package app.marlboroadvance.mpvex.ui.player

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import hd.kinoshka.app.R
import app.marlboroadvance.mpvex.preferences.PlayerPreferences
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private const val PIP_INTENTS_FILTER = "pip_action"
private const val PIP_INTENT_ACTION = "pip_action_code"
private const val PIP_PLAY = 1
private const val PIP_PAUSE = 2
private const val PIP_REWIND = 3
private const val PIP_FORWARD = 4

class MPVPipHelper(
  private val activity: AppCompatActivity,
  private val mpvView: MPVView,
) : KoinComponent {
  private val playerPreferences: PlayerPreferences by inject()
  private var pipReceiver: BroadcastReceiver? = null

  /**
   * mpv property reads wait for the core, and onStart/dimension callbacks run
   * on the main thread. Read them on a private worker and apply the params on
   * the main thread once the value (or null) is known.
   */
  private val paramsExecutor =
    Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "kino-pip-params").apply { isDaemon = true }
    }
  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile
  private var lastAspectRatio: Rational? = null

  /** Cached pause state; actions must not read mpv on the main thread. */
  @Volatile
  private var lastIsPlaying = true

  /** panscan до входа в PiP; меняется только если система не дала нужный aspect. */
  private var prePipPanscan: Double? = null

  fun onPictureInPictureModeChanged(isInPipMode: Boolean, config: Configuration? = null) {
    Log.i("MPVPipHelper", "onPictureInPictureModeChanged inPip=$isInPipMode")
    if (isInPipMode) {
      // Запоминаем исходное значение только при первом входе: повторный
      // колбэк (например, после смены конфигурации) не должен запомнить
      // уже включённый нами panscan=1.
      if (prePipPanscan == null) {
        prePipPanscan = runCatching { MPVLib.getPropertyDouble("panscan") }.getOrNull()
      }
      // Всегда заполняем окно кадром. На Pixel система может навязать ~2:1
      // даже для 16:9, а SurfaceView на первом кадре иногда сохраняет
      // полноэкранный прямоугольник — из-за этого появлялись чёрные полосы.
      // panscan=1 убирает и то, и другое; при совпадении aspect он ничего
      // не обрезает.
      runCatching { MPVLib.setPropertyDouble("panscan", 1.0) }
      val windowAspect = config
        ?.takeIf { it.screenWidthDp > 0 && it.screenHeightDp > 0 }
        ?.let { it.screenWidthDp.toFloat() / it.screenHeightDp }
      Log.i(
        "MPVPipHelper",
        "PiP fill panscan=1.0 windowAspect=$windowAspect videoAspect=${lastAspectRatio?.toFloat()}",
      )
      registerPipReceiver()
      // SurfaceView в PiP не всегда пересчитывает размер сам: без явного
      // requestLayout видео остаётся в полноэкранном прямоугольнике и
      // получает полосы по краям.
      mpvView.post {
        mpvView.requestLayout()
        mpvView.invalidate()
      }
    } else {
      prePipPanscan?.let { runCatching { MPVLib.setPropertyDouble("panscan", it) } }
      prePipPanscan = null
      unregisterPipReceiver()
    }
  }

  @Suppress("UnspecifiedRegisterReceiverFlag")
  private fun registerPipReceiver() {
    // onPictureInPictureModeChanged(true) can be delivered more than once
    // (for example after a configuration change inside PiP); never leak the
    // previous receiver.
    unregisterPipReceiver()
    pipReceiver =
      object : BroadcastReceiver() {
        override fun onReceive(
          context: Context?,
          intent: Intent?,
        ) {
          val action = intent?.getIntExtra(PIP_INTENT_ACTION, 0) ?: 0
          // mpv reads/commands stay off the main thread.
          paramsExecutor.execute {
            // Precise seek for short videos or when the preference is on.
            val duration = MPVLib.getPropertyDouble("duration") ?: 0.0
            val shouldUsePreciseSeeking = playerPreferences.usePreciseSeeking.get() || duration < 120
            val seekMode = if (shouldUsePreciseSeeking) "absolute+exact" else "absolute+keyframes"
            val current = MPVLib.getPropertyDouble("time-pos") ?: 0.0
            when (action) {
              PIP_PLAY -> MPVLib.setPropertyBoolean("pause", false)
              PIP_PAUSE -> MPVLib.setPropertyBoolean("pause", true)
              PIP_REWIND -> MPVLib.command(
                "seek",
                SeekPolicy.clampTarget(current - 10.0, duration).toString(),
                seekMode,
              )
              PIP_FORWARD -> MPVLib.command(
                "seek",
                SeekPolicy.clampTarget(current + 10.0, duration).toString(),
                seekMode,
              )
            }
            updatePictureInPictureParams()
          }
        }
      }

    val filter = IntentFilter(PIP_INTENTS_FILTER)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      activity.registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
      activity.registerReceiver(pipReceiver, filter)
    }
  }

  private fun unregisterPipReceiver() {
    pipReceiver?.let {
      runCatching { activity.unregisterReceiver(it) }
      pipReceiver = null
    }
  }

  fun updatePictureInPictureParams(retries: Int = 6) {
    if (hd.kinoshka.app.util.isTvDevice(activity)) return
    if (activity.isFinishing || activity.isDestroyed) return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

    paramsExecutor.execute {
      val ratio = readVideoAspectRatio()
      val isPlaying = MPVLib.getPropertyBoolean("pause") == false
      mainHandler.post {
        if (activity.isFinishing || activity.isDestroyed) return@post
        // Не затираем уже известный aspect на время загрузки следующего видео:
        // auto-PiP успевает прочитать params раньше, чем mpv отдаст новые.
        if (ratio != null) lastAspectRatio = ratio
        lastIsPlaying = isPlaying
        val params = buildPipParams()
        runCatching { activity.setPictureInPictureParams(params) }
          .onFailure { Log.w("MPVPipHelper", "Failed to update PiP params", it) }
      }
      // Иногда video-params/aspect появляется позже, а отдельного observer
      // для него нет (локальные файлы, быстрый auto-PiP). Несколько коротких
      // повторов гарантируют, что params получат реальный aspect.
      if (ratio == null && retries > 0) {
        Thread.sleep(250L)
        updatePictureInPictureParams(retries - 1)
      }
    }
  }

  private fun buildPipParams(): PictureInPictureParams =
    PictureInPictureParams
      .Builder()
      .apply {
        lastAspectRatio?.let { aspectRatio ->
          setAspectRatio(aspectRatio)
          Log.i("MPVPipHelper", "PiP params aspect=$aspectRatio")
          // sourceRectHint намеренно не ставим: система использует его как
          // стартовый прямоугольник и иногда фиксирует окно по аспекту
          // полноэкранного view (2.17:1), из-за чего 16:9 видео получало
          // чёрные полосы по краям. Без hint окно строится строго по aspect.
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          // Explicit entry in PlayerActivity.onUserLeaveHint reads the current
          // video aspect right before entering. System auto-enter reuses the
          // last params and can open a 21:9 video in the previous 16:9 window.
          setAutoEnterEnabled(false)
          // seamless resize на Pixel 9 Pro/Android 15 оставляет окно в
          // пропорциях полноэкранной Activity (2.17:1), игнорируя aspect видео.
          setSeamlessResizeEnabled(false)
        }

        setActions(createPipActions())
      }.build()

  /** Deterministic inspection for instrumentation tests. */
  @androidx.annotation.VisibleForTesting
  internal fun buildPipParamsForTest(): PictureInPictureParams = buildPipParams()

  /** Blocking MPV reads: only call from [paramsExecutor]. */
  private fun readVideoAspectRatio(): Rational? {
    val aspect = resolvePipAspect(
      override = null,
      paramsAspect = MPVLib.getPropertyDouble("video-params/aspect"),
      codedWidth = MPVLib.getPropertyInt("video-params/w") ?: 0,
      codedHeight = MPVLib.getPropertyInt("video-params/h") ?: 0,
      outWidth = MPVLib.getPropertyInt("video-out-params/dw") ?: 0,
      outHeight = MPVLib.getPropertyInt("video-out-params/dh") ?: 0,
      rotate = MPVLib.getPropertyInt("video-params/rotate") ?: 0,
    ) ?: return null
    return Rational((aspect * 10000).roundToInt(), 10000)
  }

  private fun createPipActions(): List<RemoteAction> {
    val isPlaying = lastIsPlaying

    return listOf(
      createRemoteAction("rewind", android.R.drawable.ic_media_rew, PIP_REWIND),
      if (isPlaying) {
        createRemoteAction("pause", R.drawable.baseline_pause_24, PIP_PAUSE)
      } else {
        createRemoteAction("play", R.drawable.baseline_play_arrow_24, PIP_PLAY)
      },
      createRemoteAction("forward", android.R.drawable.ic_media_ff, PIP_FORWARD),
    )
  }

  private fun createRemoteAction(
    title: String,
    @DrawableRes icon: Int,
    actionCode: Int,
  ): RemoteAction {
    val intent =
      Intent(PIP_INTENTS_FILTER).apply {
        putExtra(PIP_INTENT_ACTION, actionCode)
        setPackage(activity.packageName)
      }

    val pendingIntent =
      PendingIntent.getBroadcast(
        activity,
        actionCode,
        intent,
        PendingIntent.FLAG_IMMUTABLE,
      )

    return RemoteAction(
      Icon.createWithResource(activity, icon),
      title,
      title,
      pendingIntent,
    )
  }

  fun enterPipMode(): Boolean {
    if (hd.kinoshka.app.util.isTvDevice(activity)) return false
    if (activity.isFinishing || activity.isDestroyed || activity.isInPictureInPictureMode) return false
    return runCatching {
      // Синхронно дочитываем aspect перед входом: если нажать PiP сразу после
      // запуска, updatePictureInPictureParams ещё не успевает и окно открывалось
      // 16:9 с чёрными полосами, а не по пропорциям видео.
      lastAspectRatio = readVideoAspectRatio() ?: lastAspectRatio
      lastIsPlaying = MPVLib.getPropertyBoolean("pause") == false
      val entered = activity.enterPictureInPictureMode(buildPipParams())
      Log.i(
        "MPVPipHelper",
        "enterPictureInPictureMode -> $entered (alreadyInPip=${activity.isInPictureInPictureMode}, " +
          "aspect=${lastAspectRatio})",
      )
      entered
    }.onFailure {
      Log.e("MPVPipHelper", "Failed to enter PiP mode", it)
    }.getOrDefault(false)
  }

  fun onStop() {
    unregisterPipReceiver()
  }
}

/**
 * Aspect for the PiP window, from MPV properties.
 *
 * `video-out-params/dw/dh` is a display rect and already contains the
 * letterbox/pillarbox that showed up as black bars in PiP, so it is only a
 * last-resort fallback. The real display aspect (`video-params/aspect`), the
 * coded frame, or an explicit aspect override win.
 */
internal fun resolvePipAspect(
  override: Double?,
  paramsAspect: Double?,
  codedWidth: Int,
  codedHeight: Int,
  outWidth: Int,
  outHeight: Int,
  rotate: Int,
): Float? {
  val raw =
    when {
      override != null && override > 0.001 -> override
      paramsAspect != null && paramsAspect > 0.001 -> paramsAspect
      codedWidth > 0 && codedHeight > 0 -> codedWidth.toDouble() / codedHeight
      outWidth > 0 && outHeight > 0 -> outWidth.toDouble() / outHeight
      else -> return null
    }
  val oriented = if (rotate % 180 == 90) 1.0 / raw else raw
  // Android PiP supports 1:2.39..2.39:1. For 2.40:1 and ultra-tall vertical
  // video, clamping is still better than a 16:9 window with black bars.
  return oriented.coerceIn(1.0 / 2.39, 2.39).toFloat()
}
