package hd.kinoshka.app

/**
 * Readiness handoff between the first composition and the system splash screen.
 *
 * The splash stays on screen until [markReady] is called, so the icon is visible while
 * the home data is still loading and only then performs the scale-up exit animation.
 */
object AppSplashState {
    @Volatile
    private var ready = false

    val isReady: Boolean get() = ready

    fun markReady() {
        ready = true
    }
}
