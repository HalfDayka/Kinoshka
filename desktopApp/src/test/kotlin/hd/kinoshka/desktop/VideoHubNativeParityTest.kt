package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.VideoHubApi
import hd.kinoshka.app.data.source.VideoHubNative
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Parity desktop JNA: C ABI VideoHub и исторический Kotlin-парсер должны
 * выдавать одинаковые данные на golden-входах. Если Rust-ядро не собрано,
 * native-тесты пропускаются; fallback-тест работает всегда.
 */
class VideoHubNativeParityTest {

    private val seriesJson =
        """
        {
          "isSerial": true,
          "items": [
            {
              "vkId": " v1 ",
              "season": 1,
              "episode": 1,
              "voiceStudio": "AniDUB",
              "voiceType": "Многоголосый"
            },
            {
              "vkId": "v2",
              "season": 1,
              "episode": 1,
              "voiceStudio": " AniDUB ",
              "voiceType": "Многоголосый"
            },
            {
              "vkId": "v3",
              "season": 1,
              "episode": 2,
              "voiceStudio": "",
              "voiceType": "не требуется"
            },
            {"vkId": "", "season": 1, "episode": 1},
            {"vkId": "v4", "season": 0, "episode": 1},
            {"vkId": "v5", "season": 1, "episode": 0},
            {
              "vkId": "v6",
              "season": 2,
              "episode": 3,
              "voiceStudio": "AniDUB",
              "voiceType": "unknown"
            }
          ]
        }
        """.trimIndent()

    private val movieJson =
        """
        {
          "isSerial": false,
          "items": [
            {
              "vkId": "movie-v1",
              "voiceStudio": "Мосфильм-Мастер",
              "voiceType": "Дубляж"
            }
          ]
        }
        """.trimIndent()

    private val videoJson =
        """
        {
          "sources": {
            "mpeg2kUrl": " https://cdn/2160.mp4 ",
            "mpeg4kUrl": "https://cdn/1440-first.mp4",
            "mpegQhdUrl": "https://cdn/1440-second.mp4",
            "mpegFullHdUrl": "http://cdn/1080.mp4",
            "mpegHighUrl": "HTTPS://CDN/720.mp4",
            "mpegMediumUrl": "",
            "mpegLowUrl": "https://cdn/360.mp4",
            "mpegLowestUrl": "https://cdn/240.mp4",
            "mpegTinyUrl": "https://cdn/144.mp4"
          }
        }
        """.trimIndent()

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            VideoHubNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = VideoHubNative.provider
        VideoHubNative.provider = null
        return try {
            block()
        } finally {
            VideoHubNative.provider = saved
        }
    }

    @Test
    fun `native provider loads and parses series playlist`() {
        requireNative()
        assertTrue("DesktopRustCore не загрузился", DesktopRustCore.isLoaded)

        val parse = VideoHubNative.parsePlaylist(seriesJson, isSeries = true)
        assertNotNull("native VideoHub playlist не разобрался", parse)
        assertEquals("VideoHub", parse!!.sourceName)
        assertEquals("videohub://v1", parse.url)
        assertEquals(
            listOf(
                "AniDUB • Многоголосый" to "videohub://v1",
                "Оригинал" to "videohub://v3",
                "AniDUB" to "videohub://v6",
            ),
            parse.voiceRows,
        )
        assertEquals(
            listOf(
                "videohub|AniDUB|Многоголосый",
                "videohub|AniDUB|Многоголосый",
                "videohub||не требуется",
                "videohub|AniDUB|unknown",
            ),
            parse.tracks.map { it.dubId },
        )
        assertEquals(listOf(1, 1, 1, 2), parse.tracks.map { it.seasonNumber })
        assertEquals(listOf(1, 1, 2, 3), parse.tracks.map { it.episodeNumber })
        assertEquals(
            setOf(
                "videohub://v1",
                "videohub://v2",
                "videohub://v3",
                "videohub://v6",
            ),
            parse.headersByUrl.keys,
        )
        assertTrue(parse.ladders.isEmpty())
        assertTrue(parse.headers["User-Agent"]!!.contains("Android 15"))
    }

    @Test
    fun `series native matches kotlin fallback`() {
        requireNative()

        val native = VideoHubNative.parsePlaylist(seriesJson, isSeries = true)
        assertNotNull("native VideoHub playlist не разобрался", native)
        val kotlin = kotlinOnly { VideoHubApi.parsePlaylist(seriesJson, isSeries = true) }
        assertNotNull("Kotlin fallback не разобрался", kotlin)
        val viaApi = VideoHubApi.parsePlaylist(seriesJson, isSeries = true)
        assertNotNull("VideoHubApi с native-провайдером не разобрался", viaApi)

        assertEquals(kotlin, native)
        assertEquals(kotlin, viaApi)
    }

    @Test
    fun `video ladder native matches kotlin fallback and keeps order`() {
        requireNative()

        val native = VideoHubNative.parseVideo(videoJson)
        assertNotNull("native VideoHub ladder не разобрался", native)
        val kotlin = kotlinOnly { VideoHubApi.parseVideo(JSONObject(videoJson)) }
        assertNotNull("Kotlin fallback ladder не разобрался", kotlin)

        assertEquals(kotlin, native)
        assertEquals(
            listOf("2160p", "1440p", "720p", "360p", "240p", "144p"),
            native!!.keys.toList(),
        )
        assertEquals("https://cdn/2160.mp4", native["2160p"])
        assertEquals("https://cdn/1440-first.mp4", native["1440p"])
        assertEquals("HTTPS://CDN/720.mp4", native["720p"])
        assertNull(native["1080p"])
    }

    @Test
    fun `movie playlist has no pure parse and lazy detection matches`() {
        requireNative()

        assertNull(VideoHubNative.parsePlaylist(movieJson, isSeries = false))
        assertNull(kotlinOnly { VideoHubApi.parsePlaylist(movieJson, isSeries = false) })

        for (url in listOf("videohub://123", "VIDEOHUB://123", "VideoHub://123")) {
            assertEquals(
                "isLazyLink($url)",
                kotlinOnly { VideoHubApi.isLazyLink(url) },
                VideoHubApi.isLazyLink(url),
            )
            assertEquals(true, VideoHubApi.isLazyLink(url))
        }
        assertEquals(false, VideoHubApi.isLazyLink("https://cdn.example/video.mp4"))
    }

    @Test
    fun `native best key matches kotlin fallback`() {
        requireNative()

        val native = VideoHubNative.parseVideo(videoJson)!!
        assertEquals("2160p", VideoHubNative.bestQualityKey(native))
        assertEquals(
            "2160p",
            kotlinOnly {
                native.entries.maxByOrNull {
                    it.key.removeSuffix("p").toIntOrNull() ?: 0
                }?.key
            },
        )
    }

    @Test
    fun `kotlin fallback still parses when no native provider is installed`() {
        val parse = kotlinOnly { VideoHubApi.parsePlaylist(seriesJson, isSeries = true) }
        assertNotNull(parse)
        assertEquals("videohub://v1", parse!!.url)
        assertEquals(4, parse.tracks.size)
        assertEquals(
            listOf("AniDUB • Многоголосый", "Оригинал", "AniDUB"),
            parse.voiceRows.map { it.first },
        )

        val ladder = kotlinOnly { VideoHubApi.parseVideo(JSONObject(videoJson)) }
        assertNotNull(ladder)
        assertEquals(listOf("2160p", "1440p", "720p", "360p", "240p", "144p"), ladder!!.keys.toList())
        assertTrue(kotlinOnly { VideoHubApi.isLazyLink("VIDEOHUB://v1") })
    }
}
