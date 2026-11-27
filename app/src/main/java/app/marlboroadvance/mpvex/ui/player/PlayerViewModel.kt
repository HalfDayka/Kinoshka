package app.marlboroadvance.mpvex.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.FlatTranslation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class PlayerViewModel(
  host: PlayerHost,
) : BasePlayerViewModel(host) {
  // Anime-specific state
  private val _animeEpisodes = MutableStateFlow<List<AnimeEpisode>>(emptyList())
  val animeEpisodes: StateFlow<List<AnimeEpisode>> = _animeEpisodes.asStateFlow()

  private val _animeTranslations = MutableStateFlow<List<FlatTranslation>>(emptyList())
  val animeTranslations: StateFlow<List<FlatTranslation>> = _animeTranslations.asStateFlow()

  private val _currentAnimeEpisodeNumber = MutableStateFlow<Int?>(null)
  val currentAnimeEpisodeNumber: StateFlow<Int?> = _currentAnimeEpisodeNumber.asStateFlow()

  private val _currentAnimeTranslationId = MutableStateFlow<String?>(null)
  val currentAnimeTranslationId: StateFlow<String?> = _currentAnimeTranslationId.asStateFlow()

  private val _animeQualities = MutableStateFlow<Map<String, String>>(emptyMap())
  val animeQualities: StateFlow<Map<String, String>> = _animeQualities.asStateFlow()

  private val _currentAnimeQualityId = MutableStateFlow<String?>(null)
  val currentAnimeQualityId: StateFlow<String?> = _currentAnimeQualityId.asStateFlow()

  // Actual decoded frame size from mpv (video-params/w / h): lets the quality selector show
  // which concrete rung "Auto" is currently serving.
  private val _videoResolution = MutableStateFlow<Pair<Int, Int>?>(null)
  val videoResolution: StateFlow<Pair<Int, Int>?> = _videoResolution.asStateFlow()

  fun setVideoResolution(width: Int?, height: Int?) {
    _videoResolution.value =
      if (width != null && height != null && width > 0 && height > 0) width to height
      else null
  }

  // Ladder label of the url "Auto" is currently serving ("1080p"), resolved by the activity from
  // the active stream's ladder. Shown until video-params arrive, so the pill reads "Auto · 1080p"
  // right at launch instead of a bare "Auto" that hides what was picked.
  private val _autoQualityRungHint = MutableStateFlow<String?>(null)
  val autoQualityRungHint: StateFlow<String?> = _autoQualityRungHint.asStateFlow()

  fun setAutoQualityRungHint(rung: String?) {
    _autoQualityRungHint.value = rung
  }

  // Countdown before next episode: used by the "next episode" overlay and its countdown.
  private val _nextEpisodeOverlay = MutableStateFlow<Int?>(null)
  val nextEpisodeOverlay: StateFlow<Int?> = _nextEpisodeOverlay.asStateFlow()

  private val _nextEpisodeCountdown = MutableStateFlow(0)
  val nextEpisodeCountdown: StateFlow<Int> = _nextEpisodeCountdown.asStateFlow()

  fun showNextEpisodeOverlay(nextEpisode: Int, countdownSeconds: Int) {
    _nextEpisodeOverlay.value = nextEpisode
    _nextEpisodeCountdown.value = countdownSeconds
  }

  fun setNextEpisodeCountdown(seconds: Int) {
    _nextEpisodeCountdown.value = seconds
  }

  fun hideNextEpisodeOverlay() {
    _nextEpisodeOverlay.value = null
  }

  // Multi-season series (movie-series mode): distinct season numbers for the season dropdown and
  // the currently selected one. The episode dropdown shows only the active season's episodes.
  private val _animeSeasons = MutableStateFlow<List<Int>>(emptyList())
  val animeSeasons: StateFlow<List<Int>> = _animeSeasons.asStateFlow()

  private val _currentAnimeSeason = MutableStateFlow<Int?>(null)
  val currentAnimeSeason: StateFlow<Int?> = _currentAnimeSeason.asStateFlow()

  fun setAnimeSeasons(seasons: List<Int>, current: Int?) {
    _animeSeasons.value = seasons
    _currentAnimeSeason.value = current
  }

  private val _watchedEpisodesCount = MutableStateFlow(0)
  val watchedEpisodesCount: StateFlow<Int> = _watchedEpisodesCount.asStateFlow()

  private val _watchedSeasons = MutableStateFlow(0)
  val watchedSeasons: StateFlow<Int> = _watchedSeasons.asStateFlow()

  private val _watchedPerSeason = MutableStateFlow(false)
  val watchedPerSeason: StateFlow<Boolean> = _watchedPerSeason.asStateFlow()

  fun setWatchedEpisodesCount(count: Int) {
    _watchedEpisodesCount.value = count
    _watchedPerSeason.value = false
  }

  fun setWatchedSeriesProgress(seasons: Int, episodes: Int) {
    _watchedSeasons.value = seasons
    _watchedEpisodesCount.value = episodes
    _watchedPerSeason.value = true
  }

  // PENDING_MOVIE: background stream resolve failed - retryable card over the player surface.
  private val _pendingResolveError = MutableStateFlow<String?>(null)
  val pendingResolveError: StateFlow<String?> = _pendingResolveError.asStateFlow()

  /** Wired by PlayerActivity; re-runs the background resolve. */
  var onPendingRetry: (() -> Unit)? = null

  /** Wired by PlayerActivity; re-issues the last tracked stream load after a failed mpv open. */
  var onStreamLoadRetry: (() -> Unit)? = null

  fun setPendingResolveError(message: String?) {
    _pendingResolveError.value = message
  }

  fun retryPendingResolve() {
    _pendingResolveError.value = null
    (onPendingRetry ?: onStreamLoadRetry)?.invoke()
  }

  var onAnimeEpisodeSelected: ((Int) -> Unit)? = null
  var onAnimeTranslationSelected: ((String) -> Unit)? = null
  var onAnimeQualitySelected: ((String) -> Unit)? = null
  var onAnimeSeasonSelected: ((Int) -> Unit)? = null

  fun setAnimeData(
    episodes: List<AnimeEpisode>,
    translations: List<FlatTranslation>,
    currentEpisode: Int?,
    currentTranslationId: String?,
    qualities: Map<String, String> = emptyMap(),
    currentQuality: String? = null,
  ) {
    _animeEpisodes.value = episodes
    _animeTranslations.value = translations
    _currentAnimeEpisodeNumber.value = currentEpisode
    _currentAnimeTranslationId.value = currentTranslationId
    _animeQualities.value = qualities
    _currentAnimeQualityId.value = currentQuality
  }

  override fun hasNext(): Boolean =
    if (_animeEpisodes.value.size > 1) episodeAtOffsetOrNull(1) != null
    else (host as? PlayerPlaylistHost)?.hasNext() ?: false

  override fun hasPrevious(): Boolean =
    if (_animeEpisodes.value.size > 1) episodeAtOffsetOrNull(-1) != null
    else (host as? PlayerPlaylistHost)?.hasPrevious() ?: false

  override fun playNext() {
    if (_animeEpisodes.value.size > 1) playNextEpisode()
    else (host as? PlayerPlaylistHost)?.playNext()
  }

  override fun playPrevious() {
    if (_animeEpisodes.value.size > 1) playPreviousEpisode()
    else (host as? PlayerPlaylistHost)?.playPrevious()
  }

  private fun episodeAtOffsetOrNull(offset: Int): Int? {
    val current = _currentAnimeEpisodeNumber.value ?: return null
    val episodes = _animeEpisodes.value
    val idx = episodes.indexOfFirst { it.number == current }
    if (idx < 0) return null
    return episodes.getOrNull(idx + offset)?.number
  }

  fun playNextEpisode() {
    episodeAtOffsetOrNull(1)?.let { onAnimeEpisodeSelected?.invoke(it) }
  }

  fun playPreviousEpisode() {
    episodeAtOffsetOrNull(-1)?.let { onAnimeEpisodeSelected?.invoke(it) }
  }
}

class PlayerViewModelProviderFactory(
  private val host: PlayerHost,
) : ViewModelProvider.Factory {
  override fun <T : ViewModel> create(
    modelClass: Class<T>,
    extras: CreationExtras,
  ): T {
    if (modelClass.isAssignableFrom(PlayerViewModel::class.java)) {
      @Suppress("UNCHECKED_CAST")
      return PlayerViewModel(host) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class")
  }
}
