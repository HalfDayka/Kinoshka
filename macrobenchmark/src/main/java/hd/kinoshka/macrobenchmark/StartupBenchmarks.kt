package hd.kinoshka.macrobenchmark

import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold/warm launch of the real app entry point.
 *
 * Run on a device/emulator (API 26+) with:
 * `.\gradlew.bat :macrobenchmark:connectedDebugAndroidTest`
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class StartupBenchmarks {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun coldStartup() = measureStartup(StartupMode.COLD)

    @Test
    fun warmStartup() = measureStartup(StartupMode.WARM)

    private fun measureStartup(startupMode: StartupMode) {
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(StartupTimingMetric()),
            iterations = 5,
            startupMode = startupMode,
            setupBlock = {
                pressHome()
                // WARM needs a live background process, so launch once before measuring.
                startActivityAndWait()
            },
        ) {
            // Resolves the launcher intent of hd.kinoshka.app/.MainActivity.
            startActivityAndWait()
        }
    }
}

internal const val TARGET_PACKAGE = "hd.kinoshka.app"
