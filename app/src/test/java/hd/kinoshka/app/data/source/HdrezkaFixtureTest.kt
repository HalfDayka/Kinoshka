package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.MovieContentKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.MessageDigest

/**
 * Offline regression tests for the HDRezka pure parsers (search cards, title page,
 * quality ladder and Anubis fields), driven by synthetic fixtures in
 * `test-fixtures/sources/hdrezka/`. No network or Anubis HTTP calls are made.
 */
class HdrezkaFixtureTest {

    private var savedHdrezkaProvider: HdrezkaNative.Provider? = null
    private var savedWebmasterProvider: WebmasterNative.Provider? = null

    @Before
    fun isolateKotlinParsers() {
        savedHdrezkaProvider = HdrezkaNative.provider
        savedWebmasterProvider = WebmasterNative.provider
        HdrezkaNative.provider = null
        WebmasterNative.provider = null
    }

    @After
    fun restoreNativeProviders() {
        HdrezkaNative.provider = savedHdrezkaProvider
        WebmasterNative.provider = savedWebmasterProvider
    }

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/hdrezka/$name")

    @Test
    fun `search fixture parses cards normalizes urls and dedupes hits`() {
        val hits = HdrezkaApi.parseSearchHits(
            "https://rezka.fixture.invalid/",
            fixture("search_multi.html"),
        )
        assertEquals(
            listOf(
                HdrezkaApi.SearchHit(
                    title = "Fixture Series: Начало",
                    url = "https://rezka.fixture.invalid/series/drama/101-fixture-series-2020-latest.html",
                    year = 2020,
                    kind = MovieContentKind.SERIES,
                ),
                HdrezkaApi.SearchHit(
                    title = "Fixture Film",
                    url = "https://rezka.fixture.invalid/films/comedy/202-fixture-film-2019-latest.html",
                    year = 2019,
                    kind = MovieContentKind.MOVIE,
                ),
                HdrezkaApi.SearchHit(
                    title = "Fixture No Year",
                    url = "https://rezka.fixture.invalid/series/drama/303-fixture-no-year-2021-latest.html",
                    year = 2021,
                    kind = MovieContentKind.SERIES,
                ),
                HdrezkaApi.SearchHit(
                    title = "Fixture Remake",
                    url = "https://rezka.fixture.invalid/films/drama/404-fixture-remake-2018-latest.html",
                    year = 2024,
                    kind = MovieContentKind.MOVIE,
                ),
            ),
            hits,
        )
    }

    @Test
    fun `empty and changed markup search fixture yields no hits`() {
        val hits = HdrezkaApi.parseSearchHits(
            "https://rezka.fixture.invalid",
            fixture("search_empty.html"),
        )
        assertTrue(hits.isEmpty())
        assertTrue(HdrezkaApi.parseSearchHits("https://rezka.fixture.invalid", "").isEmpty())
    }

    @Test
    fun `movie title fixture parses translators post id and default without seasons`() {
        val html = fixture("title_movie.html")
        val url = "https://rezka.fixture.invalid/films/drama/7101-fixture-movie.html"
        val expectedTranslators = listOf(
            HdrezkaApi.Translator("56", "Дубляж"),
            HdrezkaApi.Translator("1", "ЛостФильм (LostFilm)"),
            HdrezkaApi.Translator("88", "Многоголосый закадровый"),
        )

        assertEquals("7101", HdrezkaApi.parsePostId(html))
        assertEquals("56", HdrezkaApi.parseDefaultTranslator(html))
        assertEquals(expectedTranslators, HdrezkaApi.parseTranslators(html))
        assertTrue(HdrezkaApi.parseSeasons(html).isEmpty())
        assertTrue(HdrezkaApi.parseEpisodes(html, 1).isEmpty())
        assertFalse(HdrezkaApi.isAnubisChallenge(html))
        assertEquals(
            HdrezkaApi.TitlePage(
                url = url,
                postId = "7101",
                translators = expectedTranslators,
                defaultTranslatorId = "56",
                seasons = emptyList(),
                episodes = emptyMap(),
            ),
            HdrezkaApi.parseTitlePage(url, html),
        )
    }

    @Test
    fun `series title fixture parses seasons episodes ordering and duplicate rows`() {
        val html = fixture("title_series.html")
        val url = "https://rezka.fixture.invalid/series/drama/8202-fixture-series.html"

        assertEquals("8202", HdrezkaApi.parsePostId(html))
        assertEquals("565", HdrezkaApi.parseDefaultTranslator(html))
        assertEquals(
            listOf(
                HdrezkaApi.Translator("565", "Дубляж"),
                HdrezkaApi.Translator("1", "ЛостФильм (LostFilm)"),
                HdrezkaApi.Translator("9", "Original"),
            ),
            HdrezkaApi.parseTranslators(html),
        )
        assertEquals(listOf(1, 2, 3), HdrezkaApi.parseSeasons(html))
        assertEquals(
            listOf(
                HdrezkaApi.EpisodeRef(1, 1, "Серия 1"),
                HdrezkaApi.EpisodeRef(1, 2, "Серия 2"),
                HdrezkaApi.EpisodeRef(1, 3, "Серия 3"),
                HdrezkaApi.EpisodeRef(1, 4, null),
            ),
            HdrezkaApi.parseEpisodes(html, 1),
        )
        assertEquals(
            listOf(
                HdrezkaApi.EpisodeRef(2, 1, "Серия 1"),
                HdrezkaApi.EpisodeRef(2, 2, "Серия 2"),
            ),
            HdrezkaApi.parseEpisodes(html, 2),
        )
        assertTrue(HdrezkaApi.parseEpisodes(html, 3).isEmpty())

        val page = HdrezkaApi.parseTitlePage(url, html)
        assertNotNull(page)
        page!!
        assertEquals(url, page.url)
        assertEquals("8202", page.postId)
        assertEquals(3, page.translators.size)
        assertEquals("565", page.defaultTranslatorId)
        assertEquals(listOf(1, 2, 3), page.seasons)
        assertEquals(setOf(1, 2), page.episodes.keys)
        assertEquals(listOf(1, 2, 3, 4), page.episodes.getValue(1).map { it.number })
        assertNull(page.episodes.getValue(1).last().title)
        assertEquals(listOf(1, 2), page.episodes.getValue(2).map { it.number })
    }

