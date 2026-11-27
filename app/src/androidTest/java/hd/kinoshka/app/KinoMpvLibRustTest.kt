package hd.kinoshka.app

import android.graphics.SurfaceTexture
import android.net.Uri
import android.util.Log
import android.view.Surface
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.AndroidRustCore
import hd.kinoshka.app.player.KinoMpvLib
import `is`.xyz.mpv.MPVNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Проверяет Rust-бэкенд [KinoMpvLib] целиком: create -> options ->
 * initialize -> observe -> loadfile -> command -> node property -> destroy.
 *
 * Тест идёт без Surface (`vo=null`), чтобы не зависеть от EGL эмулятора:
 * проверяются команды, свойства и событийный цикл, а не видео-выход
 * (для него есть отдельный `RustMpvSurfaceTest`).
 */
@RunWith(AndroidJUnit4::class)
class KinoMpvLibRustTest {
    companion object {
        private const val TAG = "KinoMpvLibRustTest"
        private const val TEST_ASSET = "kino-test.mp4"

        @Volatile
        private var mpvReady = false

        @Volatile
        private var diagnostics = "probe not run"

        @JvmStatic
        @BeforeClass
        fun probe() {
            val install = runCatching { AndroidRustCore.install() }
            val load = runCatching { AndroidRustCore.loadMpvLibrary() }
            val create = runCatching { AndroidRustCore.nativeMpvCreate() }
            val handle = create.getOrDefault(0L)
            mpvReady = handle != 0L
            if (handle != 0L) runCatching { AndroidRustCore.nativeMpvDestroy(handle) }
            diagnostics = buildString {
                append("install=").append(install.isSuccess)
                append(", loadMpv=").append(load.getOrElse { false })
                append(", create=").append(handle != 0L)
                install.exceptionOrNull()?.let { append(", installError=").append(it.message) }
                load.exceptionOrNull()?.let { append(", loadError=").append(it.message) }
                create.exceptionOrNull()?.let { append(", createError=").append(it.message) }
            }
            Log.i(TAG, "probe: $diagnostics")
        }
    }

    @Test
    fun rustFacadeLoadsFileReportsPropertiesAndNodes() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val video = File(context.cacheDir, "kino-facade-$TEST_ASSET")
        testContext.assets.open(TEST_ASSET).use { input ->
            video.outputStream().use { output -> input.copyTo(output) }
        }
        assertTrue("copied $TEST_ASSET is empty", video.length() > 0)

        val events = CopyOnWriteArrayList<String>()
        val properties = ConcurrentHashMap<String, Any?>()
        val fileLoaded = CountDownLatch(1)
        val observer =
            object : KinoMpvLib.EventObserver {
                override fun eventProperty(property: String) {
                    properties[property] = "null"
                }

                override fun eventProperty(property: String, value: Long) {
                    properties[property] = value
                }

                override fun eventProperty(property: String, value: Boolean) {
                    properties[property] = value
                }

                override fun eventProperty(property: String, value: String) {
                    properties[property] = value
                }

                override fun eventProperty(property: String, value: Double) {
                    properties[property] = value
                }

                override fun eventProperty(property: String, value: MPVNode) {
                    properties[property] = value.toJson()
                }

                override fun event(eventId: Int, data: MPVNode) {
                    events.add("$eventId:${data.toJson()}")
                    if (eventId == KinoMpvLib.MpvEvent.MPV_EVENT_FILE_LOADED) {
                        fileLoaded.countDown()
                    }
                }
            }

        KinoMpvLib.forceBackendForTest(KinoMpvLib.Backend.RUST)
        KinoMpvLib.addObserver(observer)
        try {
            KinoMpvLib.create(context)
            assertTrue("Rust session did not start", KinoMpvLib.activeBackend == KinoMpvLib.Backend.RUST)

            assertEquals(0, KinoMpvLib.setOptionString("vo", "null"))
            assertEquals(0, KinoMpvLib.setOptionString("ao", "null"))
            assertEquals(0, KinoMpvLib.setOptionString("hwdec", "no"))
            assertEquals(0, KinoMpvLib.setOptionString("idle", "yes"))
            assertEquals(0, KinoMpvLib.setOptionString("keep-open", "no"))
            assertEquals(0, KinoMpvLib.setOptionString("terminal", "no"))

            KinoMpvLib.observeProperty("pause", KinoMpvLib.MpvFormat.MPV_FORMAT_FLAG)
            KinoMpvLib.observeProperty("time-pos", KinoMpvLib.MpvFormat.MPV_FORMAT_DOUBLE)
            KinoMpvLib.observeProperty("track-list", KinoMpvLib.MpvFormat.MPV_FORMAT_NODE)
            KinoMpvLib.initialize()

            KinoMpvLib.command("loadfile", Uri.fromFile(video).toString(), "replace")
            assertTrue(
                "file-loaded not received; events=$events props=$properties",
                fileLoaded.await(10, TimeUnit.SECONDS),
            )

            waitUntil(10_000) {
                (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.0
            }
            waitUntil(5_000) { properties.containsKey("time-pos") }

            val position = KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0
            assertTrue("time-pos did not advance: $position", position > 0.0)
            Log.i(TAG, "playing: time-pos=$position props=$properties")

            KinoMpvLib.setPropertyBoolean("pause", true)
            waitUntil(2_000) { KinoMpvLib.getPropertyBoolean("pause") == true }
            assertEquals(true, KinoMpvLib.getPropertyBoolean("pause"))
            KinoMpvLib.setPropertyBoolean("pause", false)

            val seekRc = KinoMpvLib.command("seek", "0.2", "absolute")
            assertEquals("command(seek) failed", 0, seekRc)

            val node = KinoMpvLib.getPropertyNode("track-list")
            assertNotNull("track-list node is null", node)
            val json = node!!.toJson()
            assertTrue("track-list has no video track: $json", json.contains("\"video\""))
            Log.i(TAG, "track-list=$json")

            val titleNode = KinoMpvLib.getPropertyNode("metadata")
            assertNotNull("metadata node is null", titleNode)
        } finally {
            KinoMpvLib.removeObserver(observer)
            KinoMpvLib.destroy()
        }
    }

