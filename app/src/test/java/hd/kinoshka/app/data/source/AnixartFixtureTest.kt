package hd.kinoshka.app.data.source

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnixartFixtureTest {

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/anixart/$name")

    private fun json(name: String): JSONObject = JSONObject(fixture(name))

    private fun withoutNativeProviders(block: () -> Unit) {
        val savedAnixart = AnixartNative.provider
        val savedAniStar = AniStarNative.provider
        AnixartNative.provider = null
        AniStarNative.provider = null
        try {
            block()
        } finally {
            AnixartNative.provider = savedAnixart
            AniStarNative.provider = savedAniStar
        }
    }

    @Test
    fun `search response builds title variants and matches normalized or related titles`() =
        withoutNativeProviders {
            val resp = json("search_releases.json")
            val views = AnixartVideoResolver.releaseSearchViews(resp)
            assertNotNull(views)
            views!!

            // 91001/91002 have 3 title variants each, 91003 has original + related.name_ru;
            // the entry without a positive id is skipped.
            assertEquals(8, views.size)
            assertFalse(views.any { it.key == "0" })
            assertTrue(views.any { it.key == "91003" && it.title == "Фикстурный отдельный релиз" })

            // Punctuation/case differences are normalized by TitleMatching.
            assertEquals(
                "91001",
                TitleMatching.pickBest(views, "Фикстурная сага провожающая в последний путь")
            )
            assertEquals(
                "91001",
                TitleMatching.pickBest(views, "Fixture Saga Long Journey")
            )
            // The season-2 release wins only for a season-2 query.
            assertEquals(
                "91002",
                TitleMatching.pickBest(views, "Fixture Saga Long Journey 2")
            )
            // Related.name_ru is part of the searchable titles.
            assertEquals(
                "91003",
                TitleMatching.pickBest(views, "Фикстурный отдельный релиз")
            )

            // Format fallback: content[] instead of releases[] and title_alt/related fields.
            val contentViews = AnixartVideoResolver.releaseSearchViews(
                JSONObject(
                    """{"code":0,"content":[{"id":92001,"title_alt":"Запасной вариант",""" +
                        """"related":{"name_ru":"Связанное имя"}}]}"""
                )
            )
            assertEquals(
                listOf("92001" to "Запасной вариант", "92001" to "Связанное имя"),
                contentViews?.map { it.key to it.title }
            )
            assertEquals(
                "92001",
                contentViews?.let { TitleMatching.pickBest(it, "Связанное имя") }
            )
            assertNull(
                AnixartVideoResolver.releaseSearchViews(
                    JSONObject("""{"code":1,"releases":[{"id":1,"title_ru":"Fixture"}]}""")
                )
            )
        }

    @Test
    fun `dubbers response sorts pinned and views and keeps episode counts`() =
        withoutNativeProviders {
            val dubbers = AnixartVideoResolver.parseDubbersResponse(json("dubbers_response.json"))

            assertEquals(listOf(13, 12, 11, 14, 15), dubbers.map { it.id })

            val pinned = dubbers[0]
            assertEquals("Fixture Dub Pinned", pinned.name)
            assertTrue(pinned.pinned)
            assertFalse(pinned.isSub)
            assertEquals(10, pinned.viewCount)
            assertEquals(1, pinned.episodesCount)

            val beta = dubbers[1]
            assertEquals("Fixture Dub Beta", beta.name)
            assertTrue(beta.isSub)
            assertFalse(beta.pinned)
            assertEquals(500, beta.viewCount)
            // episode_count is accepted when episodes_count is absent.
            assertEquals(12, beta.episodesCount)

            val alpha = dubbers[2]
            assertEquals("Fixture Dub Alpha", alpha.name)
            assertFalse(alpha.isSub)
            assertEquals(120, alpha.viewCount)
            assertEquals(12, alpha.episodesCount)

            val unnamed = dubbers[3]
            assertEquals("Озвучка 14", unnamed.name)
            assertTrue(unnamed.isSub)
            assertEquals(50, unnamed.viewCount)
            assertEquals(0, unnamed.episodesCount)

            val partial = dubbers[4]
            assertEquals("Fixture Dub Partial", partial.name)
            assertEquals(0, partial.viewCount)
            assertFalse(partial.pinned)
            assertEquals(0, partial.episodesCount)

            assertTrue(
                AnixartVideoResolver.parseDubbersResponse(
                    JSONObject("""{"code":1,"types":[{"id":1,"name":"Fixture"}]}""")
                ).isEmpty()
            )
        }

    @Test
    fun `official sources filter dead entries and Kodik resolves first`() =
        withoutNativeProviders {
            val sources = AnixartVideoResolver.parseSourcesResponse(json("sources_official.json"))

            assertEquals(listOf(1, 2, 4, 7), sources.map { it.id })
            assertEquals(
                listOf("Sibnet", "Libria", "Источник 4", "Kodik"),
                sources.map { it.name }
            )

            val ordered = AnixartVideoResolver.orderSourcesForResolve(sources)
            assertEquals(listOf(7, 1, 2, 4), ordered.map { it.id })

            assertTrue(
                AnixartVideoResolver.parseSourcesResponse(
                    JSONObject("""{"code":1,"sources":[{"id":7,"name":"Kodik"}]}""")
                ).isEmpty()
            )
            assertTrue(
                AnixartVideoResolver.parseSourcesResponse(
                    JSONObject("""{"code":0,"sources":{"unexpected":true}}""")
                ).isEmpty()
            )
        }

    @Test
    fun `sources updates fallback dedups and filters by dubber`() =
        withoutNativeProviders {
            val updates = AnixartVideoResolver.parseSourcesFromUpdatesResponse(
                json("sources_updates.json"),
                dubberId = 11
            )

            assertEquals(listOf(7, 1, 4), updates.map { it.id })
            assertEquals(listOf("Kodik", "Sibnet", "Источник 4"), updates.map { it.name })

            assertTrue(
                AnixartVideoResolver.parseSourcesFromUpdatesResponse(
                    json("sources_updates.json"),
                    dubberId = 99
                ).isEmpty()
            )
            assertTrue(
                AnixartVideoResolver.parseSourcesFromUpdatesResponse(
                    JSONObject("""{"code":0,"content":[]}"""),
                    dubberId = 11
                ).isEmpty()
            )
            assertTrue(
                AnixartVideoResolver.parseSourcesFromUpdatesResponse(
                    JSONObject(
                        """{"code":1,"content":[{"last_episode_type_update_id":11,""" +
                            """"last_episode_source_update_id":7,""" +
                            """"last_episode_source_update_name":"Kodik"}]}"""
                    ),
                    dubberId = 11
                ).isEmpty()
            )
        }

    @Test
    fun `episodes listing sorts dedups and fills defaults`() = withoutNativeProviders {
        val episodes = AnixartVideoResolver.parseEpisodesResponse(json("episodes_listing.json"))

        assertEquals(listOf(1, 2, 4), episodes.map { it.position })
        assertEquals(
            listOf(
                "/seria/1/fixture/480p",
                "https://player.fixture.invalid/seria/2/fixture/720p",
                "https://cdn.fixture.invalid/4.m3u8"
            ),
            episodes.map { it.url }
        )

        val ep1 = episodes[0]
        assertEquals("Серия", ep1.name)
        assertEquals("/seria/1/fixture/480p", ep1.url)
        assertFalse(ep1.iframe)

        val ep2 = episodes[1]
        assertEquals("Серия 2", ep2.name)
        assertEquals("https://player.fixture.invalid/seria/2/fixture/720p", ep2.url)
        assertTrue(ep2.iframe)

        val ep4 = episodes[2]
        assertEquals("No iframe flag", ep4.name)
        assertEquals("https://cdn.fixture.invalid/4.m3u8", ep4.url)
        assertFalse(ep4.iframe)
        assertTrue(episodes.none { it.name == "Дубль" || it.name == "Bad position" || it.name == "Blank URL" })
    }

    @Test
    fun `movie position zero matches episode one and unions best quality`() =
        withoutNativeProviders {
            val movieEpisodes = AnixartVideoResolver.parseEpisodesResponse(json("episodes_movie.json"))
            assertEquals(1, movieEpisodes.size)
            val movie = movieEpisodes.single()
            assertEquals(0, movie.position)
            assertEquals("Фильм", movie.name)
            assertEquals("https://cdn.fixture.invalid/movie/720p", movie.url)
            assertFalse(movie.iframe)

            assertTrue(AnixartVideoResolver.matchesEpisodePosition(0, 1))
            assertFalse(AnixartVideoResolver.matchesEpisodePosition(0, 2))
            assertEquals(movie, AnixartVideoResolver.findEpisodeForPlayback(movieEpisodes, 1))
            assertNull(AnixartVideoResolver.findEpisodeForPlayback(movieEpisodes, 2))

            val hdMovie = AnixartVideoResolver.Episode(
                position = 0,
                name = "Фильм HD",
                url = "https://cdn.fixture.invalid/movie/1080p",
                iframe = false
            )
            val united = AnixartVideoResolver.unionEpisodes(listOf(movieEpisodes, listOf(hdMovie)))
            assertEquals(listOf(0), united.episodes.map { it.position })
            assertEquals("Фильм", united.episodes.single().name)
            assertEquals("1080p", united.bestQuality[0])
        }

    @Test
    fun `target response parses signed movie url and falls back to requested position`() =
        withoutNativeProviders {
            val target = AnixartVideoResolver.parseTargetEpisodeResponse(
                json("target_episode.json"),
                fallbackPosition = 1
            )
            assertNotNull(target)
            target!!
            assertEquals(0, target.position)
            assertEquals("Фильм", target.name)
            assertEquals(
                "https://player.fixture.invalid/seria/0/fixture/720p?d=fixture&s=fixture",
                target.url
            )
            assertTrue(target.iframe)

            val withoutPosition = AnixartVideoResolver.parseTargetEpisodeResponse(
                JSONObject("""{"code":0,"episode":{"url":"https://cdn.fixture.invalid/ep.mp4"}}"""),
                fallbackPosition = 3
            )
            assertNotNull(withoutPosition)
            withoutPosition!!
            assertEquals(3, withoutPosition.position)
            assertEquals("Серия", withoutPosition.name)
            assertFalse(withoutPosition.iframe)

            assertNull(
                AnixartVideoResolver.parseTargetEpisodeResponse(
                    JSONObject("""{"code":0,"episode":{"url":"   "}}"""),
                    fallbackPosition = 1
                )
            )
            assertNull(
                AnixartVideoResolver.parseTargetEpisodeResponse(
                    JSONObject("""{"code":1,"episode":{"url":"https://cdn.fixture.invalid/ep.mp4"}}"""),
                    fallbackPosition = 1
                )
            )
            assertNull(
                AnixartVideoResolver.parseTargetEpisodeResponse(
                    JSONObject("""{"code":0}"""),
                    fallbackPosition = 1
                )
            )
        }

    @Test
    fun `broken empty and changed format responses degrade to empty`() =
        withoutNativeProviders {
            val brokenBody = fixture("response_broken.json")
            assertNull(AnixartVideoResolver.parseJsonObjectOrNull(brokenBody))
            assertNull(AnixartVideoResolver.parseJsonObjectOrNull(""))
            assertNull(AnixartVideoResolver.parseJsonObjectOrNull("   "))
            assertNull(AnixartVideoResolver.parseJsonObjectOrNull("<html>not json</html>"))
            assertNotNull(AnixartVideoResolver.parseJsonObjectOrNull("""{"code":0}"""))

            val empty = JSONObject("{}")
            assertTrue(AnixartVideoResolver.parseDubbersResponse(empty).isEmpty())
            assertTrue(AnixartVideoResolver.parseSourcesResponse(empty).isEmpty())
            assertTrue(AnixartVideoResolver.parseSourcesFromUpdatesResponse(empty, 11).isEmpty())
            assertTrue(AnixartVideoResolver.parseEpisodesResponse(empty).isEmpty())
            assertNull(AnixartVideoResolver.parseTargetEpisodeResponse(empty, 1))
            assertNull(AnixartVideoResolver.releaseSearchViews(empty))

            assertTrue(
                AnixartVideoResolver.parseDubbersResponse(
                    JSONObject("""{"code":0,"types":"changed format"}""")
                ).isEmpty()
            )
            assertTrue(
                AnixartVideoResolver.parseSourcesResponse(
                    JSONObject("""{"code":0,"sources":"changed format"}""")
                ).isEmpty()
            )
            assertTrue(
                AnixartVideoResolver.parseSourcesFromUpdatesResponse(
                    JSONObject("""{"code":0,"content":"changed format"}"""),
                    11
                ).isEmpty()
            )
            assertTrue(
                AnixartVideoResolver.parseEpisodesResponse(
                    JSONObject("""{"code":0,"episodes":"changed format"}""")
                ).isEmpty()
            )
            assertNull(
                AnixartVideoResolver.releaseSearchViews(
                    JSONObject("""{"code":0,"releases":"changed format"}""")
                )
            )
        }
}
