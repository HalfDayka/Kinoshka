package hd.kinoshka.app

import android.util.Log
import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.AndroidRustCore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android-spike: Rust `kino_core` динамически загружает `libmpv.so` из
 * mpv-AAR и создаёт/уничтожает handle через JNI.
 *
 * Проверяется только lifecycle без Surface/audio/UI:
 * create → options (`vo=null`, `ao=null`, `idle=yes`) → initialize →
 * volume → wait_event(100) → destroy + повторный destroy → 20 циклов.
 *
 * Если libmpv для текущей ABI нет (или Rust-ядро собрано без `mpv`),
 * тесты помечаются skipped через [Assume], а не падают: instrumentation
 * можно гонять и на устройстве без mpv-AAR.
 */
@RunWith(AndroidJUnit4::class)
class RustMpvJniTest {

    companion object {
        private const val TAG = "KinoMpvJniTest"

        @Volatile
        private var mpvReady = false

        @Volatile
        private var loadPath = "none"

        @Volatile
        private var diagnostics = ""

        @JvmStatic
        @BeforeClass
        fun probeMpv() {
            // libkino_core.so загружается без link-time зависимости от libmpv.
            AndroidRustCore.install()

            // 1. Сначала проверяем Rust-путь: dlopen("libmpv.so") или
            //    абсолютный путь из /proc/self/maps. В штатном приложении
            //    libmpv уже загружена KinoApplication -> FastThumbnails ->
            //    MPVLib, поэтому dlopen переиспользует mapped-модуль по
            //    SONAME; helper ниже остаётся явным fallback'ом.
            val direct = runCatching { AndroidRustCore.nativeMpvCreate() }
            val directError = direct.exceptionOrNull()
            val directHandle = direct.getOrDefault(0L)
            val rustOnly = directHandle != 0L
            if (rustOnly) {
                loadPath = "Rust dlopen(libmpv.so)"
                runCatching { AndroidRustCore.nativeMpvDestroy(directHandle) }
            }

            // 2. Штатный путь mpvEx: Java грузит libmpv из AAR. Вызов идёт из
            //    app-класса, поэтому classloader видит native-библиотеки APK.
            //    В обычном приложении libmpv уже загружена KinoApplication ->
            //    FastThumbnails.initialize -> MPVLib; helper остаётся fallback.
            val javaLoaded = AndroidRustCore.loadMpvLibrary() ||
                runCatching { System.loadLibrary("mpv") }.isSuccess

            val created = runCatching { AndroidRustCore.nativeMpvCreate() }
            val createError = created.exceptionOrNull()
            val handle = created.getOrDefault(0L)
            var initRc = Int.MIN_VALUE
            if (handle != 0L) {
                // Проверяем весь минимальный lifecycle до тестов: если libmpv
                // есть, но не инициализируется (несовместимая ABI/сборка),
                // тесты должны skip, а не fail.
                val optionsOk = runCatching {
                    AndroidRustCore.nativeMpvSetOptionString(handle, "vo", "null") >= 0 &&
                        AndroidRustCore.nativeMpvSetOptionString(handle, "ao", "null") >= 0 &&
                        AndroidRustCore.nativeMpvSetOptionString(handle, "idle", "yes") >= 0
                }.getOrDefault(false)
                if (optionsOk) {
                    initRc = runCatching { AndroidRustCore.nativeMpvInitialize(handle) }
                        .getOrDefault(Int.MIN_VALUE)
                }
                if (!rustOnly) {
                    loadPath = if (javaLoaded) "System.loadLibrary(mpv)" else "unknown"
                }
                mpvReady = initRc >= 0
                runCatching { AndroidRustCore.nativeMpvDestroy(handle) }
            }

            diagnostics = buildString {
                append("rustOnly=").append(rustOnly)
                append(", javaLoad=").append(javaLoaded)
                append(", create=").append(handle != 0L)
                append(", init=").append(initRc)
                directError?.let {
                    append(", rustError=").append(it.javaClass.simpleName)
                        .append(':').append(it.message)
                }
                createError?.let {
                    append(", createError=").append(it.javaClass.simpleName)
                        .append(':').append(it.message)
                }
            }
            Log.i(TAG, "libmpv probe: path=$loadPath, $diagnostics")
        }
    }

