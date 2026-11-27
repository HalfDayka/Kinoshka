package app.marlboroadvance.mpvex.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResumePolicyTest {

    @Test
    fun `normal saved position is resumed`() {
        assertEquals(100, ResumePolicy.safeResumePosition(100, 900, 1000.0))
    }

    @Test
    fun `position at the very end is rejected`() {
        assertNull(ResumePolicy.safeResumePosition(999, 1, 1000.0))
        assertNull(ResumePolicy.safeResumePosition(1000, 0, 1000.0))
    }

    @Test
    fun `stale remaining cannot override live duration`() {
        // Старый timeRemaining говорил, что впереди 10 минут, но новый поток короче.
        assertNull(ResumePolicy.safeResumePosition(500, 600, 510.0))
    }

    @Test
    fun `unknown duration never auto-resumes`() {
        assertNull(ResumePolicy.safeResumePosition(100, 900, 0.0))
        assertNull(ResumePolicy.safeResumePosition(100, 900, Double.NaN))
        assertNull(ResumePolicy.safeResumePosition(100, 5, 0.0))
    }

    @Test
    fun `too early positions do not show resume`() {
        assertNull(ResumePolicy.safeResumePosition(14, 999, 1000.0))
        assertEquals(15, ResumePolicy.safeResumePosition(15, 999, 1000.0))
    }

    @Test
    fun `ending within the minimum tail is rejected`() {
        assertNull(ResumePolicy.safeResumePosition(990, 100, 1000.0))
        assertEquals(984, ResumePolicy.safeResumePosition(984, 100, 1000.0))
    }
}
