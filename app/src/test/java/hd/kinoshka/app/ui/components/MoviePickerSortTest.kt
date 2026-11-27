package hd.kinoshka.app.ui.components

import hd.kinoshka.app.data.model.qualityRank
import org.junit.Assert.assertEquals
import org.junit.Test

class MoviePickerSortTest {

    @Test
    fun `quality sort orders 4K above FHD above HD above Auto`() {
        val rows = listOf(
            MoviePickerSort.key(qualityRank = 0, hasQuality = false, episodeCount = 10),
            MoviePickerSort.key(qualityRank = 720, hasQuality = true, episodeCount = 10),
            MoviePickerSort.key(qualityRank = 1080, hasQuality = true, episodeCount = 10),
            MoviePickerSort.key(qualityRank = 2160, hasQuality = true, episodeCount = 10)
        )
        assertEquals(
            listOf(2160, 1080, 720, 0),
            rows.sortedWith(MoviePickerSort.byQuality).map { it.qualityRank }
        )
    }

    @Test
    fun `display badge labels are not used as numeric rank`() {
        // The old bug fed "FHD"/"HD" into an Int parser: every key became -1 and the
        // list stayed in its default order. Raw ladder keys must rank instead.
        assertEquals(1080, qualityRank("1080p"))
        assertEquals(720, qualityRank("720p"))
        assertEquals(0, qualityRank("Auto"))
        assertEquals(0, qualityRank("FHD"))
    }

    @Test
    fun `real ladder appears above auto only even with more episodes`() {
        val rows = listOf(
            MoviePickerSort.key(qualityRank = 0, hasQuality = false, episodeCount = 100),
            MoviePickerSort.key(qualityRank = 720, hasQuality = true, episodeCount = 1)
        )
        assertEquals(
            listOf(720, 0),
            rows.sortedWith(MoviePickerSort.byQuality).map { it.qualityRank }
        )
    }
}
