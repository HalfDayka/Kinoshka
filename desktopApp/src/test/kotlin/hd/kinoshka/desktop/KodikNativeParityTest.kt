package hd.kinoshka.desktop

import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.KodikMovieParser
import hd.kinoshka.app.data.source.KodikNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Parity desktop JNA: C ABI Kodik (parse/identity/rank) и Kotlin-фолбэк.
 */
class KodikNativeParityTest {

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

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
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
    fun `candidate parsing matches kotlin fallback`() {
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
    fun `identity and ranking match kotlin fallback`() {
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
        // Exact Kinopoisk id is authoritative even for a MOVIE request whose
        // row is labelled serial, so three candidates are expected.
        assertEquals(3, nativeAccepted.size)

        assertEquals(
            kotlinOnly { KodikMovieParser.rank(request, kotlinCandidates) },
            KodikMovieParser.rank(request, nativeCandidates)
        )
    }

    @Test
    fun `normalize helpers match kotlin`() {
        requireNative()
        for (raw in listOf("  Ёлки-Палки 2 ", "Movie: Part 1", "  ", "Ёж")) {
            assertEquals(KodikMovieParser.normalizeTitle(raw), KodikNative.normalizeTitle(raw))
        }
        assertEquals("tt100", KodikNative.normalizeImdb(" TT100 "))
        assertNull(KodikNative.normalizeImdb("not-numeric"))
        assertNull(KodikNative.normalizeImdb(null))
        assertTrue(KodikNative.normalizeTitle("Ёж") == "еж")
    }
}
