package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.local.FilmixAuthProvider
import hd.kinoshka.app.data.local.FilmixAuthRuntime
import hd.kinoshka.app.data.local.FilmixAuthState
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FilmixApiTest {

    private val previousProvider = FilmixAuthRuntime.provider

    @After
    fun tearDown() {
        FilmixAuthRuntime.provider = previousProvider
    }

    private fun fixture(name: String): String = SourceFixtureLoader.text("sources/filmix/$name")

    private fun fakeProvider(
        state: FilmixAuthState = FilmixAuthState(),
        deviceId: String = "0123456789abcdef"
    ) = object : FilmixAuthProvider {
        var current = state
        var currentDeviceId = deviceId
        override fun getAuthState(): FilmixAuthState = current
        override fun deviceId(): String = currentDeviceId
        override fun saveSession(
            token: String,
            login: String?,
            isPro: Boolean,
            isProPlus: Boolean,
            proDate: String?
        ) {
            current = FilmixAuthState(true, token, login, isPro, isProPlus, proDate)
        }
        override fun clearSession() {
            current = FilmixAuthState()
        }
    }

    // ------------------------------------------------------------ search / matching

    @Test
    fun `parseSearch reads movie fields and kind from serial_stats`() {
        val items = FilmixApi.parseSearch(fixture("search_matrix.json"))
        assertEquals(3, items.size)
        val matrix = items.first()
        assertEquals("1113", matrix.id)
        assertEquals("Матрица", matrix.title)
        assertEquals("The Matrix", matrix.originalTitle)
        assertEquals(1999, matrix.year)
        assertEquals("matricla-1999", matrix.altName)
        assertEquals(MovieContentKind.MOVIE, matrix.kind)

        val serial = items.first { it.id == "22466" }
        assertEquals(MovieContentKind.SERIES, serial.kind)
    }

    @Test
    fun `parseSearch tolerates object wrappers and broken json`() {
        val wrapped = FilmixApi.parseSearch(
            """{"results":[{"id":"7","title":"Фильм","original_title":"Film","year":2020}]}"""
        )
        assertEquals(1, wrapped.size)
        assertEquals("7", wrapped.single().id)
        assertEquals(2020, wrapped.single().year)

        // Year fallback from alt_name suffix.
        val fromAlt = FilmixApi.parseSearch(
            """[{"id":"8","title":"Старый","alt_name":"staryi-1985","serial_stats":"0"}]"""
        )
        assertEquals(1985, fromAlt.single().year)
        assertEquals(MovieContentKind.MOVIE, fromAlt.single().kind)

        assertTrue(FilmixApi.parseSearch(fixture("post_broken.json")).isEmpty())
        assertTrue(FilmixApi.parseSearch("").isEmpty())
    }

    @Test
    fun `matchRelease picks movie by normalized title and year`() {
        val items = FilmixApi.parseSearch(fixture("search_matrix.json"))
        val byRu = FilmixApi.matchRelease(items, listOf("Матрица"), 1999, MovieContentKind.MOVIE)
        assertEquals("1113", byRu?.id)
        val byOriginal = FilmixApi.matchRelease(items, listOf("the matrix"), 1999, MovieContentKind.MOVIE)
        assertEquals("1113", byOriginal?.id)
        // Movie request must not match the series row with a similar name.
        val movieOnly = FilmixApi.matchRelease(items, listOf("Матрица: Угроза"), 2003, MovieContentKind.MOVIE)
        assertNull(movieOnly)
    }

    @Test
    fun `matchRelease uses kind and year for breaking bad results`() {
        val items = FilmixApi.parseSearch(fixture("search_series_breaking_bad.json"))
        val serial = FilmixApi.matchRelease(
            items,
            listOf("Во все тяжкие", "Breaking Bad"),
            2008,
            MovieContentKind.SERIES
        )
        assertEquals("7880", serial?.id)
        // Same title as a movie request with matching year still cannot pick a series.
        assertNull(
            FilmixApi.matchRelease(
                listOf(items.last()),
                listOf("Во все тяжкие"),
                2008,
                MovieContentKind.MOVIE
            )
        )
    }

    @Test
    fun `matchRelease selects the requested remake year and permits exact title without year`() {
        val items = FilmixApi.parseSearch(fixture("search_remakes.json"))
        assertEquals(
            "9001",
            FilmixApi.matchRelease(items, listOf("Фикстура"), 1999, MovieContentKind.MOVIE)?.id
        )
        assertEquals(
            "9002",
            FilmixApi.matchRelease(items, listOf("Фикстура"), 2021, MovieContentKind.MOVIE)?.id
        )
        assertNull(FilmixApi.matchRelease(items, listOf("Фикстура"), 2010, MovieContentKind.MOVIE))
        assertEquals(
            "9002",
            FilmixApi.matchRelease(items.drop(1), listOf("Фикстура"), null, MovieContentKind.MOVIE)?.id
        )
        // Year tolerance is ±2.
        assertEquals(
            "9001",
            FilmixApi.matchRelease(listOf(items.first()), listOf("Фикстура"), 2001, MovieContentKind.MOVIE)?.id
        )
        assertNull(FilmixApi.matchRelease(listOf(items.first()), listOf("Фикстура"), 2002, MovieContentKind.MOVIE))
    }

    // ------------------------------------------------------------ post parsing

    @Test
    fun `parsePost movie links with placeholder qualities`() {
        val post = FilmixApi.parsePost(fixture("post_movie.json"))
        assertTrue(post.episodes.isEmpty())
        assertEquals(2, post.movieLinks.size)
        val dub = post.movieLinks[0]
        assertEquals("Дубляж", dub.translation)
        assertTrue(dub.link.startsWith("http://cdn.filmix.invalid/"))
        assertEquals(listOf(360, 480, 720, 1080), dub.qualities)
        val lf = post.movieLinks[1]
        assertEquals("LostFilm", lf.translation)
        assertEquals(listOf(360, 480, 720), lf.qualities)
        // ftp link is rejected: only http(s) templates are accepted.
        assertTrue(post.movieLinks.none { it.link.startsWith("ftp") })
        assertEquals(post.movieLinks, FilmixApi.parseMovieLinks(fixture("post_movie.json")))
    }

    @Test
    fun `parsePost tolerates movie map shape`() {
        val post = FilmixApi.parsePost(fixture("post_movie_object_shape.json"))
        assertEquals(1, post.movieLinks.size)
        val entry = post.movieLinks.single()
        assertEquals("Дубляж", entry.translation)
        assertEquals(listOf(480, 720, 1080), entry.qualities)
    }

    @Test
    fun `buildMovieLadder replaces bracket placeholder for every quality`() {
        val ladder = FilmixApi.buildMovieLadder(
            "http://cdn.filmix.invalid/movie/matrix_1999_[360,480,720,1080].mp4",
            listOf(360, 480, 720, 1080)
        )
        assertEquals(listOf("360p", "480p", "720p", "1080p"), ladder.keys.toList())
        assertEquals(
            "http://cdn.filmix.invalid/movie/matrix_1999_1080.mp4",
            ladder["1080p"]
        )
        assertEquals(
            "http://cdn.filmix.invalid/movie/matrix_1999_360.mp4",
            ladder["360p"]
        )
        // maxQuality caps the ladder.
        val capped = FilmixApi.buildMovieLadder(
            "http://cdn.filmix.invalid/movie/matrix_1999_[360,480,720,1080].mp4",
            listOf(360, 480, 720, 1080),
            maxQuality = 720
        )
        assertEquals(listOf("360p", "480p", "720p"), capped.keys.toList())
    }

    @Test
    fun `buildMovieLadder supports percent and concrete placeholders and direct links`() {
        val percent = FilmixApi.buildMovieLadder(
            "http://cdn.filmix.invalid/movie/film_%s.mp4?token=fixture",
            listOf(720, 1080)
        )
        assertEquals(
            "http://cdn.filmix.invalid/movie/film_1080.mp4?token=fixture",
            percent["1080p"]
        )

        val concrete = FilmixApi.buildMovieLadder(
            "http://cdn.filmix.invalid/movie/film_720.mp4?token=fixture",
            listOf(480, 1080)
        )
        assertEquals(
            "http://cdn.filmix.invalid/movie/film_480.mp4?token=fixture",
            concrete["480p"]
        )

        val direct = FilmixApi.buildMovieLadder("http://cdn.filmix.invalid/movie/direct.mp4", emptyList())
        assertEquals(mapOf("Auto" to "http://cdn.filmix.invalid/movie/direct.mp4"), direct)
        assertTrue(FilmixApi.buildMovieLadder("ftp://bad.invalid/x.mp4", listOf(720)).isEmpty())
    }

    @Test
    fun `parsePost series playlist voices seasons and episodes`() {
        val post = FilmixApi.parsePost(fixture("post_series.json"))
        assertTrue(post.movieLinks.isEmpty())
        assertEquals(4, post.episodes.size)
        val first = post.episodes.first { it.voice == "Дубляж" && it.season == 1 && it.episode == 1 }
        assertEquals(listOf(360, 480, 720, 1080), first.qualities)
        assertTrue(first.link.contains("%s.mp4"))
        assertNotNull(post.episodes.firstOrNull { it.voice == "Дубляж" && it.season == 1 && it.episode == 2 })
        assertNotNull(post.episodes.firstOrNull { it.voice == "Дубляж" && it.season == 2 && it.episode == 1 })
        assertNotNull(post.episodes.firstOrNull { it.voice == "LostFilm" && it.season == 1 && it.episode == 1 })
        assertEquals(post.episodes, FilmixApi.parsePlaylist(fixture("post_series.json")))
    }

    @Test
    fun `playlist without s-e markers falls back to ordinal season and episode`() {
        val post = FilmixApi.parsePost(fixture("post_series_fallback_order.json"))
        assertEquals(3, post.episodes.size)
        val seasonA = post.episodes.filter { it.voice == "Озвучка А" }
        assertEquals(listOf(1 to 1, 1 to 2), seasonA.map { it.season to it.episode })
        val seasonB = post.episodes.single { it.voice == "Озвучка Б" }
        assertEquals(2 to 1, seasonB.season to seasonB.episode)
    }

    @Test
    fun `buildSeriesLadder replaces percent quality and keeps query`() {
        val ladder = FilmixApi.buildSeriesLadder(
            "http://cdn.filmix.invalid/series/breaking_bad/s01e01_%s.mp4?token=fixture",
            listOf(360, 480, 720, 1080)
        )
        assertEquals(listOf("360p", "480p", "720p", "1080p"), ladder.keys.toList())
        assertEquals(
            "http://cdn.filmix.invalid/series/breaking_bad/s01e01_1080.mp4?token=fixture",
            ladder["1080p"]
        )
    }

    @Test
    fun `buildSourceParse builds movie parse with voice rows and ladders`() {
        val post = FilmixApi.parsePost(fixture("post_movie.json"))
        val parse = FilmixApi.buildSourceParse(post, isSeries = false)
        assertNotNull(parse)
        parse!!
        assertEquals("Filmix", parse.sourceName)
        assertEquals(
            "http://cdn.filmix.invalid/movie/matrix_1999_1080.mp4",
            parse.url
        )
        assertEquals(listOf("Дубляж", "LostFilm"), parse.voiceRows.map { it.first })
        assertEquals(
            "http://cdn.filmix.invalid/movie/matrix_1999_1080.mp4",
            parse.voiceRows.first().second
        )
        assertEquals(listOf("360p", "480p", "720p", "1080p"), parse.qualities.keys.toList())
        assertTrue(parse.tracks.isEmpty())
        assertTrue(parse.headers.containsKey("User-Agent"))
        assertEquals(2, parse.ladders.size)
        val lfUrl = parse.voiceRows[1].second
        assertEquals("http://cdn.filmix.invalid/movie/matrix_1999_lf_720.mp4", lfUrl)
        assertEquals(listOf("360p", "480p", "720p"), parse.ladders.getValue(lfUrl).keys.toList())
    }

    @Test
    fun `buildSourceParse builds series tracks with filmix voice dub ids and ladders`() {
        val post = FilmixApi.parsePost(fixture("post_series.json"))
        val parse = FilmixApi.buildSourceParse(post)
        assertNotNull(parse)
        parse!!
        assertEquals("Filmix", parse.sourceName)
        assertEquals(4, parse.tracks.size)
        val dub = parse.tracks.filter { it.dubTitle == "Дубляж" }
        assertEquals(3, dub.size)
        assertTrue(dub.all { it.dubId == "filmix|Дубляж" })
        assertEquals(setOf(1 to 1, 1 to 2, 2 to 1), dub.map { it.seasonNumber to it.episodeNumber }.toSet())
        val first = dub.first { it.seasonNumber == 1 && it.episodeNumber == 1 }
        assertEquals(
            "http://cdn.filmix.invalid/series/breaking_bad/s01e01_1080.mp4",
            first.playerUrl
        )
        assertEquals(listOf("360p", "480p", "720p", "1080p"), parse.ladders.getValue(first.playerUrl).keys.toList())
        val lost = parse.tracks.first { it.dubTitle == "LostFilm" }
        assertEquals("filmix|LostFilm", lost.dubId)
        assertEquals(
            "http://cdn.filmix.invalid/series/breaking_bad/lf/s01e01_1080.mp4",
            lost.playerUrl
        )
        assertEquals(listOf("Дубляж", "LostFilm"), parse.voiceRows.map { it.first })
        assertTrue(parse.voiceRows.all { it.second.startsWith("http") })
    }

    @Test
    fun `parsePost empty or broken gives no playable parse`() {
        val empty = FilmixApi.parsePost(fixture("post_empty_links.json"))
        assertTrue(empty.movieLinks.isEmpty())
        assertTrue(empty.episodes.isEmpty())
        assertNull(FilmixApi.buildSourceParse(empty))
        assertTrue(FilmixApi.parsePost(fixture("post_broken.json")).movieLinks.isEmpty())
        assertTrue(FilmixApi.parsePost("not json").episodes.isEmpty())
    }

    // ------------------------------------------------------------ auth responses / runtime

    @Test
    fun `parseLinkCode accepts ok response and rejects errors`() {
        val code = FilmixApi.parseLinkCode(fixture("token_request_ok.json"))
        assertNotNull(code)
        code!!
        assertEquals("ok", code.status)
        assertEquals("0123456789abcdef0123456789abcdef", code.code)
        assertEquals("K7Q2", code.userCode)
        assertEquals(1798038634L, code.expireSec)
        assertTrue(code.isOk)
        // expire is absolute epoch seconds on live API.
        assertEquals(1798038634L * 1000L, code.expiresAtMs(nowMs = 1_000L))
        // small values are treated as TTL seconds.
        assertEquals(1_000L + 90_000L, code.copy(expireSec = 90L).expiresAtMs(nowMs = 1_000L))
        assertFalse(code.toString().contains("0123456789abcdef0123456789abcdef"))

        assertNull(FilmixApi.parseLinkCode(fixture("token_request_error.json")))
        assertNull(FilmixApi.parseLinkCode("{}"))
        assertNull(FilmixApi.parseLinkCode("not json"))
    }

    @Test
    fun `parseProfile reads user_data and treats empty as auth invalid`() {
        val outcome = FilmixApi.parseProfileOutcome(fixture("user_profile_ok.json"))
        assertTrue(outcome is FilmixApi.FilmixFetchResult.Success)
        val profile = (outcome as FilmixApi.FilmixFetchResult.Success).value
        assertEquals("fixture_login", profile.login)
        assertTrue(profile.isPro)
        assertFalse(profile.isProPlus)
        assertEquals("2027-01-01", profile.proDate)
        assertEquals(profile, FilmixApi.parseProfile(fixture("user_profile_ok.json")))

        val empty = FilmixApi.parseProfileOutcome(fixture("user_profile_empty.json"))
        assertTrue(empty is FilmixApi.FilmixFetchResult.AuthInvalid)
        assertNull(FilmixApi.parseProfile(fixture("user_profile_empty.json")))

        val noUserData = FilmixApi.parseProfileOutcome("""{"status":"error"}""")
        assertTrue(noUserData is FilmixApi.FilmixFetchResult.AuthInvalid)
        val broken = FilmixApi.parseProfileOutcome("not json")
        assertTrue(broken is FilmixApi.FilmixFetchResult.ParseError)

        val numericFlags = (FilmixApi.parseProfileOutcome(
            """{"user_data":{"login":"x","is_pro":0,"is_pro_plus":1,"pro_date":null}}"""
        ) as FilmixApi.FilmixFetchResult.Success).value
        assertFalse(numericFlags.isPro)
        assertTrue(numericFlags.isProPlus)
        assertNull(numericFlags.proDate)
    }

    @Test
    fun `auth state hides token in toString and runtime survives unlink device id`() {
        val provider = fakeProvider()
        FilmixAuthRuntime.install(provider)
        assertFalse(FilmixAuthRuntime.isLinked())
        assertNull(FilmixAuthRuntime.token())
        assertEquals("0123456789abcdef", FilmixAuthRuntime.deviceId())

        FilmixAuthRuntime.saveSession("secret-token-value", "fixture_login", true, false, "2027-01-01")
        val state = FilmixAuthRuntime.state()
        assertTrue(state.isLoggedIn)
        assertEquals("secret-token-value", state.token)
        assertEquals("fixture_login", state.login)
        assertEquals("PRO", state.planLabel)
        assertFalse(state.toString().contains("secret-token-value"))

        FilmixAuthRuntime.clearSession()
        assertFalse(FilmixAuthRuntime.isLinked())
        assertNull(FilmixAuthRuntime.token())
        assertEquals("0123456789abcdef", FilmixAuthRuntime.deviceId())

        FilmixAuthRuntime.resetForTests()
        assertNull(FilmixAuthRuntime.provider)
        assertEquals(FilmixAuthState(), FilmixAuthRuntime.state())
        assertNull(FilmixAuthRuntime.deviceId())
    }

    @Test
    fun `resolve and resolveResult without token return immediately without network`() = runBlocking {
        val request = MoviePlaybackRequest(
            kinopoiskId = 301,
            imdbId = null,
            titles = listOf("Матрица"),
            year = 1999,
            kind = MovieContentKind.MOVIE
        )
        assertNull(FilmixApi.resolve(request, ""))
        val result = FilmixApi.resolveResult(request, "   ")
        assertTrue(result is FilmixApi.FilmixResolveResult.Failure)
        assertEquals(
            FilmixApi.FilmixResolveFailure.NOT_LINKED,
            (result as FilmixApi.FilmixResolveResult.Failure).reason
        )
    }

    @Test
    fun `filmix is registered in movie picker registry and source types`() {
        assertTrue(PlaybackSources.FILMIX in PlaybackSources.MOVIE_IDS)
        val info = PlaybackSources.info(PlaybackSources.FILMIX)
        assertNotNull(info)
        assertEquals("Filmix", info!!.displayName)
        assertEquals(setOf(SourceCategory.FILMS), info.categories)
        assertEquals(AnimeSourceType.FILMIX, info.animeSourceType)
        assertEquals(PlaybackSources.FILMIX, PlaybackSources.ddbbSourceNameToId("Filmix"))
        assertEquals(AnimeSourceType.FILMIX, PlaybackSources.animeSourceTypeForDubId("filmix|Дубляж"))
        val descriptor = SourceRegistry.descriptor(PlaybackSources.FILMIX)
        assertNotNull(descriptor)
        assertTrue(SourceCapability.REQUIRES_AUTH in descriptor!!.capabilities)
    }

    @Test
    fun `fixtures directory contains no real tokens or urls with tokens`() {
        val root = File(SourceFixtureLoader.root, "sources/filmix")
        assertTrue(root.isDirectory)
        val files = root.listFiles().orEmpty().filter { it.isFile }
        assertTrue(files.size >= 10)
        for (file in files) {
            val text = file.readText(Charsets.UTF_8)
            assertFalse(file.name, text.contains("filmixapp.cyou", ignoreCase = true))
            assertFalse(file.name, text.contains("user_dev_token=", ignoreCase = true))
        }
    }
}
