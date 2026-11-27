package hd.kinoshka.app.ui.player

/**
 * Pure decisions behind the player gestures, kept out of Compose so they can be
 * unit-tested without an emulator or a real ExoPlayer.
 */
object PlayerGestureRules {
    const val SEEK_EDGE = 0.33f
    const val SEEK_MS = 10_000L
    const val ZOOM_HIDE = 1.04f
    const val ZOOM_SHOW = 0.96f

    /** Left third = rewind, right third = forward, middle = play/pause (null). */
    fun doubleTapSeekMs(width: Float, x: Float): Long? = when {
        width <= 0f -> null
        x < width * SEEK_EDGE -> -SEEK_MS
        x > width * (1f - SEEK_EDGE) -> SEEK_MS
        else -> null
    }

    /** null = keep the current chrome state. */
    fun chromeHiddenAfterZoom(scale: Float): Boolean? = when {
        scale > ZOOM_HIDE -> true
        scale < ZOOM_SHOW -> false
        else -> null
    }
}
