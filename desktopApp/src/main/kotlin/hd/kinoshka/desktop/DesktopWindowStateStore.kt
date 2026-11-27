package hd.kinoshka.desktop

import androidx.compose.ui.window.WindowPlacement
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import kotlin.math.roundToInt

/**
 * Геометрия окна, которую можно безопасно сохранить между запусками.
 *
 * [x]/[y] — левый верхний угол в dp (Compose Desktop хранит позицию окна в dp).
 * `null` означает «позицию не сохраняли / она больше не видна на подключённых
 * экранах», и тогда окно центрируется.
 */
data class SavedWindowState(
    val x: Float?,
    val y: Float?,
    val width: Float,
    val height: Float,
    val maximized: Boolean,
) {
    companion object {
        const val DEFAULT_WIDTH = 1440f
        const val DEFAULT_HEIGHT = 900f
        const val MIN_WIDTH = 960f
        const val MIN_HEIGHT = 600f
        const val MAX_WIDTH = 10_000f
        const val MAX_HEIGHT = 10_000f

        val Default = SavedWindowState(
            x = null,
            y = null,
            width = DEFAULT_WIDTH,
            height = DEFAULT_HEIGHT,
            maximized = false,
        )
    }

    /** Приводит произвольные значения (битый файл, смена монитора) к разумным. */
    fun sanitized(): SavedWindowState {
        val safeWidth = width.takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(MIN_WIDTH, MAX_WIDTH)
            ?: DEFAULT_WIDTH
        val safeHeight = height.takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(MIN_HEIGHT, MAX_HEIGHT)
            ?: DEFAULT_HEIGHT
        val safeX = x?.takeIf { it.isFinite() }
        val safeY = y?.takeIf { it.isFinite() }
        return copy(
            x = if (safeX != null && safeY != null) safeX else null,
            y = if (safeX != null && safeY != null) safeY else null,
            width = safeWidth,
            height = safeHeight,
        )
    }

    /**
     * Если сохранённое окно целиком уехало за пределы всех экранов (например,
     * монитор отключили), возвращает состояние без координат — окно
     * отцентрируется. Небольшое перекрытие оставляем: пользователь мог
     * намеренно поставить окно у края.
     *
     * Размер дополнительно ограничивается самым большим подключённым экраном:
     * после смены монитора на меньший окно не должно открываться шире/выше
     * экрана. Пустой список экранов — тоже сбрасываем позицию в `null`.
     */
    fun fitToScreens(screens: List<ScreenBounds>): SavedWindowState {
        val clean = sanitized()
        if (screens.isEmpty()) return clean.copy(x = null, y = null)

        val maxWidth = screens.maxOfOrNull { it.width }
            ?.takeIf { it.isFinite() && it > 0f }
            ?: SavedWindowState.MIN_WIDTH
        val maxHeight = screens.maxOfOrNull { it.height }
            ?.takeIf { it.isFinite() && it > 0f }
            ?: SavedWindowState.MIN_HEIGHT
        val fitted = clean.copy(
            width = clean.width.coerceAtMost(maxOf(SavedWindowState.MIN_WIDTH, maxWidth)),
            height = clean.height.coerceAtMost(maxOf(SavedWindowState.MIN_HEIGHT, maxHeight)),
        )
        if (fitted.x == null || fitted.y == null) return fitted

        val left = fitted.x
        val top = fitted.y
        val right = left + fitted.width
        val bottom = top + fitted.height
        val visible = screens.any { screen ->
            val overlapX = minOf(right, screen.right) - maxOf(left, screen.left)
            val overlapY = minOf(bottom, screen.bottom) - maxOf(top, screen.top)
            overlapX >= 160f && overlapY >= 80f
        }
        return if (visible) fitted else fitted.copy(x = null, y = null)
    }
}

/**
 * Что именно сохранять при закрытии/переезде окна.
 *
 * `windowState.size/position` для maximized/fullscreen — это экранные
 * координаты, а не нормальная windowed-геометрия. Поэтому в этих режимах
 * сохраняем последний [lastWindowed] и отдельно флаг `maximized`.
 * Fullscreen ещё и восстанавливает то, чем он был до входа: F11 из maximized
 * должен вернуть maximized, а не обычное окно.
 */
