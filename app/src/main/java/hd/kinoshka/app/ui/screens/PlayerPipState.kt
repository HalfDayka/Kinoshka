package hd.kinoshka.app.ui.screens

import android.os.SystemClock
import android.view.KeyEvent
import android.webkit.WebView
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import java.lang.ref.WeakReference

object PlayerPipState {
    @Volatile
    var isPlayerScreenVisible: Boolean = false

    @Volatile
    var isPlaying: Boolean = false

    private var activeWebViewRef: WeakReference<WebView>? = null
    private var activeMpvViewRef: WeakReference<KinoMPVView>? = null

    // Реальный aspect видео из активного WebView/MPV. Нужен MainActivity,
    // чтобы PiP-окно подстраивалось под картинку, а не было всегда 16:9.
    @Volatile
    private var videoAspectRatio: Float? = null

    fun setActiveWebView(webView: WebView?) {
        activeWebViewRef = if (webView != null) WeakReference(webView) else null
        if (webView == null) videoAspectRatio = null
    }

    fun setActiveMpvView(mpvView: KinoMPVView?) {
        activeMpvViewRef = if (mpvView != null) WeakReference(mpvView) else null
    }

    /** Вызывается из JS-моста WebView: v.videoWidth / v.videoHeight. */
    fun setVideoAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        // Android PiP: 1:2.39..2.39:1; для 2.40:1 и ultrawide-вертикали
        // поджимаем к допустимому краю вместо отката к 16:9.
        videoAspectRatio = (width.toFloat() / height.toFloat()).coerceIn(1f / 2.39f, 2.39f)
    }

    fun clearVideoAspectRatio() {
        videoAspectRatio = null
    }

    /**
     * Текущий aspect видео. Для WebView его сообщает JS-мост, для нативного
     * KinoMPVView — mpv; если данных ещё нет, null (MainActivity возьмёт 16:9).
     */
    fun currentVideoAspectRatio(): Float? {
        videoAspectRatio?.let { return it }
        val mpv = activeMpvViewRef?.get() ?: return null
        return runCatching { mpv.getVideoOutAspect()?.toFloat() }
            .getOrNull()
            ?.takeIf { it in (1f / 2.39f)..2.39f }
    }

    /**
     * Dispatches a play/pause action. Routes to MPV player if active,
     * otherwise dispatches hardware MEDIA_PLAY_PAUSE key event to the WebView.
     */
    fun togglePlayPause() {
        val mpvView = activeMpvViewRef?.get()
        if (mpvView != null) {
            mpvView.post {
                val paused = MPVLib.getPropertyBoolean("pause") ?: false
                MPVLib.setPropertyBoolean("pause", !paused)
            }
            isPlaying = !isPlaying
            return
        }

        val webView = activeWebViewRef?.get() ?: return
        webView.post {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0)
            val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0)
            webView.dispatchKeyEvent(down)
            webView.dispatchKeyEvent(up)
        }
        isPlaying = !isPlaying
    }

    fun play() {
        val mpvView = activeMpvViewRef?.get()
        if (mpvView != null) {
            mpvView.post {
                MPVLib.setPropertyBoolean("pause", false)
            }
            isPlaying = true
            return
        }

        val webView = activeWebViewRef?.get() ?: return
        webView.post {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            webView.dispatchKeyEvent(down)
            webView.dispatchKeyEvent(up)
        }
        isPlaying = true
    }

    fun pause() {
        val mpvView = activeMpvViewRef?.get()
        if (mpvView != null) {
            mpvView.post {
                MPVLib.setPropertyBoolean("pause", true)
            }
            isPlaying = false
            return
        }

        val webView = activeWebViewRef?.get() ?: return
        webView.post {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0)
            val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0)
            webView.dispatchKeyEvent(down)
            webView.dispatchKeyEvent(up)
        }
        isPlaying = false
    }
}

