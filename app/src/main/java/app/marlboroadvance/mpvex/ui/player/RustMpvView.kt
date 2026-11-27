package app.marlboroadvance.mpvex.ui.player

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import app.marlboroadvance.mpvex.domain.anime4k.Anime4KManager
import app.marlboroadvance.mpvex.preferences.AdvancedPreferences
import app.marlboroadvance.mpvex.preferences.AudioPreferences
import app.marlboroadvance.mpvex.preferences.DecoderPreferences
import app.marlboroadvance.mpvex.preferences.PlayerPreferences
import app.marlboroadvance.mpvex.preferences.SubtitlesPreferences
import hd.kinoshka.app.player.KinoMpvLib
import `is`.xyz.mpv.KeyMapping
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * SurfaceView с Rust-owned libmpv.
 *
 * Отличие от [LegacyMPVView]: ядро создаётся через [KinoMpvLib] и
 * `RustMpvSession`, а не через mpv-AAR. Surface lifecycle: `surfaceCreated`
 * привязывает `Surface`, `surfaceDestroyed` только помечает отсоединение, а
 * новый Surface пересоздаёт Rust-ядро (wid — init-time option; rebind на
 * живом ядре может блокироваться).
 */
class RustMpvView(
    context: Context,
    attributes: AttributeSet,
) : SurfaceView(context, attributes),
    SurfaceHolder.Callback,
    KoinComponent {
    companion object {
        private const val TAG = "KinoRustMpvView"

        /** How long a Surface rebind may keep handle=0 before it is a failure. */
        private const val REBIND_GRACE_MS = 3_000L
    }

    private val audioPreferences: AudioPreferences by inject()
    private val playerPreferences: PlayerPreferences by inject()
    private val decoderPreferences: DecoderPreferences by inject()
    private val advancedPreferences: AdvancedPreferences by inject()
    private val subtitlesPreferences: SubtitlesPreferences by inject()
    private val anime4kManager: Anime4KManager by inject()

    var isExiting = false

    /** Options applied; the core may still wait for a valid Surface. */
    private var prepared = false

    /** `mpv_initialize` has run and the event thread is alive. */
    private var coreInitialized = false

    /** Last Surface handed to the session; false after surfaceDestroyed. */
    private var surfaceBound = false

    /** A detach was already requested; avoids duplicate session requests. */
    private var detachRequested = false

    /** Last time the view asked the session to bind a Surface. */
    private var lastAttachAt = 0L
    private var pendingFile: String? = null
    private var setup: MpvOptionSetup? = null

    /**
     * Размер текущего Surface. mpv Android VO рисует в буфер этого размера;
     * если не сообщать его при PiP/повороте, старый полноэкранный буфер
     * растягивается в PiP-окно (и наоборот при возврате в полный экран).
     */
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var appliedSurfaceWidth = 0
    private var appliedSurfaceHeight = 0

    /**
     * Re-attach on ON_START: some TV builds keep the SurfaceView's Surface
     * across a stop without delivering surfaceCreated on return. The session
     * coalesces the request if it already points at the same Surface.
     */
    private val lifecycleObserver =
        object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                // The surface may survive a stop (no surfaceCreated on return):
                // re-bind explicitly after the activity becomes visible again.
                maybeAttachSurface()
            }
        }

    init {
        holder.addCallback(this)
        // Do not set an opaque background: it is drawn in the window above the
        // SurfaceView's own layer and hides video on some Android TV builds.
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun initialize() {
        // A session can outlive one Activity (background playback). A new
        // View cannot reuse an already-initialized handle with a new Surface,
        // so start a clean core for this window.
        if (!prepared && KinoMpvLib.hasRustSession()) {
            Log.i(TAG, "replacing Rust session from a previous window")
            KinoMpvLib.destroyRustSession()
        }
        // The Activity can destroy the core without destroying the View
        // (mpv shutdown recovery re-runs setupMPV on the same instance).
        if (prepared && !KinoMpvLib.hasRustSession()) {
            Log.w(TAG, "Rust session vanished; re-creating it for this view")
            prepared = false
            coreInitialized = false
            surfaceBound = false
            setup = null
        }
        if (prepared) return
        if (!KinoMpvLib.createRustSession()) {
            Log.e(TAG, "Rust session unavailable; cannot initialize playback")
            return
        }
        setup =
            MpvOptionSetup(
                context = context,
                decoderPreferences = decoderPreferences,
                playerPreferences = playerPreferences,
                advancedPreferences = advancedPreferences,
                audioPreferences = audioPreferences,
                subtitlesPreferences = subtitlesPreferences,
                anime4kManager = anime4kManager,
                setOption = { name, value -> KinoMpvLib.setOptionString(name, value) },
                setVo = { value -> KinoMpvLib.setOptionString("vo", value) },
                command = { args -> KinoMpvLib.command(*args) },
            )
        setup?.applyPreInit()
        prepared = true

        // `wid` must be set before mpv_initialize. If the SurfaceView has not
        // produced a Surface yet, surfaceCreated starts the core later.
        holder.surface?.takeIf { it.isValid }?.let { startCore(it) }
    }

    private fun startCore(surface: Surface) {
        if (!surface.isValid) {
            Log.w(TAG, "startCore skipped: Surface is already released")
            return
        }
        if (coreInitialized) {
            // A live core can lose its handle (core shutdown recovery, facade
            // destroy) while the view survives; rebuild instead of binding a
            // Surface to a session that will never be initialized. Give an
            // in-flight Surface rebind time to install the replacement handle
            // before treating the core as gone.
            if (!KinoMpvLib.hasRustSession()) {
                if (SystemClock.elapsedRealtime() - lastAttachAt < REBIND_GRACE_MS) {
                    Log.i(TAG, "core is rebinding; re-attach deferred")
                    surfaceBound = false
                    return
                }
                Log.w(TAG, "Rust session disappeared while view is bound; re-initializing")
                prepared = false
                coreInitialized = false
                surfaceBound = false
                setup = null
                initialize()
                return
            }
            lastAttachAt = SystemClock.elapsedRealtime()
            surfaceBound = KinoMpvLib.attachSurface(surface)
            Log.i(TAG, "surface re-attach requested=$surfaceBound valid=${surface.isValid}")
            return
        }
        val bound = KinoMpvLib.attachSurface(surface)
        Log.i(TAG, "surface bound=$bound valid=${surface.isValid}")
        if (!bound) {
            Log.e(TAG, "failed to bind Surface before mpv_initialize")
            return
        }
        surfaceBound = true
        if (!KinoMpvLib.initializeRustSession()) {
            Log.e(TAG, "mpv_initialize failed; surface will stay black")
            surfaceBound = false
            return
        }
        coreInitialized = true
        lastAttachAt = 0L
        appliedSurfaceWidth = 0
        appliedSurfaceHeight = 0
        setup?.applyPostInit()
        // Surface may have been sized before mpv_initialize; the property was
        // dropped then, so push the real size once the core is ready.
        applySurfaceSize()
        observeRustProperties()
        Log.i(TAG, "Rust player initialized")

        pendingFile?.let { playFile(it) }
    }

    /**
     * The legacy view registers these once per core; the Rust view previously did not,
     * so `eof-reached` never reached PlayerActivity and next-episode/close-after-video
     * never fired on the default backend. RustMpvSession replays the observation cache
     * after a surface rebind, so registering once here is enough.
     */
    private fun observeRustProperties() {
        for ((name, format) in observedProps) {
            KinoMpvLib.observeProperty(name, format)
        }
    }

    private val observedProps = mapOf(
        "pause" to KinoMpvLib.MpvFormat.MPV_FORMAT_FLAG,
        "paused-for-cache" to KinoMpvLib.MpvFormat.MPV_FORMAT_FLAG,
        "video-params/aspect" to KinoMpvLib.MpvFormat.MPV_FORMAT_DOUBLE,
        "video-params/w" to KinoMpvLib.MpvFormat.MPV_FORMAT_INT64,
        "video-params/h" to KinoMpvLib.MpvFormat.MPV_FORMAT_INT64,
        "vo-drop-frame-count" to KinoMpvLib.MpvFormat.MPV_FORMAT_INT64,
        "frame-drop-count" to KinoMpvLib.MpvFormat.MPV_FORMAT_INT64,
        "eof-reached" to KinoMpvLib.MpvFormat.MPV_FORMAT_FLAG,
    )

    fun playFile(url: String) {
        pendingFile = url
        if (!coreInitialized) return
        val rc = KinoMpvLib.command("loadfile", url, "replace")
        if (rc < 0) Log.e(TAG, "loadfile rc=$rc url=$url")
    }

    fun setVo(vo: String) {
        // The Rust backend sets vo as an option during initialize(); keep this
        // method for BaseMPVView API parity and apply it before initialize.
        if (!coreInitialized) KinoMpvLib.setOptionString("vo", vo)
    }

    fun destroy() {
        val hadSession = prepared || coreInitialized
        pendingFile = null
        surfaceBound = false
        detachRequested = true
        if (hadSession) {
            runCatching { KinoMpvLib.detachSurface() }
        }
        prepared = false
        coreInitialized = false
        setup = null
        if (hadSession) {
            runCatching { KinoMpvLib.destroyRustSession() }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        findViewTreeLifecycleOwner()?.lifecycle?.addObserver(lifecycleObserver)
    }

    override fun onDetachedFromWindow() {
        runCatching {
            findViewTreeLifecycleOwner()?.lifecycle?.removeObserver(lifecycleObserver)
        }
        super.onDetachedFromWindow()
    }

    private fun maybeAttachSurface() {
        // ON_START runs while a surface rebind may have handle=0 for a short
        // time; let the worker finish instead of starting a competing core.
        postDelayed({
            if (!prepared) return@postDelayed
            val surface = holder.surface?.takeIf { it.isValid } ?: return@postDelayed
            Log.i(TAG, "surface attach on lifecycle-start valid=${surface.isValid}")
            detachRequested = false
            startCore(surface)
        }, 300)
    }

    private fun requestDetach(reason: String) {
        if (!prepared || detachRequested) return
        // Mark synchronously so surfaceDestroyed does not repeat the request.
        detachRequested = true
        surfaceBound = false
        Log.i(TAG, "surface detach on $reason")
        runCatching { KinoMpvLib.detachSurface() }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        Log.i(TAG, "surfaceCreated valid=${holder.surface?.isValid} size=${holder.surfaceFrame}")
        val surface = holder.surface ?: return
        if (!prepared) return
        // A newly created Surface is a different BufferQueue: whatever was
        // bound before is gone even if the last attach was reported as OK.
        surfaceBound = false
        detachRequested = false
        startCore(surface)
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        super.onSizeChanged(w, h, oldw, oldh)
        surfaceWidth = w
        surfaceHeight = h
        // Fires before surfaceChanged on the first layout and on PiP resize.
        // Applying twice is harmless; the Android VO coalesces the same size.
        applySurfaceSize()
    }

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) {
        Log.i(TAG, "surfaceChanged ${width}x$height format=$format bound=$surfaceBound")
        surfaceWidth = width
        surfaceHeight = height
        // Fallback for devices/emulators that resize the Surface but do not
        // deliver a fresh surfaceCreated when the window returns. The session
        // coalesces a rebind for the Surface it is already bound to.
        if (prepared) {
            holder.surface?.takeIf { it.isValid }?.let { startCore(it) }
        }
        applySurfaceSize()
    }

    /**
     * mpv's Android VO uses `android-surface-size` to configure its output
     * buffer. BaseMPVView sets it from SurfaceCallback; the Rust view used to
     * skip this, so PiP kept the fullscreen buffer and the compositor squashed
     * it horizontally (and stretched it back when PiP was expanded).
     */
    private fun applySurfaceSize() {
        if (!coreInitialized) return
        val w = surfaceWidth.takeIf { it > 0 } ?: width
        val h = surfaceHeight.takeIf { it > 0 } ?: height
        if (w <= 0 || h <= 0) return
        if (w == appliedSurfaceWidth && h == appliedSurfaceHeight) return
        appliedSurfaceWidth = w
        appliedSurfaceHeight = h
        KinoMpvLib.setPropertyString("android-surface-size", "${w}x$h")
        Log.i(TAG, "android-surface-size=${w}x$h")
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE || !prepared) return
        // Run after the traversal that may have just (re)created the Surface.
        post {
            if (!prepared) return@post
            val surface = holder.surface?.takeIf { it.isValid } ?: return@post
            startCore(surface)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.i(TAG, "surfaceDestroyed bound=$surfaceBound detachRequested=$detachRequested")
        surfaceBound = false
        if (!prepared) return
        // The lifecycle observer normally detaches on ON_STOP while the
        // Surface is still alive. Only fall back to the late callback when
        // that did not happen (window removed without a stop).
        requestDetach("surface-destroyed")
    }

    fun getVideoOutAspect(): Double? {
        val rawAspect = KinoMpvLib.getPropertyDouble("video-params/aspect")
        val rotate = KinoMpvLib.getPropertyInt("video-params/rotate") ?: 0
        val finalAspect =
            if (rawAspect == null || rawAspect < 0.001) {
                val width =
                    runCatching {
                        KinoMpvLib.getPropertyInt("width")
                            ?: KinoMpvLib.getPropertyInt("video-params/w")
                            ?: 0
                    }.getOrDefault(0)
                val height =
                    runCatching {
                        KinoMpvLib.getPropertyInt("height")
                            ?: KinoMpvLib.getPropertyInt("video-params/h")
                            ?: 0
                    }.getOrDefault(0)
                if (width > 0 && height > 0) width.toDouble() / height.toDouble() else null
            } else {
                rawAspect
            }
        return finalAspect?.takeIf { it > 0.001 }?.let {
            if (rotate % 180 == 90) 1.0 / it else it
        }
    }

    @Suppress("ReturnCount", "DEPRECATION")
    fun onKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_MULTIPLE || KeyEvent.isModifierKey(event.keyCode)) {
            return false
        }

        var mapped = KeyMapping[event.keyCode]
        if (mapped == null) {
            if (!event.isPrintingKey) return false
            val ch = event.unicodeChar
            if (ch and KeyCharacterMap.COMBINING_ACCENT != 0) return false
            mapped = ch.toChar().toString()
        }

        if (event.repeatCount > 0) return true

        val mod = mutableListOf<String>()
        event.isShiftPressed && mod.add("shift")
        event.isCtrlPressed && mod.add("ctrl")
        event.isAltPressed && mod.add("alt")
        event.isMetaPressed && mod.add("meta")

        val action = if (event.action == KeyEvent.ACTION_DOWN) "keydown" else "keyup"
        mod.add(mapped)
        KinoMpvLib.command(action, mod.joinToString("+"))
        return true
    }

    var sid: Int
        get() = KinoMpvLib.getPropertyString("sid")?.toIntOrNull() ?: -1
        set(value) = setTrack("sid", value)

    var secondarySid: Int
        get() = KinoMpvLib.getPropertyString("secondary-sid")?.toIntOrNull() ?: -1
        set(value) = setTrack("secondary-sid", value)

    var aid: Int
        get() = KinoMpvLib.getPropertyString("aid")?.toIntOrNull() ?: -1
        set(value) = setTrack("aid", value)

    private fun setTrack(name: String, value: Int) {
        if (value == -1) {
            KinoMpvLib.setPropertyString(name, "no")
        } else {
            KinoMpvLib.setPropertyInt(name, value)
        }
    }
}
