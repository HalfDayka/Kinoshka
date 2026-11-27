package hd.kinoshka.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import app.marlboroadvance.mpvex.ui.player.MPVPipHelper
import app.marlboroadvance.mpvex.ui.player.PlayerActivity
import hd.kinoshka.app.data.source.AndroidRustCore
import hd.kinoshka.app.player.KinoMpvLib
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Детерминированные lifecycle-сценарии Rust-плеера без HOME/recents.
 *
 * HOME на TV-эмуляторе нестабилен на уровне WindowManager (окно иногда
 * остаётся GONE и не получает surface), поэтому тесты проверяют то, что
 * действительно контролирует приложение:
 *
 * 1. Пересоздание Activity (config change): старый Rust handle уничтожается,
 *    новый View поднимает новый handle, Surface привязывается, видео играет.
 * 2. PiP: helper обновляет params вне main thread и не падает на устройстве
 *    без `android.software.picture_in_picture`.
 * 3. Повторный destroy фасада идемпотентен, после него можно создать новую
 *    сессию и загрузить файл.
 *
 * Тесты не используют `ActivityScenario.recreate()` вместе с PiP и не
 * полагаются на системный HOME, поэтому не должны быть flaky.
 */
@RunWith(AndroidJUnit4::class)
class RustMpvLifecycleTest {

    companion object {
        private const val TAG = "RustMpvLifecycleTest"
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

    @After
    fun cleanup() {
        runCatching { KinoMpvLib.destroy() }
    }

    @Test
    fun activityRecreateRebindsSurfaceAndKeepsPlaying() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)

