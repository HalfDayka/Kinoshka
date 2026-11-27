package hd.kinoshka.app.player

import androidx.lifecycle.viewModelScope
import app.marlboroadvance.mpvex.ui.player.PlayerViewModel
import app.mpvox.player.api.PlaybackHooks
import app.mpvox.player.api.PlaybackOption
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Maps Kinoshka's catalog playback state onto the generic MPVox player hooks.
 * Source-specific dropdowns in PlayerControls are replaced by
 * PlaybackOptionsRow, which reads these flows.
 */
class KinoPlaybackHooks(
  private val viewModel: PlayerViewModel,
) : PlaybackHooks {

  override val qualities: StateFlow<List<PlaybackOption>> =
    viewModel.animeQualities
      .map { ladder -> ladder.map { (id, label) -> PlaybackOption(id, label) } }
      .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, emptyList())

  override val selectedQualityId: StateFlow<String?> = viewModel.currentAnimeQualityId

  override val translations: StateFlow<List<PlaybackOption>> =
    viewModel.animeTranslations
      .map { list -> list.map { PlaybackOption(it.translationId, it.title) } }
      .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, emptyList())

  override val selectedTranslationId: StateFlow<String?> = viewModel.currentAnimeTranslationId

  override val seasons: StateFlow<List<PlaybackOption>> =
    viewModel.animeSeasons
      .map { list -> list.map { PlaybackOption(it.toString(), "Сезон $it") } }
      .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, emptyList())

  override val selectedSeasonId: StateFlow<String?> =
    viewModel.currentAnimeSeason
      .map { it?.toString() }
      .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, null)

  override val episodes: StateFlow<List<PlaybackOption>> =
    combine(viewModel.animeEpisodes, viewModel.currentAnimeSeason) { episodes, season ->
      val filtered =
        if (season != null) {
          episodes.filter { it.season == null || it.season == season }
        } else {
          episodes
        }
      filtered.map { episode ->
        val title = episode.title?.takeIf { it.isNotBlank() && it != episode.number.toString() }
        PlaybackOption(
          id = episode.number.toString(),
          label = title?.let { "${episode.number} · $it" } ?: episode.number.toString(),
        )
      }
    }.stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, emptyList())

  override val selectedEpisodeId: StateFlow<String?> =
    viewModel.currentAnimeEpisodeNumber
      .map { it?.toString() }
      .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, null)

  override fun onQualitySelected(id: String) {
    viewModel.onAnimeQualitySelected?.invoke(id)
  }

  override fun onTranslationSelected(id: String) {
    viewModel.onAnimeTranslationSelected?.invoke(id)
  }

  override fun onSeasonSelected(id: String) {
    id.toIntOrNull()?.let { viewModel.onAnimeSeasonSelected?.invoke(it) }
  }

  override fun onEpisodeSelected(id: String) {
    id.toIntOrNull()?.let { viewModel.onAnimeEpisodeSelected?.invoke(it) }
  }
}
