package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.AllohaApi
import hd.kinoshka.app.data.source.AllohaNative
import hd.kinoshka.app.data.source.KinoSourceNative
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * JNI smoke для Alloha на реальном `libkino_core.so`.
 *
 * Запуск: `:app:connectedDebugAndroidTest --tests "*AllohaNativeJniTest*"`.
 * Если `.so` не попала в APK (например, собрана с `-Pkino.rust.skip=true`),
 * тесты пропускаются через Assume, а не падают.
 */
@RunWith(AndroidJUnit4::class)
class AllohaNativeJniTest {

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

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "libkino_core.so / JNI Alloha provider недоступен",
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
    fun parseCatalogGoesThroughJniAndKeepsVoiceRows() {
        requireNative()

        val parse = AllohaNative.parseCatalog(42, seriesJson)
        assertNotNull("JNI Alloha parse не разобрался", parse)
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
        assertEquals(mapOf("Auto" to "https://stravers.live/p/orig/1"), parse.qualities)
        assertEquals(3, parse.ladders.size)
    }

    @Test
    fun parseCatalogMatchesKotlinFallback() {
        requireNative()

        // Production path: AllohaApi passes root.toString() to native and the
        // Kotlin parser sees the same JSONObject order, so the whole
        // SourceParse (including track order and default url) must match.
        val native = AllohaApi.parseCatalog(42, JSONObject(seriesJson))
        assertNotNull("JNI Alloha parse не разобрался", native)
        val kotlin = kotlinOnly { AllohaApi.parseCatalog(42, JSONObject(seriesJson)) }
        assertNotNull("Kotlin fallback не разобрался", kotlin)

        assertEquals(kotlin, native)
        assertEquals(
            listOf("alloha|0", "alloha|10", "alloha|20"),
            native!!.tracks.map { it.dubId },
        )
    }

    @Test
    fun iframeAndNormalizeGoThroughJni() {
        requireNative()

        assertTrue(AllohaNative.isIframe("https://miyagi-as.stravers.live/?token_movie=x") == true)
        assertTrue(AllohaNative.isIframe("https://other.cdn.example/play?token_movie=x") == true)
        assertFalse(AllohaNative.isIframe("https://cdn.example/master.m3u8") == true)

        assertEquals("Оригинал", AllohaNative.normalizeName("не требуется"))
        assertEquals("Оригинал", AllohaNative.normalizeName("  "))
        assertEquals("AniDUB", AllohaNative.normalizeName("AniDUB"))
    }
}
