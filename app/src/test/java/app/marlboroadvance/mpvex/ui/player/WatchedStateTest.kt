package app.marlboroadvance.mpvex.ui.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchedStateTest {
    @Test
    fun `crossing the threshold marks watched`() {
        assertTrue(computeWatchedStatePure(950, 1000, 0, false, 90))
        assertFalse(computeWatchedStatePure(800, 1000, 0, false, 90))
    }

    @Test
    fun `natural end marks watched even at zero position`() {
        // mpv resets time-pos to 0 when EOF fires; the EOF path passes forceWatched, but the
        // duration-based isFinished check is the second line of defence.
        assertTrue(computeWatchedStatePure(1000, 1000, 0, false, 90))
        assertTrue(computeWatchedStatePure(999, 1000, 0, false, 90))
    }

    @Test
    fun `previously watched stays watched`() {
        assertTrue(computeWatchedStatePure(10, 1000, 0, true, 90))
    }

    @Test
    fun `zero duration does not fake watched`() {
        assertFalse(computeWatchedStatePure(10, 0, 0, false, 90))
    }
}
