package app.marlboroadvance.mpvex.ui.player

import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC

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
}