        val video = copyTestClip("kino-lifecycle-recreate")
        val scenario = launchPlayer(video)
        try {
            KinoMpvLib.forceBackendForTest(KinoMpvLib.Backend.RUST)
            waitUntil(20_000, "initial playback did not start") {
                KinoMpvLib.hasRustSession() &&
                    (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.05
            }
            waitUntil(10_000, "initial VO not configured") {
                KinoMpvLib.getPropertyString("vo-configured") == "yes"
            }
            KinoMpvLib.setPropertyBoolean("pause", false)
            KinoMpvLib.command("seek", "0", "absolute")
            waitUntil(10_000, "initial playback did not reach 0.2 s") {
                (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.2
            }

            // Use Activity.recreate() directly: ActivityScenario.recreate()
            // waits for its own RESUMED bookkeeping and times out on this TV
            // build while the old window is still tearing down. The player
            // path exercised is the same config-change recreate.
            scenario.onActivity { activity -> activity.recreate() }

            // The old handle is torn down and a new one is created by the new
            // View; playback must come back on the new Surface.
            waitUntil(20_000, "playback did not resume after recreate") {
                KinoMpvLib.hasRustSession() &&
                    (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.05
            }
            // The new core has fresh options: rewind and start before the 2 s
            // asset reaches EOF.
            KinoMpvLib.command("seek", "0", "absolute")
            waitUntil(10_000, "VO not configured after recreate") {
                KinoMpvLib.getPropertyString("vo-configured") == "yes"
            }
            waitUntil(5_000, "decoded frame missing after recreate") {
                (KinoMpvLib.getPropertyInt("width") ?: 0) > 0
            }
            // A configured VO + a decoded frame means the new core is bound to
            // the new Surface; playback policy (pause) belongs to PlayerActivity
            // and is intentionally not asserted here.
            val vo = KinoMpvLib.getPropertyString("current-vo")
            val width = KinoMpvLib.getPropertyInt("width") ?: 0
            assertTrue("unexpected VO after recreate: $vo", vo?.startsWith("gpu") == true)
            assertTrue("no decoded frame after recreate: width=$width", width > 0)
            Log.i(TAG, "recreate ok: vo=$vo width=$width")
        } finally {
            scenario.close()
            video.delete()
        }
    }

    @Test
    fun pipHelperUpdatesParamsWithoutBlockingMainThread() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Assume.assumeTrue(
            "PiP is phone/tablet only; Android TV skips it",
            !hd.kinoshka.app.util.isTvDevice(context)
        )

        val video = copyTestClip("kino-lifecycle-pip")
        val scenario = launchPlayer(video)
        try {
            waitUntil(20_000, "playback did not start for PiP test") {
                KinoMpvLib.hasRustSession() &&
                    (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.05
            }
            KinoMpvLib.setPropertyString("loop-file", "inf")

            var paramsAspect: Float? = null
            var paramsActions = 0
            var helper: MPVPipHelper? = null
            val elapsed = LongArray(1)
            scenario.onActivity { activity ->
                val pipHelper = MPVPipHelper(activity, activity.player)
                helper = pipHelper
                val started = SystemClock.elapsedRealtime()
                pipHelper.updatePictureInPictureParams()
                elapsed[0] = SystemClock.elapsedRealtime() - started
            }
            val hasPip =
                InstrumentationRegistry.getInstrumentation().targetContext.packageManager
                    .hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
            // Params are read on a worker and applied on the main thread; the
            // aspect read does not depend on system PiP support.
            waitUntil(5_000, "PiP aspect was not read") {
                var ratioSet = false
                scenario.onActivity {
                    ratioSet = helper?.buildPipParamsForTest()?.aspectRatio != null
                }
                ratioSet
            }
            scenario.onActivity {
                val params = helper?.buildPipParamsForTest()
                paramsAspect = params?.aspectRatio?.toFloat()
                paramsActions = params?.actions?.size ?: 0
            }
            Log.i(
                TAG,
                "pip supported=${
                    InstrumentationRegistry.getInstrumentation().targetContext.packageManager
                        .hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
                } paramsAspect=$paramsAspect actions=$paramsActions enqueueMs=${elapsed[0]}",
            )
            assertTrue(
                "updatePictureInPictureParams blocked the main thread for ${elapsed[0]} ms",
                elapsed[0] < 500,
            )
            if (paramsAspect != null) {
                // Asset is 320x180 (16:9).
                assertEquals("PiP aspect ratio", 16f / 9f, paramsAspect!!, 0.05f)
                assertTrue("PiP actions missing", paramsActions >= 3)
            }

            // Must be a no-op / safe failure, never a crash, on devices (TV
            // AVD) where the system refuses app PiP.
            scenario.onActivity { activity ->
                activity.enterPipModeHidingOverlay()
            }
            Thread.sleep(300)
            scenario.onActivity { activity ->
                assertFalse(
                    "unexpected PiP state on a device without PiP support",
                    !activity.packageManager
                        .hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
                        activity.isInPictureInPictureMode,
                )
            }
        } finally {
            scenario.close()
            video.delete()
        }
    }

    @Test
    fun repeatedDestroyIsIdempotentAndSessionCanBeRecreated() {
        Assume.assumeTrue("libmpv unavailable: $diagnostics", mpvReady)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val video = copyTestClip("kino-lifecycle-destroy")

        KinoMpvLib.forceBackendForTest(KinoMpvLib.Backend.RUST)
        KinoMpvLib.create(context)
        KinoMpvLib.setOptionString("vo", "null")
        KinoMpvLib.setOptionString("ao", "null")
        KinoMpvLib.setOptionString("hwdec", "no")
        KinoMpvLib.setOptionString("idle", "yes")
        KinoMpvLib.initialize()
        KinoMpvLib.command("loadfile", Uri.fromFile(video).toString(), "replace")
        waitUntil(10_000, "file did not play before destroy") {
            (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.05
        }

        KinoMpvLib.destroy()
        KinoMpvLib.destroy()
        assertFalse("session still alive after destroy", KinoMpvLib.hasRustSession())

        KinoMpvLib.create(context)
        KinoMpvLib.setOptionString("vo", "null")
        KinoMpvLib.setOptionString("ao", "null")
        KinoMpvLib.setOptionString("hwdec", "no")
        KinoMpvLib.setOptionString("idle", "yes")
        KinoMpvLib.initialize()
        KinoMpvLib.command("loadfile", Uri.fromFile(video).toString(), "replace")
        waitUntil(10_000, "new session did not play after destroy") {
            (KinoMpvLib.getPropertyDouble("time-pos") ?: 0.0) > 0.05
        }
        assertNotNull(
            "new session did not expose track-list",
            KinoMpvLib.getPropertyNode("track-list"),
        )
        KinoMpvLib.destroy()
        video.delete()
    }

    private fun launchPlayer(video: File): ActivityScenario<PlayerActivity> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Keep short test assets alive past EOF and avoid playlist side effects.
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean("close_after_eof", false)
            .putBoolean("playlist_mode", false)
            .putBoolean("autoplay_next_video", false)
            .putBoolean("auto_pip_on_navigation", false)
            .commit()

        val intent =
            Intent(context, PlayerActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = Uri.fromFile(video)
                putExtra("kino_player_core", "rust")
                putExtra("filename", video.name)
            }
        val scenario = ActivityScenario.launch<PlayerActivity>(intent)
        scenario.onActivity { activity ->
            Assume.assumeTrue(
                "Rust backend unavailable: $diagnostics",
                KinoMpvLib.isRustBackend,
            )
            assertNotNull("player view is missing", activity.player)
        }
        return scenario
    }

    private fun copyTestClip(prefix: String): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val video = File(context.cacheDir, "$prefix-$TEST_ASSET")
        testContext.assets.open(TEST_ASSET).use { input ->
            video.outputStream().use { output -> input.copyTo(output) }
        }
        assertTrue("copied $TEST_ASSET is empty", video.length() > 0)
        return video
    }

    private fun waitUntil(timeoutMs: Long, message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        assertTrue(message, condition())
    }
}
