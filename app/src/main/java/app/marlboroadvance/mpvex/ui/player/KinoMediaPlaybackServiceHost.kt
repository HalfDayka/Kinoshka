package app.marlboroadvance.mpvex.ui.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import app.mpvox.player.api.MediaPlaybackServiceHost

/** Owns Kinoshka's foreground playback service binding. */
class KinoMediaPlaybackServiceHost(
  private val activity: PlayerActivity,
) : MediaPlaybackServiceHost {
  private var service: MediaPlaybackService? = null
  private var bound = false
  private var startIntent: Intent? = null

  private val connection =
    object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        val localBinder = binder as? MediaPlaybackService.MediaPlaybackBinder ?: return
        service = localBinder.getService()
        bound = true
      }

      override fun onServiceDisconnected(name: ComponentName?) {
        service = null
        bound = false
      }
    }

  override val isPlaybackServiceBound: Boolean
    get() = bound

  override fun startPlaybackService(
    mediaTitle: String,
    artist: String,
    thumbnail: android.graphics.Bitmap?,
  ) {
    if (bound) return
    MediaPlaybackService.createNotificationChannel(activity)
    MediaPlaybackService.thumbnail = thumbnail
    val intent =
      Intent(activity, MediaPlaybackService::class.java).apply {
        putExtra("media_title", mediaTitle)
        putExtra("media_artist", artist)
      }
    startIntent = intent
    activity.startForegroundService(intent)
    activity.bindService(intent, connection, Context.BIND_AUTO_CREATE)
  }

  override fun stopPlaybackService() {
    unbindPlaybackService()
    runCatching { activity.stopService(Intent(activity, MediaPlaybackService::class.java)) }
    service = null
    startIntent = null
  }

  override fun bindPlaybackService() {
    val intent = startIntent ?: return
    if (bound) return
    activity.bindService(intent, connection, Context.BIND_AUTO_CREATE)
  }

  override fun unbindPlaybackService() {
    if (!bound) return
    runCatching { activity.unbindService(connection) }
    bound = false
    service = null
  }

  override fun updateMediaInfo(
    title: String,
    artist: String,
    thumbnail: android.graphics.Bitmap?,
  ) {
    service?.setMediaInfo(title = title, artist = artist, thumbnail = thumbnail)
  }
}