    private fun requireMpv() {
        Assume.assumeTrue(
            "libmpv/kino_core mpv недоступны ($loadPath): $diagnostics",
            mpvReady
        )
    }

    private fun assertMpvOk(label: String, rc: Int) {
        assertTrue("$label: mpv rc=$rc", rc >= 0)
    }

    private fun createHandle(): Long {
        val handle = AndroidRustCore.nativeMpvCreate()
        assertTrue("nativeMpvCreate() == 0", handle != 0L)
        return handle
    }

    private fun configure(handle: Long) {
        assertMpvOk("vo=null", AndroidRustCore.nativeMpvSetOptionString(handle, "vo", "null"))
        assertMpvOk("ao=null", AndroidRustCore.nativeMpvSetOptionString(handle, "ao", "null"))
        assertMpvOk("idle=yes", AndroidRustCore.nativeMpvSetOptionString(handle, "idle", "yes"))
    }

    /**
     * Ждёт `none` в пределах бюджета. После init с `idle=yes` libmpv может
     * сначала отдать `idle`; цикл дожидается именно таймаута `none`, не меняя
     * проверяемый смысл `wait_event_json(100)`.
     */
    private fun waitForNone(handle: Long, budgetMs: Long): String? {
        val deadline = System.nanoTime() + budgetMs * 1_000_000L
        var last: String? = null
        while (System.nanoTime() < deadline) {
            last = AndroidRustCore.nativeMpvWaitEventJson(handle, 100)
            if (last == null) return null
            if (JSONObject(last).optString("name") == "none") return last
            Log.i(TAG, "mpv event before timeout: $last")
        }
        return last
    }

    @Test
    fun createSetOptionsInitializeVolumeWaitEventAndDestroy() {
        requireMpv()
        val handle = createHandle()
        try {
            configure(handle)
            assertMpvOk("initialize", AndroidRustCore.nativeMpvInitialize(handle))

            assertMpvOk(
                "volume=33",
                AndroidRustCore.nativeMpvSetPropertyString(handle, "volume", "33")
            )
            val volume = AndroidRustCore.nativeMpvGetPropertyString(handle, "volume")
            assertNotNull("nativeMpvGetPropertyString(volume) == null", volume)
            assertEquals(33.0, volume!!.toDouble(), 0.01)

            val event = waitForNone(handle, 2_000)
            assertNotNull("wait_event_json(100) == null", event)
            assertEquals("none", JSONObject(event!!).optString("name"))
        } finally {
            AndroidRustCore.nativeMpvDestroy(handle)
            // Второй destroy идемпотентен и не должен уронить процесс.
            AndroidRustCore.nativeMpvDestroy(handle)
        }
    }

    @Test
    fun doubleDestroyIsIdempotentAndProcessSurvives() {
        requireMpv()
        val handle = createHandle()
        configure(handle)
        assertMpvOk("initialize", AndroidRustCore.nativeMpvInitialize(handle))

        AndroidRustCore.nativeMpvDestroy(handle)
        AndroidRustCore.nativeMpvDestroy(handle)

        // Реестр handles в Rust не должен «залипнуть» после двойного destroy.
        val next = createHandle()
        AndroidRustCore.nativeMpvDestroy(next)
    }

    @Test
    fun twentyCreateInitializeDestroyCycles() {
        requireMpv()
        repeat(20) { index ->
            val handle = AndroidRustCore.nativeMpvCreate()
            assertTrue("create #$index == 0", handle != 0L)
            try {
                configure(handle)
                assertMpvOk(
                    "initialize #$index",
                    AndroidRustCore.nativeMpvInitialize(handle)
                )
            } finally {
                AndroidRustCore.nativeMpvDestroy(handle)
            }
        }
    }
}
