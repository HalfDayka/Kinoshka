package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.WebmasterNative
import hd.kinoshka.app.data.source.WebmasterStreamSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

/**
 * JNI smoke для Collaps/Voidboost на реальном `libkino_core.so`.
 *
 * Запуск: `:app:connectedDebugAndroidTest --tests "*WebmasterNativeJniTest*"`.
 * Если `.so` не попала в APK (например, собрана с `-Pkino.rust.skip=true`),
 * тесты пропускаются через Assume, а не падают.
 */
@RunWith(AndroidJUnit4::class)
class WebmasterNativeJniTest {

    private val collapsSeriesHtml = "<html><script>\nmakePlayer({title:\"Шоу\",playlist:{seasons:[{season:1,episodes:[" +
        "{episode:1,hls:\"https://c/e1.m3u8\",title:\"Начало\",audio:{names:[\"Дубляж\"]},cc:[]}," +
        "{episode:2,hls:\"https://c/e2.m3u8\",title:\"Второй\",audio:{names:[\"Дубляж\"]}}]}]}});\n</script>"

    private val collaps2026Html = "<script>function makePlayer(opts) { var s; if (!window.VenomPlayer) { throw 'PLAYER_LOAD_FAIL_' } }</script>" +
        "<script>makePlayer({" +
        "poster: 'data:image/gif;base64,R0lGODlhAQABAICTAEAOw=='," +
        "ui: { prevNext:  true  }," +
        "playlist: { open: true , autoNext: true , id: 5780 , current: { season:  5 , episode: \"1\" }," +
        "seasons:[{\"season\":1,\"blocked\":false,\"episodes\":[{\"episode\":\"1\",\"hls\":\"https://c/e1.m3u8\"," +
        "\"title\":\"Пацаны (1 сезон) - 1 серия\",\"audio\":{\"order\":[0,1],\"names\":[\"LostFilm\",\"Кубик в кубе\"]},\"cc\":[],\"duration\":3609}]}]," +
        "tracker: function() { var t = false; if (lastTracker + 3e5 < now) t = !t; return (t) ?\"wss://t5.zcvh.net/v1/ws\" :\"wss://t6.zcvh.net/v1/ws\" }," +
        "longDownload: 30 * 1000 }" +
        "});</script>"

    private val collapsMovieHtml =
        "makePlayer({title:\"Фильм\",source:{hls:\"https://c/master.m3u8\",audio:{names:[\"Многоголосый\"]}}});"

    private val voidboostHtml = "<select name=\"translator\" onchange=\"x()\">" +
        "<option value=\"0\" data-token=\"abc123\">Дубляж</option>" +
        "<option value=\"1\" data-token=\"def456\">Многоголосый</option>" +
        "</select>" +
        "<select name=\"season\"><option value=\"1\">1 сезон</option><option value=\"2\">2 сезон</option></select>" +
        "<select name=\"episode\"><option value=\"1\">Серия 1</option><option value=\"2\">Серия 2</option></select>"

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "libkino_core.so / JNI Collaps+Voidboost provider недоступен",
            WebmasterNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = WebmasterNative.provider
        WebmasterNative.provider = null
        return try {
            block()
        } finally {
            WebmasterNative.provider = saved
        }
    }

    @Test
    fun collapsSeriesGoesThroughJniAndMatchesKotlin() {
        requireNative()

        val native = WebmasterNative.parseCollapsMakePlayer(collapsSeriesHtml)
        assertNotNull("JNI collaps не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseCollapsMakePlayer(collapsSeriesHtml)
        }

        assertEquals(kotlin, native)
        assertEquals(1, native!!.seasons.size)
        assertEquals("https://c/e1.m3u8", native.seasons[0].episodes[0].hls)
        assertEquals(listOf("Дубляж"), native.seasons[0].episodes[0].audioNames)
    }

    @Test
    fun collaps2026ConfigGoesThroughJniAndMatchesKotlin() {
        requireNative()

        val native = WebmasterNative.parseCollapsMakePlayer(collaps2026Html)
        assertNotNull("JNI collaps 2026 не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseCollapsMakePlayer(collaps2026Html)
        }

        assertEquals(kotlin, native)
        val episode = native!!.seasons[0].episodes[0]
        assertEquals("https://c/e1.m3u8", episode.hls)
        assertEquals(listOf(0, 1), episode.audioOrder)
    }

    @Test
    fun collapsMovieGoesThroughJniAndMatchesKotlin() {
        requireNative()

        val native = WebmasterNative.parseCollapsMakePlayer(collapsMovieHtml)
        assertNotNull("JNI collaps movie не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseCollapsMakePlayer(collapsMovieHtml)
        }

        assertEquals(kotlin, native)
        assertEquals("https://c/master.m3u8", native!!.movieHls)
        assertNull(native.movieMp4)
        assertEquals(listOf("Многоголосый"), native.movieAudio)
    }

    @Test
    fun collapsEdlGoesThroughJni() {
        requireNative()

        assertEquals(
            "edl://%28%https://c/v.m3u8?token=a&b=1;!new_stream;%16%https://c/a.m3u8",
            WebmasterNative.collapsEdl("https://c/v.m3u8?token=a&b=1", "https://c/a.m3u8"),
        )
        assertEquals("https://c/v.m3u8", WebmasterNative.collapsEdl("https://c/v.m3u8", null))
    }

    @Test
    fun voidboostEmbedGoesThroughJniAndMatchesKotlin() {
        requireNative()

        val native = WebmasterNative.parseVoidboostEmbed(voidboostHtml)
        assertNotNull("JNI voidboost embed не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVoidboostEmbed(voidboostHtml)
        }

        assertEquals(kotlin, native)
        assertEquals(2, native!!.voices.size)
        assertEquals("def456", native.voices[1].token)
        assertEquals(listOf(1, 2), native.seasons)
        assertEquals("Серия 2", native.episodes[1].title)
    }

    @Test
    fun voidboostDecodeGoesThroughJniAndMatchesKotlin() {
        requireNative()

        val decoded =
            "[1080p]//s1.voidboost.tv/p/1/1/1080.mp4,[720p]//s1.voidboost.tv/p/1/1/720.mp4"
        val payload = "xx" + Base64.getEncoder().encodeToString(decoded.toByteArray(Charsets.UTF_8))
        val junk = Base64.getEncoder().encodeToString("@#".toByteArray(Charsets.UTF_8))
        val raw = "#h" + payload.substring(0, 12) + "//_//" + junk + "//_//" + payload.substring(12)

        assertEquals(decoded, WebmasterNative.decodeVoidboostFile(raw))
        assertEquals("", WebmasterNative.decodeVoidboostFile("not base64 at all"))
        assertEquals(
            kotlinOnly { WebmasterStreamSources.decodeVoidboostFile(raw) },
            WebmasterNative.decodeVoidboostFile(raw),
        )
    }

    @Test
    fun voidboostQualityChunksGoThroughJniAndMatchKotlin() {
        requireNative()

        val decoded =
            "[1080p]//s1/x/1080.mp4 or //s2/x/1080.mp4,[720p]//s1/x/720.mp4,[1080p Ultra]//s1/x/1080u.mp4"
        val native = WebmasterNative.parseVoidboostQualityChunks(decoded)
        assertNotNull("JNI voidboost ladder не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVoidboostQualityChunks(decoded)
        }

        assertEquals(kotlin, native)
        assertEquals(listOf("1080p", "720p"), native!!.keys.toList())
        assertEquals("https://s2/x/1080.mp4", native["1080p"])
        assertTrue(native.isNotEmpty())
    }
}
