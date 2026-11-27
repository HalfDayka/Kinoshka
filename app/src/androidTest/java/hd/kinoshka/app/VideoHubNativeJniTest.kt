package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.VideoHubApi
import hd.kinoshka.app.data.source.VideoHubNative
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * JNI smoke для VideoHub на реальном `libkino_core.so`.
 *
 * Запуск: `:app:connectedDebugAndroidTest --tests "*VideoHubNativeJniTest*"`.
 * Если `.so` не попала в APK (например, собрана с `-Pkino.rust.skip=true`),
 * тесты пропускаются через Assume, а не падают.
 */
@RunWith(AndroidJUnit4::class)
class VideoHubNativeJniTest {

    private val seriesJson =
        """
        {
          "isSerial": true,
          "items": [
            {
              "vkId": "v1",
              "season": 1,
              "episode": 1,
              "voiceStudio": "AniDUB",
              "voiceType": "Многоголосый"
            },
            {
              "vkId": "v2",
              "season": 1,
              "episode": 2,
              "voiceStudio": "",
              "voiceType": "не требуется"
            }
          ]
        }
        """.trimIndent()

    private val videoJson =
        """
        {
          "sources": {
            "mpeg2kUrl": "https://cdn/2160.mp4",
            "mpeg4kUrl": "https://cdn/1440.mp4",
            "mpegQhdUrl": "https://cdn/1440-alt.mp4",
            "mpegFullHdUrl": "http://cdn/1080.mp4",
            "mpegHighUrl": "https://cdn/720.mp4"
          }
        }
        """.trimIndent()

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "libkino_core.so / JNI VideoHub provider недоступен",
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
    fun parsePlaylistGoesThroughJniAndKeepsVoiceRows() {
        requireNative()

        val parse = VideoHubNative.parsePlaylist(seriesJson, isSeries = true)
        assertNotNull("JNI VideoHub playlist не разобрался", parse)
        assertEquals("VideoHub", parse!!.sourceName)
        assertEquals("videohub://v1", parse.url)
        assertEquals(
            listOf(
                "AniDUB • Многоголосый" to "videohub://v1",
                "Оригинал" to "videohub://v2",
            ),
            parse.voiceRows,
        )
        assertEquals(
            listOf("videohub|AniDUB|Многоголосый", "videohub||не требуется"),
            parse.tracks.map { it.dubId },
        )
        assertEquals(listOf(1, 1), parse.tracks.map { it.seasonNumber })
        assertEquals(listOf(1, 2), parse.tracks.map { it.episodeNumber })
        assertEquals(mapOf("Auto" to "videohub://v1"), parse.qualities)
        assertTrue(parse.ladders.isEmpty())
    }

    @Test
    fun parsePlaylistMatchesKotlinFallback() {
        requireNative()

        val native = VideoHubApi.parsePlaylist(seriesJson, isSeries = true)
        assertNotNull("JNI VideoHub parse не разобрался", native)
        val kotlin = kotlinOnly { VideoHubApi.parsePlaylist(seriesJson, isSeries = true) }
        assertNotNull("Kotlin fallback не разобрался", kotlin)

        assertEquals(kotlin, native)
    }

    @Test
    fun parseVideoAndLazyDetectionGoThroughJni() {
        requireNative()

        val native = VideoHubNative.parseVideo(videoJson)
        assertNotNull("JNI VideoHub ladder не разобрался", native)
        val kotlin = kotlinOnly { VideoHubApi.parseVideo(JSONObject(videoJson)) }
        assertNotNull("Kotlin fallback ladder не разобрался", kotlin)
        assertEquals(kotlin, native)
        assertEquals(listOf("2160p", "1440p", "720p"), native!!.keys.toList())
        assertEquals("https://cdn/1440.mp4", native["1440p"])
        assertNull(native["1080p"])
        assertEquals("2160p", VideoHubNative.bestQualityKey(native))

        assertTrue(VideoHubApi.isLazyLink("videohub://v1"))
        assertTrue(VideoHubApi.isLazyLink("VIDEOHUB://v1"))
        assertEquals(false, VideoHubApi.isLazyLink("https://cdn.example/video.mp4"))
    }
}
