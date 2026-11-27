package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Декодер JSON `SourceParse` из C ABI: все поля, порядок voiceRows/tracks и
 * поведение без провайдера. Сеть/JNI здесь не нужны — провайдер подменяется.
 */
class AllohaNativeTest {

    private val json =
        """
        {
          "sourceName": "Alloha",
          "url": "https://stravers.live/p/orig/1",
          "headers": {"Referer": "https://alloha.tv/"},
          "qualities": {"Auto": "https://stravers.live/p/orig/1"},
          "voiceRows": [
            ["Оригинал", "https://stravers.live/p/orig/1"],
            ["AniDUB", "https://stravers.live/p/10/1"]
          ],
          "tracks": [
            {
              "dubId": "alloha|0",
              "dubTitle": "Оригинал",
              "seasonNumber": 1,
              "episodeNumber": 1,
              "title": null,
              "playerUrl": "https://stravers.live/p/orig/1"
            },
            {
              "dubId": "alloha|10",
              "dubTitle": "AniDUB",
              "seasonNumber": 1,
              "episodeNumber": 2,
              "title": "Pilot",
              "playerUrl": "https://stravers.live/p/10/1"
            }
          ],
          "ladders": {
            "https://stravers.live/p/orig/1": {"Auto": "https://stravers.live/p/orig/1"},
            "https://stravers.live/p/10/1": {"Auto": "https://stravers.live/p/10/1"}
          },
          "headersByUrl": {
            "https://stravers.live/p/orig/1": {"Referer": "https://alloha.tv/"}
          }
        }
        """.trimIndent()

    private fun withProvider(provider: AllohaNative.Provider?, block: () -> Unit) {
        val saved = AllohaNative.provider
        AllohaNative.provider = provider
        try {
            block()
        } finally {
            AllohaNative.provider = saved
        }
    }

    @Test
    fun `decodes all SourceParse fields and keeps row and track order`() {
        withProvider(
            object : AllohaNative.Provider {
                override fun parseCatalogJson(kinopoiskId: Int, catalogJson: String): String = json
                override fun isIframe(url: String): Boolean = true
                override fun normalizeName(raw: String): String = "normalized"
            }
        ) {
            val parse = AllohaNative.parseCatalog(7, "{}")
            requireNotNull(parse)
            assertEquals("Alloha", parse.sourceName)
            assertEquals("https://stravers.live/p/orig/1", parse.url)
            assertEquals(mapOf("Referer" to "https://alloha.tv/"), parse.headers)
            assertEquals(
                mapOf("Auto" to "https://stravers.live/p/orig/1"),
                parse.qualities,
            )
            assertEquals(
                listOf(
                    "Оригинал" to "https://stravers.live/p/orig/1",
                    "AniDUB" to "https://stravers.live/p/10/1",
                ),
                parse.voiceRows,
            )
            assertEquals(
                listOf(
                    DdbbEpisodeTrack(
                        dubId = "alloha|0",
                        dubTitle = "Оригинал",
                        seasonNumber = 1,
                        episodeNumber = 1,
                        title = null,
                        playerUrl = "https://stravers.live/p/orig/1",
                    ),
                    DdbbEpisodeTrack(
                        dubId = "alloha|10",
                        dubTitle = "AniDUB",
                        seasonNumber = 1,
                        episodeNumber = 2,
                        title = "Pilot",
                        playerUrl = "https://stravers.live/p/10/1",
                    ),
                ),
                parse.tracks,
            )
            assertEquals(
                mapOf(
                    "https://stravers.live/p/orig/1" to
                        mapOf("Auto" to "https://stravers.live/p/orig/1"),
                    "https://stravers.live/p/10/1" to
                        mapOf("Auto" to "https://stravers.live/p/10/1"),
                ),
                parse.ladders,
            )
            assertEquals(
                mapOf(
                    "https://stravers.live/p/orig/1" to
                        mapOf("Referer" to "https://alloha.tv/"),
                ),
                parse.headersByUrl,
            )
            assertEquals(true, AllohaNative.isIframe("https://x"))
            assertEquals("normalized", AllohaNative.normalizeName("x"))
        }
    }

    @Test
    fun `absent provider returns null for every call`() {
        withProvider(null) {
            assertNull(AllohaNative.parseCatalog(7, "{}"))
            assertNull(AllohaNative.isIframe("https://stravers.live/p/1"))
            assertNull(AllohaNative.normalizeName("не требуется"))
        }
    }
}
