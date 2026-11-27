package hd.kinoshka.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerAbLoopTest {

    // --- A-B click transitions ---------------------------------------------------

    @Test
    fun `first click sets A at current position`() {
        val click = PlayerLoopTimer.onAbClick(PlayerLoopTimer.AbState(), positionSeconds = 12.4)

        assertEquals(PlayerLoopTimer.AbClick.SetA(12.4), click)
    }

    @Test
    fun `second click sets B when it is after A`() {
        val state = PlayerLoopTimer.AbState(a = 12.0)

        val click = PlayerLoopTimer.onAbClick(state, positionSeconds = 45.0)

        assertEquals(PlayerLoopTimer.AbClick.SetB(45.0), click)
    }

    @Test
    fun `B equal to A is rejected`() {
        val state = PlayerLoopTimer.AbState(a = 12.0)

        assertEquals(PlayerLoopTimer.AbClick.RejectedB, PlayerLoopTimer.onAbClick(state, 12.0))
    }

    @Test
    fun `B point gets a forward margin for mpv clipping`() {
        assertEquals(12.25, PlayerLoopTimer.bPointForClick(12.0), 0.0001)
        assertTrue(PlayerLoopTimer.bPointForClick(0.0) > 0.0)
    }

    @Test
    fun `B before A is rejected`() {
        val state = PlayerLoopTimer.AbState(a = 12.0)

        assertEquals(PlayerLoopTimer.AbClick.RejectedB, PlayerLoopTimer.onAbClick(state, 5.0))
    }

    @Test
    fun `third click clears both points`() {
        val state = PlayerLoopTimer.AbState(a = 12.0, b = 45.0)

        assertEquals(PlayerLoopTimer.AbClick.Clear, PlayerLoopTimer.onAbClick(state, 50.0))
    }

    @Test
    fun `B alone without A still starts a new loop at A`() {
        // Защита от рассинхрона: B без A считается некорректным состоянием,
        // клик начинает повтор заново с точки A.
        val state = PlayerLoopTimer.AbState(a = null, b = 45.0)

        assertEquals(PlayerLoopTimer.AbClick.SetA(30.0), PlayerLoopTimer.onAbClick(state, 30.0))
    }

    @Test
    fun `rejected B keeps state one-point`() {
        val state = PlayerLoopTimer.AbState(a = 12.0)

        assertEquals(12.0, state.a)
        assertNull(state.b)
        assertTrue(state.isActive)
    }

    // --- labels ------------------------------------------------------------------

    @Test
    fun `idle label has no timestamps`() {
        assertEquals("A-B", PlayerLoopTimer.abLabel(PlayerLoopTimer.AbState()))
    }

    @Test
    fun `A-only label waits for B`() {
        assertEquals(
            "A-B: 00:12–…",
            PlayerLoopTimer.abLabel(PlayerLoopTimer.AbState(a = 12.0)),
        )
    }

    @Test
    fun `full label shows both timestamps`() {
        assertEquals(
            "A-B: 00:12–00:45",
            PlayerLoopTimer.abLabel(PlayerLoopTimer.AbState(a = 12.0, b = 45.0)),
        )
    }

    @Test
    fun `state activity follows A point`() {
        assertFalse(PlayerLoopTimer.AbState().isActive)
        assertTrue(PlayerLoopTimer.AbState(a = 1.0).isActive)
        assertTrue(PlayerLoopTimer.AbState(a = 1.0, b = 5.0).isActive)
    }

    @Test
    fun `timestamp formatting handles minutes and hours`() {
        assertEquals("00:00", PlayerLoopTimer.formatTimestamp(0.0))
        assertEquals("00:12", PlayerLoopTimer.formatTimestamp(12.9))
        assertEquals("01:15", PlayerLoopTimer.formatTimestamp(75.0))
        assertEquals("1:01:01", PlayerLoopTimer.formatTimestamp(3661.0))
    }

    @Test
    fun `timestamp formatting clamps invalid values`() {
        assertEquals("00:00", PlayerLoopTimer.formatTimestamp(-3.0))
        assertEquals("00:00", PlayerLoopTimer.formatTimestamp(Double.NaN))
        assertEquals("00:00", PlayerLoopTimer.formatTimestamp(Double.POSITIVE_INFINITY))
    }

    // --- sleep timer -------------------------------------------------------------

    @Test
    fun `sleep timer options match the UI set`() {
        assertEquals(listOf(15, 30, 60, 90), PlayerLoopTimer.SLEEP_TIMER_OPTIONS)
    }

    @Test
    fun `sleep timer labels`() {
        assertEquals("Выкл", PlayerLoopTimer.sleepTimerLabel(null))
        assertEquals("Выкл", PlayerLoopTimer.sleepTimerLabel(0))
        assertEquals("Выкл", PlayerLoopTimer.sleepTimerLabel(-15))
        assertEquals("15 мин", PlayerLoopTimer.sleepTimerLabel(15))
        assertEquals("90 мин", PlayerLoopTimer.sleepTimerLabel(90))
    }

    @Test
    fun `countdown formatting`() {
        assertEquals("15:00", PlayerLoopTimer.formatCountdown(900))
        assertEquals("00:59", PlayerLoopTimer.formatCountdown(59))
        assertEquals("00:00", PlayerLoopTimer.formatCountdown(0))
        assertEquals("00:00", PlayerLoopTimer.formatCountdown(-5))
        assertEquals("1:30:00", PlayerLoopTimer.formatCountdown(5400))
    }
}
