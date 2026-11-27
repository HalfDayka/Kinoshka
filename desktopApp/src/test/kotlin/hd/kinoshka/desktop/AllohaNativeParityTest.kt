package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.AllohaApi
import hd.kinoshka.app.data.source.AllohaNative
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.DesktopRustCore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Parity desktop JNA: C ABI Alloha и исторический Kotlin-парсер должны
 * выдавать одинаковые данные на golden-входах. Если Rust-ядро не собрано,
 * native-тесты пропускаются; fallback-тест работает всегда.
 */
class AllohaNativeParityTest {

    private val seriesJson =
        """
        {
          "status": "success",
          "data": {
            "seasons": {
              "1": {
                "season": 1,
                "episodes": {
                  "1": {
                    "episode": 1,
                    "title": "Пилот",
                    "translation": {
                      "0": {
                        "translation": "не требуется",
                        "iframe": "https://stravers.live/p/orig/1"
                      },
                      "10": {
                        "translation": "AniDUB",
                        "iframe": "https://stravers.live/p/10/1"
                      }
                    }
                  }
                }
              },
              "2": {
                "season": 2,
                "episodes": {
                  "1": {
                    "episode": 1,
                    "title": "Финал",
                    "translation": {
                      "20": {
                        "translation": "Дубляж",
                        "iframe": "https://stravers.live/p/20/1"
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """.trimIndent()

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            AllohaNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = AllohaNative.provider
        AllohaNative.provider = null
        return try {
            block()
        } finally {
            AllohaNative.provider = saved
        }
    }

    @Test
    fun `native provider loads and parses series catalog`() {
        requireNative()
        assertTrue("DesktopRustCore не загрузился", DesktopRustCore.isLoaded)

        val parse = AllohaNative.parseCatalog(42, seriesJson)
        assertNotNull("native Alloha parse не разобрался", parse)
        assertEquals("Alloha", parse!!.sourceName)
        assertEquals("https://stravers.live/p/orig/1", parse.url)
        assertEquals(
            listOf("Оригинал", "AniDUB", "Дубляж"),
            parse.voiceRows.map { it.first },
        )
        assertEquals(
            listOf("alloha|0", "alloha|10", "alloha|20"),
            parse.tracks.map { it.dubId },
        )
        assertEquals(listOf(1, 1, 2), parse.tracks.map { it.seasonNumber })
        assertEquals(listOf(1, 1, 1), parse.tracks.map { it.episodeNumber })
        assertEquals(listOf("Пилот", "Пилот", "Финал"), parse.tracks.map { it.title })
        assertEquals(
            mapOf("Auto" to "https://stravers.live/p/orig/1"),
            parse.qualities,
        )
        assertEquals(3, parse.ladders.size)
        assertTrue(parse.headers.isEmpty())
        assertTrue(parse.headersByUrl.isEmpty())
    }

    @Test
    fun `series native matches kotlin fallback`() {
        requireNative()

        val native = AllohaNative.parseCatalog(42, seriesJson)
        assertNotNull("native Alloha parse не разобрался", native)
        val kotlin = kotlinOnly { AllohaApi.parseCatalog(42, JSONObject(seriesJson)) }
        assertNotNull("Kotlin fallback не разобрался", kotlin)
        val viaApi = AllohaApi.parseCatalog(42, JSONObject(seriesJson))
        assertNotNull("AllohaApi с native-провайдером не разобрался", viaApi)
        assertEquals(kotlin, viaApi)

        assertEquals(kotlin!!.sourceName, native!!.sourceName)
        assertEquals(kotlin.url, native.url)
        assertEquals(kotlin.headers, native.headers)
        assertEquals(kotlin.qualities, native.qualities)
        assertEquals(kotlin.ladders, native.ladders)
        assertEquals(kotlin.headersByUrl, native.headersByUrl)

        // JSONObject iteration order is unspecified, so compare rows as sets;
        // the per-episode track order is asserted on the native path above.
        assertEquals(kotlin.voiceRows.toSet(), native.voiceRows.toSet())
        val comparator = compareBy<hd.kinoshka.app.data.model.DdbbEpisodeTrack>(
            { it.seasonNumber },
            { it.episodeNumber },
            { it.dubId },
        )
        assertEquals(
            kotlin.tracks.sortedWith(comparator),
            native.tracks.sortedWith(comparator),
        )
    }

    @Test
    fun `iframe detection and name normalization match kotlin fallback`() {
        requireNative()

        val urls = listOf(
            "https://miyagi-as.stravers.live/?token_movie=x&token=y",
            "https://other.cdn.example/play?token_movie=x",
            "https://cdn.example/master.m3u8",
            "not a url",
        )
        for (url in urls) {
            assertEquals(
                "isAllohaIframe($url)",
                kotlinOnly { AllohaApi.isAllohaIframe(url) },
                AllohaNative.isIframe(url),
            )
            assertEquals(AllohaNative.isIframe(url), AllohaApi.isAllohaIframe(url))
        }
        assertEquals("Оригинал", AllohaNative.normalizeName("не требуется"))
        assertEquals("Оригинал", AllohaNative.normalizeName("  "))
        assertEquals("AniDUB", AllohaNative.normalizeName("AniDUB"))
    }

    @Test
    fun `kotlin fallback parses when no native provider is installed`() {
        assertNull(kotlinOnly { AllohaNative.parseCatalog(42, seriesJson) })
        assertNull(kotlinOnly { AllohaNative.isIframe("https://stravers.live/p/1") })
        assertNull(kotlinOnly { AllohaNative.normalizeName("не требуется") })

        val parse = kotlinOnly { AllohaApi.parseCatalog(42, JSONObject(seriesJson)) }
        assertNotNull(parse)
        assertEquals(3, parse!!.tracks.size)
        assertEquals(
            setOf(
                "Оригинал" to "https://stravers.live/p/orig/1",
                "AniDUB" to "https://stravers.live/p/10/1",
                "Дубляж" to "https://stravers.live/p/20/1",
            ),
            parse.voiceRows.toSet(),
        )
        assertNull(kotlinOnly { AllohaApi.parseCatalog(1, JSONObject("""{"status":"error"}""")) })
        assertFalse(kotlinOnly { AllohaApi.isAllohaIframe("https://cdn.example/master.m3u8") })
    }
}
