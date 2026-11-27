package app.marlboroadvance.mpvex.ui.player

import android.content.Context
import android.util.AttributeSet

import android.view.KeyCharacterMap
import android.view.KeyEvent
import app.marlboroadvance.mpvex.preferences.AdvancedPreferences
import app.marlboroadvance.mpvex.preferences.AudioPreferences
import app.marlboroadvance.mpvex.preferences.DecoderPreferences
import app.marlboroadvance.mpvex.preferences.PlayerPreferences
import app.marlboroadvance.mpvex.preferences.SubtitlesPreferences
import app.marlboroadvance.mpvex.domain.anime4k.Anime4KManager
import `is`.xyz.mpv.BaseMPVView
import `is`.xyz.mpv.KeyMapping
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.reflect.KProperty

/**
 * Monitors frame drops to detect when shaders cause performance issues.
 * When excessive drops are detected, downgrades shader quality
 * and emits warnings via callbacks (temporary + permanent).
 */
class ShaderPerformanceMonitor(
  private val decoderPreferences: DecoderPreferences,
  private val anime4kManager: Anime4KManager,
  private val onWarning: (String) -> Unit,
  private val onPermanentWarning: (String?) -> Unit,
) {
  private var lastFrameDropCheck = 0L
  private var frameDropCount = 0L
  private var consecutiveBadIntervals = 0
  private val INTERVAL_MS = 2500L
  private val DROPS_PER_SEC_THRESHOLD = 10
  private var lastDowngradeTime = 0L

  fun checkPerformance(dropCount: Long) {
    val now = System.currentTimeMillis()
    if (lastFrameDropCheck == 0L) {
      lastFrameDropCheck = now
      frameDropCount = dropCount
      return
    }
    val elapsed = now - lastFrameDropCheck
    if (elapsed < INTERVAL_MS) return
    val dropsTotal = dropCount - frameDropCount
    val dropsPerSec = (dropsTotal * 1000.0 / elapsed).toInt()
    frameDropCount = dropCount
    lastFrameDropCheck = now

    // With Anime4K OFF the drops cannot come from shaders — a seek alone spikes mpv's
    // cumulative drop counters, and without this gate every seek showed the
    // "Шейдеры перегружают устройство" toast to users who never enabled shaders.
    // Checked after the interval gate so the pref read stays off the per-tick hot path.
    if (decoderPreferences.anime4kMode.get() == "OFF") return

    if (dropsPerSec <= DROPS_PER_SEC_THRESHOLD) {
      consecutiveBadIntervals = 0
      return
    }

    consecutiveBadIntervals++
    onWarning("Шейдеры перегружают устройство: $dropsPerSec пропусков/с")
    // Need 2 consecutive bad intervals before reacting (debounce)
    if (consecutiveBadIntervals < 2) return

    // Cooldown: don't downgrade more than once every 10 seconds
    if (now - lastDowngradeTime < 10_000) return
    lastDowngradeTime = now

    val currentModeStr = decoderPreferences.anime4kMode.get()
    if (currentModeStr == "OFF") return
    val currentQualityStr = decoderPreferences.anime4kQuality.get()
    val newQuality: String
    val warningMsg: String
    when (currentQualityStr) {
      "HIGH" -> { newQuality = "BALANCED"; warningMsg = "Шейдеры тормозят на HIGH. Снижено до BALANCED" }
      "BALANCED" -> { newQuality = "FAST"; warningMsg = "Шейдеры тормозят на BALANCED. Снижено до FAST" }
      "FAST" -> {
        newQuality = "FAST"
        decoderPreferences.anime4kMode.set("OFF")
        onWarning("Шейдеры не справляются даже на FAST. Отключены")
        onPermanentWarning("Устройство не тянет Anime4K. Шейдеры отключены.")
        return
      }
      else -> return
    }
    decoderPreferences.anime4kQuality.set(newQuality)
    onWarning("$warningMsg. Применится при следующем запуске плеера")
  }

  fun reset() {
    lastFrameDropCheck = 0L
    frameDropCount = 0L
    consecutiveBadIntervals = 0
    lastDowngradeTime = 0L
  }
}

