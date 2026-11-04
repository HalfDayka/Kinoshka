package hd.kinoshka.app.data.playback

/**
 * Process-wide bridge for per-episode playback progress (fractions 0..1) read from the player's
 * Room playback-state storage. The shared movie picker cannot depend on the app module, so the
 * Android application installs this provider at startup.
 */
object SeriesProgressBridge {
    var provider: (suspend (kinopoiskId: Int) -> Map<Pair<Int, Int>, Float>)? = null
}
