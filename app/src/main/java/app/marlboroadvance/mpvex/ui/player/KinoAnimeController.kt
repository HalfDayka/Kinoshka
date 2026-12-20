package app.marlboroadvance.mpvex.ui.player

import android.os.Bundle
import android.util.Log
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptSession
import hd.kinoshka.app.data.download.toAnimeMediaStream
import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.NativePlaybackMode
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.source.ShikimoriVideoApi
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Anime catalog/extras wiring and episode/voiceover/quality callbacks. */
class KinoAnimeController(
  private val activity: PlayerActivity,
) {
  private companion object {
    const val TAG = "KinoAnime"
  }

  fun setExtras(extras: Bundle?) {
    if (extras == null) return
    val episodesJson = extras.getString("anime_episodes")
    val translationsJson = extras.getString("anime_translations")
    val qualitiesJson = extras.getString("anime_qualities")
    val currentEp = extras.getInt("anime_current_episode", -1).takeIf { it != -1 }
    val currentTr = extras.getString("anime_current_translation_id")
    val currentQ = extras.getString("anime_current_quality") ?: "Auto"
    val shikimoriId = extras.getInt("anime_shikimori_id", 0)
    val kpId = extras.getInt("movie_kinopoisk_id", 0)
    val animeTitle = extras.getString("anime_title", "")
    activity.currentAnimeSourceType = try {
      AnimeSourceType.valueOf(extras.getString("anime_source_type") ?: AnimeSourceType.KODIK.name)
    } catch (e: Exception) {
      AnimeSourceType.KODIK
    }

    // Preferred: in-process store (long catalogs skip Intent JSON to avoid
    // TransactionTooLargeException); fallback: the legacy JSON extras for short titles.
    val stored = hd.kinoshka.app.data.model.AnimeCatalogStore.get(shikimoriId, kpId)
    val episodes = if (stored != null && (stored.episodes.isNotEmpty() || stored.translations.isNotEmpty())) {
      stored.episodes
    } else if (!episodesJson.isNullOrEmpty()) {
      try { Json.decodeFromString<List<AnimeEpisode>>(episodesJson) } catch (e: Exception) { emptyList() }
    } else emptyList()

    val translations = if (stored != null && (stored.episodes.isNotEmpty() || stored.translations.isNotEmpty())) {
      stored.translations
    } else if (!translationsJson.isNullOrEmpty()) {
      try { Json.decodeFromString<List<FlatTranslation>>(translationsJson) } catch (e: Exception) { emptyList() }
    } else emptyList()

    val qualities = if (!qualitiesJson.isNullOrEmpty()) {
      try { Json.decodeFromString<Map<String, String>>(qualitiesJson) } catch (e: Exception) { emptyMap() }
    } else emptyMap()

    val initialUrl = extras.getString("anime_auto_url") ?: extras.getString("uri") ?: activity.intent.dataString
    if (!initialUrl.isNullOrBlank()) {
      activity.currentAnimeStream = AnimeMediaStream(
        url = initialUrl,
        qualities = qualities,
        headers = activity.headersFromExtras(extras),
        quality = currentQ,
      )
    }

    if (episodes.isNotEmpty() || translations.isNotEmpty()) {
      // Seasons are a movie-series-only concept; clear stale state from a previous singleTask reuse.
      activity.featureViewModel.setAnimeSeasons(emptyList(), null)
      activity.featureViewModel.onAnimeSeasonSelected = null
      // The anime path re-resolves streams on quality change — the URL watchdog is movie-only.
      activity.qualityWatchdogJob?.cancel()
      activity.featureViewModel.setAnimeData(episodes, translations, currentEp, currentTr, qualities, currentQ)
      val userStateStore = UserStateStore(activity)
      activity.libraryProfileKey()?.let { key ->
        activity.featureViewModel.setWatchedEpisodesCount(userStateStore.getProfile(key)?.watchedEpisodes ?: 0)
      }

      activity.featureViewModel.onAnimeEpisodeSelected = episodeSelected@{ epNum ->
        if (epNum == activity.featureViewModel.currentAnimeEpisodeNumber.value) {
          Log.d(TAG, "Ignoring duplicate anime episode selection: $epNum")
          return@episodeSelected
        }
        // Manual next/previous (including the player's SkipNext button) must disarm the
        // end-of-episode countdown; otherwise it fires later and advances one more episode.
        activity.cancelNextEpisodeCountdown()
        // The outgoing file keeps its media identifier only until activity.applyAnimeStream swaps it, so
        // record whether it was watched through before starting the next episode.
        activity.flushOutgoingEpisodeProgress()
        // A new episode starts at 0; a leftover voiceover/quality resume must not leak into it.
        activity.pendingSeekPosition = null
        activity.suppressAutoResumeOnce = true
        val shikimoriId = extras.getInt("anime_shikimori_id", 0)
        val animeTitle = extras.getString("anime_title", "")
        val srcType = activity.currentAnimeSourceType
        val trId = activity.featureViewModel.currentAnimeTranslationId.value ?: currentTr ?: ""
        val userStateStore = UserStateStore(activity)
        val prefQuality = userStateStore.getPreferredQuality()
        val launchGen = activity.nativeLaunchGeneration

        // Feed/prepared catalogs already carry direct episode links. Use them before
        // hitting the resolver, so MPVEX's episode selector works for hentai and
        // other sources with pre-resolved URLs.
        val liveTranslations = activity.featureViewModel.animeTranslations.value.ifEmpty { translations }
        val liveEpisodes = episodes.ifEmpty {
          liveTranslations.flatMap { it.episodes }.distinctBy { it.number }
        }
        val directEpisode = liveTranslations
          .firstOrNull { it.translationId == trId }
          ?.episodes
          ?.firstOrNull { it.number == epNum }
        val directUrl = directEpisode?.link?.takeIf(activity::isDirectPlayableLink)
        if (directUrl != null) {
          val directStream = AnimeMediaStream(
            url = directUrl,
            qualities = directEpisode.maxQuality
              ?.let { linkedMapOf(it to directUrl) }
              ?: emptyMap(),
            headers = activity.lastStreamHeaders,
          )
          fun applyDirect() {
            activity.applyAnimeStream(
              directStream, srcType, prefQuality, animeTitle, epNum, trId,
              liveEpisodes, liveTranslations,
            )
          }
          val attempt = PlaybackAttemptRuntime.start(srcType.name, engine = "MPV")
          attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, 0L))
          PlaybackAttemptRuntime.setActive(attempt)
          activity.beginTrackedStreamLoad(retry = { applyDirect() })
          applyDirect()
          return@episodeSelected
        }

        fun resolveAndApply() {
          activity.lifecycleScope.launch(Dispatchers.IO) {
            // Local-first: скачанная серия играет из офлайн-библиотеки без сети и резолва.
            val localStream = hd.kinoshka.app.data.download.EpisodeDownloadManager
              .findLocal(shikimoriId, extras.getInt("movie_kinopoisk_id", 0), srcType.name, trId, epNum)
              ?.toAnimeMediaStream()
            if (localStream != null) {
              withContext(Dispatchers.Main) {
                if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) return@withContext
                activity.applyAnimeStream(localStream, srcType, prefQuality, animeTitle, epNum, trId, episodes, translations)
              }
              return@launch
            }
            val attempt = PlaybackAttemptRuntime.start(srcType.name, engine = "MPV")
            val resolveStartedAtMs = System.currentTimeMillis()
            try {
              val stream = AnimeStreamResolver.resolveStream(shikimoriId, animeTitle, srcType, trId, epNum, extras.getInt("movie_kinopoisk_id", 0))
              val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
              withContext(Dispatchers.Main) {
                if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) {
                  cancelAttempt(attempt)
                  return@withContext
                }
                if (stream != null) {
                  attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
                  PlaybackAttemptRuntime.setActive(attempt)
                  activity.applyAnimeStream(stream, srcType, prefQuality, animeTitle, epNum, trId, episodes, translations)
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
                }
              }
            } catch (e: CancellationException) {
              cancelAttempt(attempt)
              throw e
            } catch (e: Exception) {
              failResolveAttempt(attempt, resolveStartedAtMs, e)
              throw e
            }
          }
        }

        // Tracked load: если mpv признаёт ссылку мёртвой (END_FILE reason=error), авто-retry
        // резолвит серию заново БЕЗ кэшей — переигранный из кэша подписанный url (okcdn 400
        // на второй серии) иначе не вылечить.
        activity.beginTrackedStreamLoad(retry = {
          AnimeStreamResolver.evictEpisodeResolveCache(shikimoriId, animeTitle, srcType, trId, epNum)
          if (srcType == AnimeSourceType.SHIKIMORI) {
            episodes.firstOrNull { it.number == epNum }?.link
              ?.takeIf { it.isNotBlank() }
              ?.let { ShikimoriVideoApi.evictResolveCache(it) }
          }
          resolveAndApply()
        })
        activity.featureViewModel.setAnimeData(episodes, translations, epNum, trId, activity.featureViewModel.animeQualities.value, activity.featureViewModel.currentAnimeQualityId.value)
        resolveAndApply()
      }

      activity.featureViewModel.onAnimeTranslationSelected = translationSelected@{ trId ->
        if (trId == activity.featureViewModel.currentAnimeTranslationId.value) {
          Log.d(TAG, "Ignoring duplicate anime translation selection: $trId")
          return@translationSelected
        }
        val shikimoriId = extras.getInt("anime_shikimori_id", 0)
        val animeTitle = extras.getString("anime_title", "")
        val selectedTranslation = activity.featureViewModel.animeTranslations.value.firstOrNull { it.translationId == trId }
        selectedTranslation?.let { activity.recordPlaybackUsage(it.source, it.title, activity.dubMemoryMediaKey()) }
        val srcType = selectedTranslation?.source ?: activity.currentAnimeSourceType
        val epNum = activity.featureViewModel.currentAnimeEpisodeNumber.value ?: currentEp ?: 1
        val userStateStore = UserStateStore(activity)
        val prefQuality = userStateStore.getPreferredQuality()
        val launchGen = activity.nativeLaunchGeneration

        val liveTranslations = activity.featureViewModel.animeTranslations.value.ifEmpty { translations }
        val liveEpisodes = episodes.ifEmpty {
          liveTranslations.flatMap { it.episodes }.distinctBy { it.number }
        }
        val directEpisode = selectedTranslation
          ?.episodes
          ?.firstOrNull { it.number == epNum }
        val directUrl = directEpisode?.link?.takeIf(activity::isDirectPlayableLink)
        if (directUrl != null) {
          val directStream = AnimeMediaStream(
            url = directUrl,
            qualities = directEpisode.maxQuality
              ?.let { linkedMapOf(it to directUrl) }
              ?: emptyMap(),
            headers = activity.lastStreamHeaders,
          )
          fun applyDirect() {
            activity.applyAnimeStream(
              directStream, srcType, prefQuality, animeTitle, epNum, trId,
              liveEpisodes, liveTranslations,
            )
          }
          val attempt = PlaybackAttemptRuntime.start(srcType.name, engine = "MPV")
          attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, 0L))
          PlaybackAttemptRuntime.setActive(attempt)
          activity.beginTrackedStreamLoad(retry = { applyDirect() })
          applyDirect()
          return@translationSelected
        }

        fun resolveAndApply() {
          activity.lifecycleScope.launch(Dispatchers.IO) {
            // Local-first: скачанная серия играет из офлайн-библиотеки без сети и резолва.
            val localStream = hd.kinoshka.app.data.download.EpisodeDownloadManager
              .findLocal(shikimoriId, extras.getInt("movie_kinopoisk_id", 0), srcType.name, trId, epNum)
              ?.toAnimeMediaStream()
            if (localStream != null) {
              withContext(Dispatchers.Main) {
                if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) return@withContext
                MPVLib.getPropertyDouble("time-pos")?.takeIf { it > 0 }?.let { activity.pendingSeekPosition = it }
                activity.applyAnimeStream(localStream, srcType, prefQuality, animeTitle, epNum, trId, episodes, translations)
              }
              return@launch
            }
            val attempt = PlaybackAttemptRuntime.start(srcType.name, engine = "MPV")
            val resolveStartedAtMs = System.currentTimeMillis()
            try {
              val stream = AnimeStreamResolver.resolveStream(shikimoriId, animeTitle, srcType, trId, epNum, extras.getInt("movie_kinopoisk_id", 0))
              val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
              withContext(Dispatchers.Main) {
                if (launchGen != activity.nativeLaunchGeneration || activity.isFinishing || activity.isDestroyed) {
                  cancelAttempt(attempt)
                  return@withContext
                }
                if (stream != null) {
                  attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
                  PlaybackAttemptRuntime.setActive(attempt)
                  // Voiceover switch keeps the current watch position (same episode, same time).
                  MPVLib.getPropertyDouble("time-pos")?.takeIf { it > 0 }?.let { activity.pendingSeekPosition = it }
                  activity.applyAnimeStream(stream, srcType, prefQuality, animeTitle, epNum, trId, episodes, translations)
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
                }
              }
            } catch (e: CancellationException) {
              cancelAttempt(attempt)
              throw e
            } catch (e: Exception) {
              failResolveAttempt(attempt, resolveStartedAtMs, e)
              throw e
            }
          }
        }

        // Tracked load с эвикцией кэшей на retry — как у переключения серии (Shikimori:
        // озвучка сменилась, vkId той же серии другой, честнее сбросить весь кэш резолва).
        activity.beginTrackedStreamLoad(retry = {
          AnimeStreamResolver.evictEpisodeResolveCache(shikimoriId, animeTitle, srcType, trId, epNum)
          if (srcType == AnimeSourceType.SHIKIMORI) {
            ShikimoriVideoApi.evictResolveCache(null)
          }
          resolveAndApply()
        })
        activity.featureViewModel.setAnimeData(episodes, translations, epNum, trId, activity.featureViewModel.animeQualities.value, activity.featureViewModel.currentAnimeQualityId.value)
        resolveAndApply()
      }

      activity.featureViewModel.onAnimeQualitySelected = qualitySelected@{ qId ->
        if (qId == activity.featureViewModel.currentAnimeQualityId.value) {
          Log.d(TAG, "Ignoring duplicate anime quality selection: $qId")
          return@qualitySelected
        }
        // Выбран уже играющий рунг (в т.ч. Auto·1080 → 1080): закрепляем выбор без перезагрузки.
        val activeStream = activity.currentAnimeStream
        if (qId != "Auto" && activeStream != null && activity.isQualityRungPlaying(activeStream, qId)) {
          UserStateStore(activity).setPreferredQuality(qId)
          activity.featureViewModel.setAnimeData(episodes, translations, activity.featureViewModel.currentAnimeEpisodeNumber.value, activity.featureViewModel.currentAnimeTranslationId.value, activeStream.qualities, qId)
          return@qualitySelected
        }
        activity.beginStreamLoadIndicator()
        UserStateStore(activity).setPreferredQuality(qId)

        val animeTitle = extras.getString("anime_title", "")
        val trId = activity.featureViewModel.currentAnimeTranslationId.value ?: currentTr ?: ""
        val epNum = activity.featureViewModel.currentAnimeEpisodeNumber.value ?: currentEp ?: 1

        if (qId == "Auto") {
          // Auto поверх текущего стрима: играющий рунг НЕ перезагружается — включается только
          // watchdog (ступени вниз с сохранением позиции). Резолв нужен лишь стриму без лестницы.
          val activeStreamNow = activity.currentAnimeStream
          if (activeStreamNow != null && activity.orderedConcreteQualities(activeStreamNow.qualities).isNotEmpty()) {
            activity.finishStreamLoadIndicator()
            activity.featureViewModel.setAnimeData(episodes, translations, epNum, trId, activeStreamNow.qualities, "Auto")
            activity.updateAutoRungHint(activeStreamNow.qualities, activity.currentPlayingUrl)
            activity.startAutoQualityWatchdog()
          } else {
            val shikimoriId = extras.getInt("anime_shikimori_id", 0)
            val srcType = activity.currentAnimeSourceType

            activity.lifecycleScope.launch(Dispatchers.IO) {
              // Local-first: скачанная серия играет из офлайн-библиотеки без сети и резолва.
              val localStream = hd.kinoshka.app.data.download.EpisodeDownloadManager
                .findLocal(shikimoriId, extras.getInt("movie_kinopoisk_id", 0), srcType.name, trId, epNum)
                ?.toAnimeMediaStream()
              if (localStream != null) {
                withContext(Dispatchers.Main) {
                  activity.pendingSeekPosition = MPVLib.getPropertyDouble("time-pos") ?: 0.0
                  activity.applyAnimeStream(localStream, srcType, "Auto", animeTitle, epNum, trId, episodes, translations)
                }
                return@launch
              }
              val attempt = PlaybackAttemptRuntime.start(srcType.name, engine = "MPV")
              val resolveStartedAtMs = System.currentTimeMillis()
              try {
                val stream = AnimeStreamResolver.resolveStream(shikimoriId, animeTitle, srcType, trId, epNum, extras.getInt("movie_kinopoisk_id", 0))
                val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
                withContext(Dispatchers.Main) {
                  if (stream != null) {
                    attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
                    PlaybackAttemptRuntime.setActive(attempt)
                    activity.pendingSeekPosition = MPVLib.getPropertyDouble("time-pos") ?: 0.0
                    activity.applyAnimeStream(stream, srcType, "Auto", animeTitle, epNum, trId, episodes, translations)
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
                  }
                }
              } catch (e: CancellationException) {
                cancelAttempt(attempt)
                throw e
              } catch (e: Exception) {
                failResolveAttempt(attempt, resolveStartedAtMs, e)
                throw e
              }
            }
          }
        } else {
          val stream = activity.currentAnimeStream
          if (stream != null && stream.qualities.containsKey(qId)) {
            // Бесшовная смена (video-add + swap) вместо полной перезагрузки; оверлей гасим —
            // он не нужен, видео не прерывается.
            activity.finishStreamLoadIndicator()
            activity.featureViewModel.setAnimeData(episodes, translations, epNum, trId, stream.qualities, qId)
            activity.currentAnimeStream = stream
            activity.updateAutoRungHint(stream.qualities, stream.qualities[qId])
            if (!activity.switchQualitySeamlessly(stream, qId)) {
              activity.pendingSeekPosition = MPVLib.getPropertyDouble("time-pos") ?: 0.0
              activity.applyAnimeStream(stream, activity.currentAnimeSourceType, qId, animeTitle, epNum, trId, episodes, translations)
            }
          } else {
            activity.finishStreamLoadIndicator()
          }
        }
      }
    } else if (shikimoriId > 0 &&
      extras.getString("playback_mode", NativePlaybackMode.ANIME.name) == NativePlaybackMode.ANIME.name
    ) {
      // Store miss + no JSON: process died after a large-catalog launch (JSON skipped
      // to avoid TransactionTooLarge). Playback continues from activity.currentAnimeStream, but the
      // episode/dub dropdown would stay empty — re-fetch the current source's catalog.
      val srcType = activity.currentAnimeSourceType
      val title = animeTitle
      val trId = currentTr
      val launchGen = activity.nativeLaunchGeneration
      activity.lifecycleScope.launch(Dispatchers.IO) {
        val fetched = runCatching {
          if (srcType == AnimeSourceType.CUSTOM) {
            // fetchSourceMedia не знает своих: у CUSTOM нет построчного фетча.
            // Достаём конкретный источник по неймспейсу translationId и тянем его строки.
            val customId = trId?.let { AnimeStreamResolver.customIdOfTranslation(it) }
            val custom = customId?.let { id ->
              AnimeStreamResolver.customSourceProvider?.invoke()?.firstOrNull { it.id == id }
            }
            if (custom != null) {
              AnimeStreamResolver.fetchCustomAnimeTranslations(custom, shikimoriId, title, kpId)
            } else emptyList()
          } else {
            AnimeStreamResolver.fetchSourceMedia(shikimoriId, title, srcType)
          }
        }.getOrDefault(emptyList())
        if (fetched.isEmpty()) return@launch
        hd.kinoshka.app.data.model.AnimeCatalogStore.put(shikimoriId, kpId, emptyList(), fetched)
        withContext(Dispatchers.Main) {
          if (activity.isFinishing || activity.isDestroyed) return@withContext
          if (launchGen != activity.nativeLaunchGeneration) return@withContext
          val eps = fetched.firstOrNull { it.translationId == currentTr }?.episodes
            ?: fetched.firstOrNull()?.episodes.orEmpty()
          activity.featureViewModel.setAnimeSeasons(emptyList(), null)
          activity.featureViewModel.onAnimeSeasonSelected = null
          activity.featureViewModel.setAnimeData(eps, fetched, currentEp, currentTr, qualities, currentQ)
        }
      }
    }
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

  }

