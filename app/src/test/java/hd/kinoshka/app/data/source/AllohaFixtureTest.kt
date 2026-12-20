package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Offline regression tests for the Alloha catalog parser and iframe detection based on
 * shared synthetic fixtures in `test-fixtures/sources/alloha/`.
 */
class AllohaFixtureTest {

    private var savedProvider: AllohaNative.Provider? = null

    @Before
    fun isolateKotlinParser() {
        savedProvider = AllohaNative.provider
        AllohaNative.provider = null
    }

    @After
    fun restoreNativeProvider() {
        AllohaNative.provider = savedProvider
    }

    private fun parseFixture(kinopoiskId: Int, relativePath: String): DdbbStreamResolver.SourceParse {
        val text = SourceFixtureLoader.text(relativePath)
        val parse = AllohaApi.parseCatalogBody(kinopoiskId, text)
        assertNotNull("Expected $relativePath to parse", parse)
        return parse!!
    }

    /** Mirrors freshAllohaIframe from MoviePlaybackSelectionScreen.kt without network/WebView. */
    private fun simulateFreshAllohaIframe(
        parse: DdbbStreamResolver.SourceParse,
        isSeries: Boolean,
        season: Int,
        number: Int,
        dubTitle: String,
        translationId: String,
    ): String? {
        val url = if (isSeries) {
            val tracks = parse.tracks.filter { it.seasonNumber == season && it.episodeNumber == number }
            (tracks.firstOrNull { it.dubTitle == dubTitle || it.dubId == translationId }
                ?: tracks.firstOrNull())?.playerUrl
        } else {
            parse.voiceRows.firstOrNull { it.first == dubTitle }?.second
                ?: parse.voiceRows.firstOrNull()?.second
        }
        return url?.takeIf { AllohaApi.isAllohaIframe(it) }
    }

    @Test
    fun `movie catalog fixture normalizes dubs and builds ladders`() {
        val parse = parseFixture(101, "sources/alloha/catalog_movie_multi_dub.json")
        assertEquals("Alloha", parse.sourceName)
        assertTrue(parse.tracks.isEmpty())

        val urlA = "https://player.fixture.invalid/embed?token_movie=fixture-movie-a&translation=80&token=fixture-token-a"
        val urlB = MOVIE_URL_B
        val urlOrig1 = "https://player.fixture.invalid/embed?token_movie=fixture-movie-orig-1&translation=82&token=fixture-token-c"
        val urlOrig2 = "https://player.fixture.invalid/embed?token_movie=fixture-movie-orig-2&translation=83&token=fixture-token-d"
        val urlOrig3 = "https://player.fixture.invalid/embed?token_movie=fixture-movie-orig-3&translation=84&token=fixture-token-e"
        val urlOrig4 = "https://player.fixture.invalid/embed?token_movie=fixture-movie-orig-4&translation=85&token=fixture-token-f"
        val urlOrig5 = "https://player.fixture.invalid/embed?token_movie=fixture-movie-orig-5&translation=87&token=fixture-token-h"
        val urlDupeA = "https://player.fixture.invalid/embed?token_movie=fixture-movie-dupe-a&translation=86&token=fixture-token-g"

        assertEquals(3, parse.voiceRows.size)
        val voices = parse.voiceRows.toMap()
        assertEquals(setOf("Озвучка A", "Озвучка B", "Оригинал"), voices.keys)
        assertEquals(urlB, voices.getValue("Озвучка B"))
        assertTrue(voices.getValue("Озвучка A") in setOf(urlA, urlDupeA))
        assertTrue(
            voices.getValue("Оригинал") in setOf(urlOrig1, urlOrig2, urlOrig3, urlOrig4, urlOrig5),
        )
        parse.voiceRows.forEach { (name, _) ->
            assertEquals(name.trim(), name)
            assertTrue(name.isNotBlank())
        }

        val allUrls = setOf(urlA, urlB, urlOrig1, urlOrig2, urlOrig3, urlOrig4, urlOrig5, urlDupeA)
        assertEquals(allUrls, parse.ladders.keys)
        for (url in allUrls) {
            assertEquals(mapOf("Auto" to url), parse.ladders[url])
        }
        val firstRow = parse.voiceRows.first()
        assertEquals(firstRow.second, parse.url)
        assertEquals(mapOf("Auto" to firstRow.second), parse.qualities)
    }

