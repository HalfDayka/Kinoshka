package hd.kinoshka.app.data.source

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RutubeApiTest {

    private fun hit(
        id: String,
        title: String,
        duration: Int,
        year: Int? = null,
        contentType: String? = null
    ) = RutubeApi.Hit(
        id = id,
        title = title,
        durationSec = duration,
        videoUrl = "https://rutube.ru/video/$id/",
        year = year,
        contentType = contentType
    )

    @Test
    fun `exact title beats sequel and trailer`() {
        val hits = listOf(
            hit("trailer", "Матрица (трейлер, 1999)", 120, 1999),
            hit("sequel", "Матрица: Революция (фильм, 2003)", 8296, 2003),
            hit("film", "Матрица (фильм, 1999)", 8178, 1999)
        )
        val best = RutubeApi.pickBestHit(hits, listOf("Матрица"), 1999)
        assertEquals("film", best?.id)
    }

    @Test
    fun `year selects the right remake`() {
        val hits = listOf(
            hit("old", "Матрица (фильм, 1999)", 8178, 1999),
            hit("new", "Матрица (фильм, 2021)", 8100, 2021)
        )
        assertEquals("new", RutubeApi.pickBestHit(hits, listOf("Матрица"), 2021)?.id)
        assertEquals("old", RutubeApi.pickBestHit(hits, listOf("Матрица"), 1999)?.id)
    }

    @Test
    fun `series and short clips are ignored`() {
        val hits = listOf(
            hit("series", "Матрица (сериал, 2019)", 3000, 2019, "Сериал"),
            hit("clip", "Матрица (клип, 1999)", 180, 1999),
            hit("film", "Матрица (фильм, 1999)", 8178, 1999)
        )
        assertEquals("film", RutubeApi.pickBestHit(hits, listOf("Матрица"), 1999)?.id)
    }

    @Test
    fun `no matching title returns null`() {
        val hits = listOf(hit("other", "Совершенно другой фильм (2020)", 6000, 2020))
        assertNull(RutubeApi.pickBestHit(hits, listOf("Матрица"), 1999))
    }

    @Test
    fun `parse filters hidden and livestream results`() {
        val root = JSONObject(
            """
            {"results":[
              {"id":"film","title":"Матрица (фильм, 1999)","duration":8178,
               "video_url":"https://rutube.ru/video/film/","is_hidden":false},
              {"id":"hidden","title":"Матрица (фильм, 1999)","duration":8178,
               "video_url":"https://rutube.ru/video/hidden/","is_hidden":true},
              {"id":"live","title":"Матрица live","duration":8178,
               "video_url":"https://rutube.ru/video/live/","is_livestream":true}
            ]}
            """.trimIndent()
        )
        val hits = RutubeApi.parseSearch(root)
        assertEquals(1, hits.size)
        assertEquals("film", hits.first().id)
        assertEquals(1999, hits.first().year)
    }

    @Test
    fun `normalization strips year decorations and folds yo`() {
        assertEquals(
            "матрица",
            RutubeApi.normalizeTitleForMatch("Матрица (фильм, 1999)")
        )
        assertTrue(
            RutubeApi.normalizeTitleForMatch("Волк с Уолл-стрит") ==
                RutubeApi.normalizeTitleForMatch("волк с уолл стрит")
        )
        assertTrue(
            RutubeApi.normalizeTitleForMatch("Весёлый") ==
                RutubeApi.normalizeTitleForMatch("веселый")
        )
    }

    @Test
    fun `release year is the last year in a title that contains a year`() {
        val root = JSONObject(
            """{"results":[{"id":"2012","title":"2012 (фильм, 2009)","duration":9480,
               "video_url":"https://rutube.ru/video/2012/"}]}"""
        )
        val hits = RutubeApi.parseSearch(root)
        assertEquals(2009, hits.first().year)
        assertEquals("2012", RutubeApi.pickBestHit(hits, listOf("2012"), 2009)?.id)
    }

    @Test
    fun `rutube is registered as a movie source`() {
        assertTrue(PlaybackSources.RUTUBE in PlaybackSources.MOVIE_IDS)
        assertEquals(PlaybackSources.RUTUBE, PlaybackSources.ddbbSourceNameToId("Rutube"))
        assertEquals(
            hd.kinoshka.app.data.model.AnimeSourceType.RUTUBE,
            PlaybackSources.animeSourceTypeFor(PlaybackSources.RUTUBE)
        )
    }
}
