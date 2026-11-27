package hd.kinoshka.app.player

import androidx.lifecycle.viewModelScope
import app.marlboroadvance.mpvex.ui.player.PlayerViewModel
import app.mpvox.player.api.PlaybackHooks
import app.mpvox.player.api.PlaybackOption
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.displaySourceName
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Maps Kinoshka's catalog playback state onto the generic MPVox player hooks.
 *
 * The old source-specific dropdowns were replaced by [PlaybackOption]-driven
 * rows, so this adapter must preserve their semantics:
 * - qualities are the ladder keys (values are stream URLs), "Auto" first;
 * - episodes use composite numbers (season * 100_000 + episode) for multi-season
 *   titles and are filtered by the selected season;
 * - translations are filtered by the current episode;
 * - an open dropdown pauses the player's auto-hide timer.
 */
class KinoPlaybackHooks(
  private val viewModel: PlayerViewModel,
) : PlaybackHooks {

  override val qualities: StateFlow<List<PlaybackOption>> =
    combine(
      viewModel.animeQualities,
      viewModel.videoResolution,
      viewModel.autoQualityRungHint,
    ) { ladder, resolution, hint ->
      val rung = effectiveAutoRung(resolution) ?: hint
      val auto = PlaybackOption(
        id = AUTO,
        label = if (rung.isNullOrBlank()) AUTO else "$AUTO · $rung",
      )
      val concrete = ladder.keys
        .filterNot { it.equals(AUTO, ignoreCase = true) }
        .sortedWith(
          compareByDescending<String> { label ->
            label.filter(Char::isDigit).toIntOrNull() ?: Int.MIN_VALUE
          }.thenBy { it },
        )
        .distinct()
        .map { PlaybackOption(id = it, label = it) }
      listOf(auto) + concrete
    }.stateIn(
      viewModel.viewModelScope,
      SharingStarted.Eagerly,
      listOf(PlaybackOption(AUTO, AUTO)),
    )

  override val selectedQualityId: StateFlow<String?> =
    viewModel.currentAnimeQualityId
      .map { it ?: AUTO }
      .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, AUTO)

  override val translations: StateFlow<List<PlaybackOption>> =
    combine(
      viewModel.animeTranslations,
      viewModel.currentAnimeEpisodeNumber,
    ) { list, episode ->
      list.asSequence()
        .filter { translation ->
          episode == null ||
            translation.episodes.isEmpty() ||
            translation.episodes.any { it.number == episode }
        }
        .map { translation ->
          PlaybackOption(
            id = translation.translationId,
            label = translation.title,
            detail = translation.detailLabel(),
          )
        }
        .toList()
    }.stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, emptyList())

  override val selectedTranslationId: StateFlow<String?> =
    viewModel.currentAnimeTranslationId

  override val seasons: StateFlow<List<PlaybackOption>> =
    viewModel.animeSeasons
      .map { seasons ->
        // A single season is implicit; only multi-season titles need a picker.
        if (seasons.size > 1) {
          seasons.map { PlaybackOption(id = it.toString(), label = "Сезон $it") }
        } else {
          emptyList()
        }
      }.stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, emptyList())

  override val selectedSeasonId: StateFlow<String?> =
    viewModel.currentAnimeSeason
      .map { it?.toString() }
      .stateIn(viewModel.viewModelScope, SharingStarted.Eagerly, null)

  override val episodes: StateFlow<List<PlaybackOption>> =
    combine(
      viewModel.animeEpisodes,
      viewModel.currentAnimeSeason,
    ) { list, season ->
      list.asSequence()
        .filter { episode ->
          val episodeSeason = episode.effectiveSeason()
          episodeSeason == null || season == null || episodeSeason == season
        }
        .map { episode ->
          val episodeSeason = episode.effectiveSeason()
          val base = if (episodeSeason != null) {
            "S${episodeSeason}E${episode.number % 100_000}"
          } else {
            "Эп. ${episode.number}"
          }
          val title = episode.title?.takeIf {
            it.isNotBlank() && !isSyntheticEpisodeLabel(it, episode.number)
          }
          PlaybackOption(
            id = episode.number.toString(),
            label = if (title != null) "$base · $title" else base,
          )
        }
        .toList()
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

  override fun onOptionsMenuOpen(open: Boolean) {
    viewModel.setAnimeModalOpen(open)
  }

  private fun AnimeEpisode.effectiveSeason(): Int? =
    season ?: number.takeIf { it > 100_000 }?.let { it / 100_000 }

  private fun FlatTranslation.detailLabel(): String {
    val kind = when (type) {
      "voice" -> "Озвучка"
      "orig" -> "Оригинал (без перевода)"
      else -> "Субтитры"
    }
    return "${displaySourceName()} · $kind"
  }

  private fun isSyntheticEpisodeLabel(title: String?, episodeNumber: Int): Boolean {
    val text = title?.trim().orEmpty()
    if (text.isBlank() || text.equals("null", ignoreCase = true)) return true
    val compact = text.lowercase().replace(Regex("""\s+"""), " ").trim()
    val number = episodeNumber % 100_000
    return Regex("""^(серия|эпизод|episode|special|спешл)\s*$number(\s*(из|of)\s*\d+)?$""").matches(compact) ||
      Regex("""^$number\s*(серия|эпизод|episode)$""").matches(compact) ||
      Regex("""^(сезон|season)\s*\d+\s*[,:\-]?\s*(серия|episode)\s*\d+$""").matches(compact) ||
      Regex("""^s\d+e\d+$""").matches(compact)
  }

  /**
   * Maps an actual frame size to the closest standard ladder rung. The longer
   * side is used because widescreen content (1080p at 2.35:1 = 1920x818) would
   * floor to the wrong rung by height.
   */
  private fun effectiveAutoRung(resolution: Pair<Int, Int>?): String? {
    val major = resolution?.let { maxOf(it.first, it.second) } ?: return null
    return when {
      major >= 3400 -> "2160p"
      major >= 2300 -> "1440p"
      major >= 1700 -> "1080p"
      major >= 1100 -> "720p"
      major >= 760 -> "480p"
      major >= 560 -> "360p"
      else -> "240p"
    }
  }

  private companion object {
    const val AUTO = "Auto"
  }
}
