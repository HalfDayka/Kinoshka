package hd.kinoshka.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Full-screen MPVEX is open above the feed. While it is visible, feed cards must
 * release their ExoPlayer instances: otherwise two players keep decoding the same
 * stream and audio can overlap after the user returns from the full player.
 */
object FullPlayerState {
    var open by mutableStateOf(false)
}