    @Test
    fun `missing fields title fixture keeps partial data without failing`() {
        val html = fixture("title_missing_fields.html")
        val url = "https://rezka.fixture.invalid/films/drama/9303-fixture-partial.html"

        assertEquals("9303", HdrezkaApi.parsePostId(html))
        assertEquals(
            listOf(HdrezkaApi.Translator("12", "Единственная озвучка")),
            HdrezkaApi.parseTranslators(html),
        )
        assertNull(HdrezkaApi.parseDefaultTranslator(html))
        assertTrue(HdrezkaApi.parseSeasons(html).isEmpty())
        assertTrue(HdrezkaApi.parseEpisodes(html, 1).isEmpty())

        val page = HdrezkaApi.parseTitlePage(url, html)
        assertNotNull(page)
        page!!
        assertEquals(url, page.url)
        assertEquals("9303", page.postId)
        assertEquals(listOf(HdrezkaApi.Translator("12", "Единственная озвучка")), page.translators)
        assertNull(page.defaultTranslatorId)
        assertTrue(page.seasons.isEmpty())
        assertTrue(page.episodes.isEmpty())
    }

    @Test
    fun `broken changed markup title fixture yields null and empty parts`() {
        val html = fixture("title_broken.html")
        val url = "https://rezka.fixture.invalid/films/drama/changed.html"

        assertNull(HdrezkaApi.parsePostId(html))
        assertNull(HdrezkaApi.parseDefaultTranslator(html))
        assertTrue(HdrezkaApi.parseTranslators(html).isEmpty())
        assertTrue(HdrezkaApi.parseSeasons(html).isEmpty())
        assertTrue(HdrezkaApi.parseEpisodes(html, 1).isEmpty())
        assertFalse(HdrezkaApi.isAnubisChallenge(html))
        assertNull(HdrezkaApi.parseTitlePage(url, html))
    }

    @Test
    fun `quality ladder fixture folds labels keeps first rung and picks best url`() {
        val parsed = HdrezkaApi.ladderFromUrl(fixture("ladder_quality_list.txt"))
        assertNotNull(parsed)
        val (bestUrl, ladder) = parsed!!
        assertEquals("https://cdn.fixture.invalid/hdrezka/2160.mp4", bestUrl)
        assertEquals(
            listOf("360p", "720p", "1080p", "480p", "2160p"),
            ladder.keys.toList(),
        )
        assertEquals(
            "https://cdn.fixture.invalid/hdrezka/360-alt.mp4",
            ladder["360p"],
        )
        assertEquals("https://cdn.fixture.invalid/hdrezka/720.mp4", ladder["720p"])
        assertEquals("https://cdn.fixture.invalid/hdrezka/1080.mp4", ladder["1080p"])
        assertEquals("https://cdn.fixture.invalid/hdrezka/480.mp4", ladder["480p"])
        assertEquals("https://cdn.fixture.invalid/hdrezka/2160.mp4", ladder["2160p"])
        assertFalse(ladder.containsKey("240p"))

        val direct = "https://cdn.fixture.invalid/hdrezka/direct.mp4"
        assertEquals(direct to mapOf("Auto" to direct), HdrezkaApi.ladderFromUrl(direct))
        assertNull(HdrezkaApi.ladderFromUrl("   "))
    }

    @Test
    fun `anubis challenge fixture parses fields solves nonce and builds pass url`() {
        val html = fixture("anubis_challenge.html")
        assertTrue(HdrezkaApi.isAnubisChallenge(html))
        val challenge = HdrezkaApi.parseAnubisChallenge(html)
        assertNotNull(challenge)
        challenge!!
        assertEquals(
            HdrezkaApi.AnubisChallenge(
                id = "fixture-challenge-01",
                randomData = "fixture-random-data-0001",
                difficulty = 2,
                basePrefix = "/anubis-prefix",
            ),
            challenge,
        )

        val solved = HdrezkaApi.solveAnubisNonce(challenge.randomData, challenge.difficulty)
        assertNotNull(solved)
        val (nonce, hash) = solved!!
        assertEquals(64, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((challenge.randomData + nonce.toString()).toByteArray(Charsets.UTF_8))
        assertEquals(0.toByte(), digest[0])

        val passUrl = HdrezkaApi.anubisPassUrl(
            base = "https://rezka.fixture.invalid",
            basePrefix = challenge.basePrefix,
            id = challenge.id,
            hashHex = hash,
            nonce = nonce,
            redir = "https://rezka.fixture.invalid/films/drama/fixture.html",
            elapsedMs = 123,
        )
        assertTrue(
            passUrl.startsWith(
                "https://rezka.fixture.invalid/anubis-prefix/.within.website/x/cmd/anubis/api/pass-challenge?"
            )
        )
        assertTrue("id=fixture-challenge-01" in passUrl)
        assertTrue("response=$hash" in passUrl)
        assertTrue("nonce=$nonce" in passUrl)
        assertTrue("redir=" in passUrl)
        assertTrue("elapsedTime=123" in passUrl)
    }
}
