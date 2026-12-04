package app.marlboroadvance.mpvex.ui.player

import android.util.Log
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.diagnostics.AppDiagnostics
import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import hd.kinoshka.app.data.source.StreamProxyConfig
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Quality ladder helpers shared by QOM switching, source fallback and the auto watchdog. */
class KinoQualityController(
  private val activity: PlayerActivity,
) {
  fun isPlayableStreamUrl(url: String): Boolean =
    url.startsWith("http") || url.startsWith("edl://")

  fun autoQualityRungUrl(stream: AnimeMediaStream): String =
    QUALITY_PREFERENCE_DESC.firstNotNullOfOrNull { q ->
      stream.qualities[q]?.takeIf(::isPlayableStreamUrl)
    }
      // Collaps/master ladders may expose real heights like 530p/270p that are not in the
      // standard preference list. Pick the highest remaining concrete rung instead of
      // falling back to the unparseable provider master.
      ?: stream.qualities.entries
        .filter { it.key != "Auto" }
        .sortedByDescending { it.key.removeSuffix("p").toIntOrNull() ?: 0 }
        .firstOrNull { isPlayableStreamUrl(it.value) }
        ?.value
      ?: stream.url

  fun autoPlaybackUrl(stream: AnimeMediaStream): String =
    if (stream.qualities.values.any { it.startsWith("edl://") }) autoQualityRungUrl(stream)
    else stream.url

  fun orderedConcreteQualities(qualities: Map<String, String>): List<Pair<String, String>> =
    qualities.entries
      .filter { it.key != "Auto" }
      .sortedByDescending { it.key.removeSuffix("p").toIntOrNull() ?: 0 }
      .map { it.key to it.value }

  fun updateAutoRungHint(qualities: Map<String, String>, playingUrl: String?) {
    val rung = playingUrl?.let { url -> qualities.entries.firstOrNull { it.value == url }?.key }
    activity.featureViewModel.setAutoQualityRungHint(rung)
  }

  fun qualityUrlFor(stream: AnimeMediaStream, quality: String): String? =
    when {
      quality == "Auto" -> autoQualityRungUrl(stream).takeIf { it.isNotBlank() }
      else -> stream.qualities[quality]?.takeIf(::isPlayableStreamUrl)
        ?: stream.url.takeIf { it.isNotBlank() }
    }

  fun isQualityRungPlaying(stream: AnimeMediaStream, quality: String): Boolean {
    val targetUrl = qualityUrlFor(stream, quality) ?: return false
    val targetPath = targetUrl.substringBefore('?')
    activity.currentPlayingUrl?.let { playing ->
      if (playing == targetUrl || playing.substringBefore('?') == targetPath) return true
    }
    val playingNow = mpvPlayingUrl() ?: return false
    return playingNow.substringBefore('?') == targetPath
  }

  // ============ Track-list helpers for the seamless switch and the Auto watchdog ============

  internal fun mpvTracks(type: String? = null): List<MpvTrackSnapshot> {
    val count = runCatching { MPVLib.getPropertyInt("track-list/count") }.getOrNull() ?: return emptyList()
    val result = ArrayList<MpvTrackSnapshot>(count)
    for (i in 0 until count) {
      val trackType = MPVLib.getPropertyString("track-list/$i/type") ?: continue
      if (type != null && trackType != type) continue
      val id = MPVLib.getPropertyInt("track-list/$i/id") ?: continue
      val filename = MPVLib.getPropertyString("track-list/$i/external-filename")
      val selected = MPVLib.getPropertyBoolean("track-list/$i/selected") ?: false
      result.add(MpvTrackSnapshot(trackType, id, filename, selected))
    }
    return result
  }

  internal fun mpvVideoTracks(): List<MpvTrackSnapshot> = mpvTracks("video")

  fun isVideoTrackSelectedByUrl(url: String): Boolean =
    mpvVideoTracks().any { it.filename == url && it.selected }

  /** Убирает НЕ выбранный видео-трек, добавленный для [url] (зачистка зависших переключений). */
  fun removeVideoTrackByUrl(url: String) {
    for (track in mpvVideoTracks()) {
      if (track.filename != url || track.selected) continue
      runCatching { MPVLib.command("video-remove", track.id.toString()) }
    }
  }

  /**
   * После успешного переключения выбрасывает все не выбранные треки, добавленные извне
   * (external-filename != null). "video-add" HLS добавляет вместе с видео-треком и внешний
   * аудио-трек: если оставить его — demuxer старого варианта останется жив и продолжит
   * качать сегменты уже ненужного качества впустую.
   */
  fun sweepUnselectedExternalTracks() {
    for (track in mpvTracks()) {
      if (track.selected || track.filename == null) continue
      val command = when (track.type) {
        "video" -> "video-remove"
        "audio" -> "audio-remove"
        "sub" -> "sub-remove"
        else -> continue
      }
      runCatching { MPVLib.command(command, track.id.toString()) }
    }
  }

  /** Что mpv играет прямо сейчас: external-filename выбранного видео-трека, иначе "path"
   *  главного файла (только http — локальные файлы к лестнице качеств не относятся). */
  fun mpvPlayingUrl(): String? {
    // EDL is the actual loaded path; its selected track's filename is only the inner video
    // playlist and would never match the EDL rung in the quality ladder.
    runCatching { MPVLib.getPropertyString("path") }.getOrNull()
      ?.takeIf { it.startsWith("edl://") }?.let { return it }
    mpvTracks("video").firstOrNull { it.selected && it.filename != null }?.let { return it.filename }
    return runCatching { MPVLib.getPropertyString("path") }.getOrNull()?.takeIf { it.startsWith("http") }
  }

  // ==================== Бесшовная смена качества (как на YouTube) ====================
  //
  // Новый рунг добавляется ВТОРОЙ видео-дорожкой ("video-add <url> cached"): mpv сразу
  // переключает видео на неё, а мы точным seek'ом ставим новый demuxer на текущую позицию —
  // картинка доигрывает старый вариант, пока открывается новый, без перезагрузки файла.
  // Если вариант так и не открылся (мёртвый токен CDN), тихий откат на обычную перезагрузку.
  // ВАЖНО: "video-add" открывает рунг по сети и блокирует вызывающий поток до конца
  // демuxer-open (на медленном CDN — до ~7 с), поэтому выполняется строго вне главного потока.

  /**
   * Бесшовная смена качества. Возвращает false, когда путь невозможен (мёртвое ядро, файл ещё
   * не открыт) — вызывающий делает обычный loadfile replace. Если рунг [quality] уже играет,
   * возвращает true без действий: повторный выбор того же качества (в т.ч. Auto·720 → 720 и
   * выбор после ресолва с новым токеном) не должен перезапускать видео.
   */
  fun switchQualitySeamlessly(stream: AnimeMediaStream, quality: String): Boolean {
    if (activity.mpvCoreDead) return false
    val targetUrl = qualityUrlFor(stream, quality) ?: return false
    // mpv EDL is a composite of two HLS streams; video-add treats it as a single external
    // track and never switches the picture (live report: 360p selected, video stayed 720p).
    // Force the ordinary reload path for EDL qualities.
    if (targetUrl.startsWith("edl://")) return false
    if (isQualityRungPlaying(stream, quality)) return true
    if (MPVLib.getPropertyDouble("time-pos") == null) return false // файл ещё не открылся в mpv

    Log.i(PlayerActivity.TAG, "Seamless quality switch to $quality")
    AppDiagnostics.event("seamless quality switch to $quality")
    // The main track may have been loaded through the Rust loopback proxy, so
    // mpv no longer carries the CDN headers. The extra video track is added
    // directly from the original URL and needs them back.
    if (stream.headers.isNotEmpty()) {
      activity.applyHttpHeaders(stream.headers)
      MPVLib.setPropertyString(
        "http-proxy",
        StreamProxyConfig.mpvProxyFor(targetUrl),
      )
    }
    // Зачистка зависшего трека от предыдущего незавершённого переключения выполняется в фоновой
    // корутине (video-remove тоже ходит в mpv-ядро).
    val cleanupUrl = activity.pendingSeamlessQualityUrl
    activity.pendingSeamlessQualityUrl = targetUrl
    activity.currentPlayingUrl = targetUrl
    activity.seamlessSwitchJob?.cancel()
    activity.seamlessSwitchJob = activity.lifecycleScope.launch(Dispatchers.Default) {
      cleanupUrl?.let { removeVideoTrackByUrl(it) }
      // Блокирующий сетевой open — только вне главного потока, иначе ANR (видео и UI замирают).
      // Флаг "cached" в этой сборке mpv добавляет дорожку и СРАЗУ переключает видео на неё.
      // Но свежий demuxer никогда не перематывается к позиции воспроизведения (refresh-seek для
      // видео подавлен через after_seek=true у нового demuxer), а HLS-поток читается
      // последовательно: без перемотки demuxer полз бы от нуля к текущей позиции, замораживая
      // картинку на десятки секунд при живом аудио. Глобальный seek двигает demuxer'ы всех
      // выбранных внешних треков, включая только что добавленный. Флаг "exact" обязателен:
      // обычный seek садится на keyframe до ~5 с позади цели (GOP у Aniliberty редкий), аудио
      // остаётся у цели — mpv держит звук ("delaying audio start") и прокручивает просмотренное.
      runCatching { MPVLib.command("video-add", targetUrl, "cached") }
      if (mpvVideoTracks().any { it.filename == targetUrl }) {
        // Аудио переключаем на новый рунг вместе с видео: mpv синхронизирует видео ПО аудио
        // (аудио = мастер-часы). Если аудио остаётся на старом demuxer'е, то пропуск одного
        // сегмента (TLS-сбой, Packet corrupt) рвёт его PTS ("Invalid audio PTS") — mpv делает
        // reset и видео форсажем догоняет аудио-мастер: рассинхрон и ускорение картинки.
        // Плюс оставшись без выбранных треков, старый demuxer перестаёт качать сегменты.
        // Меняем только если у основного файла один аудио-трек или уже выбран внешний
        // (иначе можно потерять пользовательский дубляж из многоголосого файла).
        val audioTracks = mpvTracks("audio")
        val selectedAudio = audioTracks.firstOrNull { it.selected }
        if (selectedAudio != null && (selectedAudio.filename != null || audioTracks.count { it.filename == null } == 1)) {
          val newAudio = audioTracks.lastOrNull { it.filename == targetUrl }
          if (newAudio != null && !newAudio.selected) {
            runCatching { MPVLib.setPropertyString("aid", newAudio.id.toString()) }
          }
        }
        val pos = MPVLib.getPropertyDouble("time-pos")
        if (pos != null && pos > 0) {
          runCatching { MPVLib.command("seek", pos.toString(), "absolute+exact") }
        }
      }

      val startTime = System.currentTimeMillis()
      var settled = false
      while (isActive && System.currentTimeMillis() - startTime < 10_000) {
        kotlinx.coroutines.delay(150)
        // Переключение вытеснено (новый файл/новый рунг) — коммитить нечего.
        if (activity.pendingSeamlessQualityUrl != targetUrl) return@launch
        if (isVideoTrackSelectedByUrl(targetUrl)) {
          settled = true
          break
        }
      }
      if (settled) {
        // Новый рунг играет — старые внешние треки можно выбросить (mpv сам их не удаляет,
        // а наложенные незавершённые переключения оставляли по дорожке каждая).
        sweepUnselectedExternalTracks()
        activity.pendingSeamlessQualityUrl = null
      } else if (activity.pendingSeamlessQualityUrl == targetUrl) {
        // Вариант не открылся за 10 с (мёртвый токен): тихий откат на обычную перезагрузку.
        Log.w(PlayerActivity.TAG, "Seamless switch to $quality did not settle — falling back to reload")
        AppDiagnostics.event("seamless switch fallback to reload")
        removeVideoTrackByUrl(targetUrl)
        activity.pendingSeamlessQualityUrl = null
        val pos = MPVLib.getPropertyDouble("time-pos")
        withContext(Dispatchers.Main) {
          activity.pendingSeekPosition = pos
          activity.beginTrackedStreamLoad(retry = { switchQualityWithReload(stream, quality) })
          activity.mpvLoadFile(targetUrl, "replace")
        }
      }
    }
    return true
  }

  /**
   * Watches playback while the quality selector is on "Auto": three consecutive 2s samples with
   * under ~1.5s of buffered-ahead video mean the network can't sustain the current variant, so
   * step one rung down the ladder (position preserved via pendingSeekPosition). A concrete user
   * choice disables the watchdog until Auto is picked again.
   */
  fun startAutoQualityWatchdog() {
    activity.qualityWatchdogJob?.cancel()
    activity.autoStallStrikes = 0
    activity.qualityWatchdogJob = activity.lifecycleScope.launch {
      while (isActive) {
        kotlinx.coroutines.delay(2000)
        if (activity.featureViewModel.currentAnimeQualityId.value != "Auto") continue
        val stream = activity.currentAnimeStream ?: continue
        val ladder = orderedConcreteQualities(stream.qualities)
        if (ladder.size < 2) continue
        val pos = MPVLib.getPropertyDouble("time-pos") ?: continue
        if (pos <= 0) continue // still opening the file
        val cacheAhead = (MPVLib.getPropertyDouble("demuxer-cache-time") ?: 0.0) - pos
        activity.autoStallStrikes = if (cacheAhead < 1.5) activity.autoStallStrikes + 1 else 0
        if (activity.autoStallStrikes < 3) continue
        activity.autoStallStrikes = 0
        // Рунг ищем и по учёту, и по факту mpv (путь без query): устаревший currentPlayingUrl
        // давал idx<0 и молча отключал авто-деградацию.
        val currentUrl = activity.currentPlayingUrl
        val playingPath = mpvPlayingUrl()?.substringBefore('?')
        val idx = ladder.indexOfFirst { pair ->
          pair.second == currentUrl || pair.second.substringBefore('?') == playingPath
        }
        if (idx < 0) continue
        val next = ladder.getOrNull(idx + 1) ?: run {
          Log.i(PlayerActivity.TAG, "Auto watchdog: already at the lowest quality (${ladder.last().first})")
          // Bottom rung still stalls: another dub/provider is the last automatic remedy.
          activity.tryAlternativeQomSource()
          return@launch
        }
        Log.i(PlayerActivity.TAG, "Auto watchdog: ${ladder[idx].first} stalls, stepping down to ${next.first}")
        activity.featureViewModel.setAutoQualityRungHint(next.first)
        if (!switchQualitySeamlessly(stream, next.first)) {
          activity.pendingSeekPosition = MPVLib.getPropertyDouble("time-pos")
          activity.currentPlayingUrl = next.second
          activity.mpvLoadFile(next.second, "replace")
        }
      }
    }
  }

  fun performQomQualitySwitch(quality: String) {
    val activeStream = activity.qomActiveStream ?: activity.currentAnimeStream ?: return
    if (quality != "Auto" && isQualityRungPlaying(activeStream, quality)) {
      UserStateStore(activity).setPreferredQuality(quality)
      activity.featureViewModel.setAnimeData(
        emptyList(),
        activity.featureViewModel.animeTranslations.value,
        null,
        activity.featureViewModel.currentAnimeTranslationId.value,
        activeStream.qualities,
        quality,
      )
      return
    }
    activity.pendingSeekPosition = null
    UserStateStore(activity).setPreferredQuality(quality)
    val effectiveQuality = quality.takeIf { it != "Auto" && activeStream.qualities.containsKey(it) } ?: "Auto"
    val url = qualityUrlFor(activeStream, effectiveQuality) ?: return
    activity.applyHttpHeaders(activeStream.headers)
    activity.featureViewModel.setAnimeData(
      emptyList(),
      activity.featureViewModel.animeTranslations.value,
      null,
      activity.featureViewModel.currentAnimeTranslationId.value,
      activeStream.qualities,
      effectiveQuality,
    )
    activity.updateAutoRungHint(activeStream.qualities, url)
    startAutoQualityWatchdog()
    activity.resetStreamLoadRetries()
    if (switchQualitySeamlessly(activeStream, effectiveQuality)) return
    activity.pendingSeekPosition = MPVLib.getPropertyDouble("time-pos") ?: 0.0
    activity.currentPlayingUrl = url
    activity.beginTrackedStreamLoad(retry = {
      performQomQualitySwitch(quality)
    })
    activity.mpvLoadFile(url, "replace")
  }

  fun switchQualityWithReload(stream: AnimeMediaStream, quality: String) {
    val targetUrl = qualityUrlFor(stream, quality) ?: return
    activity.pendingSeekPosition = MPVLib.getPropertyDouble("time-pos")
    activity.currentPlayingUrl = targetUrl
    activity.beginTrackedStreamLoad(retry = { switchQualityWithReload(stream, quality) })
    activity.mpvLoadFile(targetUrl, "replace")
  }

}

/**
 * Снимок дорожек mpv через поиндексные чтения свойств (тот же путь, что и в
 * TrackSelector). Ключ track-list — "external-filename": поля "file" в track-list НЕТ,
 * поэтому прежний вариант на getPropertyNode("track-list") с map["file"] никогда не
 * совпадал и каждое переключение по таймауту откатывалось на полную перезагрузку.
 */
internal class MpvTrackSnapshot(val type: String, val id: Int, val filename: String?, val selected: Boolean)
