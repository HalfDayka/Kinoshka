package app.marlboroadvance.mpvex.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekPolicyTest {

    @Test
    fun `target is clamped one second before the end`() {
        assertEquals(999.0, SeekPolicy.clampTarget(1000.0, 1000.0), 0.001)
        assertEquals(999.0, SeekPolicy.clampTarget(5000.0, 1000.0), 0.001)
        assertEquals(998.5, SeekPolicy.clampTarget(998.5, 1000.0), 0.001)
    }

    @Test
    fun `unknown duration leaves the target untouched`() {
        assertEquals(123.0, SeekPolicy.clampTarget(123.0, 0.0), 0.001)
        assertEquals(123.0, SeekPolicy.clampTarget(123.0, Double.NaN), 0.001)
    }

    @Test
    fun `negative and non-finite targets never go below zero`() {
        assertEquals(0.0, SeekPolicy.clampTarget(-15.0, 1000.0), 0.001)
        assertEquals(0.0, SeekPolicy.clampTarget(Double.NaN, 1000.0), 0.001)
    }

    @Test
    fun `relative seek past the safe end is detected`() {
        assertTrue(SeekPolicy.isPastEnd(990, 10, 1000.0))
        assertTrue(SeekPolicy.isPastEnd(999, 1, 1000.0))
        assertFalse(SeekPolicy.isPastEnd(980, 10, 1000.0))
        assertFalse(SeekPolicy.isPastEnd(100000, 10, 0.0))
    }
}
