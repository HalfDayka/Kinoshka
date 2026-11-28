package app.marlboroadvance.mpvex.ui.player

import app.mpvox.player.api.RecentlyPlayedEntry
import app.mpvox.player.api.RecentlyPlayedStore
import app.marlboroadvance.mpvex.utils.history.RecentlyPlayedOps

/** Kinoshka's history adapter. `mediaId` is the history file path. */
class KinoRecentlyPlayedStore : RecentlyPlayedStore {
  override suspend fun record(entry: RecentlyPlayedEntry) {
    RecentlyPlayedOps.addRecentlyPlayed(
      filePath = entry.filePath,
      fileName = entry.fileName?.takeIf { it.isNotBlank() }
        ?: entry.title?.takeIf { it.isNotBlank() }
        ?: entry.filePath.substringAfterLast('/'),
      videoTitle = entry.title,
      duration = entry.durationMs,
      fileSize = entry.fileSize,
      width = entry.width,
      height = entry.height,
      launchSource = entry.launchSource,
      playlistId = entry.playlistId,
    )
  }

  override suspend fun updateMetadata(
    mediaId: String,
    title: String?,
    durationMs: Long,
    fileSize: Long,
    width: Int,
    height: Int,
  ) {
    RecentlyPlayedOps.updateVideoMetadata(
      filePath = mediaId,
      videoTitle = title,
      duration = durationMs,
      fileSize = fileSize,
      width = width,
      height = height,
    )
  }
}
