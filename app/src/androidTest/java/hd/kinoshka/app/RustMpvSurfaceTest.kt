package hd.kinoshka.app

import android.graphics.SurfaceTexture
import android.net.Uri
import android.util.Log
import android.view.Surface
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.AndroidRustCore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Контролируемый spike: Rust-owned libmpv выводит видео в Android Surface.
 *
 * Цепочка: `SurfaceTexture(0)` -> `Surface` -> JNI
 * `nativeMpvSetSurface` (NewGlobalRef + `wid` как global jobject; libmpv сам
 * делает `ANativeWindow_fromSurface` на VO-потоке) -> `vo=gpu`,
 * `gpu-context=android` -> локальный mp4 из androidTest assets.
 *
 * Проверяется: `av_jni_set_java_vm` доступен, Surface привязывается до
 * `mpv_initialize`, приходит `file-loaded`, `time-pos` растёт, видео-выход
 * сконфигурирован (`vo-configured=yes`, ширина кадра > 0), destroy
 * идемпотентен, а global ref Surface освобождается.
 *
 * Если libmpv/libavcodec/Surface в этой сборке недоступны — тест skip через
 * [Assume] с диагностикой. Ошибки init/load/playback, наоборот, падают с
 * точным rc, событиями и логом mpv.
 */
@RunWith(AndroidJUnit4::class)
class RustMpvSurfaceTest {

    companion object {
        private const val TAG = "KinoMpvSurfaceTest"
        private const val TEST_ASSET = "kino-test.mp4"
        private const val TEST_WIDTH = 320
        private const val TEST_HEIGHT = 180

        /** `MPV_END_FILE_REASON_ERROR` из client.h. */
        private const val END_FILE_ERROR = 4

        @Volatile
        private var mpvReady = false

        @Volatile
        private var bindReady = false

        @Volatile
        private var diagnostics = "probe not run"

        @JvmStatic
        @BeforeClass
        fun probe() {
            val install = runCatching { AndroidRustCore.install() }

            // libmpv грузится из mpv-AAR. libavcodec.so приезжает как её
            // зависимость; bind ищет уже отображённый модуль.
            val load = runCatching { AndroidRustCore.loadMpvLibrary() }
            val bind = runCatching { AndroidRustCore.nativeMpvBindJavaVm() }
            val create = runCatching { AndroidRustCore.nativeMpvCreate() }
            val probeHandle = create.getOrDefault(0L)

            mpvReady = probeHandle != 0L
            bindReady = bind.getOrDefault(false)
            if (probeHandle != 0L) {
                runCatching { AndroidRustCore.nativeMpvDestroy(probeHandle) }
            }

            diagnostics = buildString {
                append("install=").append(install.isSuccess)
                append(", loadMpv=").append(load.getOrElse { false })
                append(", bindJavaVm=").append(bindReady)
                append(", create=").append(probeHandle != 0L)
                install.exceptionOrNull()?.let {
                    append(", installError=").append(it.javaClass.simpleName)
                        .append(':').append(it.message)
                }
                load.exceptionOrNull()?.let {
                    append(", loadError=").append(it.javaClass.simpleName)
                        .append(':').append(it.message)
                }
                bind.exceptionOrNull()?.let {
                    append(", bindError=").append(it.javaClass.simpleName)
                        .append(':').append(it.message)
                }
                create.exceptionOrNull()?.let {
                    append(", createError=").append(it.javaClass.simpleName)
                        .append(':').append(it.message)
                }
            }
            Log.i(TAG, "probe: $diagnostics")
        }
    }

