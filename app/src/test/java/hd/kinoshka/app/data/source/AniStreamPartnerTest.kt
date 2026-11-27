package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class AniStreamPartnerTest {

    @Test
    fun `parses partner title card with reactions and episodes`() {
        val json = """
            {
              "data": {
                "title": "Golden Time",
                "external_key": "shikimori:17895",
                "poster": "https://example/poster.jpg",
                "url": "https://anistream.ru/anime/1001083",
                "reactions": [
                  {
                    "reactioner": {
                      "id": 22,
                      "name": "Жмиль",
                      "avatar_url": "https://example/avatar.jpg",
                      "url": "https://anistream.ru/reactioners/22"
                    },
                    "episodes": [
                      {
                        "number": 1,
                        "title": "1 сезон, 1-12 серии",
                        "release_date": "2025-12-02",
                        "duration": 16989,
                        "url": "https://anistream.ru/watch/1001083?reactioner=22&episode=1"
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val title = AniStreamRepository.parseTitleJson(json)
        assertNotNull(title)
        assertEquals("Golden Time", title!!.title)
        assertEquals("shikimori:17895", title.externalKey)
        assertEquals(1, title.reactions.size)

        val reaction = title.reactions.first()
        assertEquals(22, reaction.reactioner.id)
        assertEquals("Жмиль", reaction.reactioner.name)
        assertEquals(1, reaction.episodes.size)

        val episode = reaction.episodes.first()
        assertEquals(1, episode.number)
        assertEquals("1 сезон, 1-12 серии", episode.title)
        assertEquals(16989, episode.durationSeconds)
        assertEquals(
            "https://anistream.ru/watch/1001083?reactioner=22&episode=1",
            episode.url
        )
    }

    @Test
    fun `returns null when there are no reactions`() {
        val title = AniStreamRepository.parseTitleJson(
            """{"title":"Empty","reactions":[]}"""
        )
        assertEquals(null, title)
    }
}
