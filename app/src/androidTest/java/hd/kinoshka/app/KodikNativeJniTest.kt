package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.KodikMovieParser
import hd.kinoshka.app.data.source.KodikNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * JNI parity для Kodik: разбор кандидатов, identity-фильтр и ранжирование
 * должны совпадать с Kotlin-фолбэком.
 */
@RunWith(AndroidJUnit4::class)
class KodikNativeJniTest {

    private val candidatesJson = """
        {"results":[
          {"link":"//player.example/movie","type":"foreign-movie","material_data":{
            "kinopoisk_id":"123","imdb_id":"TT100","title":"Movie","year":"2024"}},
          {"link":"https://player.example/dup-kp","kinopoisk_id":999,"imdb_id":"tt100",
           "title":"Movie","year":2024,"type":"movie"},
          {"link":"https://player.example/wrong-year","title":"Movie","year":2011,"type":"movie"},
          {"type":"serial","kinopoisk_id":123,"title":"Show","year":2024,"seasons":{
            "1":{"episodes":{"1":{"link":"//player.example/s1e1"}}},
            "2":{"episodes":{"2":"https://player.example/s2e2"}}
          }}
        ]}
    """.trimIndent()

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "libkino_core.so / JNI Kodik provider недоступен",
            KodikNative.provider != null,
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

    @Test
    fun parseCandidatesMatchesKotlinFallback() {
        requireNative()
        val native = KodikMovieParser.parseCandidates(candidatesJson)
        val kotlin = kotlinOnly { KodikMovieParser.parseCandidates(candidatesJson) }
        assertEquals(kotlin, native)
        assertEquals(4, native.size)
        assertEquals("tt100", native[0].imdbId)
        assertEquals(2024, native[0].year)
        assertEquals(MovieContentKind.SERIES, native[3].kind)
        assertEquals(
            listOf(1 to 1, 2 to 2),
            native[3].episodes.map { it.seasonNumber to it.episodeNumber }
        )
        assertEquals("https://player.example/s1e1", native[3].episodes[0].playerUrl)
        assertEquals("Серия 1", native[3].episodes[0].title)
    }

    @Test
    fun identityAndRankingMatchKotlinFallback() {
        requireNative()
        val request = MoviePlaybackRequest(
            123, "tt100", listOf("Movie"), 2024, MovieContentKind.MOVIE
        )
        val nativeCandidates = KodikMovieParser.parseCandidates(candidatesJson)
        val kotlinCandidates = kotlinOnly { KodikMovieParser.parseCandidates(candidatesJson) }

        val nativeAccepted = KodikMovieParser.acceptedCandidates(request, nativeCandidates)
        val kotlinAccepted = kotlinOnly {
            KodikMovieParser.acceptedCandidates(request, kotlinCandidates)
        }
        assertEquals(kotlinAccepted, nativeAccepted)
        assertEquals(3, nativeAccepted.size)

        assertEquals(
            kotlinOnly { KodikMovieParser.rank(request, kotlinCandidates) },
            KodikMovieParser.rank(request, nativeCandidates)
        )
    }

    @Test
    fun normalizeHelpersMatchKotlin() {
        requireNative()
        for (raw in listOf("  Ёлки-Палки 2 ", "Movie: Part 1", "  ", "Ёж")) {
            assertEquals(
                KodikMovieParser.normalizeTitle(raw),
                KodikNative.normalizeTitle(raw)
            )
        }
        assertEquals("tt100", KodikNative.normalizeImdb(" TT100 "))
        assertNull(KodikNative.normalizeImdb("not-numeric"))
        assertNull(KodikNative.normalizeImdb(null))
        assertTrue(KodikNative.normalizeTitle("Ёж") == "еж")
    }
}
