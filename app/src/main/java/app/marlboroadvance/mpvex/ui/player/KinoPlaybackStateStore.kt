package app.marlboroadvance.mpvex.ui.player

import app.mpvox.player.api.PlaybackSnapshot
import app.mpvox.player.api.PlaybackStateStore
import app.marlboroadvance.mpvex.database.entities.PlaybackStateEntity
import app.marlboroadvance.mpvex.domain.playbackstate.repository.PlaybackStateRepository

/** Kinoshka's Room playback_state adapter for the shared playback state contract. */
class KinoPlaybackStateStore(
  private val repository: PlaybackStateRepository,
) : PlaybackStateStore {
  override suspend fun load(mediaId: String): PlaybackSnapshot? =
    repository.getVideoDataByTitle(mediaId)?.toSnapshot()

  override suspend fun save(snapshot: PlaybackSnapshot) {
    repository.upsert(snapshot.toEntity())
  }

  override suspend fun clear(mediaId: String) {
    repository.deleteByTitle(mediaId)
  }

  private fun PlaybackStateEntity.toSnapshot(): PlaybackSnapshot =
    PlaybackSnapshot(
      mediaId = mediaTitle,
      positionMs = lastPosition * 1000L,
      durationMs = (lastPosition + timeRemaining) * 1000L,
      speed = playbackSpeed.toFloat(),
      videoZoom = videoZoom,
      audioTrackId = aid.takeIf { it > 0 },
      audioDelayMs = audioDelay,
      subtitleTrackId = sid.takeIf { it > 0 },
      secondarySubtitleTrackId = secondarySid.takeIf { it > 0 },
      subtitleDelayMs = subDelay,
      subtitleSpeed = subSpeed.toFloat(),
      timeRemainingMs = timeRemaining * 1000L,
      externalSubtitles = externalSubtitles.split("|").filter { it.isNotBlank() },
      watched = hasBeenWatched,
      updatedAtMs = System.currentTimeMillis(),
    )

  private fun PlaybackSnapshot.toEntity(): PlaybackStateEntity {
    val remaining = if (timeRemainingMs > 0) {
      (timeRemainingMs / 1000L).toInt()
    } else {
      ((durationMs - positionMs) / 1000L).toInt().coerceAtLeast(0)
    }
    return PlaybackStateEntity(
      mediaTitle = mediaId,
      lastPosition = (positionMs / 1000L).toInt(),
      playbackSpeed = speed.toDouble(),
      videoZoom = videoZoom,
      sid = subtitleTrackId ?: -1,
      secondarySid = secondarySubtitleTrackId ?: -1,
      subDelay = subtitleDelayMs,
      subSpeed = subtitleSpeed.toDouble(),
      aid = audioTrackId ?: -1,
      audioDelay = audioDelayMs,
      timeRemaining = remaining,
      externalSubtitles = externalSubtitles.joinToString("|"),
      hasBeenWatched = watched,
    )
  }
}
