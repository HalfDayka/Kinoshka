package app.marlboroadvance.mpvex.ui.player

import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.MovieSeriesPlaybackContext
import hd.kinoshka.app.data.model.MovieStreamResult
import hd.kinoshka.app.data.source.MovieStreamResolver
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Movie-series extras, season/episode/voiceover UI wiring and stream handoff. */
class KinoSeriesController(
  private val activity: PlayerActivity,
) {
  private companion object {
    const val TAG = "KinoSeries"
  }
  fun setExtras(extras: Bundle?) {
    extras ?: return
    // Preferred: in-process store (the full context is too large for an intent transaction);
    // fallback: the legacy JSON extra for small contexts.
    val context: MovieSeriesPlaybackContext = extras.getInt("movie_series_kp_id", 0)
      .takeIf { it > 0 }
      ?.let { hd.kinoshka.app.data.model.MovieSeriesContextStore.get(it) }
      ?: run {
        val contextJson = extras.getString("movie_series_context") ?: return
        runCatching { Json.decodeFromString<MovieSeriesPlaybackContext>(contextJson) }
          .onFailure { Log.e(TAG, "Failed to decode movie series context", it) }
          .getOrNull() ?: return
      }
    activity.movieSeriesContext = context
    setupControls(
      context,
      extras.getString("anime_current_quality") ?: "Auto",
      extras.getString("anime_current_translation_id")
    )
  }

  fun setupControls(
    context: MovieSeriesPlaybackContext,
    currentQuality: String,
    preferredTranslationId: String? = null,
  ) {
    activity.movieSeriesContext = context

    val uiEpisodes = context.episodes.map { episode ->
      AnimeEpisode(
        number = episode.playerEpisodeKey,
        // Row layout: title line is "Сезон N, серия N" (built in the dropdown), the t1 name
        // rides in `title` and renders as the subtitle line.
        title = episode.title?.takeIf { it.isNotBlank() },
        link = episode.playerUrl,
        season = episode.seasonNumber,
      )
    }
    // Only dubs that actually carry the CURRENT episode: the catalog lists every dub of the
    // whole series, but each dub covers its own episode subset — offering the rest produced
    // "unavailable voiceover" picks.
    val translations = activity.seriesTranslationsFor(context, context.currentEpisode)
    // Preferred-start (ddbb only): highlight + usage record follow the remembered favorite
    // dub; kodik contexts can't attribute the resolved stream to a dub, so they keep first.
    val rememberedId = if (context.isDirectSource) activity.rememberedDubId(translations) else null
    // The dub the user picked in the movie picker must win over the remembered favorite.
    val requestedId = preferredTranslationId?.takeIf { id ->
      translations.any { it.translationId == id }
    }
    val currentTranslationId = requestedId ?: rememberedId ?: translations.firstOrNull()?.translationId
    // Launch-time renewal: record the dub that actually starts playback (picker choice or the
    // remembered favorite), so the Continue card and the dub list can rank it next time.
    val launchId = requestedId ?: rememberedId
    launchId?.let { trId ->
      context.candidates.firstOrNull { it.translationId == trId }?.let { dub ->
        activity.recordPlaybackUsage(
          translations.firstOrNull { it.translationId == trId }?.source
            ?: if (context.isDirectSource) AnimeSourceType.DDBB else AnimeSourceType.KODIK,
          dub.translationTitle ?: trId,
          activity.dubMemoryMediaKey(context.kinopoiskId)
        )
      }
    }

    activity.featureViewModel.setAnimeData(
      uiEpisodes,
      translations,
      context.currentEpisode.playerEpisodeKey,
      currentTranslationId,
      activity.currentAnimeStream?.qualities.orEmpty(),
      currentQuality,
    )

    // Season dropdown: distinct seasons from the episode metadata; picking a season only
    // re-filters the episode list (no playback change) until an episode is chosen.
    val seasons = context.episodes.map { it.seasonNumber }.distinct().sorted()
    activity.featureViewModel.setAnimeSeasons(seasons, context.currentEpisode.seasonNumber)
    // Галочки «просмотрено» в списке серий повторяют отметку из библиотечного «Прогресса просмотра».
    activity.libraryProfileKey()?.let { key ->
      val profile = UserStateStore(activity).getProfile(key)
      activity.featureViewModel.setWatchedSeriesProgress(profile?.watchedSeasons ?: 0, profile?.watchedEpisodes ?: 0)
    }
    activity.featureViewModel.onAnimeSeasonSelected = seasonSelected@{ season ->
      if (season == activity.featureViewModel.currentAnimeSeason.value) return@seasonSelected
      activity.featureViewModel.setAnimeSeasons(seasons, season)
    }
    activity.startAutoQualityWatchdog()

    activity.featureViewModel.onAnimeEpisodeSelected = episodeSelected@{ episodeKey ->
      val activeContext = activity.movieSeriesContext ?: return@episodeSelected
      if (episodeKey == activeContext.currentEpisode.playerEpisodeKey) return@episodeSelected
      // Same race as the anime path: a manual episode jump must cancel the pending auto-next.
      activity.cancelNextEpisodeCountdown()
      val selected = activeContext.episodes.firstOrNull { it.playerEpisodeKey == episodeKey } ?: return@episodeSelected
      // Commit the outgoing episode's watched state while its identifier still points at it.
      activity.flushOutgoingEpisodeProgress()
      activity.beginStreamLoadIndicator()
      activity.pendingSeekPosition = null
      activity.suppressAutoResumeOnce = true
      val launchGen = activity.nativeLaunchGeneration
      activity.lifecycleScope.launch(Dispatchers.IO) {
        if (activeContext.isDirectSource) {
          // ddbb/turbo catalog: every candidate carries ready CDN urls — no HLS extraction.
          val requestedTrId = activity.featureViewModel.currentAnimeTranslationId.value
          val picked = activity.pickDirectSeriesStream(activeContext, selected, requestedTrId, allowFallback = true)
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) return@withContext
            if (picked != null) {
              val (stream, trId) = picked
              val updatedContext = activeContext.copy(
                currentEpisode = selected.copy(playerUrl = stream.url),
                audioTrackIndex = stream.audioTrackIndex ?: activeContext.audioTrackIndex
              )
              activity.movieSeriesContext = updatedContext
              activity.currentAnimeStream = stream
              activity.featureViewModel.setAnimeSeasons(
                updatedContext.episodes.map { it.seasonNumber }.distinct().sorted(),
                selected.seasonNumber,
              )
              UserStateStore(activity).updateSeriesProgress(
                updatedContext.kinopoiskId,
                selected.seasonNumber,
                selected.episodeNumber,
              )
              // Overlay clears on MPV_EVENT_FILE_LOADED, once the new file really buffers.
              activity.applyMovieSeriesStream(
                stream, updatedContext,
                UserStateStore(activity).getPreferredQuality(), trId,
                // Следующая серия — новый файл: позицию прошлой серии не переносим.
                // preservePosition нужен только смене озвучки/качества той же серии.
                preservePosition = false
              )
              if (trId != requestedTrId) {
                // The current dub doesn't cover this episode and another one was substituted —
                // say so, otherwise the user hears a "wrong" voiceover with no explanation.
                val fromName = activeContext.candidates
                  .firstOrNull { it.translationId == requestedTrId }?.translationTitle ?: requestedTrId
                val toName = activeContext.candidates
                  .firstOrNull { it.translationId == trId }?.translationTitle ?: trId
                Toast.makeText(
                  activity,
                  "Озвучки «$fromName» нет для этой серии — включена «$toName»",
                  Toast.LENGTH_LONG
                ).show()
              }
            } else {
              activity.finishStreamLoadIndicator()
              Toast.makeText(activity, "Не удалось открыть выбранную серию", Toast.LENGTH_SHORT).show()
            }
          }
        } else {
          val result = MovieStreamResolver.resolveEpisode(
            activeContext.request, selected, activeContext.candidates,
            translationId = activity.featureViewModel.currentAnimeTranslationId.value,
          )
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) return@withContext
            if (result is MovieStreamResult.Success) {
              val updatedContext = activeContext.copy(currentEpisode = selected)
              activity.movieSeriesContext = updatedContext
              activity.currentAnimeStream = result.stream
              activity.featureViewModel.setAnimeSeasons(
                updatedContext.episodes.map { it.seasonNumber }.distinct().sorted(),
                selected.seasonNumber,
              )
              UserStateStore(activity).updateSeriesProgress(
                updatedContext.kinopoiskId,
                selected.seasonNumber,
                selected.episodeNumber,
              )
              activity.applyMovieSeriesStream(result.stream, updatedContext, UserStateStore(activity).getPreferredQuality())
            } else {
              activity.finishStreamLoadIndicator()
              Toast.makeText(activity, "Не удалось открыть выбранную серию", Toast.LENGTH_SHORT).show()
            }
          }
        }
      }
    }

    activity.featureViewModel.onAnimeTranslationSelected = translationSelected@{ trId ->
      val activeContext = activity.movieSeriesContext ?: return@translationSelected
      if (trId == activity.featureViewModel.currentAnimeTranslationId.value) return@translationSelected
      activeContext.candidates.firstOrNull { it.translationId == trId }?.let { dub ->
        activity.recordPlaybackUsage(
          activity.seriesTranslationsFor(activeContext, activeContext.currentEpisode)
            .firstOrNull { it.translationId == trId }?.source
            ?: if (activeContext.isDirectSource) AnimeSourceType.DDBB else AnimeSourceType.KODIK,
          dub.translationTitle ?: trId,
          activity.dubMemoryMediaKey(activeContext.kinopoiskId)
        )
      }
      // Commit progress of the outgoing stream, then re-resolve the SAME episode under the new dub.
      activity.flushOutgoingEpisodeProgress()
      activity.beginStreamLoadIndicator()
      val launchGen = activity.nativeLaunchGeneration
      activity.lifecycleScope.launch(Dispatchers.IO) {
        if (activeContext.isDirectSource) {
          // Strict: the user tapped a SPECIFIC dub — silently playing another one's audio is
          // exactly the "several dubs sound the same" bug. Absent episode → toast, keep playing.
          val picked = activity.pickDirectSeriesStream(activeContext, activeContext.currentEpisode, trId, allowFallback = false)
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) return@withContext
            if (picked != null) {
              val (stream, _) = picked
              val updatedContext = activeContext.copy(audioTrackIndex = stream.audioTrackIndex)
              activity.movieSeriesContext = updatedContext
              activity.currentAnimeStream = stream
              activity.applyMovieSeriesStream(
                stream, updatedContext,
                UserStateStore(activity).getPreferredQuality(), trId,
                preservePosition = true
              )
            } else {
              activity.finishStreamLoadIndicator()
              Toast.makeText(activity, "Озвучка недоступна для этой серии", Toast.LENGTH_SHORT).show()
            }
          }
        } else {
          val result = MovieStreamResolver.resolveEpisode(
            activeContext.request, activeContext.currentEpisode, activeContext.candidates,
            translationId = trId,
          )
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) return@withContext
            if (result is MovieStreamResult.Success) {
              activity.movieSeriesContext = activeContext
              activity.currentAnimeStream = result.stream
              activity.applyMovieSeriesStream(
                result.stream,
                activeContext,
                UserStateStore(activity).getPreferredQuality(),
                trId,
                // Смена озвучки той же серии: остаёмся на текущей минуте.
                preservePosition = true
              )
            } else {
              activity.finishStreamLoadIndicator()
              Toast.makeText(activity, "Озвучка недоступна для этой серии", Toast.LENGTH_SHORT).show()
            }
          }
        }
      }
    }

    activity.featureViewModel.onAnimeQualitySelected = qualitySelected@{ quality ->
      val activeContext = activity.movieSeriesContext ?: return@qualitySelected
      val stream = activity.currentAnimeStream ?: return@qualitySelected
      if (quality == activity.featureViewModel.currentAnimeQualityId.value) return@qualitySelected
      UserStateStore(activity).setPreferredQuality(quality)
      // Выбран уже играющий рунг (в т.ч. Auto·1080 → 1080): закрепляем выбор без перезагрузки.
      if (quality != "Auto" && activity.isQualityRungPlaying(stream, quality)) {
        activity.featureViewModel.setAnimeData(
          activity.featureViewModel.animeEpisodes.value,
          activity.featureViewModel.animeTranslations.value,
          activity.featureViewModel.currentAnimeEpisodeNumber.value,
          activity.featureViewModel.currentAnimeTranslationId.value,
          stream.qualities,
          quality,
        )
        return@qualitySelected
      }
      // Бесшовная смена (video-add + swap) — до общей перезагрузки.
      val effectiveQuality = quality.takeIf { it != "Auto" && stream.qualities.containsKey(it) } ?: "Auto"
      if (activity.switchQualitySeamlessly(stream, effectiveQuality)) {
        activity.featureViewModel.setAnimeData(
          activity.featureViewModel.animeEpisodes.value,
          activity.featureViewModel.animeTranslations.value,
          activity.featureViewModel.currentAnimeEpisodeNumber.value,
          activity.featureViewModel.currentAnimeTranslationId.value,
          stream.qualities,
          effectiveQuality,
        )
        activity.updateAutoRungHint(stream.qualities, activity.currentPlayingUrl)
        activity.startAutoQualityWatchdog()
        return@qualitySelected
      }
      activity.pendingSeekPosition = MPVLib.getPropertyDouble("time-pos") ?: 0.0
      // Tracked so a dead variant url auto-retries; the retry re-runs activity.applyMovieSeriesStream
      // directly — it has no duplicate guard, unlike this callback (the first attempt already
      // updated currentAnimeQualityId, and a guarded re-issue used to no-op into a black screen).
      activity.beginTrackedStreamLoad(retry = { activity.applyMovieSeriesStream(stream, activeContext, quality) })
      activity.applyMovieSeriesStream(stream, activeContext, quality)
    }
  }

  }

