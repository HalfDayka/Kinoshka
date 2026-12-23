package hd.kinoshka.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingMoviePreviewTest {
    @Test
    fun `auto rung hint is null for empty ladder`() {
        assertNull(pendingMoviePreviewAutoRungHint(emptyMap()))
    }

    @Test
    fun `auto rung hint picks the preferred standard rung`() {
        val qualities = mapOf(
            "720p" to "https://cdn.example/720.mp4",
            "1080p" to "https://cdn.example/1080.mp4"
        )
        assertEquals("1080p", pendingMoviePreviewAutoRungHint(qualities))
    }

    @Test
    fun `auto rung hint picks nonstandard height when no preferred rung exists`() {
        assertEquals(
            "462p",
            pendingMoviePreviewAutoRungHint(mapOf("462p" to "https://cdn.example/462.mp4"))
        )
        assertEquals(
            "462p",
            pendingMoviePreviewAutoRungHint(
                mapOf(
                    "270p" to "https://cdn.example/270.mp4",
                    "462p" to "https://cdn.example/462.mp4"
                )
            )
        )
    }

    @Test
    fun `auto rung hint accepts edl urls`() {
        val qualities = mapOf(
            "720p" to "edl://segment-graph",
            "480p" to "https://cdn.example/480.mp4"
        )
        assertEquals("720p", pendingMoviePreviewAutoRungHint(qualities))
    }

    @Test
    fun `auto rung hint is null for auto only ladder`() {
        assertNull(
            pendingMoviePreviewAutoRungHint(mapOf("Auto" to "https://cdn.example/master.m3u8"))
        )
    }

    @Test
    fun `direct movie translation id uses source and raw dub title`() {
        assertEquals(
            "TURBO|Дубляж",
            pendingMoviePreviewTranslationId("TURBO", "raw", "Дубляж", isSeries = false)
        )
    }

    @Test
    fun `kodik movie translation id is the raw id`() {
        assertEquals(
            "12345",
            pendingMoviePreviewTranslationId("KODIK", "12345", "Дубляж", isSeries = false)
        )
    }

    @Test
    fun `series translation id keeps the raw id for every source`() {
        assertEquals(
            "turbo|dub",
            pendingMoviePreviewTranslationId("TURBO", "turbo|dub", "Дубляж", isSeries = true)
        )
        assertEquals(
            "12345",
            pendingMoviePreviewTranslationId("KODIK", "12345", "Дубляж", isSeries = true)
        )
    }

    @Test
    fun `movie preview clears series fields and computes pills`() {
        val preview = buildPendingMoviePreview(
            sourceId = "TURBO",
            rawTranslationId = "turbo|dub",
            rawDubTitle = "Дубляж",
            isSeries = false,
            season = 2,
            episode = 5,
            episodeTitle = "Серия 5",
            episodes = listOf(
                AnimeEpisode(number = 200_005, title = "Серия 5", link = "https://cdn.example/5", season = 2)
            ),
            seasons = listOf(1, 2),
            qualities = mapOf(
                "1080p" to "https://cdn.example/1080.mp4",
                "720p" to "https://cdn.example/720.mp4"
            )
        )

        assertEquals("TURBO", preview.sourceId)
        assertEquals("TURBO|Дубляж", preview.translationId)
        assertEquals("Дубляж", preview.dubTitle)
        assertEquals("voice", preview.dubType)
        assertEquals("1080p", preview.autoRungHint)
        assertEquals(2, preview.qualities.size)
        assertNull(preview.season)
        assertNull(preview.episode)
        assertNull(preview.episodeTitle)
        assertTrue(preview.episodes.isEmpty())
        assertTrue(preview.seasons.isEmpty())
        assertFalse(preview.isSeries)
    }

    @Test
    fun `series preview preserves episode metadata and splits dub type`() {
        val episodes = listOf(
            AnimeEpisode(number = 100_001, title = "Пилот", link = "https://cdn.example/s1e1", season = 1),
            AnimeEpisode(number = 100_002, title = "Серия 2", link = "https://cdn.example/s1e2", season = 1)
        )
        val preview = buildPendingMoviePreview(
            sourceId = "KODIK",
            rawTranslationId = "12345",
            rawDubTitle = "Оригинал",
            isSeries = true,
            season = 1,
            episode = 1,
            episodeTitle = "Пилот",
            episodes = episodes,
            seasons = listOf(1),
            qualities = emptyMap()
        )

        assertEquals("KODIK", preview.sourceId)
        assertEquals("12345", preview.translationId)
        assertEquals("Оригинал", preview.dubTitle)
        assertEquals("orig", preview.dubType)
        assertEquals(1, preview.season)
        assertEquals(1, preview.episode)
        assertEquals("Пилот", preview.episodeTitle)
        assertEquals(episodes, preview.episodes)
        assertEquals(listOf(1), preview.seasons)
        assertNull(preview.autoRungHint)
        assertTrue(preview.isSeries)
    }

    @Test
    fun `direct series preview keeps raw translation id and uses ladder`() {
        val preview = buildPendingMoviePreview(
            sourceId = "TURBO",
            rawTranslationId = "turbo|dub",
            rawDubTitle = "Дубляж",
            isSeries = true,
            season = 2,
            episode = 3,
            episodeTitle = "Серия 3",
            episodes = listOf(
                AnimeEpisode(number = 200_003, title = "Серия 3", link = "https://cdn.example/s2e3", season = 2)
            ),
            seasons = listOf(1, 2),
            qualities = mapOf("720p" to "https://cdn.example/720.mp4")
        )

        assertEquals("turbo|dub", preview.translationId)
        assertEquals("720p", preview.autoRungHint)
        assertEquals(2, preview.season)
        assertEquals(3, preview.episode)
        assertEquals(listOf(1, 2), preview.seasons)
        assertTrue(preview.isSeries)
    }
}
