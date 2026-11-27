package hd.kinoshka.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetailsProgressTest {

    @Test
    fun `aired episodes raise a stale profile total`() {
        assertEquals(12, resolveProgressTotal(profileTotal = 7, animeTotalEpisodes = 12, episodesAired = 8))
    }

    @Test
    fun `aired episodes are used when the anime total is unknown`() {
        assertEquals(8, resolveProgressTotal(profileTotal = 7, animeTotalEpisodes = null, episodesAired = 8))
    }

    @Test
    fun `profile total survives when no anime metadata is available`() {
        assertEquals(7, resolveProgressTotal(profileTotal = 7, animeTotalEpisodes = null, episodesAired = null))
    }

    @Test
    fun `zero and null totals do not produce a denominator`() {
        assertNull(resolveProgressTotal(profileTotal = 0, animeTotalEpisodes = null, episodesAired = 0))
    }
}
