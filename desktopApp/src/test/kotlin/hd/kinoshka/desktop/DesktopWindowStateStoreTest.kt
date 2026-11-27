package hd.kinoshka.desktop

import androidx.compose.ui.window.WindowPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopWindowStateStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `missing file yields defaults`() {
        val store = DesktopWindowStateStore(temp.newFile("missing.properties").also { it.delete() })
        val state = store.load()
        assertEquals(SavedWindowState.Default, state)
    }

    @Test
    fun `round trips geometry and maximized flag`() {
        val file = temp.newFile("window.properties")
        val store = DesktopWindowStateStore(file)
        val state = SavedWindowState(
            x = 120f,
            y = 80f,
            width = 1600f,
            height = 950f,
            maximized = true,
        )
        store.save(state)
        assertEquals(state, store.load())
    }

    @Test
    fun `broken values are sanitized instead of crashing`() {
        val file = temp.newFile("window.properties")
        file.writeText(
            """
            window.x=NaN
            window.y=Infinity
            window.width=-5
            window.height=999999
            window.maximized=maybe
            """.trimIndent()
        )
        val state = DesktopWindowStateStore(file).load()
        assertNull(state.x)
        assertNull(state.y)
        assertEquals(SavedWindowState.DEFAULT_WIDTH, state.width)
        assertEquals(SavedWindowState.MAX_HEIGHT, state.height)
        assertEquals(false, state.maximized)
    }

    @Test
    fun `tiny window is raised to usable minimum`() {
        val file = temp.newFile("window.properties")
        file.writeText(
            """
            window.x=10
            window.y=10
            window.width=100
            window.height=100
            window.maximized=false
            """.trimIndent()
        )
        val state = DesktopWindowStateStore(file).load()
        assertEquals(SavedWindowState.MIN_WIDTH, state.width)
        assertEquals(SavedWindowState.MIN_HEIGHT, state.height)
    }

    @Test
    fun `window fully outside all screens is centered`() {
        val state = SavedWindowState(9000f, 5000f, 1440f, 900f, false)
        val fitted = state.fitToScreens(
            listOf(ScreenBounds(left = 0f, top = 0f, width = 1920f, height = 1080f))
        )
        assertNull(fitted.x)
        assertNull(fitted.y)
        assertEquals(1440f, fitted.width)
    }

    @Test
    fun `window partially visible on second monitor is kept`() {
        val state = SavedWindowState(1850f, 100f, 1440f, 900f, false)
        val fitted = state.fitToScreens(
            listOf(
                ScreenBounds(0f, 0f, 1920f, 1080f),
                ScreenBounds(1920f, 0f, 2560f, 1440f),
            )
        )
        assertEquals(1850f, fitted.x)
        assertTrue(fitted.y == 100f)
    }

    @Test
    fun `window larger than screen is clamped to screen size`() {
        val state = SavedWindowState(100f, 100f, 3000f, 2000f, false)
        val fitted = state.fitToScreens(
            listOf(ScreenBounds(left = 0f, top = 0f, width = 1920f, height = 1080f))
        )
        assertEquals(1920f, fitted.width)
        assertEquals(1080f, fitted.height)
        assertEquals(100f, fitted.x)
        assertEquals(100f, fitted.y)
    }

    @Test
    fun `empty screen list drops position`() {
        val state = SavedWindowState(100f, 100f, 1440f, 900f, false)
        val fitted = state.fitToScreens(emptyList())
        assertNull(fitted.x)
        assertNull(fitted.y)
        assertEquals(1440f, fitted.width)
        assertEquals(900f, fitted.height)
    }

    @Test
    fun `x without y is centered`() {
        val state = SavedWindowState(100f, null, 1440f, 900f, false)
        val fitted = state.fitToScreens(
            listOf(ScreenBounds(left = 0f, top = 0f, width = 1920f, height = 1080f))
        )
        assertNull(fitted.x)
        assertNull(fitted.y)
    }

    @Test
    fun `maximized saves last windowed bounds instead of screen bounds`() {
        val lastWindowed = SavedWindowState(100f, 80f, 1440f, 900f, false)
        val current = SavedWindowState(0f, 0f, 1920f, 1080f, true)

        val saved = selectWindowStateToSave(
            placement = WindowPlacement.Maximized,
            current = current,
            lastWindowed = lastWindowed,
            placementBeforeFullscreen = WindowPlacement.Floating,
        )

        assertEquals(lastWindowed.copy(maximized = true), saved)
    }

    @Test
    fun `floating saves current bounds`() {
        val lastWindowed = SavedWindowState(100f, 80f, 1440f, 900f, false)
        val current = SavedWindowState(120f, 90f, 1280f, 720f, false)

        val saved = selectWindowStateToSave(
            placement = WindowPlacement.Floating,
            current = current,
            lastWindowed = lastWindowed,
            placementBeforeFullscreen = WindowPlacement.Floating,
        )

        assertEquals(current.copy(maximized = false), saved)
    }

    @Test
    fun `fullscreen from maximized restores maximized flag with windowed bounds`() {
        val lastWindowed = SavedWindowState(100f, 80f, 1440f, 900f, false)
        val current = SavedWindowState(0f, 0f, 1920f, 1080f, false)

        val saved = selectWindowStateToSave(
            placement = WindowPlacement.Fullscreen,
            current = current,
            lastWindowed = lastWindowed,
            placementBeforeFullscreen = WindowPlacement.Maximized,
        )

        assertEquals(lastWindowed.copy(maximized = true), saved)
    }

    @Test
    fun `fullscreen from floating restores windowed bounds as floating`() {
        val lastWindowed = SavedWindowState(100f, 80f, 1440f, 900f, false)
        val current = SavedWindowState(0f, 0f, 1920f, 1080f, false)

        val saved = selectWindowStateToSave(
            placement = WindowPlacement.Fullscreen,
            current = current,
            lastWindowed = lastWindowed,
            placementBeforeFullscreen = WindowPlacement.Floating,
        )

        assertEquals(lastWindowed.copy(maximized = false), saved)
    }

    @Test
    fun `only floating window updates last windowed geometry`() {
        val current = SavedWindowState(0f, 0f, 1920f, 1080f, true)

        assertEquals(
            current.copy(maximized = false),
            captureWindowedState(WindowPlacement.Floating, current),
        )
        assertNull(captureWindowedState(WindowPlacement.Maximized, current))
        assertNull(captureWindowedState(WindowPlacement.Fullscreen, current))
    }

    @Test
    fun `save leaves no temporary files behind`() {
        val file = temp.newFile("window.properties")
        DesktopWindowStateStore(file).save(SavedWindowState(10f, 20f, 1280f, 720f, false))

        val leftovers = temp.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Остались temp-файлы: $leftovers", leftovers.isEmpty())
    }
}
