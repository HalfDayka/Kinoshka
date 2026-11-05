package hd.kinoshka.app.data.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedClassificationTest {

    private fun item(
        id: Int = 1,
        genres: List<String> = emptyList(),
        isAnime: Boolean = false,
        adult: Boolean = false,
        contentType: String? = null
    ) = FeedItem(
        kinopoiskId = id,
        title = "Тест",
        originalTitle = null,
        posterUrl = "https://example.com/poster.jpg",
        year = 2024,
        rating = 8.0,
        genres = genres,
        shortDescription = null,
        isAnime = isAnime,
        isAdultContent = adult,
        contentType = contentType
    )

    @Test
    fun `hentai genre wins over anime flag`() {
        val hentai = item(genres = listOf("Аниме", "Хентай"), isAnime = true)
        assertEquals(FeedChip.HENTAI, hentai.detectedSection())
    }

    @Test
    fun `ecchi stays in anime`() {
        val ecchi = item(genres = listOf("Аниме", "Этти"), isAnime = true)
        assertEquals(FeedChip.ANIME, ecchi.detectedSection())
        assertFalse(ecchi.genres.hasHentaiGenre())
    }

    @Test
    fun `erotica is not hentai`() {
        assertFalse(listOf("Эротика").hasHentaiGenre())
    }

    @Test
    fun `kp movie and series are separated by content type`() {
        assertEquals(FeedChip.FILMS, item(contentType = "MOVIE").detectedSection())
        assertEquals(FeedChip.SERIES, item(contentType = "TV_SERIES").detectedSection())
        assertEquals(FeedChip.SERIES, item(contentType = "TV_SHOW").detectedSection())
    }

    @Test
    fun `cartoon genre wins for kp`() {
        assertEquals(FeedChip.CARTOONS, item(genres = listOf("Мультфильм", "Комедия")).detectedSection())
    }

    @Test
    fun `explicit hentai flag is respected for legacy cards`() {
        assertTrue(item(adult = true).detectedSection() == FeedChip.HENTAI)
        assertTrue(item(adult = true, isAnime = true).detectedSection() == FeedChip.HENTAI)
    }
}
