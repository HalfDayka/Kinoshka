package hd.kinoshka.app.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerGestureRulesTest {

    @Test
    fun `double tap edges seek ten seconds`() {
        assertEquals(-10_000L, PlayerGestureRules.doubleTapSeekMs(1_000f, 100f))
        assertEquals(10_000L, PlayerGestureRules.doubleTapSeekMs(1_000f, 900f))
        assertNull(PlayerGestureRules.doubleTapSeekMs(1_000f, 500f))
    }

    @Test
    fun `double tap ignores zero width`() {
        assertNull(PlayerGestureRules.doubleTapSeekMs(0f, 0f))
    }

    @Test
    fun `pinch in hides chrome and pinch out restores it`() {
        assertEquals(true, PlayerGestureRules.chromeHiddenAfterZoom(1.2f))
        assertEquals(false, PlayerGestureRules.chromeHiddenAfterZoom(0.85f))
        assertNull(PlayerGestureRules.chromeHiddenAfterZoom(1.0f))
        assertTrue(PlayerGestureRules.ZOOM_HIDE > PlayerGestureRules.ZOOM_SHOW)
        assertFalse(PlayerGestureRules.doubleTapSeekMs(1_000f, 500f) != null)
    }
}