class LegacyMPVView(
  context: Context,
  attributes: AttributeSet,
) : BaseMPVView(context, attributes),
  KoinComponent {
  private val audioPreferences: AudioPreferences by inject()
  private val playerPreferences: PlayerPreferences by inject()
  private val decoderPreferences: DecoderPreferences by inject()
  private val advancedPreferences: AdvancedPreferences by inject()
  private val subtitlesPreferences: SubtitlesPreferences by inject()
  private val anime4kManager: Anime4KManager by inject()

  var isExiting = false

  fun getVideoOutAspect(): Double? {
    // Try to get aspect from video-params/aspect first
    val rawAspect = MPVLib.getPropertyDouble("video-params/aspect")
    val rotate = MPVLib.getPropertyInt("video-params/rotate") ?: 0

    // If aspect is not available or 0, calculate from width and height
    val finalAspect = if (rawAspect == null || rawAspect < 0.001) {
      val width = runCatching {
        MPVLib.getPropertyInt("width") ?: MPVLib.getPropertyInt("video-params/w") ?: 0
      }.getOrDefault(0)

      val height = runCatching {
        MPVLib.getPropertyInt("height") ?: MPVLib.getPropertyInt("video-params/h") ?: 0
      }.getOrDefault(0)

      if (width > 0 && height > 0) {
        width.toDouble() / height.toDouble()
      } else {
        null
      }
    } else {
      rawAspect
    }

    return finalAspect?.let { aspect ->
      if (aspect <= 0.001) {
        return null
      }
      val isRotated = (rotate % 180 == 90)
      val correctedAspect = if (isRotated) 1.0 / aspect else aspect
      correctedAspect
    }
  }

  class TrackDelegate(
    private val name: String,
  ) {
    operator fun getValue(
      thisRef: Any?,
      property: KProperty<*>,
    ): Int {
      val v = MPVLib.getPropertyString(name)
      // we can get null here for "no" or other invalid value
      return v?.toIntOrNull() ?: -1
    }

    operator fun setValue(
      thisRef: Any?,
      property: KProperty<*>,
      value: Int,
    ) {
      if (value == -1) MPVLib.setPropertyString(name, "no") else MPVLib.setPropertyInt(name, value)
    }
  }

  var sid: Int by TrackDelegate("sid")
  var secondarySid: Int by TrackDelegate("secondary-sid")
  var aid: Int by TrackDelegate("aid")

  override fun initOptions() {
    MpvOptionSetup(
      context = context,
      decoderPreferences = decoderPreferences,
      playerPreferences = playerPreferences,
      advancedPreferences = advancedPreferences,
      audioPreferences = audioPreferences,
      subtitlesPreferences = subtitlesPreferences,
      anime4kManager = anime4kManager,
      setOption = { name, value -> MPVLib.setOptionString(name, value) },
      setVo = { setVo(it) },
      command = { args -> MPVLib.command(*args) },
    ).applyPreInit()
  }

  override fun observeProperties() {
    for ((name, format) in observedProps) MPVLib.observeProperty(name, format)
  }

  override fun postInitOptions() {
    MpvOptionSetup(
      context = context,
      decoderPreferences = decoderPreferences,
      playerPreferences = playerPreferences,
      advancedPreferences = advancedPreferences,
      audioPreferences = audioPreferences,
      subtitlesPreferences = subtitlesPreferences,
      anime4kManager = anime4kManager,
      setOption = { name, value -> MPVLib.setOptionString(name, value) },
      setVo = { setVo(it) },
      command = { args -> MPVLib.command(*args) },
    ).applyPostInit()
  }

  @Suppress("ReturnCount", "DEPRECATION")
  fun onKey(event: KeyEvent): Boolean {
    if (event.action == KeyEvent.ACTION_MULTIPLE || KeyEvent.isModifierKey(event.keyCode)) {
      return false
    }

    var mapped = KeyMapping[event.keyCode]
    if (mapped == null) {
      // Fallback to produced glyph
      if (!event.isPrintingKey) {
        return false
      }

      val ch = event.unicodeChar
      if (ch.and(KeyCharacterMap.COMBINING_ACCENT) != 0) {
        return false // dead key
      }
      mapped = ch.toChar().toString()
    }

    if (event.repeatCount > 0) {
      return true
    }

    val mod: MutableList<String> = mutableListOf()
    event.isShiftPressed && mod.add("shift")
    event.isCtrlPressed && mod.add("ctrl")
    event.isAltPressed && mod.add("alt")
    event.isMetaPressed && mod.add("meta")

    val action = if (event.action == KeyEvent.ACTION_DOWN) "keydown" else "keyup"
    mod.add(mapped)
    MPVLib.command(action, mod.joinToString("+"))

    return true
  }

  private val observedProps =
    mapOf(
      "pause" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
      "paused-for-cache" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
      "video-params/aspect" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
      "video-params/w" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
      "video-params/h" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
      "vo-drop-frame-count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
      "frame-drop-count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
      "eof-reached" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
      "user-data/mpvex/show_text" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/toggle_ui" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/show_panel" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/set_button_title" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/reset_button_title" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/toggle_button" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/seek_by" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/seek_to" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/seek_by_with_text" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/seek_to_with_text" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
      "user-data/mpvex/software_keyboard" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
    )

}
