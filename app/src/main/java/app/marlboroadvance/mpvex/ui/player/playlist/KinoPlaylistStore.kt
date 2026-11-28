package app.marlboroadvance.mpvex.ui.player.playlist

import android.net.Uri
import app.marlboroadvance.mpvex.database.repository.PlaylistRepository

/** Kinoshka's Room-backed adapter for the shared playlist contract. */
class KinoPlaylistStore(
  private val repository: PlaylistRepository,
) : PlaylistStore {
  override suspend fun getPlaylist(id: Int): PlaylistInfo? =
    repository.getPlaylistById(id)?.let { entity ->
      PlaylistInfo(
        id = entity.id,
        name = entity.name,
        isM3u = entity.isM3uPlaylist,
      )
    }

  override suspend fun getItemUris(id: Int): List<Uri> =
    repository.getPlaylistItemsAsUris(id)

  override suspend fun getItemCount(id: Int): Int =
    repository.getPlaylistItemCount(id)

  override suspend fun updatePlayHistory(id: Int, filePath: String) {
    repository.updatePlayHistory(id, filePath)
  }
}
