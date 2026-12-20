package hd.kinoshka.app.data.jellyfin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinProgressHookTest {

    @Test
    fun `inactive tracker never reports anything`() {
        val tracker = JellyfinPlaybackReportTracker()
        assertNull(tracker.activeItemId())
        assertFalse(tracker.shouldReportPausedProgress(10_000L))
        assertFalse(tracker.shouldReportStopped(10_000L))
        tracker.notePlaybackStarted()
        assertFalse(tracker.shouldReportStopped(0L))

        tracker.reset("   ")
        assertNull(tracker.activeItemId())
        assertFalse(tracker.shouldReportPausedProgress(10_000L))
        assertFalse(tracker.shouldReportStopped(10_000L))
    }

    @Test
    fun `paused progress requires positive position and dedupes close reports`() {
        val tracker = JellyfinPlaybackReportTracker(progressMinDeltaMs = 1_000L)
        tracker.reset("item-1")
        assertEquals("item-1", tracker.activeItemId())

        assertFalse(tracker.shouldReportPausedProgress(0L))
        assertFalse(tracker.shouldReportPausedProgress(-500L))

        assertTrue(tracker.shouldReportPausedProgress(60_000L))
        // Same position or a tiny drift is throttled.
        assertFalse(tracker.shouldReportPausedProgress(60_000L))
        assertFalse(tracker.shouldReportPausedProgress(60_500L))
        // Watching a bit more makes the next pause worth reporting.
        assertTrue(tracker.shouldReportPausedProgress(61_000L))
        assertFalse(tracker.shouldReportPausedProgress(61_100L))
    }

    @Test
    fun `stopped requires started playback and dedupes unchanged position`() {
        val tracker = JellyfinPlaybackReportTracker(stoppedMinDeltaMs = 1_000L)
        tracker.reset("item-1")

        // No FILE_LOADED and time-pos is 0: nothing to report.
        assertFalse(tracker.shouldReportStopped(0L))

        // A positive position itself proves playback started.
        assertTrue(tracker.shouldReportStopped(30_000L))
        assertFalse(tracker.shouldReportStopped(30_000L))
        assertFalse(tracker.shouldReportStopped(30_400L))
        assertTrue(tracker.shouldReportStopped(31_500L))
    }

    @Test
    fun `notePlaybackStarted allows stopped at zero position`() {
        val tracker = JellyfinPlaybackReportTracker()
        tracker.reset("movie-1")
        tracker.notePlaybackStarted()
        assertTrue(tracker.shouldReportStopped(0L))
        assertFalse(tracker.shouldReportStopped(0L))
        // Negative positions are clamped to zero for comparison/sending.
        assertFalse(tracker.shouldReportStopped(-10L))
    }

    @Test
    fun `reset clears progress and stop state for the next title`() {
        val tracker = JellyfinPlaybackReportTracker()
        tracker.reset("ep-1")
        assertTrue(tracker.shouldReportPausedProgress(10_000L))
        assertTrue(tracker.shouldReportStopped(10_000L))

        tracker.reset("ep-2")
        assertEquals("ep-2", tracker.activeItemId())
        // New title starts fresh: same position is reportable again.
        assertTrue(tracker.shouldReportPausedProgress(10_000L))
        assertTrue(tracker.shouldReportStopped(10_000L))
    }

    @Test
    fun `markPlayed is sent once per item id across resets`() {
        val tracker = JellyfinPlaybackReportTracker()
        tracker.reset("ep-1")
        assertTrue(tracker.shouldMarkPlayed("ep-1"))
        assertFalse(tracker.shouldMarkPlayed("ep-1"))
        assertFalse(tracker.shouldMarkPlayed("  ep-1  "))

        tracker.reset("ep-2")
        assertTrue(tracker.shouldMarkPlayed("ep-2"))

        // Returning to an already reported item does not repeat markPlayed in the same session.
        tracker.reset("ep-1")
        assertFalse(tracker.shouldMarkPlayed("ep-1"))

        assertFalse(tracker.shouldMarkPlayed(""))
        assertFalse(tracker.shouldMarkPlayed("   "))
    }
}
