package hd.kinoshka.app

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.splashscreen.SplashScreenViewProvider
import hd.kinoshka.app.data.download.DownloadNotifications
import hd.kinoshka.app.ui.DownloadsNav
import hd.kinoshka.app.ui.KinoApp
import hd.kinoshka.app.ui.screens.PlayerPipState
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PIP_PLAY_PAUSE -> {
                    PlayerPipState.togglePlayPause()
                    updatePipParams()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Install before super.onCreate: the system splash must own the first frame.
        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition { !AppSplashState.isReady }
        splashScreen.setOnExitAnimationListener(::animateSplashExit)
        super.onCreate(savedInstanceState)
        // Телефон/планшет остаются портретными (android:screenOrientation="portrait").
        // Горизонталь разрешаем только на Android TV — landscape включает
        // TV-дизайн (rememberTvLayout).
        if (isAndroidTv()) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        enableEdgeToEdge()
        maybeOpenDownloads(intent)

        // Register PiP action receiver
        val filter = IntentFilter(ACTION_PIP_PLAY_PAUSE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(pipReceiver, filter)
        }

        // NOTE: no audio focus here. Grabbing AUDIOFOCUS_GAIN at cold start pauses whatever
        // music is playing in the background; media keys are routed either to the foreground
        // activity (onKeyDown below, focus-independent) or to KinoMediaPlaybackService's
        // MediaSession while playback is running.

        setContent {
            KinoApp()
        }
    }

    /**
     * Cold-start handoff through a vector overlay.
     *
     * The androidx splash icon is a bitmap by the time it reaches the window; scaling it
     * up makes the K blurry. We put a full-screen [SplashLogoOverlayView] above the decor,
     * remove the system splash, and continue the animation there: the icon slides left so
     * the K's opening is centered, pulses once, then zooms through the letter while the
     * black backdrop dissolves. The vector is redrawn every frame, so the logo stays sharp.
     */
    private fun animateSplashExit(provider: SplashScreenViewProvider) {
        // На повторном запуске/CLER_TASK система может отдать провайдер без
        // валидного iconView; раньше это давало NPE в onSplashScreenExit.
        runCatching { animateSplashExitInner(provider) }
            .onFailure { runCatching { provider.remove() } }
    }

    private fun animateSplashExitInner(provider: SplashScreenViewProvider) {
        val root = window.decorView as? ViewGroup
        if (root == null) {
            animateSplashExitLegacy(provider)
            return
        }
        val icon = provider.iconView
        val bounds = Rect()
        (icon as? android.widget.ImageView)?.drawable?.copyBounds(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            bounds.set(0, 0, icon.width, icon.height)
        }
        val iconLocation = IntArray(2)
        icon.getLocationOnScreen(iconLocation)

        val overlay = SplashLogoOverlayView(this)
        root.addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        overlay.addOnLayoutChangeListener(object : android.view.View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: android.view.View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                if (view.width <= 0 || view.height <= 0) return
                overlay.removeOnLayoutChangeListener(this)
                val overlayLocation = IntArray(2)
                overlay.getLocationOnScreen(overlayLocation)
                // The platform starting window draws the vector at 1.5x its intrinsic
                // bounds (the icon view itself stays 504 px). Match that factor so the
                // handoff is seamless; otherwise the logo visibly shrinks on frame one.
                val systemScale = 1.5f
                val sx = icon.scaleX * systemScale
                val sy = icon.scaleY * systemScale
                val centreX = iconLocation[0] + icon.pivotX +
                    (bounds.centerX() - icon.pivotX) * icon.scaleX + icon.translationX
                val centreY = iconLocation[1] + icon.pivotY +
                    (bounds.centerY() - icon.pivotY) * icon.scaleY + icon.translationY
                val halfWidth = bounds.width() * sx / 2f
                val halfHeight = bounds.height() * sy / 2f
                val startRect = RectF(
                    centreX - halfWidth - overlayLocation[0],
                    centreY - halfHeight - overlayLocation[1],
                    centreX + halfWidth - overlayLocation[0],
                    centreY + halfHeight - overlayLocation[1]
                )
                if (BuildConfig.DEBUG) {
                    android.util.Log.d("KinoSplash", "handoff start=$startRect")
                }
                // The overlay is already laid out and draws in this frame; removing the
                // system splash now cannot expose a blank frame.
                provider.remove()
                overlay.start(startRect) {
                    runCatching { root.removeView(overlay) }
                }
            }
        })
    }

    /**
     * Fallback for an unusual window hierarchy: the system icon fades out in place.
     * Kept so a failed handoff still ends with the known animation instead of hanging.
     */
    private fun animateSplashExitLegacy(provider: SplashScreenViewProvider) {
        val splashView = provider.view
        val icon = provider.iconView
        // Never paint an opaque plate behind the glyph: the K's gaps must show the
        // already-composed home screen through them.
        icon.background = null
        startSplashFade(splashView, icon, provider)
    }

    private fun startSplashFade(
        splashView: android.view.View,
        icon: android.view.View,
        provider: SplashScreenViewProvider
    ) {
        // No zoom and no pulse: the centered icon simply dissolves together with
        // the splash backdrop, revealing the already-composed app underneath.
        fadeSplashBackdrops(splashView, skip = icon, duration = 320L, startDelay = 50L)
        icon.animate()
            .alpha(0f)
            .setStartDelay(50L)
            .setDuration(320L)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction { provider.remove() }
            .start()
    }

    /** Fades every opaque backdrop in the splash hierarchy except the icon itself. */
    private fun fadeSplashBackdrops(
        view: android.view.View,
        skip: android.view.View,
        duration: Long,
        startDelay: Long
    ) {
        if (view !== skip) {
            val background = view.background
            if (background != null) {
                val drawable = background.mutate()
                val animator = android.animation.ValueAnimator.ofInt(255, 0).apply {
                    this.duration = duration
                    this.startDelay = startDelay
                    addUpdateListener { drawable.alpha = it.animatedValue as Int }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            view.background = null
                        }
                    })
                }
                animator.start()
            }
        }
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) {
                fadeSplashBackdrops(view.getChildAt(index), skip, duration, startDelay)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                PlayerPipState.togglePlayPause()
                updatePipParams()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                PlayerPipState.play()
                updatePipParams()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                PlayerPipState.pause()
                updatePipParams()
                true
            }
            // Hardware keyboard back: Compose only sees key events while a focus target
            // exists, so Escape/Alt+Left must be caught here as well (TV remotes send BACK,
            // which the framework already routes).
            KeyEvent.KEYCODE_ESCAPE -> {
                if (event?.repeatCount == 0) onBackPressedDispatcher.onBackPressed()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event?.isAltPressed == true) {
                    if (event.repeatCount == 0) onBackPressedDispatcher.onBackPressed()
                    true
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(pipReceiver)
        } catch (_: Exception) {
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isInPictureInPictureMode) return
        if (!PlayerPipState.isPlayerScreenVisible) return
        runCatching { enterPictureInPictureMode(buildPipParams()) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTask: тап по уведомлению скачивания при живом процессе приходит сюда.
        maybeOpenDownloads(intent)
    }

    /** Тап по уведомлению скачивания → открыть страницу «Загрузки» (см. [DownloadsNav]). */
    private fun maybeOpenDownloads(intent: Intent?) {
        if (intent?.getBooleanExtra(DownloadNotifications.EXTRA_OPEN_DOWNLOADS, false) == true) {
            DownloadsNav.openRequest++
        }
    }

    /** true только на Android TV (leanback): планшет/foldable сюда не попадают. */
    private fun isAndroidTv(): Boolean {
        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
        return packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            updatePipParams()
        }
    }

    private fun updatePipParams() {
        if (isInPictureInPictureMode) {
            runCatching { setPictureInPictureParams(buildPipParams()) }
        }
    }

    private fun buildPipParams(): PictureInPictureParams {
        // PiP должен повторять aspect самого видео, а не всегда 16:9.
        // WebView сообщает размеры через JS-мост, нативный MPV — через mpv;
        // если данных ещё нет, остаётся безопасный 16:9.
        val ratio = PlayerPipState.currentVideoAspectRatio()
            ?.let { Rational((it * 10000f).roundToInt(), 10000) }
            ?: Rational(16, 9)
        val builder = PictureInPictureParams.Builder().setAspectRatio(ratio)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(false)
        }

        val pendingFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val intent = Intent(ACTION_PIP_PLAY_PAUSE)
        val pi = PendingIntent.getBroadcast(this, 0, intent, pendingFlags)

        val iconRes =
            if (PlayerPipState.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val title = if (PlayerPipState.isPlaying) "Пауза" else "Воспроизведение"
        val action = RemoteAction(Icon.createWithResource(this, iconRes), title, title, pi)
        builder.setActions(arrayListOf(action))

        return builder.build()
    }

    companion object {
        const val ACTION_PIP_PLAY_PAUSE = "hd.kinoshka.app.ACTION_PIP_PLAY_PAUSE"
    }
}