    @Test
    fun rustFacadeProducesThumbnailWithSurface() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val video = File(context.cacheDir, "kino-thumb-$TEST_ASSET")
        testContext.assets.open(TEST_ASSET).use { input ->
            video.outputStream().use { output -> input.copyTo(output) }
        }

        val surfaceTexture = runCatching { SurfaceTexture(0) }.getOrNull()
        Assume.assumeNotNull("SurfaceTexture unavailable", surfaceTexture)
        surfaceTexture!!.setDefaultBufferSize(320, 180)
        val surface = Surface(surfaceTexture)
        val fileLoaded = CountDownLatch(1)
        val observer =
            object : KinoMpvLib.EventObserver {
                override fun eventProperty(property: String) = Unit
                override fun eventProperty(property: String, value: Long) = Unit
                override fun eventProperty(property: String, value: Boolean) = Unit
                override fun eventProperty(property: String, value: String) = Unit
                override fun eventProperty(property: String, value: Double) = Unit
                override fun eventProperty(property: String, value: MPVNode) = Unit

                override fun event(eventId: Int, data: MPVNode) {
                    if (eventId == KinoMpvLib.MpvEvent.MPV_EVENT_FILE_LOADED) fileLoaded.countDown()
                }
            }

        KinoMpvLib.forceBackendForTest(KinoMpvLib.Backend.RUST)
        KinoMpvLib.addObserver(observer)
        try {
            KinoMpvLib.create(context)
            assertEquals(0, KinoMpvLib.setOptionString("vo", "gpu"))
            assertEquals(0, KinoMpvLib.setOptionString("gpu-context", "android"))
            assertEquals(0, KinoMpvLib.setOptionString("ao", "null"))
            assertEquals(0, KinoMpvLib.setOptionString("hwdec", "no"))
            assertEquals(0, KinoMpvLib.setOptionString("keep-open", "no"))
            assertEquals(0, KinoMpvLib.setOptionString("idle", "yes"))
            assertEquals(0, KinoMpvLib.setOptionString("screenshot-format", "jpg"))
            assertTrue("attachSurface failed", KinoMpvLib.attachSurface(surface))
            KinoMpvLib.initialize()
            KinoMpvLib.command("loadfile", Uri.fromFile(video).toString(), "replace")
            assertTrue("file-loaded not received", fileLoaded.await(10, TimeUnit.SECONDS))
            waitUntil(10_000) { (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.3 }

            val thumbnail = KinoMpvLib.grabThumbnail(180)
            assertNotNull("Rust thumbnail is null", thumbnail)
            assertTrue("thumbnail width=${thumbnail!!.width}", thumbnail.width > 0)
            assertTrue("thumbnail height=${thumbnail.height}", thumbnail.height in 1..180)
            Log.i(TAG, "thumbnail=${thumbnail.width}x${thumbnail.height}")
        } finally {
            KinoMpvLib.removeObserver(observer)
            KinoMpvLib.destroy()
            runCatching { surface.release() }
            surfaceTexture.release()
        }
    }

    @Test
    fun rustFacadeAddsExternalSubtitleTrack() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val video = File(context.cacheDir, "kino-sub-$TEST_ASSET")
        testContext.assets.open(TEST_ASSET).use { input ->
            video.outputStream().use { output -> input.copyTo(output) }
        }
        val subtitle = File(context.cacheDir, "kino-sub.srt")
        subtitle.writeText(
            """
            1
            00:00:00,000 --> 00:00:02,000
            Hello from Rust subtitles
            """.trimIndent(),
        )

