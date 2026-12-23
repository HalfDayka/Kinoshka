package app.marlboroadvance.mpvex.ui.player

import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.diagnostics.AppDiagnostics
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptSession
import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.model.MoviePlaybackFailure
import hd.kinoshka.app.data.model.NativePlaybackMode
import hd.kinoshka.app.data.model.PendingMovieRequestStore
import hd.kinoshka.app.data.playback.MovieNativeLauncher
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** PENDING_MOVIE resolve/retry lifecycle, kept out of PlayerActivity. */
class KinoPendingMovieController(
  private val activity: PlayerActivity,
) {
  fun setExtras(extras: Bundle?) {
    if (extras == null || extras.getString("playback_mode") != NativePlaybackMode.PENDING_MOVIE.name) return
    val kpId = extras.getInt("movie_kinopoisk_id", 0)
    val launch = PendingMovieRequestStore.get(kpId)
    if (launch == null) {
      // Store entry lost (process death or stale launch): nothing to resolve in-process.
      Log.w(TAG, "PENDING_MOVIE without a stored request for kpId=$kpId")
      activity.pendingMovieViewModel.setPendingResolveError("Не удалось получить данные фильма для поиска потока")
      return
    }
    PendingMovieRequestStore.remove(kpId)
    // UI-only snapshot of the tapped picker row: paint the correct voiceover/quality pills
    // before the background resolve starts. No playback/network/usage side effects here.
    launch.preview?.let { activity.applyPendingMoviePreview(it) }
    activity.pendingMovieViewModel.onPendingRetry = {
      activity.resetStreamLoadRetries()
      retry(launch, isRetry = true)
    }
    activity.pendingResolveInFlight = true
    activity.beginStreamLoadIndicator()
    resolve(launch)
  }

  fun retry(launch: PendingMovieRequestStore.PendingMovieLaunch, isRetry: Boolean = true) {
    activity.pendingResolveInFlight = true
    activity.beginStreamLoadIndicator()
    resolve(launch, isRetry)
  }

  private fun resolve(launch: PendingMovieRequestStore.PendingMovieLaunch, isRetry: Boolean = false) {
    // Profile decides which S/E to resume; read once per attempt on the main thread (prefs IO).
    val profile = activity.libraryProfileKey()?.let { key -> UserStateStore(activity).getProfile(key) }
    val resolveStartMs = System.currentTimeMillis()
    val launchGen = activity.nativeLaunchGeneration
    activity.lifecycleScope.launch(Dispatchers.IO) {
      if (isRetry) launch.request.kinopoiskId?.takeIf { it > 0 }?.let { DdbbStreamResolver.evictResolveCache(it) }
      val pickSelection = launch.resolveSelection
      if (pickSelection != null && isRetry) {
        Log.i(TAG, "PENDING_MOVIE retry: replacing the picker snapshot with a fresh provider race")
      }
      val picked = if (isRetry) null else pickSelection?.invoke()
      activity.pendingPickerTranslationId = picked?.currentTranslationId
      val payload = when {
        picked != null -> {
          val context = picked.seriesContext
          if (context != null && picked.episode != null) {
            MovieNativeLauncher.NativeLaunchPayload.MovieSeries(context, picked.stream)
          } else {
            MovieNativeLauncher.NativeLaunchPayload.QualityOnlyMovie(
              picked.stream,
              picked.translations,
              picked.preparedStreams
            )
          }
        }
        pickSelection != null && !isRetry -> MovieNativeLauncher.NativeLaunchPayload.Failed(
          MoviePlaybackFailure.STREAM_EXTRACTION_FAILED
        )
        else -> MovieNativeLauncher.resolve(launch.request, profile, UserStateStore(activity)) { merged ->
          activity.lifecycleScope.launch(Dispatchers.Main) {
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (launchGen != activity.nativeLaunchGeneration) return@launch
            if (activity.effectiveNativePlaybackMode == NativePlaybackMode.MOVIE_SERIES) activity.refreshSeriesVoiceoverRows()
            else activity.refreshQomVoiceoverRows(merged)
          }
        }
      }
      // Picker handoff (resolveSelection) is the only branch where the final source id is
      // known reliably (MoviePickerResult.sourceId). Classic PENDING_MOVIE resolves through
      // MovieNativeLauncher carry no single source — no attempt is fabricated for them.
      val pickedAttempt: PlaybackAttemptSession? = picked?.let { pickedResult ->
        val elapsedMs = (System.currentTimeMillis() - resolveStartMs).coerceAtLeast(0L)
        PlaybackAttemptRuntime.start(
          sourceId = pickedResult.sourceId,
          engine = "MPV",
          startedAtMs = resolveStartMs
        ).also { attempt ->
          attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
        }
      }
      Log.i(TAG, "PENDING_MOVIE resolve done in ${System.currentTimeMillis() - resolveStartMs}ms (${payload.javaClass.simpleName})")
      AppDiagnostics.event("resolve done in ${System.currentTimeMillis() - resolveStartMs}ms → ${payload.javaClass.simpleName}")
      withContext(Dispatchers.Main) {
        Log.i(TAG, "PENDING_MOVIE main-thread handoff at +${System.currentTimeMillis() - resolveStartMs}")
        if (activity.isFinishing || activity.isDestroyed) {
          pickedAttempt?.let { if (!it.isFinished) it.finish(PlaybackAttemptOutcome.CANCELLED) }
          return@withContext
        }
        if (launchGen != activity.nativeLaunchGeneration) {
          Log.i(TAG, "PENDING_MOVIE handoff dropped: a newer title already opened")
          pickedAttempt?.let { if (!it.isFinished) it.finish(PlaybackAttemptOutcome.CANCELLED) }
          return@withContext
        }
        activity.pendingResolveInFlight = false
        pickedAttempt?.let { PlaybackAttemptRuntime.setActive(it) }
        when (payload) {
          is MovieNativeLauncher.NativeLaunchPayload.QualityOnlyMovie -> {
            activity.currentAnimeStream = payload.stream
            activity.effectiveNativePlaybackMode = NativePlaybackMode.QUALITY_ONLY_MOVIE
            activity.autoFallbackTriedIds.clear()
            activity.autoSlowStartStepped = false
            launch.request.kinopoiskId?.takeIf { it > 0 }?.let { kpId ->
              hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.put(kpId, payload.preparedStreams)
            }
            activity.applyQualityOnlyMovieSetup(
              payload.stream,
              payload.translations,
              activity.pendingPickerTranslationId ?: activity.preferredTranslationId(payload.translations),
              UserStateStore(activity).getPreferredQuality()
            )
            activity.pendingMovieFileName = launch.displayTitle
            activity.applyHttpHeaders(payload.stream.headers)
            val resolvedUrl = activity.currentPlayingUrl
            if (resolvedUrl.isNullOrBlank()) {
              PlaybackAttemptRuntime.finishActive(PlaybackAttemptOutcome.CANCELLED)
              return@withContext
            }
            activity.pendingMovieMediaIdentifier = activity.stableKinoshkaIdentifier()
              ?: activity.getMediaIdentifierFromUri(Uri.parse(resolvedUrl), activity.pendingMovieFileName)
            MPVLib.setPropertyString("media-title", activity.pendingMovieFileName)
            if (isRetry) {
              val desiredId = activity.pendingPickerTranslationId
                ?: activity.rememberedDubId(payload.translations)
                ?: payload.translations.firstOrNull()?.translationId
              if (desiredId != null) {
                val desiredStream = launch.request.kinopoiskId?.takeIf { kp -> kp > 0 }
                  ?.let { kp -> hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.get(kp)[desiredId] }
                if (desiredStream != null) {
                  val aliveIds = activity.probePreparedRowIds(payload.translations)
                  if (desiredId !in aliveIds) {
                    val fallbackTrack = payload.translations.firstOrNull { it.translationId in aliveIds }
                    val prepared = fallbackTrack?.let {
                      launch.request.kinopoiskId?.takeIf { kp -> kp > 0 }
                        ?.let { kp -> hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.get(kp)[it.translationId] }
                    }
                    if (fallbackTrack != null && prepared != null) {
                      Log.i(TAG, "Retry probe: preferred row $desiredId is dead → starting on <${fallbackTrack.title}>")
                      activity.loadPreparedQomVoiceover(fallbackTrack, prepared, payload.translations)
                      return@withContext
                    }
                    if (aliveIds.isEmpty()) {
                      activity.finishStreamLoadIndicator()
                      activity.showStreamLoadError(activity.streamLoadErrorMessage(slowStart = false))
                      return@withContext
                    }
                  }
                }
              }
            }
            if (activity.pendingPickerTranslationId == null && activity.startQomOnRememberedDub(payload.translations)) return@withContext
            activity.beginTrackedStreamLoad(retry = { retry(launch, isRetry = true) })
            activity.mpvLoadFile(resolvedUrl, "replace")
          }
          is MovieNativeLauncher.NativeLaunchPayload.MovieSeries -> {
            activity.effectiveNativePlaybackMode = NativePlaybackMode.MOVIE_SERIES
            activity.setupMovieSeriesControls(
              payload.context,
              UserStateStore(activity).getPreferredQuality(),
              activity.pendingPickerTranslationId,
            )
            UserStateStore(activity).updateSeriesProgress(
              payload.context.kinopoiskId,
              payload.context.currentEpisode.seasonNumber,
              payload.context.currentEpisode.episodeNumber
            )
            var seriesStream = payload.stream
            var seriesContext = payload.context
            var seriesTrId: String? = activity.pendingPickerTranslationId
            if (activity.pendingPickerTranslationId == null && payload.context.isDirectSource) {
              val rememberedId = activity.rememberedDubId(activity.seriesTranslationsFor(payload.context, payload.context.currentEpisode))
              if (rememberedId != null) {
                withContext(Dispatchers.IO) {
                  activity.pickDirectSeriesStream(payload.context, payload.context.currentEpisode, rememberedId, allowFallback = true)
                }?.let { picked ->
                  seriesStream = picked.first
                  seriesTrId = picked.second
                  seriesContext = payload.context.copy(
                    currentEpisode = payload.context.currentEpisode.copy(playerUrl = picked.first.url)
                  )
                }
              }
            }
            activity.beginTrackedStreamLoad(retry = { retry(launch, isRetry = true) })
            activity.applyMovieSeriesStream(seriesStream, seriesContext, UserStateStore(activity).getPreferredQuality(), seriesTrId)
          }
          is MovieNativeLauncher.NativeLaunchPayload.Failed -> {
            activity.finishStreamLoadIndicator()
            Log.w(TAG, "PENDING_MOVIE resolve failed: ${payload.reason}")
            AppDiagnostics.event("resolve failed: ${payload.reason}")
            activity.pendingMovieViewModel.setPendingResolveError(payload.reason.userMessage())
          }
        }
      }
    }
  }

  private companion object {
    const val TAG = "KinoPendingMovie"
  }
}

