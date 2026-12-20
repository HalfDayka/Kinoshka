package hd.kinoshka.desktop

import hd.kinoshka.app.data.model.KodikMovieCandidate
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MovieEpisodeRef
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.KodikMovieParser
import hd.kinoshka.app.data.source.KodikNative
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Desktop-JNA parity/golden для Kodik на общих фикстурах `test-fixtures/sources/kodik/`
 * и ожиданиях `test-fixtures/parity/kodik/expected.json` + `rank_requests.json`.
 *
 * Каждый вход прогоняется через нативный C ABI (`KodikNative`) и через исторический
 * Kotlin-фолбэк (провайдер временно отключается), после чего сверяется с общим golden.
 * `rank`/`acceptedCandidates` сравниваются как полные нормализованные списки кандидатов:
 * golden задаёт ожидаемый порядок `sourceIndex`, а сами объекты берутся из golden
 * `parseCandidates`.
 */
class KodikFixtureParityTest {

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded && KodikNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = KodikNative.provider
        KodikNative.provider = null
        return try {
            block()
        } finally {
            KodikNative.provider = saved
        }
    }

    private fun expectedJson(): JSONObject =
        JSONObject(SourceFixtureLoader.text("parity/kodik/expected.json"))

    private fun optionalString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.getString(key)
    }

    private fun optionalInt(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.getInt(key)
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { array.getString(it) }
    }

    private fun intList(array: JSONArray?): List<Int> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { array.getInt(it) }
    }

    private fun candidateFromJson(item: JSONObject): KodikMovieCandidate {
        val episodes = item.optJSONArray("episodes")?.let { array ->
            (0 until array.length()).map { index ->
                val episode = array.getJSONObject(index)
                MovieEpisodeRef(
                    seasonNumber = episode.getInt("seasonNumber"),
                    episodeNumber = episode.getInt("episodeNumber"),
                    title = optionalString(episode, "title"),
                    playerUrl = episode.getString("playerUrl"),
                )
            }
        }.orEmpty()
        return KodikMovieCandidate(
            sourceIndex = item.getInt("sourceIndex"),
            kinopoiskId = optionalInt(item, "kinopoiskId"),
            imdbId = optionalString(item, "imdbId"),
            title = optionalString(item, "title"),
            originalTitle = optionalString(item, "originalTitle"),
            year = optionalInt(item, "year"),
            kind = MovieContentKind.valueOf(item.getString("kind")),
            translationId = optionalString(item, "translationId"),
            translationTitle = optionalString(item, "translationTitle"),
            topLevelPlayerUrl = optionalString(item, "topLevelPlayerUrl"),
            episodes = episodes,
        )
    }

    private fun expectedCandidates(
        container: JSONObject,
        fixtureName: String,
    ): List<Pair<KodikMovieCandidate, List<Int>>> {
        val array = container.getJSONArray(fixtureName)
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            candidateFromJson(item) to intList(item.optJSONArray("seasons"))
        }
    }

    private fun derivedSeasons(candidate: KodikMovieCandidate): List<Int> =
        candidate.episodes
            .map { it.seasonNumber }
            .filter { it > 0 }
            .distinct()
            .sorted()

    private fun assertSeasons(
        label: String,
        actual: List<KodikMovieCandidate>,
        expected: List<Pair<KodikMovieCandidate, List<Int>>>,
    ) {
        assertEquals("$label: количество кандидатов", expected.size, actual.size)
        actual.forEachIndexed { index, candidate ->
            assertEquals(
                "$label: seasons кандидата #$index",
                expected[index].second,
                derivedSeasons(candidate),
            )
        }
    }

    private fun indexesToCandidates(
        indexes: JSONArray,
        byIndex: Map<Int, KodikMovieCandidate>,
    ): List<KodikMovieCandidate> =
        (0 until indexes.length()).map { index ->
            val sourceIndex = indexes.getInt(index)
            byIndex[sourceIndex]
                ?: throw AssertionError("Неизвестный sourceIndex=$sourceIndex")
        }

    @Test
    fun `parseCandidates fixtures match kotlin and rust golden`() {
        requireNative()
        val expected = expectedJson()
        val fixtures = expected.getJSONObject("parseCandidates")
        assertEquals(3, fixtures.length())
        val names = fixtures.keys()
        var checked = 0
        while (names.hasNext()) {
            val fileName = names.next()
            val body = SourceFixtureLoader.text("sources/kodik/$fileName")
            val expectedList = expectedCandidates(fixtures, fileName)
            val expectedCandidates = expectedList.map { it.first }

            val native = KodikMovieParser.parseCandidates(body)
            val kotlin = kotlinOnly { KodikMovieParser.parseCandidates(body) }
            assertEquals("$fileName: native candidates != golden", expectedCandidates, native)
            assertEquals("$fileName: kotlin candidates != golden", expectedCandidates, kotlin)
            assertEquals("$fileName: kotlin и rust candidates различаются", kotlin, native)
            assertSeasons("$fileName native", native, expectedList)
            assertSeasons("$fileName kotlin", kotlin, expectedList)

            val results = JSONObject(body).getJSONArray("results")
            val items = (0 until results.length()).map { results.getJSONObject(it) }
            val nativeFromItems = KodikMovieParser.parseCandidates(items)
            val kotlinFromItems = kotlinOnly { KodikMovieParser.parseCandidates(items) }
            assertEquals(
                "$fileName: native list overload != golden",
                expectedCandidates,
                nativeFromItems,
            )
            assertEquals(
                "$fileName: kotlin list overload != golden",
                expectedCandidates,
                kotlinFromItems,
            )
            assertEquals(
                "$fileName: list overload parity",
                kotlinFromItems,
                nativeFromItems,
            )
            checked += 1
        }
        assertEquals("Ожидались все 3 Kodik-фикстуры поиска", 3, checked)
    }

    @Test
    fun `rank and accepted fixtures match kotlin and rust golden`() {
        requireNative()
        val expected = expectedJson()
        val requests = JSONObject(SourceFixtureLoader.text("parity/kodik/rank_requests.json"))
        val cases = requests.getJSONArray("cases")
        val parseGolden = expected.getJSONObject("parseCandidates")
        val rankGolden = expected.getJSONObject("rankCases")
        assertEquals("количество rank-кейсов", cases.length(), rankGolden.length())
        assertTrue("ожидались rank-кейсы", cases.length() >= 10)

        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val id = case.getString("id")
            val fixture = case.getString("fixture")
            val fixtureName = fixture.substringAfterLast('/')
            val body = SourceFixtureLoader.text(fixture)
            val parsedExpected = expectedCandidates(parseGolden, fixtureName)
                .map { it.first }
                .associateBy { it.sourceIndex }
            val requestObj = case.getJSONObject("request")
            val request = MoviePlaybackRequest(
                kinopoiskId = optionalInt(requestObj, "kinopoiskId"),
                imdbId = optionalString(requestObj, "imdbId"),
                titles = stringList(requestObj.optJSONArray("titles")),
                year = optionalInt(requestObj, "year"),
                kind = MovieContentKind.valueOf(requestObj.getString("kind")),
            )
            val origin = optionalString(case, "origin")
                ?.let { KodikMovieParser.MatchOrigin.valueOf(it) }
                ?: KodikMovieParser.MatchOrigin.TITLE
            val want = rankGolden.getJSONObject(id)
            val expectedAccepted = indexesToCandidates(
                want.getJSONArray("acceptedSourceIndexes"),
                parsedExpected,
            )
            val expectedRank = indexesToCandidates(
                want.getJSONArray("rankSourceIndexes"),
                parsedExpected,
            )

            val nativeCandidates = KodikMovieParser.parseCandidates(body)
            val nativeAccepted = KodikMovieParser.acceptedCandidates(
                request,
                nativeCandidates,
                origin,
            )
            val nativeRank = KodikMovieParser.rank(request, nativeCandidates)

            val kotlinCandidates = kotlinOnly { KodikMovieParser.parseCandidates(body) }
            val kotlinAccepted = kotlinOnly {
                KodikMovieParser.acceptedCandidates(request, kotlinCandidates, origin)
            }
            val kotlinRank = kotlinOnly { KodikMovieParser.rank(request, kotlinCandidates) }

            assertEquals("$id: native accepted != golden", expectedAccepted, nativeAccepted)
            assertEquals("$id: kotlin accepted != golden", expectedAccepted, kotlinAccepted)
            assertEquals("$id: accepted parity", kotlinAccepted, nativeAccepted)
            assertEquals("$id: native rank != golden", expectedRank, nativeRank)
            assertEquals("$id: kotlin rank != golden", expectedRank, kotlinRank)
            assertEquals("$id: rank parity", kotlinRank, nativeRank)
        }
    }

    @Test
    fun `normalize helpers match kotlin and rust golden`() {
        requireNative()
        val expected = expectedJson()

        val titles = expected.getJSONArray("normalizeTitle")
        assertTrue(titles.length() >= 8)
        for (index in 0 until titles.length()) {
            val case = titles.getJSONObject(index)
            val raw = case.getString("raw")
            val want = case.getString("expected")
            assertEquals(
                "kotlin normalizeTitle($raw)",
                want,
                KodikMovieParser.normalizeTitle(raw),
            )
            assertEquals(
                "kotlinOnly normalizeTitle($raw)",
                want,
                kotlinOnly { KodikMovieParser.normalizeTitle(raw) },
            )
            assertEquals(
                "native normalizeTitle($raw)",
                want,
                KodikNative.normalizeTitle(raw),
            )
        }

        val imdbs = expected.getJSONArray("normalizeImdb")
        assertTrue(imdbs.length() >= 8)
        for (index in 0 until imdbs.length()) {
            val case = imdbs.getJSONObject(index)
            val raw = optionalString(case, "raw")
            val want = optionalString(case, "expected")
            assertEquals(
                "kotlin normalizeImdb($raw)",
                want,
                KodikMovieParser.normalizeImdb(raw),
            )
            assertEquals(
                "native normalizeImdb($raw)",
                want,
                KodikNative.normalizeImdb(raw),
            )
        }
    }

    @Test
    fun `broken and empty inputs are safe and match golden`() {
        requireNative()
        val expected = expectedJson()
        val edge = expected.getJSONObject("edgeCases")

        val expired = SourceFixtureLoader.text(
            edge.getJSONObject("expiredResponse").getString("fixture")
        )
        assertTrue("native expired parseCandidates", KodikMovieParser.parseCandidates(expired).isEmpty())
        assertTrue(
            "kotlin expired parseCandidates",
            kotlinOnly { KodikMovieParser.parseCandidates(expired) }.isEmpty(),
        )

        for (key in listOf("malformedJson", "emptyString", "resultsNull")) {
            val input = edge.getJSONObject(key).getString("input")
            assertTrue(
                "$key: native parseCandidates должен вернуть пустой список",
                KodikMovieParser.parseCandidates(input).isEmpty(),
            )
            val fallback = kotlinOnly {
                runCatching { KodikMovieParser.parseCandidates(input) }
            }
            assertTrue(
                "$key: Kotlin fallback должен бросить контролируемую ошибку",
                fallback.isFailure,
            )
        }

        val request = MoviePlaybackRequest(
            kinopoiskId = null,
            imdbId = null,
            titles = listOf("Fixture Film"),
            year = 2024,
            kind = MovieContentKind.MOVIE,
        )
        assertTrue(KodikMovieParser.acceptedCandidates(request, emptyList()).isEmpty())
        assertTrue(
            kotlinOnly {
                KodikMovieParser.acceptedCandidates(request, emptyList())
            }.isEmpty()
        )
        assertTrue(KodikMovieParser.rank(request, emptyList()).isEmpty())
        assertTrue(kotlinOnly { KodikMovieParser.rank(request, emptyList()) }.isEmpty())
    }
}