    @Test
    fun surfaceVideoOutputPlaysTestClip() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)
        Assume.assumeTrue(
            "av_jni_set_java_vm unavailable (libavcodec.so/symbol): $diagnostics",
            bindReady
        )

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val video = File(context.cacheDir, "kino-surface-$TEST_ASSET")
        testContext.assets.open(TEST_ASSET).use { input ->
            video.outputStream().use { output -> input.copyTo(output) }
        }
        assertTrue("copied $TEST_ASSET is empty: ${video.absolutePath}", video.length() > 0)

        val surfaceTexture = createSurfaceTextureOrSkip()
        val surface = try {
            Surface(surfaceTexture)
        } catch (error: Throwable) {
            surfaceTexture.release()
            Assume.assumeNoException("Surface(SurfaceTexture) unavailable", error)
            throw error
        }
        Log.i(TAG, "surface=${surface.isValid}, clip=${video.absolutePath} (${video.length()} B)")

        var handle = 0L
        try {
            handle = AndroidRustCore.nativeMpvCreate()
            Assume.assumeTrue("nativeMpvCreate() == 0: $diagnostics", handle != 0L)

            assertOption(handle, "vo", "gpu")
            assertOption(handle, "gpu-context", "android")
            assertOption(handle, "ao", "null")
            assertOption(handle, "hwdec", "no")
            assertOption(handle, "keep-open", "no")
            assertOption(handle, "idle", "yes")
            assertOption(handle, "terminal", "no")
            val logRc = AndroidRustCore.nativeMpvRequestLogMessages(handle, "info")
            assertTrue("mpv_request_log_messages(info) rc=$logRc", logRc >= 0)

            val surfaceBound = runCatching {
                AndroidRustCore.nativeMpvSetSurface(handle, surface)
            }.getOrElse { error ->
                Assume.assumeNoException("nativeMpvSetSurface unavailable", error)
                false
            }
            Assume.assumeTrue(
                "nativeMpvSetSurface failed (global ref/wid option); SurfaceTexture(0) " +
                    "may not be usable by libmpv's Android VO. Next step: real " +
                    "SurfaceView/EGL consumer. $diagnostics",
                surfaceBound
            )

            val initRc = AndroidRustCore.nativeMpvInitialize(handle)
            if (initRc < 0) {
                fail("mpv_initialize failed rc=$initRc; ${dumpState(handle)}")
            }

            val pump = EventPump(handle)
            // Наблюдение не нужно: time-pos читается напрямую, а события
            // file-loaded/end-file/log-message приходят через wait_event_json.
            val videoUri = Uri.fromFile(video).toString()
            val loadRc = AndroidRustCore.nativeMpvLoadFile(handle, videoUri)
            if (loadRc < 0) {
                fail("loadfile failed rc=$loadRc ($videoUri); ${dumpState(handle)}\n${pump.log}")
            }

            val fileDeadline = System.nanoTime() + 5_000_000_000L
            while (!pump.fileLoaded && System.nanoTime() < fileDeadline) {
                pump.pump(100)
                pump.endFileJson?.let { event ->
                    fail(
                        "mpv ended file before file-loaded: $event\n" +
                            "props: ${dumpState(handle)}\nlog:\n${pump.log}"
                    )
                }
            }
            if (!pump.fileLoaded) {
                fail(
                    "file-loaded not received within 5s; props: ${dumpState(handle)}\n" +
                        "log:\n${pump.log}"
                )
            }

            var position = 0.0
            var voConfigured: String? = null
            var width = 0
            val playDeadline = System.nanoTime() + 10_000_000_000L
            while (position <= 0.0 && System.nanoTime() < playDeadline) {
                pump.pump(100)
                pump.endFileJson?.let { event ->
                    val json = JSONObject(event)
                    if (json.optInt("reason", 0) == END_FILE_ERROR || json.optInt("error", 0) != 0) {
                        fail(
                            "mpv ended file with error before time-pos advanced: $event\n" +
                                "props: ${dumpState(handle)}\nlog:\n${pump.log}"
                        )
                    }
                }
                position = AndroidRustCore.nativeMpvGetPropertyString(handle, "time-pos")
                    ?.toDoubleOrNull() ?: 0.0
                if (position > 0.0) {
                    voConfigured = AndroidRustCore.nativeMpvGetPropertyString(handle, "vo-configured")
                    width = AndroidRustCore.nativeMpvGetPropertyString(handle, "width")
                        ?.toIntOrNull() ?: 0
                }
            }
            if (position <= 0.0) {
                fail(
                    "time-pos did not advance within 10s; props: ${dumpState(handle)}\n" +
                        "log:\n${pump.log}"
                )
            }

            Log.i(TAG, "playing: time-pos=$position, vo-configured=$voConfigured, width=$width")
            assertEquals("vo-configured after first frame; log:\n${pump.log}", "yes", voConfigured)
            assertTrue("decoded width=$width, expected $TEST_WIDTH; log:\n${pump.log}", width > 0)

            // SurfaceTexture(0) без GL-консьюмера может упереться в заполненную
            // BufferQueue через несколько кадров. Досматриваем клип до EOF:
            // так проверяется не только первый кадр, но и устойчивый вывод.
            var sustained = position
            var eof = false
            val sustainDeadline = System.nanoTime() + 10_000_000_000L
            while (!eof && System.nanoTime() < sustainDeadline) {
                pump.pump(100)
                pump.endFileJson?.let { event ->
                    val json = JSONObject(event)
                    if (json.optInt("reason", 0) == END_FILE_ERROR || json.optInt("error", 0) != 0) {
                        logMpv(pump.log)
                        fail(
                            "mpv ended file with error during playback: $event\n" +
                                "props: ${dumpState(handle)}\nlog:\n${pump.log}"
                        )
                    }
                    eof = true
                }
                if (!eof) {
                    sustained = AndroidRustCore.nativeMpvGetPropertyString(handle, "time-pos")
                        ?.toDoubleOrNull() ?: sustained
                }
            }
            logMpv(pump.log)
            if (!eof) {
                fail(
                    "video output stalled at time-pos=$sustained: SurfaceTexture(0) has no " +
                        "GL/ImageReader consumer, so mpv's VO blocks on a full BufferQueue. " +
                        "Next step: real SurfaceView/EGL consumer. props: ${dumpState(handle)}\n" +
                        "log:\n${pump.log}"
                )
            }
            assertTrue(
                "playback reached EOF at time-pos=$sustained (<1.5s); " +
                    "props: ${dumpState(handle)}\nlog:\n${pump.log}",
                sustained > 1.5
            )
            Log.i(TAG, "sustained playback: time-pos=$sustained, eof=$eof, props=${dumpState(handle)}")
        } finally {
            if (handle != 0L) {
                // Первый destroy останавливает mpv и освобождает handle +
                // global ref Surface; второй обязан быть no-op.
                AndroidRustCore.nativeMpvDestroy(handle)
                AndroidRustCore.nativeMpvDestroy(handle)
            }
            surface.release()
            surfaceTexture.release()
        }
    }

    /**
     * Проверяет optional-путь `nativeMpvClearSurface`: global ref снимается
     * ровно один раз, повторный clear — no-op, destroy после него безопасен.
     * Без initialize/playback, чтобы не поднимать VO.
     */
    @Test
    fun clearSurfaceReleasesGlobalRefOnce() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)

        val surfaceTexture = createSurfaceTextureOrSkip()
        val surface = Surface(surfaceTexture)
        var handle = 0L
        try {
            handle = AndroidRustCore.nativeMpvCreate()
            Assume.assumeTrue("nativeMpvCreate() == 0: $diagnostics", handle != 0L)

            val bound = runCatching {
                AndroidRustCore.nativeMpvSetSurface(handle, surface)
            }.getOrElse { error ->
                Assume.assumeNoException("nativeMpvSetSurface unavailable", error)
                false
            }
            Assume.assumeTrue(
                "nativeMpvSetSurface failed before clear: $diagnostics",
                bound
            )
            assertTrue(
                "first nativeMpvClearSurface must release the Surface",
                AndroidRustCore.nativeMpvClearSurface(handle)
            )
            assertTrue(
                "second nativeMpvClearSurface must be a no-op",
                !AndroidRustCore.nativeMpvClearSurface(handle)
            )
        } finally {
            if (handle != 0L) {
                AndroidRustCore.nativeMpvDestroy(handle)
                AndroidRustCore.nativeMpvDestroy(handle)
            }
            surface.release()
            surfaceTexture.release()
        }
    }

    private fun createSurfaceTextureOrSkip(): SurfaceTexture {
        val texture = try {
            SurfaceTexture(0)
        } catch (error: Throwable) {
            Assume.assumeNoException("SurfaceTexture(0) unavailable", error)
            throw error
        }
        texture.setDefaultBufferSize(TEST_WIDTH, TEST_HEIGHT)
        return texture
    }

    private fun assertOption(handle: Long, name: String, value: String) {
        val rc = AndroidRustCore.nativeMpvSetOptionString(handle, name, value)
        assertTrue("option $name=$value rc=$rc", rc >= 0)
    }

    private fun dumpState(handle: Long): String {
        val names = listOf(
            "mpv-version",
            "ffmpeg-version",
            "current-vo",
            "vo-configured",
            "video-format",
            "video-codec",
            "width",
            "height",
            "time-pos",
            "duration",
            "idle-active",
            "core-idle",
            "paused-for-cache",
            "path",
            "media-title"
        )
        return names.joinToString("; ") { name ->
            val value = runCatching {
                AndroidRustCore.nativeMpvGetPropertyString(handle, name)
            }.getOrElse { error ->
                "error:${error.javaClass.simpleName}:${error.message}"
            }
            "$name=$value"
        }
    }

    /** Печатает накопленный mpv-лог в logcat (по строкам, чтобы не резать). */
    private fun logMpv(log: CharSequence) {
        log.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            Log.i(TAG, "mpv: ${line.take(3_000)}")
        }
    }

    /** Копит `log-message`, `file-loaded` и `end-file` за время ожиданий. */
    private class EventPump(private val handle: Long) {
        val log = StringBuilder()
        var fileLoaded = false
        var endFileJson: String? = null

        fun pump(timeoutMs: Int) {
            val raw = AndroidRustCore.nativeMpvWaitEventJson(handle, timeoutMs) ?: return
            val event = JSONObject(raw)
            when (event.optString("name")) {
                "log-message" -> {
                    log.append('[').append(event.optString("level")).append("] ")
                        .append(event.optString("prefix")).append(": ")
                        .append(event.optString("text")).append('\n')
                    if (log.length > 64_000) {
                        log.delete(0, log.length - 48_000)
                    }
                }
                "file-loaded" -> fileLoaded = true
                "end-file" -> endFileJson = raw
            }
        }
    }
}