internal fun selectWindowStateToSave(
    placement: WindowPlacement,
    current: SavedWindowState,
    lastWindowed: SavedWindowState,
    placementBeforeFullscreen: WindowPlacement,
): SavedWindowState = when (placement) {
    WindowPlacement.Floating -> current.copy(maximized = false)
    WindowPlacement.Maximized -> lastWindowed.copy(maximized = true)
    WindowPlacement.Fullscreen -> lastWindowed.copy(
        maximized = placementBeforeFullscreen == WindowPlacement.Maximized
    )
}

/**
 * Геометрия, которую можно запомнить как «нормальное» окно. Только Floating:
 * maximized/fullscreen отдают размер экрана и затёрли бы windowed-состояние.
 */
internal fun captureWindowedState(
    placement: WindowPlacement,
    current: SavedWindowState,
): SavedWindowState? = if (placement == WindowPlacement.Floating) {
    current.copy(maximized = false)
} else {
    null
}

/** Прямоугольник экрана в тех же единицах, что и [SavedWindowState]. */
data class ScreenBounds(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

/**
 * Маленькое хранилище геометрии главного окна в `~/.kino-desktop/window.properties`.
 * Формат намеренно текстовый: его легко посмотреть и починить руками.
 */
class DesktopWindowStateStore(private val file: File) {

    fun load(): SavedWindowState {
        if (!file.isFile) return SavedWindowState.Default
        return runCatching {
            val props = Properties()
            file.inputStream().use(props::load)
            SavedWindowState(
                x = props.getProperty(KEY_X)?.toFloatOrNull(),
                y = props.getProperty(KEY_Y)?.toFloatOrNull(),
                width = props.getProperty(KEY_WIDTH)?.toFloatOrNull()
                    ?: SavedWindowState.DEFAULT_WIDTH,
                height = props.getProperty(KEY_HEIGHT)?.toFloatOrNull()
                    ?: SavedWindowState.DEFAULT_HEIGHT,
                maximized = props.getProperty(KEY_MAXIMIZED)?.toBooleanStrictOrNull() ?: false,
            ).sanitized()
        }.getOrElse {
            // Битый файл не должен мешать запуску, но и молчать о нём не стоит:
            // иначе «окно каждый раз открывается по центру» невозможно объяснить.
            println("[Kino] Не удалось прочитать геометрию окна из ${file.absolutePath}: ${it.message}")
            SavedWindowState.Default
        }
    }

    /**
     * Пишет состояние атомарно: временный файл создаётся уникальным
     * ([Files.createTempFile]), поэтому параллельные/повторные сохранения не
     * делят один `*.tmp` и не теряют данные друг друга.
     */
    @Synchronized
    fun save(state: SavedWindowState) {
        val clean = state.sanitized()
        runCatching {
            val target = file.absoluteFile
            val parent = target.parentFile
                ?: error("не удалось определить каталог для ${target.path}")
            parent.mkdirs()

            val props = Properties().apply {
                clean.x?.let { setProperty(KEY_X, it.roundToInt().toString()) }
                clean.y?.let { setProperty(KEY_Y, it.roundToInt().toString()) }
                setProperty(KEY_WIDTH, clean.width.roundToInt().toString())
                setProperty(KEY_HEIGHT, clean.height.roundToInt().toString())
                setProperty(KEY_MAXIMIZED, clean.maximized.toString())
            }

            // Пишем через временный файл: обрыв при выходе не оставит половину
            // properties-файла, из-за которой окно сбросится на дефолт.
            val temp = Files.createTempFile(parent.toPath(), "${target.name}.", ".tmp")
            try {
                temp.toFile().outputStream().use { props.store(it, "Kinoshka desktop window state") }
                runCatching {
                    Files.move(
                        temp,
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                }.onFailure {
                    Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                // После успешного move temp уже не существует — deleteIfExists безопасен.
                runCatching { Files.deleteIfExists(temp) }
            }
        }.onFailure {
            println("[Kino] Не удалось сохранить геометрию окна в ${file.absolutePath}: ${it.message}")
        }
    }

    private companion object {
        const val KEY_X = "window.x"
        const val KEY_Y = "window.y"
        const val KEY_WIDTH = "window.width"
        const val KEY_HEIGHT = "window.height"
        const val KEY_MAXIMIZED = "window.maximized"
    }
}