        val fileLoaded = CountDownLatch(1)
        val observer =
            object : KinoMpvLib.EventObserver {
                override fun eventProperty(property: String) = Unit
                override fun eventProperty(property: String, value: Long) = Unit
                override fun eventProperty(property: String, value: Boolean) = Unit
                override fun eventProperty(property: String, value: String) = Unit
                override fun eventProperty(property: String, value: Double) = Unit
                override fun eventProperty(property: String, value: MPVNode) = Unit

                override fun event(eventId: Int, data: MPVNode) {
                    if (eventId == KinoMpvLib.MpvEvent.MPV_EVENT_FILE_LOADED) fileLoaded.countDown()
                }
            }

        KinoMpvLib.forceBackendForTest(KinoMpvLib.Backend.RUST)
        KinoMpvLib.addObserver(observer)
        try {
            KinoMpvLib.create(context)
            assertEquals(0, KinoMpvLib.setOptionString("vo", "null"))
            assertEquals(0, KinoMpvLib.setOptionString("ao", "null"))
            assertEquals(0, KinoMpvLib.setOptionString("hwdec", "no"))
            assertEquals(0, KinoMpvLib.setOptionString("idle", "yes"))
            assertEquals(0, KinoMpvLib.setOptionString("sub-auto", "no"))
            KinoMpvLib.initialize()
            KinoMpvLib.command("loadfile", Uri.fromFile(video).toString(), "replace")
            assertTrue("file-loaded not received", fileLoaded.await(10, TimeUnit.SECONDS))

            val addRc = KinoMpvLib.command("sub-add", Uri.fromFile(subtitle).toString(), "select")
            assertEquals("sub-add failed", 0, addRc)
            waitUntil(5_000) {
                KinoMpvLib.getPropertyNode("track-list")
                    ?.toJson()
                    ?.contains("\"type\":\"sub\"") == true
            }
            val trackList = KinoMpvLib.getPropertyNode("track-list")?.toJson().orEmpty()
            assertTrue("external subtitle track missing: $trackList", trackList.contains("\"sub\""))
            assertTrue("sid was not selected", (KinoMpvLib.getPropertyInt("sid") ?: -1) >= 0)

            KinoMpvLib.command("seek", "0.5", "absolute")
            waitUntil(5_000) {
                KinoMpvLib.getPropertyString("sub-text")
                    ?.contains("Hello from Rust subtitles") == true
            }
            val subText = KinoMpvLib.getPropertyString("sub-text")
            assertTrue("sub-text not decoded: $subText", subText?.contains("Hello") == true)
            Log.i(TAG, "subtitle track: $trackList text=$subText")
        } finally {
            KinoMpvLib.removeObserver(observer)
            KinoMpvLib.destroy()
            subtitle.delete()
        }
    }

    @Test
    fun rustFacadeRebindsSurfaceAfterDetach() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val video = File(context.cacheDir, "kino-rebind-$TEST_ASSET")
        testContext.assets.open(TEST_ASSET).use { input ->
            video.outputStream().use { output -> input.copyTo(output) }
        }

        val firstTexture = runCatching { SurfaceTexture(0) }.getOrNull()
        Assume.assumeNotNull("SurfaceTexture unavailable", firstTexture)
        firstTexture!!.setDefaultBufferSize(320, 180)
        val firstSurface = Surface(firstTexture)
        val secondTexture = SurfaceTexture(0).apply { setDefaultBufferSize(320, 180) }
        val secondSurface = Surface(secondTexture)

        KinoMpvLib.forceBackendForTest(KinoMpvLib.Backend.RUST)
        try {
            KinoMpvLib.create(context)
            assertEquals(0, KinoMpvLib.setOptionString("vo", "gpu"))
            assertEquals(0, KinoMpvLib.setOptionString("gpu-context", "android"))
            assertEquals(0, KinoMpvLib.setOptionString("ao", "null"))
            assertEquals(0, KinoMpvLib.setOptionString("hwdec", "no"))
            assertEquals(0, KinoMpvLib.setOptionString("loop-file", "inf"))
            assertEquals(0, KinoMpvLib.setOptionString("idle", "yes"))
            assertTrue("attachSurface #1 failed", KinoMpvLib.attachSurface(firstSurface))
            KinoMpvLib.initialize()
            KinoMpvLib.command("loadfile", Uri.fromFile(video).toString(), "replace")
            waitUntil(10_000) { (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.2 }
            assertEquals("yes", KinoMpvLib.getPropertyString("vo-configured"))

            KinoMpvLib.detachSurface()
            Thread.sleep(250)
            assertTrue("attachSurface #2 failed", KinoMpvLib.attachSurface(secondSurface))
            waitUntil(10_000) { KinoMpvLib.getPropertyString("vo-configured") == "yes" }
            val before = KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0
            waitUntil(5_000) { (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > before }
            Log.i(TAG, "surface rebound: time-pos=$before -> ${KinoMpvLib.getPropertyDouble("time-pos")}")
        } finally {
            KinoMpvLib.destroy()
            runCatching { firstSurface.release() }
            runCatching { secondSurface.release() }
            firstTexture.release()
            secondTexture.release()
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }
}
