package app.marlboroadvance.mpvex.ui.player

import android.util.Log
import hd.kinoshka.app.R
import hd.kinoshka.app.data.local.UserStateStore

/** Kinoshka foreground playback service with catalog state flushing. */
class KinoMediaPlaybackService : BaseMediaPlaybackService() {
  override val playerActivityClass: Class<out android.app.Activity> = PlayerActivity::class.java

  override val notificationSmallIcon: Int = R.drawable.ic_launcher_foreground

  override fun onTaskRemovedCleanup() {
    runCatching { UserStateStore(this).flushToDisk() }
      .onFailure { Log.e("KinoMediaPlaybackService", "Error flushing user state", it) }
  }
}
