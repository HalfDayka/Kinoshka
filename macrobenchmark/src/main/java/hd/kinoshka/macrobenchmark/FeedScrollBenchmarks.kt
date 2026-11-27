package hd.kinoshka.macrobenchmark

import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Fling through the recommendation feed (a Compose VerticalPager).
 *
 * The feed is the third section of the home screen's bottom pill. The pill buttons expose
 * content descriptions (Библиотека, Обзор, Лента, Профиль), so setup taps the "Лента"
 * item by description and then verifies the feed's section pill is on screen.
 *
 * Requires network: the feed needs its first page of recommendations to exist.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class FeedScrollBenchmarks {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun feedScroll() {
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            iterations = 5,
            startupMode = StartupMode.WARM,
            setupBlock = {
                pressHome()
                startActivityAndWait()
                openRecommendationFeed()
            },
        ) {
            repeat(SWIPES_PER_ITERATION) {
                device.swipe(
                    device.displayWidth / 2,
                    (device.displayHeight * 0.78f).toInt(),
                    device.displayWidth / 2,
                    (device.displayHeight * 0.22f).toInt(),
                    SWIPE_STEPS,
                )
                // Let the pager snap to the next card before the next gesture.
                Thread.sleep(SWIPE_SETTLE_MS)
            }
        }
    }

    private fun MacrobenchmarkScope.openRecommendationFeed() {
        val feedTab = device.wait(Until.findObject(By.desc(FEED_TAB_DESCRIPTION)), UI_TIMEOUT_MS)
        checkNotNull(feedTab) {
            "Bottom navigation item \"$FEED_TAB_DESCRIPTION\" not found within ${UI_TIMEOUT_MS}ms"
        }
        feedTab.click()

        // First visit shows the FILMS -> SERIES -> ANIME taste wizard; skip each step so the
        // pager underneath can be measured. On later runs the wizard is already gone.
        var skips = 0
        while (skips < MAX_ONBOARDING_SKIPS) {
            val skip = device.findObject(By.text(ONBOARDING_SKIP_TEXT)) ?: break
            skip.click()
            skips++
            Thread.sleep(ONBOARDING_STEP_MS)
        }

        check(device.wait(Until.hasObject(By.descContains(FEED_READY_DESCRIPTION)), UI_TIMEOUT_MS)) {
            "Recommendation feed did not become visible within ${UI_TIMEOUT_MS}ms"
        }
        // First page comes from the network; let the pager mount its cards.
        Thread.sleep(FEED_LOAD_SETTLE_MS)
    }

    private companion object {
        const val FEED_TAB_DESCRIPTION = "Лента"
        const val FEED_READY_DESCRIPTION = "Раздел"
        const val ONBOARDING_SKIP_TEXT = "Пропустить"
        const val MAX_ONBOARDING_SKIPS = 3
        const val ONBOARDING_STEP_MS = 600L
        const val UI_TIMEOUT_MS = 15_000L
        const val FEED_LOAD_SETTLE_MS = 2_000L
        const val SWIPES_PER_ITERATION = 4
        const val SWIPE_STEPS = 18
        const val SWIPE_SETTLE_MS = 400L
    }
}
