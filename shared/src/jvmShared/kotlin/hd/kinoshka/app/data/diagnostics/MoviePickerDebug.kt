package hd.kinoshka.app.data.diagnostics

/**
 * Debug-only auto-selection for the movie picker.
 *
 * The debug bridge fills [pending] and opens the details screen; the shared picker consumes the
 * request once the real source catalog has settled and then runs the exact same tap path
 * ([hd.kinoshka.app.ui.components.MoviePlaybackSelectionScreen] -> resolve -> player). This lets
 * an on-device test verify the production flow without screenshots or taps. The defaults are
 * inert, so release builds are unaffected.
 */
object MoviePickerDebug {
    data class AutoPick(
        val kinopoiskId: Int,
        val sourceId: String,
        val dubTitle: String?,
        val season: Int,
        val episode: Int,
        /** Skip the PENDING host to exercise the direct `onMovieSelected` launch path. */
        val forceDirect: Boolean = false,
    )

    @Volatile
    var pending: AutoPick? = null
        private set

    @Volatile
    var status: String = "idle"
        private set

    fun request(
        kinopoiskId: Int,
        sourceId: String,
        dubTitle: String? = null,
        season: Int = 1,
        episode: Int = 1,
        forceDirect: Boolean = false,
    ) {
        pending = AutoPick(
            kinopoiskId = kinopoiskId,
            sourceId = sourceId.uppercase(),
            dubTitle = dubTitle?.takeIf { it.isNotBlank() },
            season = season,
            episode = episode,
            forceDirect = forceDirect,
        )
        status = "requested kp=$kinopoiskId source=$sourceId direct=$forceDirect"
    }

    fun clear() {
        pending = null
    }

    fun report(message: String) {
        status = message
        DebugState.event("movie auto-pick: $message")
    }
}
