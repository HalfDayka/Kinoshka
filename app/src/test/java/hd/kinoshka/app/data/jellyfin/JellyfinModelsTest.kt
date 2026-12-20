package hd.kinoshka.app.data.jellyfin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinModelsTest {

    private fun item(
        played: Boolean = false,
        position: Long? = null,
        runtime: Long? = null
    ) = JellyfinItem(
        id = "item-1",
        name = "Фильм",
        originalTitle = null,
        year = null,
        type = JellyfinItemType.MOVIE,
        overview = null,
        runtimeTicks = runtime,
        rating = null,
        primaryImageTag = null,
        seriesId = null,
        seasonNumber = null,
        episodeNumber = null,
        indexNumber = null,
        parentIndexNumber = null,
        played = played,
        playbackPositionTicks = position
    )

    private fun episode(
        played: Boolean = false,
        position: Long? = null,
        runtime: Long? = null
    ) = JellyfinEpisode(
        id = "ep-1",
        name = "Серия",
        seasonNumber = 1,
        episodeNumber = 1,
        overview = null,
        runtimeTicks = runtime,
        played = played,
        playbackPositionTicks = position
    )

    @Test
    fun `played elements have full progress regardless of position`() {
        assertEquals(1f, progressFraction(item(played = true))!!, 0f)
        assertEquals(1f, progressFraction(item(played = true, position = 0L, runtime = 100L))!!, 0f)
        assertEquals(1f, progressFraction(episode(played = true))!!, 0f)
        assertEquals(1f, progressFraction(episode(played = true, position = 10L, runtime = 100L))!!, 0f)
    }

    @Test
    fun `progress fraction requires positive position and runtime and clamps to one`() {
        assertNull(progressFraction(item(position = null, runtime = 100L)))
        assertNull(progressFraction(item(position = 0L, runtime = 100L)))
        assertNull(progressFraction(item(position = -50L, runtime = 100L)))
        assertNull(progressFraction(item(position = 50L, runtime = null)))
        assertNull(progressFraction(item(position = 50L, runtime = 0L)))
        assertNull(progressFraction(item(position = 50L, runtime = -100L)))

        assertEquals(0.5f, progressFraction(item(position = 50L, runtime = 100L))!!, 0.0001f)
        assertEquals(1f, progressFraction(item(position = 100L, runtime = 100L))!!, 0f)
        assertEquals(1f, progressFraction(item(position = 250L, runtime = 100L))!!, 0f)

        assertNull(progressFraction(episode(position = 0L, runtime = 100L)))
        assertEquals(0.25f, progressFraction(episode(position = 25L, runtime = 100L))!!, 0.0001f)
        assertEquals(1f, progressFraction(episode(position = 300L, runtime = 100L))!!, 0f)
    }

    @Test
    fun `formatPosition formats minutes seconds and hours`() {
        val twelveThirtyFour = 12L * 60L * 10_000_000L + 34L * 10_000_000L
        val twentyFourMin = 24L * 60L * 10_000_000L
        assertEquals("12:34", formatPosition(twelveThirtyFour, null))
        assertEquals("12:34 / 24:00", formatPosition(twelveThirtyFour, twentyFourMin))
        assertEquals("12:34", formatPosition(twelveThirtyFour, 0L))
        assertEquals("12:34", formatPosition(twelveThirtyFour, -1L))
        // Позиция >= длительности: дробную часть не показываем.
        assertEquals("24:00", formatPosition(twentyFourMin, twentyFourMin))
        assertEquals("1:00:00", formatPosition(60L * 60L * 10_000_000L, null))
        assertEquals(
            "1:02:03 / 2:00:00",
            formatPosition(
                (3600L + 2L * 60L + 3L) * 10_000_000L,
                2L * 3600L * 10_000_000L
            )
        )
        assertEquals("0:00", formatPosition(1L, null))
    }

    @Test
    fun `formatPosition returns null for missing zero or negative position`() {
        assertNull(formatPosition(null, 100L))
        assertNull(formatPosition(0L, 100L))
        assertNull(formatPosition(-10L, 100L))
    }

    @Test
    fun `new model fields keep safe defaults for positional-like construction`() {
        val defaults = item()
        assertEquals(false, defaults.played)
        assertNull(defaults.playbackPositionTicks)
        val epDefaults = episode()
        assertEquals(false, epDefaults.played)
        assertNull(epDefaults.playbackPositionTicks)
        assertNull(epDefaults.primaryImageTag)

        val page = JellyfinPage(items = listOf(defaults), totalCount = null, startIndex = 0)
        assertTrue(page.items.size == 1)
        assertNull(page.totalCount)
    }
}
