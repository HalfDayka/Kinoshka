package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.WebmasterNative
import hd.kinoshka.app.data.source.WebmasterStreamSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * Parity desktop JNA: нативные Collaps/Voidboost-парсеры должны выдавать те же
 * данные, что и исторический Kotlin-фолбэк, на golden-входах. Если Rust-ядро
 * не собрано, native-тесты пропускаются; fallback-тест работает всегда.
 */
class CollapsVoidboostNativeParityTest {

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

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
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
    fun `collaps series native matches kotlin fallback`() {
        requireNative()

        val native = WebmasterNative.parseCollapsMakePlayer(collapsSeriesHtml)
        assertNotNull("native collaps не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseCollapsMakePlayer(collapsSeriesHtml)
        }

        assertEquals(kotlin, native)
        assertEquals(1, native!!.seasons.size)
        assertEquals(listOf("Дубляж"), native.seasons[0].episodes[0].audioNames)
    }

    @Test
    fun `collaps 2026 js config native matches kotlin fallback`() {
        requireNative()

        val native = WebmasterNative.parseCollapsMakePlayer(collaps2026Html)
        assertNotNull("native collaps 2026 не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseCollapsMakePlayer(collaps2026Html)
        }

        assertEquals(kotlin, native)
        val episode = native!!.seasons[0].episodes[0]
        assertEquals("https://c/e1.m3u8", episode.hls)
        assertEquals("Пацаны (1 сезон) - 1 серия", episode.title)
        assertEquals(listOf("LostFilm", "Кубик в кубе"), episode.audioNames)
        assertEquals(listOf(0, 1), episode.audioOrder)
    }

    @Test
    fun `collaps movie native matches kotlin fallback`() {
        requireNative()

        val native = WebmasterNative.parseCollapsMakePlayer(collapsMovieHtml)
        assertNotNull("native collaps movie не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseCollapsMakePlayer(collapsMovieHtml)
        }

        assertEquals(kotlin, native)
        assertEquals("https://c/master.m3u8", native!!.movieHls)
        assertEquals(listOf("Многоголосый"), native.movieAudio)
        assertTrue(native.seasons.isEmpty())
    }

    @Test
    fun `collaps foreign embed is null in both paths`() {
        requireNative()

        assertNull(WebmasterNative.parseCollapsMakePlayer("<html>no player here</html>"))
        assertNull(
            kotlinOnly {
                WebmasterStreamSources.parseCollapsMakePlayer("<html>no player here</html>")
            }
        )
    }

    @Test
    fun `collaps real delivembd movie embed native matches kotlin fallback`() {
        requireNative()
        val fixture = File("../app/src/test/resources/custom/delivembd_matrix_301.html")
        assumeTrue("real delivembd fixture отсутствует", fixture.isFile)
        val html = fixture.readText(Charsets.UTF_8)

        val native = WebmasterNative.parseCollapsMakePlayer(html)
        assertNotNull("native collaps movie fixture не разобрался", native)
        val kotlin = kotlinOnly { WebmasterStreamSources.parseCollapsMakePlayer(html) }

        assertEquals(kotlin, native)
        assertTrue(native!!.seasons.isEmpty())
        assertEquals(17, native.movieAudio.size)
        assertEquals("Рус. Дублированный", native.movieAudio[0])
        assertEquals("Eng.Original", native.movieAudio[16])
        assertNotNull(native.movieHls)
    }

    @Test
    fun `collaps edl native matches expected fixed-length form`() {
        requireNative()

        assertEquals(
            "edl://%28%https://c/v.m3u8?token=a&b=1;!new_stream;%16%https://c/a.m3u8",
            WebmasterNative.collapsEdl("https://c/v.m3u8?token=a&b=1", "https://c/a.m3u8"),
        )
        assertEquals(
            "https://c/v.m3u8",
            WebmasterNative.collapsEdl("https://c/v.m3u8", null),
        )
        assertEquals(
            "https://c/v.m3u8",
            WebmasterNative.collapsEdl("https://c/v.m3u8", "  "),
        )
    }

    @Test
    fun `voidboost embed native matches kotlin fallback`() {
        requireNative()

        val native = WebmasterNative.parseVoidboostEmbed(voidboostHtml)
        assertNotNull("native voidboost embed не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVoidboostEmbed(voidboostHtml)
        }

        assertEquals(kotlin, native)
        assertEquals(2, native!!.voices.size)
        assertEquals("abc123", native.voices[0].token)
        assertEquals(listOf(1, 2), native.seasons)
        assertEquals(listOf(1, 2), native.episodes.map { it.number })
    }

    @Test
    fun `voidboost decode native matches kotlin fallback`() {
        requireNative()

        val decoded =
            "[1080p]//s1.voidboost.tv/p/1/1/1080.mp4,[720p]//s1.voidboost.tv/p/1/1/720.mp4"
        val payload = "xx" + Base64.getEncoder().encodeToString(decoded.toByteArray(Charsets.UTF_8))
        val junk = Base64.getEncoder().encodeToString("@#".toByteArray(Charsets.UTF_8))
        val raw = "#h" + payload.substring(0, 12) + "//_//" + junk + "//_//" + payload.substring(12)

        assertEquals(decoded, WebmasterNative.decodeVoidboostFile(raw))
        val kotlin = kotlinOnly { WebmasterStreamSources.decodeVoidboostFile(raw) }
        assertEquals(kotlin, WebmasterNative.decodeVoidboostFile(raw))
        assertEquals("", WebmasterNative.decodeVoidboostFile("not base64 at all"))
    }

    @Test
    fun `voidboost quality chunks native match kotlin fallback and order`() {
        requireNative()

        val decoded =
            "[1080p]//s1/x/1080.mp4 or //s2/x/1080.mp4,[720p]//s1/x/720.mp4,[1080p Ultra]//s1/x/1080u.mp4"
        val native = WebmasterNative.parseVoidboostQualityChunks(decoded)
        assertNotNull("native voidboost ladder не разобрался", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVoidboostQualityChunks(decoded)
        }

        assertEquals(kotlin, native)
        assertEquals(listOf("1080p", "720p"), native!!.keys.toList())
        assertEquals("https://s2/x/1080.mp4", native["1080p"])
        assertEquals("https://s1/x/720.mp4", native["720p"])
    }

    @Test
    fun `kotlin fallback still parses when no native provider is installed`() {
        val collaps = kotlinOnly {
            WebmasterStreamSources.parseCollapsMakePlayer(collapsSeriesHtml)
        }
        assertNotNull(collaps)
        assertEquals("https://c/e1.m3u8", collaps!!.seasons[0].episodes[0].hls)

        val embed = kotlinOnly { WebmasterStreamSources.parseVoidboostEmbed(voidboostHtml) }
        assertEquals(2, embed.voices.size)

        val ladder = kotlinOnly {
            WebmasterStreamSources.parseVoidboostQualityChunks("[720p]//h/x.mp4")
        }
        assertEquals("https://h/x.mp4", ladder["720p"])
    }
}