    @Test
    fun `series catalog fixture builds sorted deduped tracks and ladders`() {
        val parse = parseFixture(102, "sources/alloha/catalog_series_nested.json")
        assertEquals("Alloha", parse.sourceName)

        assertEquals(6, parse.tracks.size)
        assertEquals(
            listOf(1 to 1, 1 to 1, 1 to 2, 1 to 2, 2 to 1, 2 to 1),
            parse.tracks.map { it.seasonNumber to it.episodeNumber },
        )
        assertEquals(
            parse.tracks.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber })),
            parse.tracks,
        )
        assertEquals(
            6,
            parse.tracks.map { Triple(it.dubId, it.seasonNumber, it.episodeNumber) }.toSet().size,
        )
        assertEquals(
            1,
            parse.tracks.count {
                it.dubId == "alloha|80" && it.seasonNumber == 1 && it.episodeNumber == 1
            },
        )

        val expectedTracks = setOf(
            DdbbEpisodeTrack(
                dubId = "alloha|80",
                dubTitle = "Озвучка A",
                seasonNumber = 1,
                episodeNumber = 1,
                title = "Fixture Episode 1",
                playerUrl = SERIES_URL_S1E1_A,
            ),
            DdbbEpisodeTrack(
                dubId = "alloha|93",
                dubTitle = "Оригинал",
                seasonNumber = 1,
                episodeNumber = 1,
                title = "Fixture Episode 1",
                playerUrl = SERIES_URL_S1E1_O,
            ),
            DdbbEpisodeTrack(
                dubId = "alloha|80",
                dubTitle = "Озвучка A",
                seasonNumber = 1,
                episodeNumber = 2,
                title = "Fixture Episode 2",
                playerUrl = SERIES_URL_S1E2_A,
            ),
            DdbbEpisodeTrack(
                dubId = "alloha|93",
                dubTitle = "Оригинал",
                seasonNumber = 1,
                episodeNumber = 2,
                title = "Fixture Episode 2",
                playerUrl = SERIES_URL_S1E2_O,
            ),
            DdbbEpisodeTrack(
                dubId = "alloha|80",
                dubTitle = "Озвучка A",
                seasonNumber = 2,
                episodeNumber = 1,
                title = "Fixture Episode 3",
                playerUrl = SERIES_URL_S2E1_A,
            ),
            DdbbEpisodeTrack(
                dubId = "alloha|93",
                dubTitle = "Оригинал",
                seasonNumber = 2,
                episodeNumber = 1,
                title = "Fixture Episode 3",
                playerUrl = SERIES_URL_S2E1_O,
            ),
        )
        assertEquals(expectedTracks, parse.tracks.toSet())
        assertTrue(parse.tracks.all { it.dubId.startsWith("alloha|") })

        val voices = parse.voiceRows.toMap()
        assertEquals(2, parse.voiceRows.size)
        assertEquals(setOf("Озвучка A", "Оригинал"), voices.keys)
        assertEquals(SERIES_URL_HEADER, voices.getValue("Озвучка A"))
        assertTrue(
            voices.getValue("Оригинал") in
                setOf(SERIES_URL_S1E1_O, SERIES_URL_S1E2_O, SERIES_URL_S2E1_O),
        )

        val allUrls = setOf(
            SERIES_URL_HEADER,
            SERIES_URL_S1E1_A,
            SERIES_URL_S1E1_O,
            SERIES_URL_S1E2_A,
            SERIES_URL_S1E2_O,
            SERIES_URL_S2E1_A,
            SERIES_URL_S2E1_O,
        )
        assertEquals(allUrls, parse.ladders.keys)
        for (url in allUrls) {
            assertEquals(mapOf("Auto" to url), parse.ladders[url])
        }
        assertEquals(parse.tracks.first().playerUrl, parse.url)
        assertTrue(parse.url in setOf(SERIES_URL_S1E1_A, SERIES_URL_S1E1_O))
        assertEquals(mapOf("Auto" to parse.url), parse.qualities)
    }

    @Test
    fun `single iframe fallback fixture keeps data name and Alloha default`() {
        val text = SourceFixtureLoader.text("sources/alloha/catalog_movie_single_iframe.json")
        val singleUrl =
            "https://player.fixture.invalid/embed?token_movie=fixture-single&translation=1&token=fixture-token-single"

        val parse = AllohaApi.parseCatalogBody(103, text)
        assertNotNull(parse)
        val named = parse!!
        assertEquals("Alloha", named.sourceName)
        assertTrue(named.tracks.isEmpty())
        assertEquals(listOf("Fixture Movie Single" to singleUrl), named.voiceRows)
        assertEquals(singleUrl, named.url)
        assertEquals(mapOf("Auto" to singleUrl), named.qualities)
        assertEquals(mapOf(singleUrl to mapOf("Auto" to singleUrl)), named.ladders)

        val withoutNameRoot = JSONObject(text)
        withoutNameRoot.getJSONObject("data").remove("name")
        val withoutName = AllohaApi.parseCatalog(103, withoutNameRoot)
        assertNotNull(withoutName)
        assertEquals(listOf("Alloha" to singleUrl), withoutName!!.voiceRows)
        assertEquals(singleUrl, withoutName.url)
    }

    @Test
    fun `empty and broken catalog fixtures return null without throwing`() {
        val emptyText = SourceFixtureLoader.text("sources/alloha/catalog_empty.json")
        assertNull(AllohaApi.parseCatalogBody(104, emptyText))

        val withoutData = JSONObject(emptyText).apply { remove("data") }
        assertNull(AllohaApi.parseCatalog(104, withoutData))

        val failed = JSONObject(emptyText).apply { put("status", "error") }
        assertNull(AllohaApi.parseCatalog(104, failed))

        val brokenText = SourceFixtureLoader.text("sources/alloha/catalog_broken.json")
        assertTrue(brokenText.isNotBlank())
        assertNull(AllohaApi.parseCatalogBody(105, brokenText))
        assertNull(AllohaApi.parseCatalogBody(105, "[]"))
    }

    @Test
    fun `missing fields fixture extracts only valid iframe links`() {
        val text = SourceFixtureLoader.text("sources/alloha/catalog_missing_fields.json")
        val parse = AllohaApi.parseCatalogBody(106, text)
        assertNotNull(parse)
        val parsed = parse!!

        val urlA = "https://player.fixture.invalid/embed?token_movie=fixture-missing-a&translation=80&token=fixture-token-missing-a"
        val urlNoName = "https://player.fixture.invalid/embed?token_movie=fixture-missing-noname&translation=81&token=fixture-token-missing-b"
        val urlKey = "https://player.fixture.invalid/embed?token_movie=fixture-missing-key&translation=abc&token=fixture-token-missing-key"
        val urlS = "https://player.fixture.invalid/embed?token_movie=fixture-missing-s&translation=90&season=1&episode=1&token=fixture-token-missing-s"
        val urlS2 = "https://player.fixture.invalid/embed?token_movie=fixture-missing-s2&translation=92&season=1&episode=1&token=fixture-token-missing-s2"

        assertEquals(4, parsed.voiceRows.size)
        assertEquals(
            mapOf(
                "Озвучка A" to urlA,
                "Озвучка Key" to urlKey,
                "Оригинал" to urlNoName,
                "Озвучка S" to urlS,
            ),
            parsed.voiceRows.toMap(),
        )
        assertEquals(2, parsed.tracks.size)
        assertEquals(
            setOf(
                DdbbEpisodeTrack(
                    dubId = "alloha|90",
                    dubTitle = "Озвучка S",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    title = null,
                    playerUrl = urlS,
                ),
                DdbbEpisodeTrack(
                    dubId = "alloha|92",
                    dubTitle = "Оригинал",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    title = null,
                    playerUrl = urlS2,
                ),
            ),
            parsed.tracks.toSet(),
        )

        val validUrls = setOf(urlA, urlNoName, urlKey, urlS, urlS2)
        assertEquals(validUrls, parsed.ladders.keys)
        for (url in validUrls) {
            assertEquals(mapOf("Auto" to url), parsed.ladders[url])
        }
        assertEquals(parsed.tracks.first().playerUrl, parsed.url)
        assertTrue(parsed.url in setOf(urlS, urlS2))
        assertEquals(mapOf("Auto" to parsed.url), parsed.qualities)

        val invalidOnly = JSONObject(text)
        val translations = invalidOnly.getJSONObject("data").getJSONObject("translation_iframe")
        for (key in translations.keys().asSequence().toList()) {
            translations.put(
                key,
                JSONObject().put("iframe", "ftp://files.fixture.invalid/broken"),
            )
        }
        invalidOnly.getJSONObject("data").remove("seasons")
        assertNull(AllohaApi.parseCatalog(106, invalidOnly))
    }

    @Test
    fun `changed format fixture returns null without throwing`() {
        val text = SourceFixtureLoader.text("sources/alloha/catalog_changed_format.json")
        val root = JSONObject(text)
        val data = root.getJSONObject("data")
        assertTrue(data.get("translation_iframe") is JSONArray)
        assertTrue(data.get("seasons") is JSONArray)

        assertNull(AllohaApi.parseCatalogBody(107, text))

        root.put("data", JSONArray().put(data))
        assertNull(AllohaApi.parseCatalog(107, root))
    }

    @Test
    fun `iframe cases fixture matches Alloha iframe detector`() {
        val root = JSONObject(SourceFixtureLoader.text("sources/alloha/iframe_cases.json"))
        val cases = root.getJSONArray("cases")
        assertEquals(13, cases.length())

        var expectedTrue = 0
        var expectedFalse = 0
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val url = case.getString("url")
            val expected = case.getBoolean("expected")
            val actual = AllohaApi.isAllohaIframe(url)
            val reason = case.optString("reason")
            assertTrue(
                "case #$index ($reason): url=$url expected=$expected actual=$actual",
                actual == expected,
            )
            if (expected) expectedTrue++ else expectedFalse++
        }
        assertEquals(4, expectedTrue)
        assertEquals(9, expectedFalse)
    }

    @Test
    fun `picker fixture candidates are playable and fresh iframe selection matches UI`() {
        val movie = parseFixture(101, "sources/alloha/catalog_movie_multi_dub.json")
        assertTrue(movie.voiceRows.isNotEmpty())
        for ((dubTitle, playerUrl) in movie.voiceRows) {
            assertTrue("movie dub title must not be blank", dubTitle.isNotBlank())
            assertTrue("movie player URL must not be blank", playerUrl.isNotBlank())
            assertTrue(
                "movie player URL must be an Alloha iframe: $playerUrl",
                AllohaApi.isAllohaIframe(playerUrl),
            )
            assertEquals(mapOf("Auto" to playerUrl), movie.ladders[playerUrl])
        }
        assertEquals(
            MOVIE_URL_B,
            simulateFreshAllohaIframe(
                movie,
                isSeries = false,
                season = 0,
                number = 0,
                dubTitle = "Озвучка B",
                translationId = "",
            ),
        )
        val movieOriginal = movie.voiceRows.first { it.first == "Оригинал" }
        assertEquals(
            movieOriginal.second,
            simulateFreshAllohaIframe(movie, false, 0, 0, "Оригинал", ""),
        )
        assertEquals(
            movie.voiceRows.first().second,
            simulateFreshAllohaIframe(movie, false, 0, 0, "Missing Dub", "missing"),
        )

        val series = parseFixture(102, "sources/alloha/catalog_series_nested.json")
        assertTrue(series.tracks.isNotEmpty())
        for (track in series.tracks) {
            assertTrue(track.dubId.startsWith("alloha|"))
            assertTrue("track dub title must not be blank", track.dubTitle.isNotBlank())
            assertTrue("track player URL must not be blank", track.playerUrl.isNotBlank())
            assertTrue(
                "track player URL must be an Alloha iframe: ${track.playerUrl}",
                AllohaApi.isAllohaIframe(track.playerUrl),
            )
            assertEquals(mapOf("Auto" to track.playerUrl), series.ladders[track.playerUrl])
        }
        for ((dubTitle, playerUrl) in series.voiceRows) {
            assertTrue(dubTitle.isNotBlank())
            assertTrue(playerUrl.isNotBlank())
            assertTrue(AllohaApi.isAllohaIframe(playerUrl))
            assertEquals(mapOf("Auto" to playerUrl), series.ladders[playerUrl])
        }
        assertEquals(
            SERIES_URL_S1E2_A,
            simulateFreshAllohaIframe(series, true, 1, 2, "Озвучка A", "alloha|80"),
        )
        assertEquals(
            SERIES_URL_S2E1_O,
            simulateFreshAllohaIframe(series, true, 2, 1, "Оригинал", "alloha|93"),
        )
        assertEquals(
            SERIES_URL_S1E1_O,
            simulateFreshAllohaIframe(series, true, 1, 1, "Unknown Dub", "alloha|93"),
        )
        val firstEpisodeTwo = series.tracks
            .first { it.seasonNumber == 1 && it.episodeNumber == 2 }
            .playerUrl
        assertEquals(
            firstEpisodeTwo,
            simulateFreshAllohaIframe(series, true, 1, 2, "Unknown Dub", "unknown"),
        )
        assertNull(simulateFreshAllohaIframe(series, true, 9, 9, "Озвучка A", "alloha|80"))
    }

    private companion object {
        const val MOVIE_URL_B =
            "https://player.fixture.invalid/embed?token_movie=fixture-movie-b&translation=81&token=fixture-token-b"
        const val SERIES_URL_HEADER =
            "https://player.fixture.invalid/embed?token_movie=fixture-series-header&translation=80&token=fixture-token-series-header"
        const val SERIES_URL_S1E1_A =
            "https://player.fixture.invalid/embed?token_movie=fixture-s1e1-a&translation=80&season=1&episode=1&token=fixture-token-s1e1-a"
        const val SERIES_URL_S1E1_O =
            "https://player.fixture.invalid/embed?token_movie=fixture-s1e1-orig&translation=93&season=1&episode=1&token=fixture-token-s1e1-o"
        const val SERIES_URL_S1E2_A =
            "https://player.fixture.invalid/embed?token_movie=fixture-s1e2-a&translation=80&season=1&episode=2&token=fixture-token-s1e2-a"
        const val SERIES_URL_S1E2_O =
            "https://player.fixture.invalid/embed?token_movie=fixture-s1e2-orig&translation=93&season=1&episode=2&token=fixture-token-s1e2-o"
        const val SERIES_URL_S2E1_A =
            "https://player.fixture.invalid/embed?token_movie=fixture-s2e1-a&translation=80&season=2&episode=1&token=fixture-token-s2e1-a"
        const val SERIES_URL_S2E1_O =
            "https://player.fixture.invalid/embed?token_movie=fixture-s2e1-orig&translation=93&season=2&episode=1&token=fixture-token-s2e1-o"
    }
}
