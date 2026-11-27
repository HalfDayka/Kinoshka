package hd.kinoshka.app

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import hd.kinoshka.app.data.source.AndroidRustCore
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Debug-only spike: Rust-owned libmpv renders into a real [SurfaceView].
 *
 * В отличие от `RustMpvSurfaceTest` здесь Surface принадлежит SurfaceView
 * (BufferQueue + SurfaceFlinger consumer), а не `SurfaceTexture(0)` без
 * GL-консьюмера, поэтому VO не должен упираться в переполненную очередь.
 *
 * Activity намеренно не использует Compose и ничего не меняет в обычном
 * плеере: это изолированная площадка для проверки цепочки
 * Rust `kino_mpv_*` -> JNI `wid=<global jobject Surface>` -> `vo=gpu` +
 * `gpu-context=android`.
 *
 * Запуск:
 * `adb shell am start -n hd.kinoshka.app/.RustMpvDebugActivity`
 * Логи: `adb logcat -s KinoRustMpvDebug`.
 */
class RustMpvDebugActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "KinoRustMpvDebug"
        private const val TEST_RES = R.raw.kino_test
        private const val TEST_FILE_NAME = "kino_rust_mpv_debug.mp4"

        /** set_option_string до initialize; порядок как в spike-тесте. */
        private val MPV_OPTIONS = listOf(
            "vo" to "gpu",
            "gpu-context" to "android",
            "ao" to "null",
            "hwdec" to "no",
            "keep-open" to "no",
            "idle" to "yes",
            "terminal" to "no",
            // Клип 2 с: без loop на скриншоте через 5-8 с был бы idle/чёрный
            // экран, а не testsrc.
            "loop-file" to "inf",
        )

        /** Свойства, которые печатаются в logcat раз в секунду. */
        private val STATUS_PROPERTIES = listOf(
            "vo-configured",
            "current-vo",
            "time-pos",
            "duration",
            "video-codec",
            "video-format",
            "width",
            "height",
            "idle-active",
            "core-idle",
            "paused-for-cache",
            "mpv-version",
        )
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var errorView: TextView

    private val handleLock = Any()
    private val logLock = Any()

    /** Opaque `kino_mpv_create()`; 0 — mpv не поднят. */
    @Volatile
    private var mpvHandle = 0L

    @Volatile
    private var statusThread: HandlerThread? = null

    private var statusHandler: Handler? = null
    private val mpvLog = StringBuilder()

    @Volatile
    private var lastTimePos = Double.NaN

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate")

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )

        val root = FrameLayout(this)
        surfaceView = SurfaceView(this).apply {
            keepScreenOn = true
            holder.addCallback(this@RustMpvDebugActivity)
        }
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        errorView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xD9000000.toInt())
            textSize = 15f
            setPadding(32, 20, 32, 20)
            visibility = View.GONE
        }
        root.addView(
            errorView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        setContentView(root)
        Log.i(TAG, "contentView=SurfaceView fullscreen; cacheDir=${cacheDir.absolutePath}")
    }

    // --- SurfaceHolder.Callback ---------------------------------------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        Log.i(
            TAG,
            "surfaceCreated: valid=${holder.surface.isValid}, " +
                "frame=${holder.surfaceFrame.width()}x${holder.surfaceFrame.height()}"
        )
        try {
            startPlayback(holder)
        } catch (error: Throwable) {
            reportFailure("surfaceCreated", error)
            teardown("surfaceCreated failure")
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.i(TAG, "surfaceChanged: format=$format, size=${width}x$height")
        // libmpv сам перестраивает EGL surface по `wid`; размер только логируем.
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.i(TAG, "surfaceDestroyed")
        teardown("surfaceDestroyed")
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        teardown("onDestroy")
        super.onDestroy()
    }

    // --- Playback ------------------------------------------------------------

    private fun startPlayback(holder: SurfaceHolder) {
        // Surface может пересоздаться (например, после смены конфигурации).
        teardown("restart before surfaceCreated")

        step("install")
        AndroidRustCore.install()

        step("loadMpvLibrary")
        if (!AndroidRustCore.loadMpvLibrary()) {
            fail("loadMpvLibrary", "libmpv.so failed to load (System.loadLibrary(\"mpv\"))")
        }

        step("nativeMpvBindJavaVm")
        if (AndroidRustCore.nativeMpvBindJavaVm()) {
            Log.i(TAG, "av_jni_set_java_vm: ok")
        } else {
            // hwdec=no и ao=null — JNI FFmpeg не обязателен; не блокируем spike.
            Log.w(TAG, "av_jni_set_java_vm: unavailable (continuing with hwdec=no)")
        }

        step("nativeMpvCreate")
        val handle = AndroidRustCore.nativeMpvCreate()
        if (handle == 0L) {
            fail("nativeMpvCreate", "handle == 0 (libmpv unavailable)")
        }
        synchronized(handleLock) { mpvHandle = handle }
        Log.i(TAG, "mpv handle=$handle")

        for ((name, value) in MPV_OPTIONS) {
            val rc = AndroidRustCore.nativeMpvSetOptionString(handle, name, value)
            Log.i(TAG, "option $name=$value rc=$rc")
            if (rc < 0) fail("option $name=$value", "mpv_set_option_string rc=$rc")
        }

        // До initialize: иначе ранние сообщения VO/EGL не попадут в logcat.
        val logRc = AndroidRustCore.nativeMpvRequestLogMessages(handle, "info")
        Log.i(TAG, "requestLogMessages(info) rc=$logRc")

        step("nativeMpvSetSurface")
        if (!AndroidRustCore.nativeMpvSetSurface(handle, holder.surface)) {
            fail("nativeMpvSetSurface", "wid global ref rejected; surface.isValid=${holder.surface.isValid}")
        }
        Log.i(TAG, "surface bound: ${holder.surfaceFrame.width()}x${holder.surfaceFrame.height()}")

        step("nativeMpvInitialize")
        val initRc = AndroidRustCore.nativeMpvInitialize(handle)
        Log.i(TAG, "mpv_initialize rc=$initRc")
        if (initRc < 0) fail("nativeMpvInitialize", "rc=$initRc; ${dumpState(handle)}")

        step("copy raw")
        val video = copyTestClip()
        Log.i(TAG, "clip=${video.absolutePath} (${video.length()} B)")

        val uri = Uri.fromFile(video).toString()
        step("nativeMpvLoadFile")
        val loadRc = AndroidRustCore.nativeMpvLoadFile(handle, uri)
        Log.i(TAG, "loadfile $uri rc=$loadRc")
        if (loadRc < 0) fail("nativeMpvLoadFile", "rc=$loadRc; ${dumpState(handle)}")

        startStatusPump(handle)
    }

    private fun copyTestClip(): File {
        val target = File(cacheDir, TEST_FILE_NAME)
        resources.openRawResource(TEST_RES).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        if (target.length() == 0L) fail("copy raw", "copied empty file ${target.absolutePath}")
        return target
    }

    /** Раз в секунду печатает свойства и события libmpv (log-message и т.п.). */
    private fun startStatusPump(handle: Long) {
        val thread = HandlerThread("kino-rust-mpv-status").apply { start() }
        val handler = Handler(thread.looper)
        statusThread = thread
        statusHandler = handler

        val tick = object : Runnable {
            private var lastStatusAt = 0L

            override fun run() {
                if (mpvHandle != handle) return
                try {
                    pumpEvents(handle)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastStatusAt >= 1_000L) {
                        lastStatusAt = now
                        logStatus(handle)
                    }
                } catch (error: Throwable) {
                    Log.e(TAG, "status pump error: ${error.javaClass.simpleName}: ${error.message}")
                }
                if (mpvHandle == handle) handler.postDelayed(this, 250L)
            }
        }
        handler.post(tick)
        Log.i(TAG, "status pump started")
    }

    private fun pumpEvents(handle: Long) {
        repeat(64) {
            val raw = AndroidRustCore.nativeMpvWaitEventJson(handle, 0) ?: return
            val event = JSONObject(raw)
            when (event.optString("name")) {
                "log-message" -> {
                    val level = event.optString("level")
                    val prefix = event.optString("prefix")
                    val text = event.optString("text").trimEnd()
                    appendMpvLog("[$level] $prefix: $text")
                    Log.i(TAG, "mpv[$level] $prefix: $text")
                }
                "file-loaded" -> Log.i(TAG, "event: file-loaded")
                "start-file" -> Log.i(TAG, "event: start-file")
                "end-file" -> Log.i(TAG, "event: end-file $raw")
                "video-reconfig" -> Log.i(TAG, "event: video-reconfig $raw")
                "playback-restart" -> Log.i(TAG, "event: playback-restart")
                "none" -> return
                else -> Log.d(TAG, "event: $raw")
            }
        }
    }

    private fun logStatus(handle: Long) {
        val values = STATUS_PROPERTIES.joinToString(separator = " ") { name ->
            "$name=${AndroidRustCore.nativeMpvGetPropertyString(handle, name) ?: "null"}"
        }
        val timePos = AndroidRustCore.nativeMpvGetPropertyString(handle, "time-pos")
            ?.toDoubleOrNull()
        val delta = if (timePos != null && !lastTimePos.isNaN()) timePos - lastTimePos else Double.NaN
        lastTimePos = timePos ?: Double.NaN
        Log.i(
            TAG,
            "status: $values time-pos-delta=${
                if (delta.isNaN()) "n/a" else String.format(Locale.US, "%.2f", delta)
            }"
        )

        val voConfigured = AndroidRustCore.nativeMpvGetPropertyString(handle, "vo-configured")
        if (voConfigured != "yes") {
            Log.w(TAG, "vo-configured=$voConfigured (VO not configured yet)")
        }
    }

    private fun dumpState(handle: Long): String = STATUS_PROPERTIES.joinToString("; ") { name ->
        val value = runCatching {
            AndroidRustCore.nativeMpvGetPropertyString(handle, name)
        }.getOrElse { "error:${it.javaClass.simpleName}:${it.message}" }
        "$name=$value"
    }

    // --- Teardown / errors ----------------------------------------------------

    /**
     * Идемпотентно снимает Surface и уничтожает handle. Повторный вызов
     * (surfaceDestroyed + onDestroy) — no-op. Останавливает status pump до
     * destroy, чтобы wait_event не работал с уже освобождённым handle.
     */
    private fun teardown(reason: String) {
        val thread: HandlerThread?
        val handler: Handler?
        val handle: Long
        synchronized(handleLock) {
            handle = mpvHandle
            mpvHandle = 0L
            thread = statusThread
            handler = statusHandler
            statusThread = null
            statusHandler = null
        }
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread?.join(1_000L)

        if (handle == 0L) {
            Log.i(TAG, "teardown($reason): no-op (handle=0)")
            return
        }
        Log.i(TAG, "teardown($reason): clearSurface + destroy handle=$handle")
        runCatching { AndroidRustCore.nativeMpvClearSurface(handle) }
            .onFailure { Log.w(TAG, "clearSurface failed: ${it.message}") }
        runCatching { AndroidRustCore.nativeMpvDestroy(handle) }
            .onFailure { Log.w(TAG, "destroy failed: ${it.message}") }
        Log.i(TAG, "teardown($reason): done")
    }

    /** Показывает причину на экране и в Toast; Activity при этом не падает. */
    private fun reportFailure(stage: String, error: Throwable) {
        val message = "${error.javaClass.simpleName}: ${error.message}"
        Log.e(TAG, "FAILED at $stage: $message", error)
        val tail = synchronized(logLock) {
            mpvLog.lineSequence().filter { it.isNotBlank() }.toList().takeLast(6)
        }
        val details = buildString {
            append("RustMpvDebug error\n")
            append("stage: ").append(stage).append('\n')
            append(message)
            if (tail.isNotEmpty()) {
                append("\n--- mpv log tail ---\n")
                append(tail.joinToString("\n") { it.take(300) })
            }
            append("\n\nlogcat: ").append(TAG)
        }
        runOnUiThread {
            errorView.text = details
            errorView.visibility = View.VISIBLE
            Toast.makeText(this, "RustMpvDebug: $stage: $message", Toast.LENGTH_LONG).show()
        }
    }

    private fun fail(stage: String, message: String): Nothing =
        throw IllegalStateException("$stage: $message")

    private fun step(name: String) {
        Log.i(TAG, "step: $name")
    }

    private fun appendMpvLog(line: String) {
        synchronized(logLock) {
            mpvLog.append(line).append('\n')
            if (mpvLog.length > 32_000) {
                mpvLog.delete(0, mpvLog.length - 24_000)
            }
        }
    }
}
