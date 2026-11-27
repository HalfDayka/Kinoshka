package hd.kinoshka.app

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Проверяет, что APK действительно пригоден для Android TV: leanback-запуск,
 * TV UI mode и отсутствие обязательного touchscreen. На телефоне — skip.
 */
@RunWith(AndroidJUnit4::class)
class TvPlatformTest {

    @Test
    fun leanbackLauncherAndTvModeAreAvailable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTv = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        assumeTrue("не TV-устройство", isTv)

        assertTrue(
            "Android TV должен объявлять leanback feature",
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        )
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val requiredTouch = info.reqFeatures?.any {
            it.name == PackageManager.FEATURE_TOUCHSCREEN
        } == true
        assertFalse("TV-сборка не должна требовать touchscreen", requiredTouch)

        val leanback = context.packageManager.getLeanbackLaunchIntentForPackage(context.packageName)
        assertNotNull("нет LEANBACK_LAUNCHER intent", leanback)
        assertTrue(
            "leanback intent должен иметь категорию LEANBACK_LAUNCHER",
            leanback!!.categories?.contains(Intent.CATEGORY_LEANBACK_LAUNCHER) == true
        )
    }
}
