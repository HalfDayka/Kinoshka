package app.marlboroadvance.mpvex.ui.player

import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import hd.kinoshka.app.player.KinoMpvLib as MPVLib

/** Quality ladder helpers shared by QOM switching, source fallback and the auto watchdog. */
class KinoQualityController(
  private val activity: PlayerActivity,
) {
  fun isPlayableStreamUrl(url: String): Boolean =
    url.startsWith("http") || url.startsWith("edl://")

  fun autoQualityRungUrl(stream: AnimeMediaStream): String =
    QUALITY_PREFERENCE_DESC.firstNotNullOfOrNull { q ->
      stream.qualities[q]?.takeIf(::isPlayableStreamUrl)
    } ?: stream.url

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
    val playingNow = activity.mpvPlayingUrl() ?: return false
    return playingNow.substringBefore('?') == targetPath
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
    activity.startAutoQualityWatchdog()
    activity.resetStreamLoadRetries()
    if (activity.switchQualitySeamlessly(activeStream, effectiveQuality)) return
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
