package app.marlboroadvance.mpvex.ui.player

import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.cast.CastPlayback
import hd.kinoshka.app.data.cast.CastRelayServer
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.MovieSeriesPlaybackContext
import hd.kinoshka.app.ui.player.CastRemoteActivity
import hd.kinoshka.app.util.isTvDevice
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * Chromecast lifecycle for the player: session start/end, relay registration and
 * the remote-control handoff. Keeps cast-specific state out of PlayerActivity.
 */
class KinoCastController(
  private val activity: PlayerActivity,
  private val viewModel: PlayerViewModel,
  private val state: () -> State,
) {
  data class State(
    val intent: Intent,
    val movieSeriesContext: MovieSeriesPlaybackContext?,
    val stream: AnimeMediaStream?,
    val title: String,
  )

  fun setup() {
    if (isTvDevice(activity)) return
    CastPlayback.init(
      activity,
      activity,
      onSessionStarted = { onSessionStarted() },
      onSessionEnded = { onSessionEnded() },
      onSessionResumed = { onSessionStarted() },
    )
    if (CastPlayback.isCasting) {
      activity.lifecycleScope.launch {
        repeat(60) {
          if (state().stream != null) {
            onSessionStarted()
            return@launch
          }
          delay(500)
        }
      }
    }
  }

  fun cleanup() {
    val keepRelay = CastPlayback.hasSession()
    CastPlayback.release(activity)
    if (!keepRelay) {
      CastRelayServer.stopInstance()
    }
  }

  private fun onSessionStarted() {
    castCurrentStream()
    val current = state()
    val filmKpId = current.intent.getIntExtra("movie_kinopoisk_id", 0)
      .takeIf { it > 0 } ?: current.movieSeriesContext?.kinopoiskId ?: 0
    val remote = Intent(activity, CastRemoteActivity::class.java).apply {
      putExtra(CastRemoteActivity.EXTRA_MODE, if (filmKpId > 0) "film" else "anime")
      putExtra(CastRemoteActivity.EXTRA_FILM_KP_ID, filmKpId)
      putExtra(CastRemoteActivity.EXTRA_FILM_IS_SERIES, current.movieSeriesContext != null)
      putExtra(CastRemoteActivity.EXTRA_FILM_DIRECT, current.movieSeriesContext?.isDirectSource == true)
      if (filmKpId > 0) {
        putExtra(
          CastRemoteActivity.EXTRA_FILM_EPISODES,
          runCatching { Json.encodeToString(viewModel.animeEpisodes.value.orEmpty()) }.getOrDefault("[]"),
        )
        putExtra(
          CastRemoteActivity.EXTRA_FILM_TRANSLATIONS,
          runCatching { Json.encodeToString(viewModel.animeTranslations.value.orEmpty()) }.getOrDefault("[]"),
        )
        putExtra(CastRemoteActivity.EXTRA_PLAYER_INTENT, current.intent)
      }
      putExtra(
        CastRemoteActivity.EXTRA_SHIKIMORI_ID,
        current.intent.getIntExtra("anime_shikimori_id", 0),
      )
      putExtra(
        CastRemoteActivity.EXTRA_ANIME_TITLE,
        current.intent.getStringExtra("anime_title").orEmpty(),
      )
      putExtra(
        CastRemoteActivity.EXTRA_EPISODE,
        viewModel.currentAnimeEpisodeNumber.value ?: current.intent.getIntExtra("anime_current_episode", 1),
      )
      putExtra(CastRemoteActivity.EXTRA_TRANSLATION_ID, viewModel.currentAnimeTranslationId.value)
      putExtra(CastRemoteActivity.EXTRA_QUALITY, viewModel.currentAnimeQualityId.value)
      putExtra(
        CastRemoteActivity.EXTRA_ANIME_QUALITIES,
        runCatching { Json.encodeToString(current.stream?.qualities.orEmpty()) }.getOrDefault("{}"),
      )
      putExtra(
        CastRemoteActivity.EXTRA_DISPLAY_TITLE,
        current.title.takeIf { it.isNotBlank() } ?: "Киношка",
      )
    }
    activity.startActivity(remote)
    Toast.makeText(activity, "Трансляция на ТВ", Toast.LENGTH_SHORT).show()
    activity.finish()
  }

  private fun castCurrentStream() {
    val current = state()
    val stream = current.stream ?: run {
      Log.w(TAG, "cast: no active stream")
      return
    }
    val quality = viewModel.currentAnimeQualityId.value
      ?.takeIf { it != "Auto" && stream.qualities.containsKey(it) }
    val relay = CastRelayServer.getInstance()
      .register(activity, stream.url, stream.headers, stream.qualities, quality)
    if (relay == null) {
      Toast.makeText(activity, "Ошибка: подключите телефон к Wi-Fi", Toast.LENGTH_SHORT).show()
      return
    }
    val position = (viewModel.pos ?: 0).toLong()
    val duration = viewModel.duration?.toLong()
    CastPlayback.load(
      relay,
      current.title.takeIf { it.isNotBlank() } ?: "Киношка",
      position,
      duration,
    )
    Log.i(TAG, "cast load @ $position sec (local paused)")
  }

  private fun onSessionEnded() {
    CastRelayServer.getInstance().unregisterAll()
    if (!CastPlayback.hasSession()) {
      CastRelayServer.stopInstance()
    }
    activity.lifecycleScope.launch {
      val position = CastPlayback.lastPositionSec()
      if (position > 0) viewModel.seekTo(position.toInt())
      viewModel.unpause()
    }
  }

  private companion object {
    const val TAG = "KinoCastController"
  }
}
