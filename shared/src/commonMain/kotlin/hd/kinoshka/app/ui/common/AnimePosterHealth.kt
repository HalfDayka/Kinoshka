package hd.kinoshka.app.ui.common

/**
 * Session-scoped health flag for the HD anime poster mirror.
 *
 * Smarthard serves 1000+ px covers, but it is not reachable from every network.
 * Once a single smarthard request fails we stop putting it first for the rest of
 * the session and fall back to Shikimori's original immediately — otherwise every
 * grid tile would wait for the same connect timeout and show a blank poster.
 *
 * The flag is reset on the next app start, so a temporarily-down mirror recovers
 * without a reinstall.
 */
object AnimePosterHealth {
    @Volatile
    var smarthardBlocked: Boolean = false
        private set

    fun markSmarthardFailed() {
        smarthardBlocked = true
    }
}
