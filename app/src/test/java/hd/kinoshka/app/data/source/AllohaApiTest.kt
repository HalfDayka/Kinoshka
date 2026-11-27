package hd.kinoshka.app.data.source

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AllohaApiTest {
    @Test
    fun `series catalog becomes episode tracks per translation`() {
        val json = JSONObject(
            """
            {
              "status": "success",
              "data": {
                "name": "Тест",
                "translation_iframe": {
                  "80": {"name": "Дубляж", "iframe": "https://miyagi-as.stravers.live/?token_movie=t&translation=80&token=x"}
                },
                "seasons": {
                  "1": {
                    "season": 1,
                    "episodes": {
                      "1": {"episode": 1, "translation": {
                        "80": {"translation": "Дубляж", "iframe": "https://miyagi-as.stravers.live/?token_movie=t&translation=80&season=1&episode=1&token=x"},
                        "93": {"translation": "Оригинал", "iframe": "https://miyagi-as.stravers.live/?token_movie=t&translation=93&season=1&episode=1&token=x"}
                      }},
                      "2": {"episode": 2, "translation": {
                        "80": {"translation": "Дубляж", "iframe": "https://miyagi-as.stravers.live/?token_movie=t&translation=80&season=1&episode=2&token=x"}
                      }}
                    }
                  }
                }
              }
            }
            """.trimIndent()
        )
        val parse = AllohaApi.parseCatalog(1, json)
        assertNotNull(parse)
        assertEquals("Alloha", parse!!.sourceName)
        assertEquals(3, parse.tracks.size)
        assertEquals(setOf("Дубляж", "Оригинал"), parse.tracks.map { it.dubTitle }.toSet())
        assertEquals(listOf(1, 1, 2), parse.tracks.map { it.episodeNumber })
        assertEquals(1, parse.tracks.first { it.dubTitle == "Дубляж" }.seasonNumber)
        assertEquals("https://miyagi-as.stravers.live/?token_movie=t&translation=80&season=1&episode=1&token=x",
            parse.tracks.first { it.dubTitle == "Дубляж" }.playerUrl)
    }

    @Test
    fun `movie catalog keeps one voice row per translation`() {
        val json = JSONObject(
            """
            {
              "status": "success",
              "data": {
                "name": "Фильм",
                "translation_iframe": {
                  "93": {"name": "Оригинал", "iframe": "https://example.test/orig"},
                  "80": {"name": "Дубляж", "iframe": "https://example.test/dub"}
                }
              }
            }
            """.trimIndent()
        )
        val parse = AllohaApi.parseCatalog(2, json)
        assertNotNull(parse)
        assertEquals(0, parse!!.tracks.size)
        assertEquals(setOf("Оригинал" to "https://example.test/orig", "Дубляж" to "https://example.test/dub"), parse.voiceRows.toSet())
    }

    @Test
    fun `placeholder translation names become a readable original row`() {
        val json = JSONObject(
            """
            {
              "status": "success",
              "data": {
                "name": "Тест",
                "seasons": {
                  "1": {
                    "season": 1,
                    "episodes": {
                      "1": {"episode": 1, "translation": {
                        "1": {"translation": "Не требуется", "iframe": "https://example.test/1"}
                      }}
                    }
                  }
                }
              }
            }
            """.trimIndent()
        )
        val parse = AllohaApi.parseCatalog(4, json)
        assertNotNull(parse)
        assertEquals(listOf("Оригинал"), parse!!.tracks.map { it.dubTitle })
        assertEquals(listOf("Оригинал"), parse.voiceRows.map { it.first })
    }

    @Test
    fun `invalid status returns null`() {
        val json = JSONObject("""{"status":"error"}""")
        assertNull(AllohaApi.parseCatalog(3, json))
    }

    @Test
    fun `alloha iframe detection survives rotating hosts`() {
        assertEquals(true, AllohaApi.isAllohaIframe("https://miyagi-as.stravers.live/?token_movie=x&token=y"))
        assertEquals(true, AllohaApi.isAllohaIframe("https://other.cdn.example/play?token_movie=x"))
        assertEquals(false, AllohaApi.isAllohaIframe("https://cdn.example/master.m3u8"))
    }

    @Test
    fun `shikimori row key merges voice types but keeps subtitles separate`() {
        val voice1 = ShikimoriVideoApi.CvhItem("vk1", "AnimeVost", "Одноголосый", 4, 1)
        val voice2 = voice1.copy(voiceType = "Многоголосый", episode = 14)
        val subtitles = voice1.copy(voiceType = "Субтитры")
        assertEquals(ShikimoriVideoApi.rowKey(voice1), ShikimoriVideoApi.rowKey(voice2))
        assertNotEquals(ShikimoriVideoApi.rowKey(voice1), ShikimoriVideoApi.rowKey(subtitles))
        assertEquals("sub", ShikimoriVideoApi.rowType(subtitles))
    }
}
