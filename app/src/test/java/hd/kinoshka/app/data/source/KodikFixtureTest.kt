package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KodikFixtureTest {

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/kodik/$name")

    @Test
    fun `movie search parses multiple dubs and drops linkless rows`() {
        val candidates = KodikMovieParser.parseCandidates(fixture("search_movie.json"))

        assertEquals(3, candidates.size)

        val first = candidates[0]
        assertEquals(MovieContentKind.MOVIE, first.kind)
        assertEquals(500001, first.kinopoiskId)
        assertEquals("tt5000001", first.imdbId)
        assertEquals("Fixture Film", first.title)
        assertEquals("Fixture Film Original", first.originalTitle)
        assertEquals(2024, first.year)
        assertEquals("101", first.translationId)
        assertEquals("Fixture Dub", first.translationTitle)
        assertEquals("https://player.fixture.invalid/video/1001/a/720p", first.topLevelPlayerUrl)
        assertTrue(first.episodes.isEmpty())

        val second = candidates[1]
        assertEquals("102", second.translationId)
        assertEquals("Fixture Dub Two", second.translationTitle)
        assertEquals("https://player.fixture.invalid/video/1001/b/1080p", second.topLevelPlayerUrl)

        val third = candidates[2]
        assertEquals("https://player.fixture.invalid/video/600002/a/480p", third.topLevelPlayerUrl)
        assertEquals("103", third.translationId)
    }

    @Test
    fun `identity filters foreign candidates and ranks matching dubs`() {
        val candidates = KodikMovieParser.parseCandidates(fixture("search_movie.json"))
        val request = MoviePlaybackRequest(
            kinopoiskId = 500001,
            imdbId = "tt5000001",
            titles = listOf("Fixture Film"),
            year = 2024,
            kind = MovieContentKind.MOVIE
        )

        val acceptedByKp = KodikMovieParser.acceptedCandidates(
            request,
            candidates,
            KodikMovieParser.MatchOrigin.KINOPOISK_ID
        )
        assertEquals(listOf("101", "102"), acceptedByKp.map { it.translationId })

        val titleRequest = MoviePlaybackRequest(
            kinopoiskId = null,
            imdbId = null,
            titles = listOf("Fixture Film"),
            year = 2024,
            kind = MovieContentKind.MOVIE
        )
        val acceptedByTitle = KodikMovieParser.acceptedCandidates(titleRequest, candidates)
        assertEquals(listOf("101", "102"), acceptedByTitle.map { it.translationId })

        val ranked = KodikMovieParser.rank(
            request,
            listOf(candidates[2], candidates[1], candidates[0], candidates[0])
        )
        assertEquals(listOf("101", "102", "103"), ranked.map { it.translationId })
    }

    @Test
    fun `series search parses seasons episodes and specials`() {
        val text = fixture("search_series.json")
        val candidates = KodikMovieParser.parseCandidates(text)

        assertEquals(3, candidates.size)
        val first = candidates[0]
        assertEquals(MovieContentKind.SERIES, first.kind)
        assertEquals(500020, first.kinopoiskId)
        assertEquals("tt5000020", first.imdbId)
        assertEquals("201", first.translationId)
        assertEquals("Fixture Voice", first.translationTitle)

        val second = candidates[1]
        assertEquals("Fixture Subtitles", second.translationTitle)
        assertEquals("https://player.fixture.invalid/video/2001/b/720p", second.topLevelPlayerUrl)

        val third = candidates[2]
        assertTrue(third.episodes.isEmpty())
        assertEquals("203", third.translationId)

        assertEquals(
            listOf(1 to 1, 1 to 2, 1 to 5, 1 to 6, 2 to 3, 2 to 4),
            first.episodes.map { it.seasonNumber to it.episodeNumber }
        )
        assertEquals(
            "https://player.fixture.invalid/seria/2001/s2e3/480p",
            first.episodes[4].playerUrl
        )

        val rawFirst = JSONObject(text).getJSONArray("results").getJSONObject(0)
        val episodes = AnimeStreamResolver.extractKodikEpisodes(rawFirst)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 10001, 10002), episodes.map { it.number })
        assertEquals("Сезон 2, Серия 3", episodes[2].title)
        assertEquals("Special 1", episodes[6].title)
        assertEquals("1080p", episodes[0].maxQuality)
        assertEquals("480p", episodes[2].maxQuality)
        assertEquals("480p", episodes[7].maxQuality)
        assertEquals("https://player.fixture.invalid/seria/2001/sp2/480p", episodes[7].link)

        assertEquals(
            "1080p",
            AnimeStreamResolver.qualityFromLink("https://player.fixture.invalid/video/1/a/1080P?token=fixture")
        )
        assertEquals(
            "720p",
            AnimeStreamResolver.qualityFromLink("https://player.fixture.invalid/video/1/a/", fallback = "720p")
        )
        assertNull(AnimeStreamResolver.qualityFromLink(null))
    }

    @Test
    fun `filters fuzzy title results and keeps only specials season`() {
        val items = JSONObject(fixture("search_fuzzy.json"))
            .getJSONArray("results")
            .let { array -> List(array.length()) { array.getJSONObject(it) } }

        val byShikimori = AnimeStreamResolver.filterKodikResultsForTitle(items, 8801, "Fixture Specials")
        assertEquals(1, byShikimori.size)
        assertEquals("500012", byShikimori.single().getString("kinopoisk_id"))
        // Авторитетный shikimori_id: ранний возврат byId не применяет title-фильтр
        // и не срезает сезоны — в строке остаются оба сезона.
        assertEquals(
            setOf("0", "1"),
            byShikimori.single().getJSONObject("seasons").keys().asSequence().toSet()
        )

        val collision = AnimeStreamResolver.filterKodikResultsForTitle(items, 7777, "Fixture Specials")
        // byId возвращает обе строки с совпавшим shikimori_id без title-фильтрации.
        assertEquals(2, collision.size)
        assertEquals(setOf("600002", "500010"), collision.map { it.getString("kinopoisk_id") }.toSet())

        val showSpecials = AnimeStreamResolver.filterKodikResultsForTitle(items, 0, "Fixture Show Specials")
        assertEquals(1, showSpecials.size)
        assertEquals("500011", showSpecials.single().getString("kinopoisk_id"))
        assertEquals(
            setOf("0"),
            showSpecials.single().getJSONObject("seasons").keys().asSequence().toSet()
        )
        assertFalse(showSpecials.single().has("episodes"))

        assertTrue(
            AnimeStreamResolver.filterKodikResultsForTitle(items, 0, "Completely Unknown").isEmpty()
        )
    }

    @Test
    fun `parses fake token store and decodes fake tokens`() {
        val tokens = AnimeStreamResolver.parseKodikTokens(fixture("tokens.json"))
        assertEquals(
            listOf("fixture-tkn-alpha1", "fixture-tkn-beta22", "fixture-tkn-gamma3"),
            tokens
        )
        assertEquals(
            "fixture-tkn-alpha1",
            AnimeStreamResolver.decodeKodikToken("01SZyVHd4lmZxEGawxWYt42a")
        )
        assertEquals(
            "fixture-tkn-beta22",
            AnimeStreamResolver.decodeKodikToken("01SZyVHd4lmZyITY0VmYt42a")
        )
        assertEquals(
            "fixture-tkn-gamma3",
            AnimeStreamResolver.decodeKodikToken("01SZyVHd4lmZzEWbtF2Zt42a")
        )
    }

    @Test
    fun `decodes rot base64 links and normalizes qualities`() {
        val text = fixture("links_rot.json")
        val links = AnimeStreamResolver.parseKodikLinks(text)

        assertEquals(5, links.size)
        assertEquals(setOf("1080p", "720p", "480p", "360p", "2160p"), links.keys)
        assertEquals("https://cdn.fixture.invalid/hls/1080/index.m3u8", links["1080p"])
        assertEquals("https://cdn.fixture.invalid/hls/720/index.m3u8", links["720p"])
        assertEquals("https://cdn.fixture.invalid/hls/480/index.m3u8", links["480p"])
        assertEquals("https://cdn.fixture.invalid/hls/360/index.m3u8", links["360p"])
        assertEquals("https://cdn.fixture.invalid/hls/2160/index.m3u8", links["2160p"])

        val encoded720 = JSONObject(text)
            .getJSONObject("links")
            .getJSONObject("720")
            .getString("link")
        assertEquals(
            "https://cdn.fixture.invalid/hls/720/index.m3u8",
            AnimeStreamResolver.decodeKodikUrl(encoded720)
        )
        val passthrough = "https://cdn.fixture.invalid/hls/master.m3u8"
        assertEquals(passthrough, AnimeStreamResolver.decodeKodikUrl(passthrough))
    }

    @Test
    fun `extracts player payload script endpoint and direct hls ladder`() {
        val html = fixture("player_embed.html")
        val payload = AnimeStreamResolver.extractKodikPayload(html)
        assertEquals(
            mapOf(
                "d" to "https://cdn.fixture.invalid",
                "d_sign" to "fixture-d-sign",
                "pd" to "fixture-pd-value",
                "pd_sign" to "fixture-pd-sign",
                "ref" to "fixture-ref",
                "ref_sign" to "fixture-ref-sign",
                "type" to "fixture-type",
                "hash" to "fixture-hash",
                "id" to "fixture-id",
                "bad_user" to "false",
                "cdn_is_working" to "true",
                "info" to "{}"
            ),
            payload
        )
        assertEquals(
            "https://player.fixture.invalid/video/2001/a/720p",
            AnimeStreamResolver.extractKodikPlayerLink(html)
        )

        val js = fixture("player_script.js")
        assertEquals("/ftor", AnimeStreamResolver.extractKodikApiEndpoint(js))
        assertEquals(
            mapOf(
                "1080p" to "https://cdn.fixture.invalid/hls/1080/index.m3u8",
                "720p" to "https://cdn.fixture.invalid/hls/720/index.m3u8",
                "Auto" to "https://cdn.fixture.invalid/hls/auto/master.m3u8?token=fixture"
            ),
            AnimeStreamResolver.extractM3u8Links(js)
        )
        assertNull(AnimeStreamResolver.extractKodikPayload(js))
    }

    @Test
    fun `expired responses and broken json return empty or controlled error`() {
        val expired = fixture("expired_response.json")
        assertTrue(KodikMovieParser.parseCandidates(expired).isEmpty())
        assertTrue(AnimeStreamResolver.parseKodikTokens(expired).isEmpty())
        assertTrue(AnimeStreamResolver.parseKodikLinks(expired).isEmpty())

        val broken = "{\"results\":[{\"link\":\""
        assertTrue(runCatching { KodikMovieParser.parseCandidates(broken) }.isFailure)
        assertTrue(AnimeStreamResolver.parseKodikLinks(broken).isEmpty())

        val formatChanged = """{"status":"ok","data":{"results":[]}}"""
        assertTrue(KodikMovieParser.parseCandidates(formatChanged).isEmpty())
    }

    @Test
    fun `cdnlibs fallback relabels rows as kodik`() {
        val rows = listOf(
            FlatTranslation(
                source = AnimeSourceType.ANILIB,
                translationId = "v1|AniLibria",
                title = "AniLibria",
                type = "voice",
                episodes = listOf(
                    AnimeEpisode(1, "Серия 1", "https://player.fixture.invalid/seria/1/720p")
                )
            ),
            FlatTranslation(
                source = AnimeSourceType.ANILIB,
                translationId = "s0|Subs",
                title = "Subs",
                type = "sub",
                episodes = emptyList()
            ),
            FlatTranslation(
                source = AnimeSourceType.ANILIB,
                translationId = "default",
                title = "Fallback",
                type = "voice",
                episodes = emptyList()
            ),
            FlatTranslation(
                source = AnimeSourceType.ANILIB,
                translationId = "609",
                title = "Legacy",
                type = "voice",
                episodes = emptyList()
            )
        )

        val adapted = AnimeStreamResolver.adaptCdnlibsRowsToKodik(rows)
        assertEquals(
            listOf("v1|AniLibria", "s0|Subs", "v0|", "v0|"),
            adapted.map { it.translationId }
        )
        assertTrue(adapted.all { it.source == AnimeSourceType.KODIK })
        assertEquals(rows.first().episodes, adapted.first().episodes)

        assertTrue(AnimeStreamResolver.isCdnlibsTranslationId("v1|AniLibria"))
        assertTrue(AnimeStreamResolver.isCdnlibsTranslationId("s0|Subs"))
        assertTrue(AnimeStreamResolver.isCdnlibsTranslationId("v0|"))
        assertFalse(AnimeStreamResolver.isCdnlibsTranslationId("609"))
        assertFalse(AnimeStreamResolver.isCdnlibsTranslationId("default"))
        assertTrue(AnimeStreamResolver.adaptCdnlibsRowsToKodik(emptyList()).isEmpty())
    }
}
