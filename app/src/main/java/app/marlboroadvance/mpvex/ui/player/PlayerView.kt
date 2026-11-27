package app.marlboroadvance.mpvex.ui.player

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.widget.FrameLayout
import hd.kinoshka.app.player.KinoMpvLib

/**
 * Хост видео-поверхности. Внутри — либо проверенный [LegacyMPVView] на
 * mpv-AAR, либо [RustMpvView] на `libkino_core.so`.
 *
 * Выбор делается до inflate layout в `KinoMpvLib.selectBackend(...)`.
 * Для остального кода API совместим с прежним `MPVView` (holder,
 * initialize, playFile, sid/aid, onKey, aspect), поэтому PlayerActivity
 * и Compose-контролы не знают, какое ядро сейчас играет.
 */
class MPVView(
    context: Context,
    attributes: AttributeSet,
) : FrameLayout(context, attributes) {
    private val legacyView: LegacyMPVView? =
        if (!KinoMpvLib.isRustBackend) {
            LegacyMPVView(context, attributes).also { addView(it, matchParent()) }
        } else {
            null
        }

    private val rustView: RustMpvView? =
        if (KinoMpvLib.isRustBackend) {
            RustMpvView(context, attributes).also { addView(it, matchParent()) }
        } else {
            null
        }

    private fun matchParent() =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

    val holder: SurfaceHolder?
        get() = legacyView?.holder ?: rustView?.holder

    var isExiting: Boolean
        get() = legacyView?.isExiting ?: rustView?.isExiting ?: false
        set(value) {
            legacyView?.isExiting = value
            rustView?.isExiting = value
        }

    fun initialize(
        configDir: String,
        cacheDir: String,
    ) {
        if (legacyView != null) {
            legacyView.initialize(configDir, cacheDir)
        } else {
            rustView?.initialize()
        }
    }

    fun destroy() {
        legacyView?.destroy()
        rustView?.destroy()
    }

    fun playFile(url: String) {
        legacyView?.playFile(url)
        rustView?.playFile(url)
    }

    fun setVo(vo: String) {
        legacyView?.setVo(vo)
        rustView?.setVo(vo)
    }

    fun onKey(event: KeyEvent): Boolean =
        legacyView?.onKey(event) ?: rustView?.onKey(event) ?: false

    fun getVideoOutAspect(): Double? =
        legacyView?.getVideoOutAspect() ?: rustView?.getVideoOutAspect()

    var sid: Int
        get() = legacyView?.sid ?: rustView?.sid ?: -1
        set(value) {
            legacyView?.sid = value
            rustView?.sid = value
        }

    var secondarySid: Int
        get() = legacyView?.secondarySid ?: rustView?.secondarySid ?: -1
        set(value) {
            legacyView?.secondarySid = value
            rustView?.secondarySid = value
        }

    var aid: Int
        get() = legacyView?.aid ?: rustView?.aid ?: -1
        set(value) {
            legacyView?.aid = value
            rustView?.aid = value
        }
}
