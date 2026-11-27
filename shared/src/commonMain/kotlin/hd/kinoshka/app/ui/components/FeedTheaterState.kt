package hd.kinoshka.app.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Horizontal feed player is visible above HomeScreen. The shared bottom navigation
 * pill is drawn one level above the feed, so it needs this flag to hide itself.
 *
 * The flags live outside the feed composition: changing requestedOrientation can
 * recreate the window/composition, and the open theater must survive that instead
 * of folding back to the feed while the user is watching.
 */
object FeedTheaterState {
    var open by mutableStateOf(false)
    var startId by mutableIntStateOf(0)
    /** True = landscape theater. Survives the window re-creation the rotation causes. */
    var landscape by mutableStateOf(true)
    /** Closing the theater must reveal the feed, even if the HomeShell was recreated. */
    var returnToFeed by mutableStateOf(false)
}

/**
 * Vertical feed pinch-to-zoom hides the TikTok chrome. The bottom navigation pill
 * lives above the feed, so the hidden flag has to travel through a shared object.
 */
object FeedChromeState {
    var hidden by mutableStateOf(false)
}
