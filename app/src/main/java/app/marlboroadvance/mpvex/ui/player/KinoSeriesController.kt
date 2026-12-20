package app.marlboroadvance.mpvex.ui.player

import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptSession
import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.MoviePlaybackFailure
import hd.kinoshka.app.data.model.MovieSeriesPlaybackContext
import hd.kinoshka.app.data.model.MovieStreamResult
import hd.kinoshka.app.data.source.MovieStreamResolver
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.MovieEpisodeRef
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import hd.kinoshka.app.data.playback.MovieNativeLauncher
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.WebmasterStreamSources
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
    val translations = seriesTranslationsFor(context, context.currentEpisode)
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
          val availableForSelected = seriesTranslationsFor(activeContext, selected)
          val attemptSourceId = availableForSelected
            .firstOrNull { it.translationId == requestedTrId }?.source?.name
            ?: availableForSelected.firstOrNull()?.source?.name
            ?: AnimeSourceType.DDBB.name
          val attempt = PlaybackAttemptRuntime.start(attemptSourceId, engine = "MPV")
          val resolveStartedAtMs = System.currentTimeMillis()
          val picked = try {
            pickDirectSeriesStream(activeContext, selected, requestedTrId, allowFallback = true)
          } catch (e: CancellationException) {
            cancelAttempt(attempt)
            throw e
          } catch (e: Exception) {
            failResolveAttempt(attempt, resolveStartedAtMs, e)
            throw e
          }
          val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) {
              cancelAttempt(attempt)
              return@withContext
            }
            if (picked != null) {
              val (stream, trId) = picked
              attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
              if (trId != requestedTrId) {
                runCatching { attempt.markFallback(attempt.sourceId) }
              }
              PlaybackAttemptRuntime.setActive(attempt)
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
              applyMovieSeriesStream(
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
              attempt.stage(
                SourceStageResult.failed(
                  SourceStage.STREAM_RESOLVE,
                  elapsedMs,
                  SourceFailure(attempt.sourceId, SourceStage.STREAM_RESOLVE, SourceErrorCode.STREAM_UNAVAILABLE)
                )
              )
              attempt.finish(PlaybackAttemptOutcome.FAILED)
              activity.finishStreamLoadIndicator()
              Toast.makeText(activity, "Не удалось открыть выбранную серию", Toast.LENGTH_SHORT).show()
            }
          }
        } else {
          val attempt = PlaybackAttemptRuntime.start(AnimeSourceType.KODIK.name, engine = "MPV")
          val resolveStartedAtMs = System.currentTimeMillis()
          val result = try {
            MovieStreamResolver.resolveEpisode(
              activeContext.request, selected, activeContext.candidates,
              translationId = activity.featureViewModel.currentAnimeTranslationId.value,
            )
          } catch (e: CancellationException) {
            cancelAttempt(attempt)
            throw e
          } catch (e: Exception) {
            failResolveAttempt(attempt, resolveStartedAtMs, e)
            throw e
          }
          val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) {
              cancelAttempt(attempt)
              return@withContext
            }
            if (result is MovieStreamResult.Success) {
              attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
              PlaybackAttemptRuntime.setActive(attempt)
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
              applyMovieSeriesStream(result.stream, updatedContext, UserStateStore(activity).getPreferredQuality())
            } else {
              val code = sourceErrorCodeFor((result as? MovieStreamResult.Unavailable)?.reason)
              attempt.stage(
                SourceStageResult.failed(
                  SourceStage.STREAM_RESOLVE,
                  elapsedMs,
                  SourceFailure(attempt.sourceId, SourceStage.STREAM_RESOLVE, code)
                )
              )
              attempt.finish(PlaybackAttemptOutcome.FAILED)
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
          seriesTranslationsFor(activeContext, activeContext.currentEpisode)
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
          val availableForEpisode = seriesTranslationsFor(activeContext, activeContext.currentEpisode)
          val attemptSourceId = availableForEpisode
            .firstOrNull { it.translationId == trId }?.source?.name
            ?: availableForEpisode.firstOrNull()?.source?.name
            ?: AnimeSourceType.DDBB.name
          val attempt = PlaybackAttemptRuntime.start(attemptSourceId, engine = "MPV")
          val resolveStartedAtMs = System.currentTimeMillis()
          val picked = try {
            pickDirectSeriesStream(activeContext, activeContext.currentEpisode, trId, allowFallback = false)
          } catch (e: CancellationException) {
            cancelAttempt(attempt)
            throw e
          } catch (e: Exception) {
            failResolveAttempt(attempt, resolveStartedAtMs, e)
            throw e
          }
          val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) {
              cancelAttempt(attempt)
              return@withContext
            }
            if (picked != null) {
              val (stream, _) = picked
              attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
              PlaybackAttemptRuntime.setActive(attempt)
              val updatedContext = activeContext.copy(audioTrackIndex = stream.audioTrackIndex)
              activity.movieSeriesContext = updatedContext
              activity.currentAnimeStream = stream
              applyMovieSeriesStream(
                stream, updatedContext,
                UserStateStore(activity).getPreferredQuality(), trId,
                preservePosition = true
              )
            } else {
              attempt.stage(
                SourceStageResult.failed(
                  SourceStage.STREAM_RESOLVE,
                  elapsedMs,
                  SourceFailure(attempt.sourceId, SourceStage.STREAM_RESOLVE, SourceErrorCode.STREAM_UNAVAILABLE)
                )
              )
              attempt.finish(PlaybackAttemptOutcome.FAILED)
              activity.finishStreamLoadIndicator()
              Toast.makeText(activity, "Озвучка недоступна для этой серии", Toast.LENGTH_SHORT).show()
            }
          }
        } else {
          val attempt = PlaybackAttemptRuntime.start(AnimeSourceType.KODIK.name, engine = "MPV")
          val resolveStartedAtMs = System.currentTimeMillis()
          val result = try {
            MovieStreamResolver.resolveEpisode(
              activeContext.request, activeContext.currentEpisode, activeContext.candidates,
              translationId = trId,
            )
          } catch (e: CancellationException) {
            cancelAttempt(attempt)
            throw e
          } catch (e: Exception) {
            failResolveAttempt(attempt, resolveStartedAtMs, e)
            throw e
          }
          val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
          withContext(Dispatchers.Main) {
            if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) {
              cancelAttempt(attempt)
              return@withContext
            }
            if (result is MovieStreamResult.Success) {
              attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
              PlaybackAttemptRuntime.setActive(attempt)
              activity.movieSeriesContext = activeContext
              activity.currentAnimeStream = result.stream
              applyMovieSeriesStream(
                result.stream,
                activeContext,
                UserStateStore(activity).getPreferredQuality(),
                trId,
                // Смена озвучки той же серии: остаёмся на текущей минуте.
                preservePosition = true
              )
            } else {
              val code = sourceErrorCodeFor((result as? MovieStreamResult.Unavailable)?.reason)
              attempt.stage(
                SourceStageResult.failed(
                  SourceStage.STREAM_RESOLVE,
                  elapsedMs,
                  SourceFailure(attempt.sourceId, SourceStage.STREAM_RESOLVE, code)
                )
              )
              attempt.finish(PlaybackAttemptOutcome.FAILED)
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
      // Tracked so a dead variant url auto-retries; the retry re-runs applyMovieSeriesStream
      // directly — it has no duplicate guard, unlike this callback (the first attempt already
      // updated currentAnimeQualityId, and a guarded re-issue used to no-op into a black screen).
      activity.beginTrackedStreamLoad(retry = { applyMovieSeriesStream(stream, activeContext, quality) })
      applyMovieSeriesStream(stream, activeContext, quality)
    }
  }

    fun refreshSeriesVoiceoverRows() {
    val current = activity.movieSeriesContext ?: return
    if (!current.isDirectSource) return
    val fresh = hd.kinoshka.app.data.model.MovieSeriesContextStore.get(current.kinopoiskId) ?: return
    if (fresh.candidates.size <= current.candidates.size) return
    activity.movieSeriesContext = fresh
    activity.featureViewModel.setAnimeData(
      fresh.episodes.map { episode ->
        AnimeEpisode(
          number = episode.playerEpisodeKey,
          title = episode.title?.takeIf(String::isNotBlank),
          link = episode.playerUrl,
          season = episode.seasonNumber
        )
      },
      seriesTranslationsFor(fresh, fresh.currentEpisode),
      activity.featureViewModel.currentAnimeEpisodeNumber.value,
      activity.featureViewModel.currentAnimeTranslationId.value,
      activity.featureViewModel.animeQualities.value,
      activity.featureViewModel.currentAnimeQualityId.value
    )
    Log.i(TAG, "Late series merge: +${fresh.candidates.size - current.candidates.size} dubs joined the dropdown")
  }

  suspend fun pickDirectSeriesStream(
    context: MovieSeriesPlaybackContext,
    episode: MovieEpisodeRef,
    translationId: String?,
    allowFallback: Boolean,
  ): Pair<AnimeMediaStream, String>? {
    val dubs = context.candidates.filter { !it.translationId.isNullOrBlank() }
    if (dubs.isEmpty()) return null
    val ordered = if (allowFallback) {
      dubs.filter { it.translationId == translationId } + dubs.filter { it.translationId != translationId }
    } else {
      dubs.filter { it.translationId == translationId }
    }
    for (dub in ordered) {
      val ref = dub.episodes.firstOrNull {
        it.seasonNumber == episode.seasonNumber && it.episodeNumber == episode.episodeNumber
      } ?: continue
      val url = ref.playerUrl
      if (url.isBlank()) continue
      if (hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(url)) {
        val stream = hd.kinoshka.app.data.source.VideoHubApi.resolveLazy(url)
        if (stream != null) return stream to dub.translationId!!
        continue
      }
      if (hd.kinoshka.app.data.source.AllohaApi.isAllohaIframe(url)) {
        // A null first harvest usually means a cold WebView, not a dead episode: retry once
        // with a fresh one before this dub is skipped.
        val harvested = activity.resolveAllohaPlaybackStream(url)
        if (harvested != null) return harvested to dub.translationId!!
        continue
      }
      val catalogue = LinkedHashMap(DdbbStreamResolver.directQualities(context.kinopoiskId, url).orEmpty())
      // Per-url headers: a merged direct catalog carries dubs from several providers whose
      // urls need different headers (turbo requires its embed's Referer, VideoCDN none).
      val headers = DdbbStreamResolver.directHeaders(context.kinopoiskId, url).ifEmpty { context.directHeaders }
      // Collaps rows are per-audio-rendition dubs ("collaps:0", "collaps:1", …); carry the
      // index so mpv selects the matching audio track, not always the first one.
      val audioIndex = dub.translationId
        ?.takeIf { it.startsWith("collaps:") }
        ?.substringAfterLast(':')
        ?.toIntOrNull()
      // Same fast-start ladder as the picker: one video variant + one audio rendition per
      // quality. Without it every episode switch fell back to the slow full master.
      val qualities = if (audioIndex != null) {
        WebmasterStreamSources.collapsQualityLadder(url, audioIndex, headers) ?: catalogue
      } else {
        catalogue
      }
      val bestKey = QUALITY_PREFERENCE_DESC.firstOrNull { qualities.containsKey(it) }
      val stream = AnimeMediaStream(
        // Original provider URL stays the fallback/cast target; Auto resolves the concrete
        // rung (Collaps EDL) from the ladder.
        url = url,
        qualities = qualities,
        headers = headers,
        quality = bestKey ?: "Auto",
        audioTrackIndex = audioIndex
      )
      return stream to dub.translationId!!
    }
    return null
  }

  fun seriesTranslationsFor(
    context: MovieSeriesPlaybackContext,
    episode: MovieEpisodeRef,
  ): List<FlatTranslation> =
    context.candidates
      .filter { candidate ->
        !candidate.translationId.isNullOrBlank() && candidate.episodes.any {
          it.seasonNumber == episode.seasonNumber && it.episodeNumber == episode.episodeNumber
        }
      }
      .map { dub ->
        // DIRECT series catalogs carry the concrete provider per dub (Turbo/HDRezka/…,
        // from the source-namespaced dubId) — a blanket DDBB put every dub under one
        // chip, while hardcoding KODIK did the same for Kodik ("у сериалов вся озвучка Kodik").
        // splitDubTrack also strips "(субтитры)"/Original markers into proper types.
        val rawTitle = dub.translationTitle ?: dub.translationId.orEmpty()
        val (dubTitle, kind) = MovieNativeLauncher.splitDubTrack(rawTitle)
        // Бейдж качества в «Вариантах озвучки»: у direct-источника лучший рунг серии
        // лежит в кэшированной лестнице turbo-каталога; у Kodik данных о качестве нет.
        val best = if (context.isDirectSource) {
          dub.episodes.firstOrNull {
            it.seasonNumber == episode.seasonNumber && it.episodeNumber == episode.episodeNumber
          }?.playerUrl?.takeIf { it.isNotBlank() }?.let { url ->
            val ladder = hd.kinoshka.app.data.source.VideoHubApi.cachedLadderFor(url)
              ?: DdbbStreamResolver.directQualities(context.kinopoiskId, url)
            ladder?.let { QUALITY_PREFERENCE_DESC.firstOrNull { rung -> it.containsKey(rung) } }
          }
        } else null
        FlatTranslation(
          source = if (context.isDirectSource)
            hd.kinoshka.app.data.source.PlaybackSources.animeSourceTypeForDubId(dub.translationId.orEmpty())
          else AnimeSourceType.KODIK,
          translationId = dub.translationId ?: rawTitle,
          title = if (rawTitle.isBlank()) "Озвучка" else dubTitle,
          type = kind,
          episodes = if (best == null) emptyList()
          else listOf(AnimeEpisode(number = episode.playerEpisodeKey, maxQuality = best))
        )
      }

  fun applyMovieSeriesStream(
    stream: AnimeMediaStream,
    context: MovieSeriesPlaybackContext,
    requestedQuality: String,
    translationId: String? = null,
    preservePosition: Boolean = false,
  ) {
    if (preservePosition) {
      MPVLib.getPropertyDouble("time-pos")?.takeIf { it > 0 }?.let { activity.pendingSeekPosition = it }
    }
    val effectiveQuality = requestedQuality.takeIf { it != "Auto" && stream.qualities.containsKey(it) } ?: "Auto"
    // Same Auto guard as setQualityOnlyMovieExtras: a literal Auto entry can be an unplayable
    // master URL — Auto resolves the best concrete rung (Collaps: a two-stream EDL).
    val url = if (effectiveQuality == "Auto") activity.autoPlaybackUrl(stream)
      else stream.qualities[effectiveQuality] ?: stream.url
    val episode = context.currentEpisode
    activity.pendingMovieFileName = "${context.displayTitle} • S${episode.seasonNumber}E${episode.episodeNumber}"
    activity.pendingMovieMediaIdentifier = "ks_series_${context.kinopoiskId}_s${episode.seasonNumber}e${episode.episodeNumber}"
    MPVLib.setPropertyString("media-title", activity.pendingMovieFileName)
    activity.applyAnimeTransportOptions(false)
    activity.applyHttpHeaders(stream.headers)
    val uiEpisodes = context.episodes.map {
      // NAMED args: AnimeEpisode's 4th positional is `id`, not `season` — passing seasonNumber
      // positionally silently nulled every row's season and broke the episode-list filter.
      AnimeEpisode(
        number = it.playerEpisodeKey,
        title = it.title?.takeIf { name -> name.isNotBlank() },
        link = it.playerUrl,
        season = it.seasonNumber
      )
    }
    // Re-filter the dub list for the NEW episode (each dub covers its own episode subset) and
    // keep the highlight on the dub that is actually playing.
    val availableTranslations = seriesTranslationsFor(context, episode)
    val highlightId = translationId
      ?.takeIf { trId -> availableTranslations.any { it.translationId == trId } }
      ?: availableTranslations.firstOrNull()?.translationId
      ?: translationId
      ?: activity.featureViewModel.currentAnimeTranslationId.value
    activity.featureViewModel.setAnimeData(
      uiEpisodes,
      availableTranslations,
      episode.playerEpisodeKey,
      highlightId,
      stream.qualities,
      effectiveQuality,
    )
    activity.featureViewModel.setAnimeSeasons(
      context.episodes.map { it.seasonNumber }.distinct().sorted(),
      episode.seasonNumber,
    )
    activity.currentPlayingUrl = url
    // Качество-меню и watchdog читают activity.currentAnimeStream — без обновления первое нажатие
    // качества после запуска сериала молча игнорировалось (поле было null до первого
    // переключения озвучки/серии), а авто-спуск рунга вообще не работал.
    activity.currentAnimeStream = stream
    // An EDL carries its chosen audio rendition already; an index into the old master would
    // point at a track that no longer exists.
    activity.pendingAudioTrackIndex = if (url.startsWith("edl://")) null
      else context.audioTrackIndex ?: stream.audioTrackIndex
    activity.updateAutoRungHint(stream.qualities, url)
    activity.mpvLoadFile(url, "replace")
  }

  private fun cancelAttempt(attempt: PlaybackAttemptSession) {
    if (attempt.isFinished) return
    if (PlaybackAttemptRuntime.active() === attempt) {
      PlaybackAttemptRuntime.finishActive(PlaybackAttemptOutcome.CANCELLED)
    } else {
      attempt.finish(PlaybackAttemptOutcome.CANCELLED)
    }
  }

  private fun failResolveAttempt(
    attempt: PlaybackAttemptSession,
    startedAtMs: Long,
    error: Throwable,
  ) {
    if (attempt.isFinished) return
    try {
      val elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
      val failure = PlaybackAttemptRuntime.failureFor(
        attempt.sourceId,
        SourceStage.STREAM_RESOLVE,
        error
      )
      attempt.stage(SourceStageResult.failed(SourceStage.STREAM_RESOLVE, elapsedMs, failure))
      if (PlaybackAttemptRuntime.active() === attempt) {
        PlaybackAttemptRuntime.finishActive(PlaybackAttemptOutcome.FAILED, failure)
      } else {
        attempt.finish(PlaybackAttemptOutcome.FAILED)
      }
    } catch (cancel: CancellationException) {
      cancelAttempt(attempt)
      throw cancel
    }
  }

  private fun sourceErrorCodeFor(reason: MoviePlaybackFailure?): SourceErrorCode = when (reason) {
    MoviePlaybackFailure.NETWORK_ERROR -> SourceErrorCode.NETWORK_UNAVAILABLE
    MoviePlaybackFailure.PROVIDER_ERROR -> SourceErrorCode.UNKNOWN
    MoviePlaybackFailure.NO_PROVIDER_RESULTS,
    MoviePlaybackFailure.NO_MATCHING_RESULTS,
    MoviePlaybackFailure.NO_PLAYABLE_REFERENCES,
    MoviePlaybackFailure.STREAM_EXTRACTION_FAILED,
    null -> SourceErrorCode.STREAM_UNAVAILABLE
  }

}

