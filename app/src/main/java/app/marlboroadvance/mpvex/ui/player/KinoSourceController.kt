package app.marlboroadvance.mpvex.ui.player

import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.diagnostics.AppDiagnostics
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.NativePlaybackMode
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.SourceCircuitBreaker
import hd.kinoshka.app.data.source.SourceExecutionPolicy
import hd.kinoshka.app.data.source.WebmasterStreamSources
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Source helpers for QOM voiceovers: ladders, headers and lazy-link resolution. */
class KinoSourceController(
  private val activity: PlayerActivity,
) {
  fun voiceoverLadderFor(resolvedUrl: String): Map<String, String> =
    hd.kinoshka.app.data.source.VideoHubApi.cachedLadderFor(resolvedUrl)
      ?: DdbbStreamResolver.cachedLadderFor(resolvedUrl).orEmpty()

  fun isPreparedQomRow(track: FlatTranslation): Boolean {
    val kpId = activity.intent.getIntExtra("movie_kinopoisk_id", 0)
    if (kpId <= 0) return false
    return hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.get(kpId)[track.translationId] != null
  }

  fun voiceoverHeadersFor(track: FlatTranslation): Map<String, String> {
    val link = track.episodes.firstOrNull()?.link.orEmpty()
    if (hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(link)) {
      return hd.kinoshka.app.data.source.VideoHubApi.headers()
    }
    if (hd.kinoshka.app.data.source.AllohaApi.isAllohaIframe(link)) {
      DdbbStreamResolver.allohaHeadersFor(link).takeIf { it.isNotEmpty() }?.let { return it }
    }
    val looksKodik = listOf("kodik", "vsh.my", "kdkonl", "aniqit", "kodi.my", "obrut.show", "/seria/", "/video/")
      .any { link.contains(it, ignoreCase = true) }
    if (looksKodik) return AnimeStreamResolver.kodikPlaybackHeaders()
    activity.intent.getIntExtra("movie_kinopoisk_id", 0)
      .takeIf { it > 0 }
      ?.let { kpId -> DdbbStreamResolver.directHeaders(kpId).takeIf { it.isNotEmpty() } }
      ?.let { return it }
    return activity.currentAnimeStream?.headers ?: AnimeStreamResolver.kodikPlaybackHeaders()
  }

  suspend fun resolveVoiceoverLink(link: String): String? {
    if (hd.kinoshka.app.data.source.AllohaApi.isAllohaIframe(link)) {
      return resolveAllohaPlaybackStream(link)?.url
    }
    return kotlinx.coroutines.withTimeoutOrNull(VOICEOVER_RESOLVE_TIMEOUT_MS) {
      if (hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(link)) {
        return@withTimeoutOrNull hd.kinoshka.app.data.source.VideoHubApi.resolveLazy(link)?.url
      }
      if (link.contains(".mp4") || link.contains(".m3u8") || link.contains(".webm") || link.contains("/stream/UTN")) return@withTimeoutOrNull link
      val looksKodik = listOf("kodik", "vsh.my", "kdkonl", "aniqit", "kodi.my", "obrut.show", "/seria/", "/video/").any { link.contains(it, ignoreCase = true) }
      if (!looksKodik) return@withTimeoutOrNull link
      val qualities = runCatching {
        AnimeStreamResolver.resolveKodikHls(AnimeStreamResolver.absoluteKodikUrl(link))
      }.getOrDefault(emptyMap())
      QUALITY_PREFERENCE_DESC.firstOrNull { qualities.containsKey(it) }?.let { qualities[it] }
        ?: qualities.values.firstOrNull()
    }
  }

  suspend fun resolveAllohaPlaybackStream(link: String): AnimeMediaStream? {
    val first = kotlinx.coroutines.withTimeoutOrNull(ALLOHA_HARVEST_ATTEMPT_TIMEOUT_MS) {
      DdbbStreamResolver.resolveAllohaIframe(link)
    }
    if (first != null) return first
    Log.w(TAG, "Alloha harvest empty, retrying with a fresh WebView")
    AppDiagnostics.event("alloha harvest retry (forceRefresh)")
    return kotlinx.coroutines.withTimeoutOrNull(ALLOHA_HARVEST_RETRY_TIMEOUT_MS) {
      DdbbStreamResolver.resolveAllohaIframe(
        link,
        timeoutMs = ALLOHA_HARVEST_ATTEMPT_TIMEOUT_MS,
        forceRefresh = true,
      )
    }
  }

  fun tryAlternativeQomSource(): Boolean {
    if (activity.effectiveNativePlaybackMode != NativePlaybackMode.QUALITY_ONLY_MOVIE) return false
    val translations = activity.featureViewModel.animeTranslations.value
    if (translations.size < 2) return false
    val currentId = activity.featureViewModel.currentAnimeTranslationId.value
    val failedSource = translations.firstOrNull { it.translationId == currentId }?.source
    currentId?.let { activity.autoFallbackTriedIds.add(it) }
    MPVLib.getPropertyDouble("time-pos")?.takeIf { it > 0 }?.let { activity.pendingSeekPosition = it }
    var skippedOpen = 0
    val candidates = translations
      .filter { track ->
        track.translationId != currentId &&
          !track.episodes.firstOrNull()?.link.isNullOrBlank() &&
          activity.autoFallbackTriedIds.add(track.translationId)
      }
      .sortedByDescending { it.source != failedSource }
      .filter { track ->
        // Неизвестные/DDBB/custom-строки не имеют дескриптора реестра, поэтому
        // отсекаем только открытый предохранитель (PLAYBACK не блокирует фолбэк).
        val skip = SourceCircuitBreaker.shouldSkipForPlayback(track.source.name)
        if (skip) {
          skippedOpen++
          Log.i(TAG, "Cross-source fallback: skip ${track.source.name} (open circuit breaker)")
        }
        !skip
      }
      .take(SourceExecutionPolicy.MAX_AUTO_FALLBACK_ATTEMPTS)
    if (candidates.isEmpty()) {
      if (skippedOpen > 0) {
        Log.w(TAG, "Cross-source fallback: all $skippedOpen alternatives skipped (open circuit breaker)")
      }
      return false
    }
    activity.lifecycleScope.launch {
      val aliveIds = activity.probePreparedRowIds(candidates)
      if (activity.isFinishing || activity.isDestroyed) return@launch
      val track = candidates.firstOrNull { it.translationId in aliveIds }
        ?: candidates.firstOrNull { !isPreparedQomRow(it) }
      if (track == null) {
        Log.w(TAG, "Cross-source fallback: all ${candidates.size} alternatives probe-dead")
        AppDiagnostics.event("cross-source fallback: all ${candidates.size} alternatives probe-dead")
        activity.finishStreamLoadIndicator()
        activity.showStreamLoadError(activity.streamLoadErrorMessage(slowStart = false))
        return@launch
      }
      Log.i(TAG, "Cross-source fallback: ${failedSource?.name ?: "current"} failed → ${track.source} <${track.title}>")
      AppDiagnostics.event("cross-source fallback → ${track.source} <${track.title}>")
      // Mark the active attempt (if the failing load is still unresolved) as having
      // fallen back from the failed source; finished attempts are never touched.
      PlaybackAttemptRuntime.active()?.let { activeAttempt ->
        if (!activeAttempt.isFinished) {
          runCatching { activeAttempt.markFallback(failedSource?.name ?: activeAttempt.sourceId) }
        }
      }
      val kpId = activity.intent.getIntExtra("movie_kinopoisk_id", 0)
      val prepared = if (kpId > 0) hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.get(kpId)[track.translationId] else null
      if (prepared != null) {
        activity.loadPreparedQomVoiceover(track, prepared, translations)
      } else {
        activity.loadQomVoiceover(track, track.episodes.firstOrNull()?.link.orEmpty(), translations, fromAutoFallback = true)
      }
    }
    return true
  }

  fun retryQomSingleDubFreshResolve(slowStart: Boolean): Boolean {
    if (activity.effectiveNativePlaybackMode != NativePlaybackMode.QUALITY_ONLY_MOVIE) return false
    val kpId = activity.intent.getIntExtra("movie_kinopoisk_id", 0).takeIf { it > 0 } ?: return false
    if (activity.qomFreshResolveAttempts >= 1) return false
    val translations = activity.featureViewModel.animeTranslations.value
    if (translations.size != 1) return false
    val track = translations.firstOrNull() ?: return false
    activity.qomFreshResolveAttempts += 1
    MPVLib.getPropertyDouble("time-pos")?.takeIf { it > 0 }?.let { activity.pendingSeekPosition = it }
    Log.i(TAG, "Single-dub QOM recovery: fresh ddbb re-resolve for kp=$kpId")
    AppDiagnostics.event("single-dub fresh re-resolve kp=$kpId")
    activity.lifecycleScope.launch(Dispatchers.IO) {
      DdbbStreamResolver.evictResolveCache(kpId)
      val fresh = runCatching { DdbbStreamResolver.resolveMovieStream(kpId) }.getOrNull()
      withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext
        val url = fresh?.url?.takeIf { it.isNotBlank() }
        if (url == null || url == activity.currentPlayingUrl) {
          Log.w(TAG, "Single-dub fresh re-resolve yielded nothing new")
          activity.finishStreamLoadIndicator()
          activity.showStreamLoadError(activity.streamLoadErrorMessage(slowStart = slowStart))
          return@withContext
        }
        val ladder = fresh.qualities.ifEmpty { mapOf("Auto" to url) }
        val stream = AnimeMediaStream(url = url, qualities = ladder, headers = fresh.headers)
        val playUrl = activity.autoPlaybackUrl(stream)
        activity.qomActiveStream = stream
        activity.currentAnimeStream = stream
        activity.currentPlayingUrl = playUrl
        activity.applyHttpHeaders(fresh.headers)
        activity.featureViewModel.setAnimeData(emptyList(), translations, null, track.translationId, ladder, "Auto")
        activity.updateAutoRungHint(ladder, playUrl)
        activity.startAutoQualityWatchdog()
        activity.beginTrackedStreamLoad(retry = {
          activity.applyHttpHeaders(fresh.headers)
          activity.mpvLoadFile(playUrl, "replace")
        })
        activity.mpvLoadFile(playUrl, "replace")
      }
    }
    return true
  }

  fun refreshQomVoiceoverRows(merged: List<FlatTranslation>) {
    if (activity.effectiveNativePlaybackMode != NativePlaybackMode.QUALITY_ONLY_MOVIE) return
    val current = activity.featureViewModel.animeTranslations.value
    val added = merged.size - current.size
    if (added <= 0) return
    activity.featureViewModel.setAnimeData(
      emptyList(),
      merged,
      null,
      activity.featureViewModel.currentAnimeTranslationId.value,
      activity.qomActiveStream?.qualities ?: activity.currentAnimeStream?.qualities ?: emptyMap(),
      activity.featureViewModel.currentAnimeQualityId.value
    )
    Log.i(TAG, "Late voiceover merge: +$added rows joined the dropdown after playback started")
  }

  fun loadQomVoiceover(
    track: FlatTranslation,
    rawLink: String,
    translations: List<FlatTranslation>,
    fromAutoFallback: Boolean = false,
    preservePosition: Boolean = true,
  ) {
    if (preservePosition) {
      MPVLib.getPropertyDouble("time-pos")?.takeIf { it > 0 }?.let { activity.pendingSeekPosition = it }
    }
    activity.beginTrackedStreamLoad(retry = { loadQomVoiceover(track, rawLink, translations, fromAutoFallback) })
    val launchGen = activity.nativeLaunchGeneration
    activity.lifecycleScope.launch(Dispatchers.IO) {
      val resolved = resolveVoiceoverLink(rawLink)
      withContext(Dispatchers.Main) {
        if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) return@withContext
        val url = resolved
        if (url.isNullOrBlank()) {
          activity.streamLoadRetryAction = null
          activity.finishStreamLoadIndicator()
          if (fromAutoFallback && tryAlternativeQomSource()) return@withContext
          Toast.makeText(activity, "Не удалось получить ссылку потока", Toast.LENGTH_SHORT).show()
          return@withContext
        }
        activity.pendingMovieFileName =
          activity.intent.getStringExtra("title")?.substringBefore(" ·")?.ifBlank { "Видео" } ?: "Видео"
        activity.pendingMovieMediaIdentifier = activity.stableKinoshkaIdentifier()
          ?: activity.getMediaIdentifierFromUri(Uri.parse(url), activity.pendingMovieFileName)
        MPVLib.setPropertyString("media-title", activity.pendingMovieFileName)
        val headers = voiceoverHeadersFor(track)
        activity.applyHttpHeaders(headers)
        val collapsLadder = if (track.source == AnimeSourceType.COLLAPS) {
          WebmasterStreamSources.collapsQualityLadder(url, 0, headers)
        } else null
        val ladder = collapsLadder ?: voiceoverLadderFor(url)
        val stream = AnimeMediaStream(url = url, qualities = ladder, headers = headers)
        val playUrl = if (collapsLadder != null) activity.autoQualityRungUrl(stream) else url
        activity.qomActiveStream = stream
        activity.currentPlayingUrl = playUrl
        activity.updateAutoRungHint(ladder, playUrl)
        activity.featureViewModel.setAnimeData(
          emptyList(),
          translations,
          null,
          track.translationId,
          ladder,
          activity.featureViewModel.currentAnimeQualityId.value
            .takeIf { ladder.isNotEmpty() && it != "Auto" && ladder.containsKey(it) } ?: "Auto",
        )
        activity.startAutoQualityWatchdog()
        activity.mpvLoadFile(playUrl, "replace")
      }
    }
  }

  fun loadPreparedQomVoiceover(
    track: FlatTranslation,
    stream: AnimeMediaStream,
    translations: List<FlatTranslation>,
    preservePosition: Boolean = true,
  ) {
    val quality = UserStateStore(activity).getPreferredQuality()
      .takeIf { it != "Auto" && stream.qualities.containsKey(it) } ?: "Auto"
    if (preservePosition) {
      MPVLib.getPropertyDouble("time-pos")?.takeIf { it > 0 }?.let { activity.pendingSeekPosition = it }
    }
    activity.qomActiveStream = stream
    activity.currentPlayingUrl = if (quality != "Auto") stream.qualities[quality] ?: stream.url
      else activity.autoQualityRungUrl(stream)
    activity.applyHttpHeaders(stream.headers)
    activity.featureViewModel.setAnimeData(emptyList(), translations, null, track.translationId, stream.qualities, quality)
    activity.updateAutoRungHint(stream.qualities, activity.currentPlayingUrl)
    activity.startAutoQualityWatchdog()
    activity.resetStreamLoadRetries()
    activity.beginTrackedStreamLoad(retry = { retryQomVoiceoverLoad(track, translations) })
    activity.mpvLoadFile(activity.currentPlayingUrl!!, "replace")
  }

  private fun retryQomVoiceoverLoad(track: FlatTranslation, translations: List<FlatTranslation>) {
    activity.intent.getIntExtra("movie_kinopoisk_id", 0).takeIf { it > 0 }?.let { kpId ->
      DdbbStreamResolver.evictResolveCache(kpId)
      hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.remove(kpId, track.translationId)
    }
    val link = track.episodes.firstOrNull()?.link.orEmpty()
    if (link.isBlank()) {
      activity.finishStreamLoadIndicator()
      return
    }
    loadQomVoiceover(track, link, translations)
  }

  private companion object {

    const val TAG = "KinoSourceController"
    const val VOICEOVER_RESOLVE_TIMEOUT_MS = 12_000L
    const val ALLOHA_HARVEST_ATTEMPT_TIMEOUT_MS = 25_000L
    const val ALLOHA_HARVEST_RETRY_TIMEOUT_MS = 25_000L
  }
}

