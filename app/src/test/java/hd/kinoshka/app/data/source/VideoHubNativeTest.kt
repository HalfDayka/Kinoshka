package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Декодер JSON VideoHub из C ABI: все поля `SourceParse`, порядок
 * `voiceRows`/`tracks`/качеств и поведение без провайдера. Сеть/JNI здесь не
 * нужны — провайдер подменяется.
 */
class VideoHubNativeTest {

    private val sourceParseJson =
        """
        {
          "sourceName": "VideoHub",
          "url": "videohub://v1",
          "headers": {"User-Agent": "UA"},
          "qualities": {"Auto": "videohub://v1"},
          "voiceRows": [
            ["AniDUB • Многоголосый", "videohub://v1"],
            ["Оригинал", "videohub://v2"]
          ],
          "tracks": [
            {
              "dubId": "videohub|AniDUB|Многоголосый",
              "dubTitle": "AniDUB • Многоголосый",
              "seasonNumber": 1,
              "episodeNumber": 1,
              "title": null,
              "playerUrl": "videohub://v1"
            },
            {
              "dubId": "videohub||не требуется",
              "dubTitle": "Оригинал",
              "seasonNumber": 1,
              "episodeNumber": 2,
              "title": "Серия",
              "playerUrl": "videohub://v2"
            }
          ],
          "ladders": {},
          "headersByUrl": {
            "videohub://v1": {"User-Agent": "UA"},
            "videohub://v2": {"User-Agent": "UA"}
          }
        }
        """.trimIndent()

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

    private fun withProvider(provider: VideoHubNative.Provider?, block: () -> Unit) {
        val saved = VideoHubNative.provider
        VideoHubNative.provider = provider
        try {
            block()
        } finally {
            VideoHubNative.provider = saved
        }
    }

    @Test
    fun `decodes all SourceParse fields and keeps row and track order`() {
        withProvider(
            object : VideoHubNative.Provider {
                override fun parsePlaylistJson(json: String, isSeries: Boolean): String =
                    sourceParseJson

                override fun parseVideoJson(json: String): String? = null
                override fun isLazyLink(url: String): Boolean = true
            }
        ) {
            val parse = VideoHubNative.parsePlaylist("{}", true)
            requireNotNull(parse)
            assertEquals("VideoHub", parse.sourceName)
            assertEquals("videohub://v1", parse.url)
            assertEquals(mapOf("User-Agent" to "UA"), parse.headers)
            assertEquals(mapOf("Auto" to "videohub://v1"), parse.qualities)
            assertEquals(
                listOf(
                    "AniDUB • Многоголосый" to "videohub://v1",
                    "Оригинал" to "videohub://v2",
                ),
                parse.voiceRows,
            )
            assertEquals(
                listOf(
                    DdbbEpisodeTrack(
                        dubId = "videohub|AniDUB|Многоголосый",
                        dubTitle = "AniDUB • Многоголосый",
                        seasonNumber = 1,
                        episodeNumber = 1,
                        title = null,
                        playerUrl = "videohub://v1",
                    ),
                    DdbbEpisodeTrack(
                        dubId = "videohub||не требуется",
                        dubTitle = "Оригинал",
                        seasonNumber = 1,
                        episodeNumber = 2,
                        title = "Серия",
                        playerUrl = "videohub://v2",
                    ),
                ),
                parse.tracks,
            )
            assertEquals(
                mapOf(
                    "videohub://v1" to mapOf("User-Agent" to "UA"),
                    "videohub://v2" to mapOf("User-Agent" to "UA"),
                ),
                parse.headersByUrl,
            )
            assertTrue(parse.ladders.isEmpty())
            assertEquals(true, VideoHubNative.isLazyLink("VIDEOHUB://v1"))
        }
    }

    @Test
    fun `decodes ordered quality ladder`() {
        withProvider(
            object : VideoHubNative.Provider {
                override fun parsePlaylistJson(json: String, isSeries: Boolean): String? = null
                override fun parseVideoJson(json: String): String =
                    """{"2160p":"https://cdn/2160.mp4","1440p":"https://cdn/1440.mp4"}"""

                override fun isLazyLink(url: String): Boolean? = null
            }
        ) {
            val ladder = VideoHubNative.parseVideo("{}")
            requireNotNull(ladder)
            assertEquals(listOf("2160p", "1440p"), ladder.keys.toList())
            assertEquals("https://cdn/2160.mp4", ladder["2160p"])
        }
    }

    @Test
    fun `absent or broken provider returns null`() {
        withProvider(null) {
            assertNull(VideoHubNative.parsePlaylist("{}", true))
            assertNull(VideoHubNative.parseVideo("{}"))
            assertNull(VideoHubNative.isLazyLink("videohub://v1"))
        }
        withProvider(
            object : VideoHubNative.Provider {
                override fun parsePlaylistJson(json: String, isSeries: Boolean): String = "not json"
                override fun parseVideoJson(json: String): String = "not json"
                override fun isLazyLink(url: String): Boolean? = null
            }
        ) {
            assertNull(VideoHubNative.parsePlaylist("{}", true))
            assertNull(VideoHubNative.parseVideo("{}"))
        }
    }

    @Test
    fun `kotlin fallback parses series and video when native is absent`() {
        withProvider(null) {
            val parse = VideoHubApi.parsePlaylist(seriesJson, isSeries = true)
            requireNotNull(parse)
            assertEquals("VideoHub", parse.sourceName)
            assertEquals("videohub://v1", parse.url)
            assertEquals(2, parse.tracks.size)
            assertEquals(
                listOf(
                    "AniDUB • Многоголосый" to "videohub://v1",
                    "Оригинал" to "videohub://v2",
                ),
                parse.voiceRows,
            )

            val ladder = VideoHubApi.parseVideo(JSONObject(videoJson))
            requireNotNull(ladder)
            assertEquals(listOf("2160p", "1440p", "720p"), ladder.keys.toList())
            assertTrue(VideoHubApi.isLazyLink("VIDEOHUB://v1"))
            assertNull(VideoHubApi.parsePlaylist("""{"isSerial":false,"items":[]}""", false))

            val marker = VideoHubApi.parsePlaylist(
                """
                {
                  "isSerial": true,
                  "items": [{
                    "vkId": "v9",
                    "season": 1,
                    "episode": 1,
                    "voiceStudio": "",
                    "voiceType": "Без перевода"
                  }]
                }
                """.trimIndent(),
                isSeries = true,
            )
            assertEquals("Оригинал", marker!!.voiceRows.single().first)
        }
    }

    @Test
    fun `best quality key matches maxByOrNull semantics`() {
        assertEquals(
            "2160p",
            VideoHubNative.bestQualityKey(
                linkedMapOf(
                    "1080p" to "a",
                    "2160p" to "b",
                    "720p" to "c",
                )
            ),
        )
        assertEquals(
            "1080",
            VideoHubNative.bestQualityKey(
                linkedMapOf(
                    "1080" to "a",
                    "1080p" to "b",
                )
            ),
        )
        assertEquals("Auto", VideoHubNative.bestQualityKey(mapOf("Auto" to "a")))
        assertNull(VideoHubNative.bestQualityKey(emptyMap()))
    }
}
