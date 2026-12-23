package hd.kinoshka.desktop

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import hd.kinoshka.app.data.api.ApiClient
import hd.kinoshka.app.data.local.KinoPrefs
import hd.kinoshka.app.data.local.UserStateStoreBase
import hd.kinoshka.app.data.model.FilmItem
import hd.kinoshka.app.data.repo.AnimeRepository
import hd.kinoshka.app.data.repo.FilmsRepository
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.ui.screens.AboutScreen
import hd.kinoshka.app.ui.screens.AnimeCalendarScreen
import hd.kinoshka.app.ui.screens.AnimeFeedScreen
import hd.kinoshka.app.ui.screens.DetailsScreen
import hd.kinoshka.app.data.local.PlayerMode
import hd.kinoshka.app.ui.components.AnimePlaybackSelectionSheet
import hd.kinoshka.app.ui.screens.FilmsViewModel
import hd.kinoshka.app.ui.screens.SettingsScreen
import hd.kinoshka.app.ui.screens.SourcesSettingsScreen
import hd.kinoshka.app.ui.screens.TileSizeSettingsScreen
import hd.kinoshka.app.ui.tv.HomeScreenTv
import hd.kinoshka.app.ui.tv.LocalKeyboardNavigation
import hd.kinoshka.app.ui.tv.TvSecondaryContainer
import hd.kinoshka.app.ui.tv.TvButton
import hd.kinoshka.app.ui.tv.inputModeTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.GraphicsEnvironment
import java.io.File
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

/** Заголовок главного окна; используется и для поиска HWND в Win32. */
const val MAIN_WINDOW_TITLE = "Киношка"

/** Версия desktop-сборки для экрана «О приложении». */
val DESKTOP_VERSION: String = DesktopBuildInfo.displayVersion

/**
 * Пауза между снятием native fullscreen (через Floating) и возвратом в
 * maximized. Compose 1.12 применяет placement к окну следующим кадром, поэтому
 * недостаточно выставить два значения подряд — они схлопнутся в одно.
 */
private const val FULLSCREEN_EXIT_SETTLE_MS = 120L

/**
 * Страховка для packaged-сборки: после закрытия окна Compose штатно диспозит
 * композицию (PlayerScreen.flush позиции в onDispose) и `application` сам
 * вызывает System.exit. Но non-daemon потоки OkHttp/корутин могут оставить JVM
 * живой без окон. Watchdog не обрывает shutdown сразу: ждёт 3 секунды, и только
 * потом прекращает процесс.
 */
private const val EXIT_WATCHDOG_DELAY_MS = 3_000L

private val exitWatchdogStarted = AtomicBoolean(false)

private fun startExitWatchdog() {
    if (!exitWatchdogStarted.compareAndSet(false, true)) return
    Thread({
        try {
            Thread.sleep(EXIT_WATCHDOG_DELAY_MS)
        } catch (_: InterruptedException) {
            return@Thread
        }
        // Сюда попадаем, только если JVM всё ещё жива: при нормальном
        // завершении daemon-поток умирает вместе с процессом. halt, а не
        // exitProcess: к этому моменту штатный shutdown уже имел 3 секунды,
        // а зависшие shutdown-hooks не должны снова вешать процесс.
        println("[Kino] Штатное завершение не уложилось в ${EXIT_WATCHDOG_DELAY_MS} мс; принудительный halt(0)")
        Runtime.getRuntime().halt(0)
    }, "kino-exit-watchdog").apply {
        isDaemon = true
        start()
    }
}

sealed interface Screen {
    data object Home : Screen
    data object Settings : Screen
    data object Sources : Screen
    data object OverviewSettings : Screen
    data object LibrarySettings : Screen
    data object About : Screen
    data object Calendar : Screen
    data object Feed : Screen
    data object Downloads : Screen
    data class Details(val film: FilmItem) : Screen
}

fun main(args: Array<String>) = application {
    // Нативное ядро (Rust) подключается до первых сетевых резолвов: сейчас
    // оно ускоряет разбор turbo-конфигов Ddbb, дальше сюда же переедут другие
    // платформенно-нейтральные hot paths. Без библиотеки — Kotlin-фолбэк.
    // remember: application-контент композируется многократно, install()
    // идемпотентен, но повторные загрузки DLL нам не нужны.
    remember { DesktopRustCore.install() }
    val repository = remember { buildRepository() }
    // Общий FilmsViewModel (shared): та же модель состояния, что и на телефоне.
    val desktopPrefs = remember { KinoPrefs.createDefault() }
    val userStateStore = remember { UserStateStoreBase(desktopPrefs) }
    remember {
        hd.kinoshka.app.data.source.RutrackerResolver.attachPrefs(desktopPrefs)
        hd.kinoshka.app.data.source.HdrezkaApi.attachPrefs(desktopPrefs)
        hd.kinoshka.app.data.local.FilmixAuthRuntime.install(
            DesktopFilmixAuthStore(desktopPrefs)
        )
        hd.kinoshka.app.data.source.StreamProxyConfig.proxyUrl =
            desktopPrefs.getString("desktop_proxy_url", null)?.takeIf { it.isNotBlank() }
        // Анонимный daily ping для админки.
        hd.kinoshka.app.data.telemetry.UsageTelemetry.ping(
            desktopPrefs,
            DesktopBuildInfo.versionName,
            "desktop"
        )
    }
    var desktopProxyUrl by remember {
        mutableStateOf(desktopPrefs.getString("desktop_proxy_url", "").orEmpty())
    }
    // Свои источники (вариант A): реестр имён, прокси-хосты и health-провайдер.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        hd.kinoshka.app.data.source.syncCustomSourceRuntime { userStateStore.getCustomSources() }
        // Код JS-плагинов (вариант C) — в каталоге данных десктопа.
        hd.kinoshka.app.data.source.JsPluginStore.init(
            java.io.File(System.getProperty("user.home"), ".kino-desktop").apply { mkdirs() }
        )
        // Кэш витрины каталога плагинов — там же.
        hd.kinoshka.app.data.source.PluginCatalog.init(
            java.io.File(System.getProperty("user.home"), ".kino-desktop").apply { mkdirs() }
        )
    }
    val shikimoriAuthStore = remember { DesktopShikimoriAuthStore(desktopPrefs) }
    val anixartAuthStore = remember { DesktopAnixartAuthStore(desktopPrefs) }
    val viewModel = remember {
        buildViewModel(repository, userStateStore, shikimoriAuthStore, anixartAuthStore)
    }
    val scope = rememberCoroutineScope()
    val (initial, initialPlayer) = remember { initialScreenAndPlayer(args, repository) }
    var screen by remember { mutableStateOf(initial) }
    // Плеер открывается ПОВЕРХ текущего экрана в собственном окне: главное окно
    // сохраняет состояние (детали/главную) и показывается снова после закрытия.
    var playerArgs by remember { mutableStateOf(initialPlayer) }
    var playerParentBounds by remember { mutableStateOf<java.awt.Rectangle?>(null) }
    var playerParentFullscreen by remember { mutableStateOf(false) }

    // Phone → PC cast receiver: LAN HTTP + UDP discovery. The stream URL is
    // already resolved by the phone, so the PC just opens its normal player.
    val pcCastServer = remember { PcCastServer.start() }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { pcCastServer?.stop() }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        PcCastBridge.requests.collectLatest { request ->
            playerParentBounds = null
            playerParentFullscreen = false
            playerArgs = PlayerLaunchArgs(
                streamUrl = request.url,
                headers = request.headers,
                title = request.title,
                sourceType = "DIRECT",
            )
        }
    }
    // Куда возвращаться из деталей: открыто из Новостей — назад на ленту.
    var detailsReturn by remember { mutableStateOf<Screen>(Screen.Home) }
    // Скролл ленты: живёт выше переключения screen, уход в детали позицию не сносит.
    val feedListState = remember { LazyListState() }
    // Рамка фокуса только для клавиатуры/пульта: стрелки включают режим, мышь гасит.
    val keyboardNavigation = remember { mutableStateOf(false) }

    fun openDetailsById(targetId: Int) {
        // DetailsScreen сам грузит данные через loadDetails(); этот путь умеет
        // и Kinopoisk id, и синтетические Shikimori id (ANIME_ID_OFFSET).
        // Раньше здесь был запрос только к Kinopoisk API, поэтому аниме из
        // «Продолжить просмотр»/библиотеки молча не открывалось.
        screen = Screen.Details(FilmItem(targetId, null, null, null, null, null))
    }

    // Геометрия окна переживает перезапуск: размер, позиция и maximized.
    // Fullscreen намеренно не сохраняем — при следующем старте окно должно
    // быть обычным, а не «залипшим» на весь экран.
    val windowStateStore = remember {
        DesktopWindowStateStore(
            File(System.getProperty("user.home"), ".kino-desktop/window.properties")
        )
    }
    val initialWindow = remember {
        val screens = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment()
                .screenDevices
                .map { it.defaultConfiguration.bounds }
                .map { ScreenBounds(it.x.toFloat(), it.y.toFloat(), it.width.toFloat(), it.height.toFloat()) }
        }.getOrDefault(emptyList())
        windowStateStore.load().fitToScreens(screens)
    }
    val windowState = rememberWindowState(
        width = initialWindow.width.dp,
        height = initialWindow.height.dp,
        position = if (initialWindow.x != null && initialWindow.y != null) {
            WindowPosition(initialWindow.x.dp, initialWindow.y.dp)
        } else {
            WindowPosition(Alignment.Center)
        },
        placement = if (initialWindow.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
    )
    // Куда вернуться из fullscreen: F11 из maximized должен вернуть maximized,
    // а не «обычное» окно. Последняя windowed-геометрия нужна, чтобы закрытие
    // приложения в fullscreen/maximized не сохранило экранные координаты как
    // размер окна.
    var placementBeforeFullscreen by remember {
        mutableStateOf(if (initialWindow.maximized) WindowPlacement.Maximized else WindowPlacement.Floating)
    }
    var lastWindowed by remember { mutableStateOf(initialWindow.copy(maximized = false)) }
    // Компенсация особенности Compose 1.12: setter Maximized не снимает native
    // fullscreen, поэтому выход всегда идёт через Floating, а в maximized
    // возвращаемся отдельным шагом. Пока идёт этот переход, не запоминаем
    // промежуточную Floating-геометрию (она ещё может быть экранной).
    var placementTransitionJob by remember { mutableStateOf<Job?>(null) }
    var fullscreenRestoreTarget by remember { mutableStateOf<WindowPlacement?>(null) }
    var windowedCaptureSuspended by remember { mutableStateOf(false) }
    // F11 auto-repeat не должен дёргать fullscreen на каждый KeyDown.
    var f11KeyDown by remember { mutableStateOf(false) }
    // Windows: настоящий borderless-fullscreen на монитор (без рамки и таскбара).
    var nativeFullscreen by remember { mutableStateOf(false) }

    // --- PC auto-update (same updates.json as Android, desktop section) ---
    var desktopUpdate by remember { mutableStateOf<DesktopRelease?>(null) }
    var updateChecking by remember { mutableStateOf(false) }
    var updateDownloading by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableIntStateOf(0) }
    var updateStatus by remember {
        mutableStateOf("Версия ${DesktopBuildInfo.versionName}. Обновления с сервера «Киношка».")
    }
    var betaUpdates by remember {
        mutableStateOf(desktopPrefs.getBoolean("desktop_beta_updates", DesktopBuildInfo.isBeta))
    }
    var showUpdateDialog by remember { mutableStateOf(false) }

    // --- Desktop accounts / cloud ---
    var showShikimoriLogin by remember { mutableStateOf(false) }
    var showAnixartLogin by remember { mutableStateOf(false) }
    var showRutrackerLogin by remember { mutableStateOf(false) }
    var showCloudConfig by remember { mutableStateOf(false) }
    var rutrackerUser by remember { mutableStateOf(hd.kinoshka.app.data.source.RutrackerResolver.savedUsername()) }
    var cloudConfig by remember { mutableStateOf(DesktopCloudSync.load(desktopPrefs)) }
    var cloudStatus by remember { mutableStateOf<String?>(null) }

    fun uploadLibraryToCloud() {
        scope.launch {
            cloudStatus = "Выгрузка…"
            val result = withContext(Dispatchers.IO) {
                DesktopCloudSync.upload(cloudConfig, viewModel.exportLibraryJson())
            }
            cloudStatus = result.fold(
                onSuccess = { "Библиотека выгружена в облако" },
                onFailure = { "Ошибка выгрузки: ${it.message}" }
            )
        }
    }

    fun restoreLibraryFromCloud() {
        scope.launch {
            cloudStatus = "Загрузка…"
            val result = withContext(Dispatchers.IO) {
                DesktopCloudSync.download(cloudConfig)
            }
            result.onSuccess { raw ->
                viewModel.importLibraryJson(raw).fold(
                    onSuccess = { cloudStatus = "Библиотека восстановлена" },
                    onFailure = { cloudStatus = "Ошибка импорта: ${it.message}" }
                )
            }.onFailure {
                cloudStatus = "Ошибка загрузки: ${it.message}"
            }
        }
    }

    fun checkDesktopUpdate(manual: Boolean) {
        if (updateChecking || updateDownloading) return
        updateChecking = true
        if (manual) updateStatus = "Проверяю обновления на сервере…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                DesktopUpdateChecker.check(betaUpdates)
            }
            result.onSuccess { release ->
                desktopUpdate = release
                if (release == null) {
                    if (manual) updateStatus = "Установлена последняя версия."
                } else {
                    updateStatus = "Доступна версия ${release.versionName}."
                    val prompted = desktopPrefs.getString("desktop_prompted_version", null)
                    if (manual || prompted != release.versionName) {
                        showUpdateDialog = true
                        desktopPrefs.putString("desktop_prompted_version", release.versionName)
                            ?.apply()
                    }
                }
            }.onFailure {
                if (manual) updateStatus = "Ошибка проверки: ${it.message}"
            }
            updateChecking = false
        }
    }

    fun downloadAndInstallDesktopUpdate() {
        val release = desktopUpdate ?: return
        if (updateDownloading) return
        updateDownloading = true
        updateProgress = 0
        updateStatus = "Скачивание ${release.versionName}…"
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    DesktopUpdateChecker.download(
                        release = release,
                        dir = File(System.getProperty("user.home"), ".kino-desktop/updates"),
                        onProgress = { updateProgress = it },
                    )
                }
            }
            result.onSuccess { msi ->
                updateStatus = "Запускаю установщик…"
                if (DesktopUpdateChecker.install(msi)) {
                    exitApplication()
                } else {
                    updateStatus = "Не удалось запустить установщик. Файл: ${msi.absolutePath}"
                    updateDownloading = false
                }
            }.onFailure {
                updateStatus = "Ошибка загрузки: ${it.message}"
                updateDownloading = false
            }
        }
    }

    LaunchedEffect(Unit) {
        delay(1_500)
        checkDesktopUpdate(manual = false)
    }

    fun isWindowsPlatform(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    fun currentWindowState(): SavedWindowState {
        val absolute = windowState.position as? WindowPosition.Absolute
        return SavedWindowState(
            x = absolute?.x?.value,
            y = absolute?.y?.value,
            width = windowState.size.width.value,
            height = windowState.size.height.value,
            maximized = windowState.placement == WindowPlacement.Maximized,
        )
    }

    fun stateToSave(): SavedWindowState {
        if (nativeFullscreen) {
            return lastWindowed.copy(
                maximized = placementBeforeFullscreen == WindowPlacement.Maximized
            )
        }
        val placement = windowState.placement
        val restoreTarget = fullscreenRestoreTarget
        if (restoreTarget != null && placement == WindowPlacement.Floating) {
            // Закрытие в коротком окне между Floating и Maximized: текущие
            // bounds ещё могут быть экранными, поэтому берём последнюю
            // подтверждённую windowed-геометрию.
            return lastWindowed.copy(maximized = restoreTarget == WindowPlacement.Maximized)
        }
        return selectWindowStateToSave(
            placement = placement,
            current = currentWindowState(),
            lastWindowed = lastWindowed,
            placementBeforeFullscreen = placementBeforeFullscreen,
        )
    }

    fun exitFullscreen() {
        if (windowState.placement != WindowPlacement.Fullscreen) return
        val restoreTarget = placementBeforeFullscreen
        placementTransitionJob?.cancel()
        placementTransitionJob = null
        fullscreenRestoreTarget = restoreTarget
        windowedCaptureSuspended = true
        // Floating — единственный setter, который гарантированно снимает
        // native fullscreen (и заодно maximized). Maximized напрямую оставил
        // бы окно в fullscreen.
        windowState.placement = WindowPlacement.Floating
        placementBeforeFullscreen = WindowPlacement.Floating
        placementTransitionJob = scope.launch {
            // Даём Compose применить Floating к native окну: за это время
            // Skiko/Windows восстанавливают нормальные границы.
            delay(FULLSCREEN_EXIT_SETTLE_MS)
            if (restoreTarget == WindowPlacement.Maximized) {
                windowState.placement = WindowPlacement.Maximized
                // И этот переход должен дойти до окна до снятия защиты.
                delay(FULLSCREEN_EXIT_SETTLE_MS)
            }
            // lastWindowed намеренно не перезаписываем здесь: до входа в
            // fullscreen там уже лежала правильная windowed-геометрия, а
            // snapshotFlow подхватит её изменения после снятия защиты.
            fullscreenRestoreTarget = null
            windowedCaptureSuspended = false
            placementTransitionJob = null
        }
    }

    fun toggleFullscreen() {
        if (isWindowsPlatform()) {
            val hwnd = Win32.findWindowHwnd(MAIN_WINDOW_TITLE) ?: return
            if (nativeFullscreen) {
                Win32.exitBorderlessFullscreen(hwnd)
                nativeFullscreen = false
                windowedCaptureSuspended = false
                val target = lastWindowed
                if (target.x != null && target.y != null) {
                    windowState.position = WindowPosition(target.x.dp, target.y.dp)
                } else {
                    windowState.position = WindowPosition(Alignment.Center)
                }
                windowState.size = androidx.compose.ui.unit.DpSize(
                    target.width.dp,
                    target.height.dp
                )
                windowState.placement = if (
                    placementBeforeFullscreen == WindowPlacement.Maximized
                ) {
                    WindowPlacement.Maximized
                } else {
                    WindowPlacement.Floating
                }
                return
            }
            if (windowState.placement == WindowPlacement.Floating) {
                lastWindowed = currentWindowState().copy(maximized = false)
            }
            placementBeforeFullscreen = windowState.placement
            val screen = runCatching {
                java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .defaultScreenDevice.defaultConfiguration.bounds
            }.getOrNull() ?: return
            // Compose владеет WindowState и сбрасывает позицию/размер,
            // поэтому синхронизируем state с экраном до нативного SetWindowPos.
            windowState.position = WindowPosition(0.dp, 0.dp)
            windowState.size = androidx.compose.ui.unit.DpSize(
                screen.width.dp,
                screen.height.dp
            )
            if (Win32.enterBorderlessFullscreen(
                    hwnd,
                    screen,
                    maximized = placementBeforeFullscreen == WindowPlacement.Maximized
                )
            ) {
                nativeFullscreen = true
                windowedCaptureSuspended = true
            }
            return
        }
        if (windowState.placement == WindowPlacement.Fullscreen) {
            exitFullscreen()
        } else {
            placementTransitionJob?.cancel()
            placementTransitionJob = null
            fullscreenRestoreTarget = null
            windowedCaptureSuspended = false
            placementBeforeFullscreen = windowState.placement
            windowState.placement = WindowPlacement.Fullscreen
        }
    }

    // Сохраняем с задержкой, чтобы перетаскивание/ресайз не писали файл на
    // каждый кадр. collectLatest отменяет предыдущее сохранение при новом
    // изменении — на диск попадает только финальная геометрия.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        snapshotFlow { Triple(windowState.placement, windowState.size, windowState.position) }
            .collectLatest { (placement, size, position) ->
                if (!windowedCaptureSuspended) {
                    val absolute = position as? WindowPosition.Absolute
                    captureWindowedState(
                        placement = placement,
                        current = SavedWindowState(
                            x = absolute?.x?.value,
                            y = absolute?.y?.value,
                            width = size.width.value,
                            height = size.height.value,
                            maximized = placement == WindowPlacement.Maximized,
                        ),
                    )?.let { lastWindowed = it }
                }
                delay(750)
                windowStateStore.save(stateToSave())
            }
    }

    Window(
        onCloseRequest = {
            if (nativeFullscreen) {
                Win32.findWindowHwnd(MAIN_WINDOW_TITLE)?.let { Win32.exitBorderlessFullscreen(it) }
                nativeFullscreen = false
            }
            // Сначала снимаем итоговое состояние (пока переход не отменён),
            // затем даём Compose штатно диспознуться: PlayerScreen.flush
            // позиции живёт в onDispose, а exitProcess здесь оборвал бы его.
            val finalState = stateToSave()
            placementTransitionJob?.cancel()
            placementTransitionJob = null
            windowStateStore.save(finalState)
            // Штатное завершение: exitApplication диспозит окна/композицию,
            // чтобы PlayerScreen успел сохранить позицию. Watchdog — только
            // страховка от зависших non-daemon потоков packaged-сборки.
            exitApplication()
            startExitWatchdog()
        },
        title = MAIN_WINDOW_TITLE,
        state = windowState,
        // F11 — полный экран, Esc — выйти из него. Кнопка в TV-шапке делает
        // то же самое; горячие клавиши остаются для клавиатуры/пульта.
        // F11 auto-repeat: переключаем только на первом KeyDown до KeyUp.
        onPreviewKeyEvent = { event ->
            when (event.key) {
                Key.F11 -> when {
                    event.type == KeyEventType.KeyDown -> {
                        if (!f11KeyDown) {
                            f11KeyDown = true
                            toggleFullscreen()
                        }
                        true
                    }
                    event.type == KeyEventType.KeyUp -> {
                        f11KeyDown = false
                        true
                    }
                    else -> false
                }
                Key.Escape -> {
                    // Открытый шит фильтров на главной должен получать Esc сам;
                    // в fullscreen не перехватываем его у overlay.
                    if (
                        event.type == KeyEventType.KeyDown &&
                        !viewModel.uiState.showFilterSheet &&
                        (nativeFullscreen || windowState.placement == WindowPlacement.Fullscreen)
                    ) {
                        toggleFullscreen()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        },
    ) {
        // Адаптивный масштаб десктопа: на широких окнах (2K/4K) телефонные
        // dp-размеры выглядят крошечно. Масштабируем плотность, а не отдельные
        // экраны — вместе с текстом растут иконки, отступы и элементы управления.
        // Ниже 1360dp масштаб остаётся 1x, чтобы маленькие окна не ломались.
        val baseDensity = LocalDensity.current
        val windowWidthPx = LocalWindowInfo.current.containerSize.width
        val contentScale = ((windowWidthPx / baseDensity.density) / 1280f).coerceIn(1f, 1.7f)
        CompositionLocalProvider(
            LocalDensity provides Density(
                density = baseDensity.density * contentScale,
                fontScale = baseDensity.fontScale
            )
        ) {
        KinoDesktopTheme(themeMode = viewModel.uiState.themeMode) {
            val focusManager = LocalFocusManager.current
            // Вторичные страницы (настройки, профиль, источники…) не ставят
            // фокус сами, а Compose Desktop не умеет стрелки «из пустоты».
            // Как только экран сменился, ставим первый focusable-элемент.
            LaunchedEffect(screen) {
                if (screen == Screen.Home || screen is Screen.Details) return@LaunchedEffect
                withFrameNanos { }
                withFrameNanos { }
                runCatching {
                    focusManager.clearFocus(force = true)
                    if (!focusManager.moveFocus(FocusDirection.Next)) {
                        focusManager.moveFocus(FocusDirection.Down)
                    }
                }
            }
            // Surface задаёт LocalContentColor (= onBackground): без него текст вне
            // карточек получает чёрный по умолчанию и исчезает на тёмном фоне.
            CompositionLocalProvider(LocalKeyboardNavigation provides keyboardNavigation.value) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .focusGroup()
                        .inputModeTracker(keyboardNavigation)
                        // Compose Desktop не маппит стрелки на moveFocus — без этого
                        // клавиатура работает только на Home/деталях, где фокус
                        // ставится вручную. Bubble-фаза: TextField/Slider получают
                        // стрелки первыми и забирают их себе.
                        .onKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            if (event.key == Key.Escape || event.key == Key.Backspace) {
                                when (val currentScreen = screen) {
                                    Screen.Home -> false
                                    is Screen.Details -> {
                                        screen = detailsReturn
                                        true
                                    }
                                    Screen.OverviewSettings, Screen.LibrarySettings -> {
                                        screen = Screen.Settings
                                        true
                                    }
                                    else -> {
                                        screen = Screen.Home
                                        true
                                    }
                                }
                            } else {
                                val direction = when (event.key) {
                                    Key.DirectionLeft -> FocusDirection.Left
                                    Key.DirectionRight -> FocusDirection.Right
                                    Key.DirectionUp -> FocusDirection.Up
                                    Key.DirectionDown -> FocusDirection.Down
                                    else -> null
                                }
                                direction != null && focusManager.moveFocus(direction)
                            }
                        }
                ) {
                    when (val current = screen) {
                        // Дизайн единый с Android TV: тот же HomeScreenTv, что
                        // включается на телевизоре и планшете в landscape. Старый
                        // Lampa-экран ПК оставлен в проекте как референс, но
                        // больше не является основным интерфейсом.
                        is Screen.Home -> HomeScreenTv(
                            state = viewModel.uiState,
                            onQueryChange = viewModel::onQueryChange,
                            onSubmitSearch = viewModel::submitSearch,
                            onRetry = viewModel::retryHome,
                            onTabSelected = viewModel::onTabSelected,
                            onContentTypeSelected = viewModel::onContentTypeSelected,
                            onOpenFilm = { film ->
                                detailsReturn = Screen.Home
                                screen = Screen.Details(film)
                            },
                            onOpenHistoryFilm = { targetId ->
                                detailsReturn = Screen.Home
                                openDetailsById(targetId)
                            },
                            onOpenFilmEditor = {},
                            onDiscoverCategorySelected = viewModel::onDiscoverCategorySelected,
                            onLoadMore = viewModel::loadMore,
                            onRemoveFromHistory = viewModel::removeFromHistory,
                            // Профиль — единственная вкладка внутри TV-главной;
                            // вложенной страницы ProfileScreen больше нет.
                            onOpenProfile = {},
                            onOpenSettings = { screen = Screen.Settings },
                            onOpenAbout = { screen = Screen.About },
                            onOpenDownloads = { screen = Screen.Downloads },
                            onUpdateFilters = viewModel::updateFilters,
                            onToggleFilterSheet = viewModel::setShowFilterSheet,
                            onOpenCalendar = { screen = Screen.Calendar },
                            onOpenFeed = { screen = Screen.Feed },
                            onOpenTopic = { screen = Screen.Feed },
                            onSeeAll = viewModel::openOverviewSeeAll,
                            onLibrarySortSelected = viewModel::setLibrarySortType,
                            librarySortReversed = viewModel.uiState.librarySortReversed,
                            onLibrarySortReversedChanged = viewModel::setLibrarySortReversed,
                            onHentaiVisibilityChanged = viewModel::setHentaiVisibleInLibrary,
                            onInstantSearch = viewModel::onSearchQueryChanged,
                            onRemoveSearchHistory = viewModel::removeSearchQueryFromHistory,
                            onClearSearchHistory = viewModel::clearSearchHistory,
                            // Файловый бэкап библиотеки — тот же, что в старом
                            // desktop-профиле, но в секции Профиля TV-дизайна.
                            onExportLibraryToFile = {
                                val json = viewModel.exportLibraryJson()
                                scope.launch {
                                    withContext(Dispatchers.IO) { exportLibraryFile(json) }
                                }
                            },
                            onImportLibraryFromFile = {
                                scope.launch {
                                    val payload = withContext(Dispatchers.IO) { importLibraryFile() }
                                    if (payload != null) viewModel.importLibraryJson(payload)
                                }
                            },
                            // Аккаунты Shikimori/Anixart на ПК работают через те же
                            // диалоги входа, что и раньше в ProfileScreen.
                            onShikimoriLogin = { showShikimoriLogin = true },
                            onLogoutShikimori = { viewModel.logoutShikimori() },
                            onAnixartLogin = { showAnixartLogin = true },
                            onLogoutAnixart = { viewModel.logoutAnixart() },
                            // ПК-специфика: Rutracker, WebDAV, приёмник трансляции.
                            profileExtraContent = {
                                DesktopProfileExtras(
                                    avatarUrl = viewModel.uiState.profileAvatar,
                                    rutrackerUser = rutrackerUser,
                                    cloudUrl = cloudConfig.url,
                                    cloudStatus = cloudStatus,
                                    castServer = pcCastServer,
                                    castError = PcCastServer.lastError,
                                    onPickAvatar = {
                                        pickAvatarFile()?.let(viewModel::setProfileAvatar)
                                    },
                                    onRutrackerLogin = { showRutrackerLogin = true },
                                    onLogoutRutracker = {
                                        hd.kinoshka.app.data.source.RutrackerResolver.logout()
                                        rutrackerUser = null
                                    },
                                    onConfigureCloud = { showCloudConfig = true },
                                    onCloudUpload = ::uploadLibraryToCloud,
                                    onCloudRestore = ::restoreLibraryFromCloud,
                                    onOpenSettings = { screen = Screen.Settings },
                                    onOpenAbout = { screen = Screen.About },
                                )
                            },
                            // На ПК нет Android-аватара/PiP, но аккаунты и загрузки
                            // доступны; «Загрузки» остаются точкой входа.
                            androidFeaturesAvailable = true,
                            downloadsAvailable = true,
                            isFullscreen = nativeFullscreen ||
                                windowState.placement == WindowPlacement.Fullscreen,
                            onFullscreenToggle = ::toggleFullscreen,
                        )
                        is Screen.Details -> DetailsScreen(
                            filmId = current.film.kinopoiskId,
                            state = viewModel.detailsState,
                            load = viewModel::loadDetails,
                            onWatch = viewModel::onWatch,
                            onSaveUserProfile = viewModel::saveUserProfile,
                            onOpenUrl = ::openInBrowser,
                            onOpenFilm = { targetId ->
                                // Детали догружаются по kp-Id, экран сам подтянет данные.
                                scope.launch {
                                    runCatching { repository.details(targetId) }.onSuccess { d ->
                                        screen = Screen.Details(
                                            FilmItem(
                                                d.kinopoiskId, d.nameRu, d.nameOriginal,
                                                d.posterUrlPreview, d.ratingKinopoisk, d.year
                                            )
                                        )
                                    }
                                }
                            },
                            onBack = { screen = detailsReturn },
                            // Слоты скачивания/выбора источника — null; нативный плеер: общий
                            // DetailsScreen передаёт полный payload, mpv играет его на ПК.
                            onOpenNativePlayer = { streamUrl, headers, qualities, title, epNum, epTitle, shikimoriId, kinopoiskId, srcType, episodes, translations, trId, seriesContext ->
                                playerParentBounds = window.bounds
                                playerParentFullscreen = nativeFullscreen ||
                                    windowState.placement == WindowPlacement.Fullscreen
                                playerArgs = PlayerLaunchArgs(
                                    streamUrl = streamUrl,
                                    headers = headers,
                                    qualities = qualities,
                                    title = title,
                                    episodeNumber = epNum,
                                    shikimoriId = shikimoriId,
                                    kinopoiskId = kinopoiskId,
                                    sourceType = srcType,
                                    episodes = episodes,
                                    translations = translations,
                                    currentTranslationId = trId,
                                    seriesContext = seriesContext,
                                    autoPlayNextEpisode = viewModel.uiState.autoPlayNextEpisode,
                                    autoResumePlayback = viewModel.uiState.autoResumePlayback
                                )
                            },
                            // Desktop must select episode/voiceover/source explicitly: the old
                            // fallback resolved the first stream and opened the player immediately.
                            animeSelectionScreen = { shikimoriId, kinopoiskId, animeTitle, imdbId, _isMovie, _expectedEpisodes, onDismiss, onStreamSelected ->
                                AnimePlaybackSelectionSheet(
                                    shikimoriId = shikimoriId,
                                    animeTitle = animeTitle,
                                    kinopoiskId = kinopoiskId,
                                    imdbId = imdbId,
                                    userStateStore = userStateStore,
                                    onDismissRequest = onDismiss,
                                    onStreamSelected = { stream, epNum, epTitle, source, translationTitle, episodes, translations, trId ->
                                        onStreamSelected(
                                            stream, epNum, epTitle, source, translationTitle,
                                            episodes, translations, trId
                                        )
                                    }
                                )
                            },
                            playerMode = PlayerMode.MPVEX,
                            userStateStore = userStateStore,
                            // Реальные иконки источников в кино-пикере и хентай-выборе.
                            sourceIcon = { id, size ->
                                DesktopSourceIcon(id, Modifier.size(size))
                            }
                        )
                        is Screen.Settings -> TvSecondaryContainer {
                            SettingsScreen(
                                onBack = { screen = Screen.Home },
                                selectedThemeMode = viewModel.uiState.themeMode,
                                hideRussianContent = viewModel.uiState.hideRussianContent,
                                selectedDiscoverTileSize = viewModel.uiState.discoverTileSize,
                                selectedLibraryTileSize = viewModel.uiState.libraryTileSize,
                                selectedShowFpsCounter = viewModel.uiState.showFpsCounter,
                                fastEpisodeLaunch = viewModel.uiState.fastEpisodeLaunch,
                                onFastEpisodeLaunchChanged = viewModel::setFastEpisodeLaunch,
                                autoPlayNextEpisode = viewModel.uiState.autoPlayNextEpisode,
                                onAutoPlayNextEpisodeChanged = viewModel::setAutoPlayNextEpisode,
                                autoResumePlayback = viewModel.uiState.autoResumePlayback,
                                onAutoResumePlaybackChanged = viewModel::setAutoResumePlayback,
                                proxyUrl = desktopProxyUrl,
                                onProxyUrlChanged = { value ->
                                    desktopProxyUrl = value
                                    val normalized = value.trim().takeIf { it.isNotEmpty() }
                                    desktopPrefs.putString("desktop_proxy_url", normalized)?.apply()
                                    hd.kinoshka.app.data.source.StreamProxyConfig.proxyUrl = normalized
                                },
                                rutrackerMirror = hd.kinoshka.app.data.source.RutrackerResolver.preferredMirror(),
                                onRutrackerMirrorChanged = {
                                    hd.kinoshka.app.data.source.RutrackerResolver.setMirror(it)
                                },
                                hdrezkaMirror = hd.kinoshka.app.data.source.HdrezkaApi.preferredMirror(),
                                onHdrezkaMirrorChanged = {
                                    hd.kinoshka.app.data.source.HdrezkaApi.setMirror(it)
                                },
                                onThemeModeSelected = viewModel::setThemeMode,
                                onHideRussianChanged = viewModel::setHideRussianContent,
                                onShowFpsCounterChanged = viewModel::setShowFpsCounter,
                                showDebugSettings = false,
                                onOpenAbout = { screen = Screen.About },
                                onOpenSources = { screen = Screen.Sources },
                                onOpenOverview = { screen = Screen.OverviewSettings },
                                onOpenLibrary = { screen = Screen.LibrarySettings }
                            )
                        }
                        is Screen.OverviewSettings -> TvSecondaryContainer {
                            TileSizeSettingsScreen(
                                onBack = { screen = Screen.Settings },
                                title = "Обзор",
                                subtitle = "Внешний вид страницы",
                                selected = viewModel.uiState.discoverTileSize,
                                onSelected = viewModel::setDiscoverTileSize
                            )
                        }
                        is Screen.LibrarySettings -> TvSecondaryContainer {
                            TileSizeSettingsScreen(
                                onBack = { screen = Screen.Settings },
                                title = "Библиотека",
                                subtitle = "Внешний вид страницы",
                                selected = viewModel.uiState.libraryTileSize,
                                onSelected = viewModel::setLibraryTileSize
                            )
                        }
                        is Screen.Sources -> TvSecondaryContainer {
                            var disabledKeys by remember { mutableStateOf(userStateStore.getDisabledSourceKeys()) }
                            var customSources by remember { mutableStateOf(userStateStore.getCustomSources()) }
                            var exchangeMessage by remember { mutableStateOf<String?>(null) }
                            // Каталог JS-плагинов (витрина index.json + кэш на сутки).
                            var catalogEntries by remember {
                                mutableStateOf(emptyList<hd.kinoshka.app.data.source.PluginCatalog.Entry>())
                            }
                            var catalogFresh by remember { mutableStateOf(true) }
                            var catalogLoading by remember { mutableStateOf(false) }
                            var catalogBusyId by remember { mutableStateOf<String?>(null) }
                            var catalogMessage by remember { mutableStateOf<String?>(null) }
                            var catalogUrl by remember { mutableStateOf(userStateStore.getCustomCatalogUrl()) }
                            androidx.compose.runtime.LaunchedEffect(Unit) {
                                hd.kinoshka.app.data.source.PluginCatalog.loadCachedIndex()?.let {
                                    catalogEntries = it.index.entries
                                    catalogFresh = it.fresh
                                }
                            }
                            fun refreshCatalog() {
                                if (catalogLoading) return
                                catalogLoading = true
                                scope.launch {
                                    val raw = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        hd.kinoshka.app.data.source.PluginCatalog.fetchIndex(
                                            userStateStore.catalogIndexUrl()
                                        )
                                    }
                                    if (raw != null) {
                                        withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            hd.kinoshka.app.data.source.PluginCatalog.saveCachedIndex(raw)
                                        }
                                        hd.kinoshka.app.data.source.PluginCatalog.parseIndex(raw)?.let {
                                            catalogEntries = it.entries
                                            catalogFresh = true
                                            catalogMessage = null
                                        } ?: run { catalogMessage = "Витрина повреждена" }
                                    } else {
                                        hd.kinoshka.app.data.source.PluginCatalog.loadCachedIndex()?.let {
                                            catalogEntries = it.index.entries
                                            catalogFresh = it.fresh
                                            catalogMessage = "Офлайн: показан сохранённый список"
                                        } ?: run { catalogMessage = "Витрина недоступна" }
                                    }
                                    catalogLoading = false
                                }
                            }
                            fun installCatalogEntry(entry: hd.kinoshka.app.data.source.PluginCatalog.Entry) {
                                if (catalogBusyId != null) return
                                catalogBusyId = entry.id
                                scope.launch {
                                    val result = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        hd.kinoshka.app.data.source.PluginCatalog.installFromEntry(
                                            entry = entry,
                                            customs = userStateStore.getCustomSources(),
                                            save = userStateStore::savePluginSource
                                        )
                                    }
                                    catalogMessage = when (result) {
                                        is hd.kinoshka.app.data.source.PluginCatalog.InstallResult.Installed ->
                                            if (result.updated) "Обновлено до v${result.version}"
                                            else "Установлено v${result.version}"
                                        is hd.kinoshka.app.data.source.PluginCatalog.InstallResult.Rejected ->
                                            "Не ставится: ${result.message}"
                                    }
                                    if (result is hd.kinoshka.app.data.source.PluginCatalog.InstallResult.Installed) {
                                        customSources = userStateStore.getCustomSources()
                                    }
                                    catalogBusyId = null
                                }
                            }
                            // Обмен своими источниками файлом JSON (как библиотека
                            // в профиле): экспорт своих, импорт слиянием с отчётом.
                            fun exportCustomSources() {
                                scope.launch {
                                    val json = userStateStore.exportCustomSourcesJson()
                                    exchangeMessage = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        runCatching {
                                            val chooser = JFileChooser()
                                            chooser.dialogTitle = "Экспорт своих источников"
                                            chooser.selectedFile = File("kinoshka-custom-sources.json")
                                            chooser.fileFilter = FileNameExtensionFilter("JSON", "json")
                                            var path: String? = null
                                            java.awt.EventQueue.invokeAndWait {
                                                if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                                                    path = chooser.selectedFile.absolutePath
                                                }
                                            }
                                            path?.let { p ->
                                                val file = if (p.endsWith(".json", true)) File(p) else File("$p.json")
                                                file.writeText(json, Charsets.UTF_8)
                                                "Экспорт завершён: ${file.name}"
                                            } ?: "Экспорт отменён"
                                        }.getOrElse { "Ошибка экспорта: ${it.message}" }
                                    }
                                }
                            }
                            fun importCustomSources() {
                                scope.launch {
                                    exchangeMessage = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        runCatching {
                                            val chooser = JFileChooser()
                                            chooser.dialogTitle = "Импорт своих источников"
                                            chooser.fileFilter = FileNameExtensionFilter("JSON", "json")
                                            var text: String? = null
                                            java.awt.EventQueue.invokeAndWait {
                                                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                                                    text = chooser.selectedFile.readText(Charsets.UTF_8)
                                                }
                                            }
                                            text?.let { payload ->
                                                userStateStore.importCustomSourcesJson(payload).fold(
                                                    onSuccess = { report ->
                                                        customSources = userStateStore.getCustomSources()
                                                        report.summary()
                                                    },
                                                    onFailure = { "Ошибка импорта: ${it.message}" }
                                                )
                                            } ?: "Импорт отменён"
                                        }.getOrElse { "Ошибка импорта: ${it.message}" }
                                    }
                                }
                            }
                            SourcesSettingsScreen(
                                onBack = { screen = Screen.Settings },
                                disabledKeys = disabledKeys,
                                onSourceEnabledChanged = { id, category, enabled ->
                                    userStateStore.setSourceEnabled(id, enabled, category)
                                    disabledKeys = userStateStore.getDisabledSourceKeys()
                                },
                                customSources = customSources,
                                onSaveCustomSource = { src ->
                                    userStateStore.saveCustomSource(src)
                                    customSources = userStateStore.getCustomSources()
                                },
                                onDeleteCustomSource = { id ->
                                    userStateStore.deleteCustomSource(id)
                                    customSources = userStateStore.getCustomSources()
                                },
                                onMoveCustomSource = { id, delta ->
                                    userStateStore.moveCustomSource(id, delta)
                                    customSources = userStateStore.getCustomSources()
                                },
                                onSavePluginSource = { src, code ->
                                    if (!userStateStore.savePluginSource(src, code)) {
                                        exchangeMessage = "Не удалось записать код плагина"
                                    }
                                    customSources = userStateStore.getCustomSources()
                                },
                                onExportCustomSourcesFile = ::exportCustomSources,
                                onImportCustomSourcesFile = ::importCustomSources,
                                fileExchangeMessage = exchangeMessage,
                                catalogEntries = catalogEntries,
                                catalogFresh = catalogFresh,
                                catalogLoading = catalogLoading,
                                catalogBusyId = catalogBusyId,
                                catalogMessage = catalogMessage,
                                appVersion = DESKTOP_VERSION,
                                catalogUrl = catalogUrl,
                                onRefreshCatalog = ::refreshCatalog,
                                onInstallCatalogEntry = ::installCatalogEntry,
                                onCatalogUrlChanged = { url ->
                                    userStateStore.setCustomCatalogUrl(url)
                                    catalogUrl = userStateStore.getCustomCatalogUrl()
                                    catalogMessage = if (url.isBlank()) {
                                        "Витрина: официальная"
                                    } else {
                                        "Витрина: своя — нажмите «Обновить»"
                                    }
                                },
                                // Реальные иконки: аниме — те же логотипы, что в мобильном
                                // пикере, остальные — PNG-логотипы из ресурсов.
                                sourceIcon = { info ->
                                    DesktopSourceIcon(
                                        sourceId = info.id,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            )
                        }
                        is Screen.About -> TvSecondaryContainer {
                            AboutScreen(
                                onBack = { screen = Screen.Home },
                                updateStatusText = updateStatus,
                                isUpdateCheckRunning = updateChecking || updateDownloading,
                                onCheckUpdates = { checkDesktopUpdate(manual = true) },
                                updateAvailableTag = desktopUpdate?.versionName,
                                onDownloadUpdate = { downloadAndInstallDesktopUpdate() },
                                betaUpdatesEnabled = betaUpdates,
                                onBetaUpdatesChanged = { enabled ->
                                    betaUpdates = enabled
                                    desktopPrefs.putBoolean("desktop_beta_updates", enabled)?.apply()
                                    desktopUpdate = null
                                    checkDesktopUpdate(manual = true)
                                },
                                onOpenGithub = { openInBrowser("https://github.com/HalfDayka/Kinoshka") },
                                onOpenTelegram = { openInBrowser("https://t.me/Kinoshka_HalfDay") },
                                onOpen4Pda = { openInBrowser("https://4pda.to/forum/index.php?showtopic=1125992") },
                                onOpenShikimori = { openInBrowser("https://shiki-mori.com") },
                                appVersion = DesktopBuildInfo.displayVersion
                            )
                        }
                        is Screen.Calendar -> TvSecondaryContainer {
                            AnimeCalendarScreen(
                                calendarItems = viewModel.uiState.calendarItems,
                                loading = viewModel.uiState.calendarLoading,
                                onBack = { screen = Screen.Home },
                                onOpenAnime = { targetId ->
                                    detailsReturn = Screen.Home
                                    openDetailsById(targetId + hd.kinoshka.app.data.model.ANIME_ID_OFFSET)
                                }
                            )
                        }
                        is Screen.Feed -> TvSecondaryContainer {
                            AnimeFeedScreen(
                                topics = viewModel.uiState.topics,
                                loading = viewModel.uiState.topicsLoading,
                                onBack = { screen = Screen.Home },
                                onOpenAnime = { targetId ->
                                    detailsReturn = Screen.Feed
                                    openDetailsById(targetId + hd.kinoshka.app.data.model.ANIME_ID_OFFSET)
                                },
                                loadComments = viewModel::loadTopicComments,
                                onOpenStudio = { studioId, studioName ->
                                    viewModel.searchStudio(studioId, studioName)
                                    screen = Screen.Home
                                },
                                listState = feedListState
                            )
                        }
                        is Screen.Downloads -> TvSecondaryContainer {
                            DownloadsScreen(onBack = { screen = Screen.Home })
                        }
                        is Screen.Downloads -> TvSecondaryContainer {
                            DownloadsScreen(onBack = { screen = Screen.Home })
                        }
                    }
                    if (showUpdateDialog) {
                        val release = desktopUpdate
                        if (release != null) {
                            AlertDialog(
                                onDismissRequest = {
                                    if (!updateDownloading) showUpdateDialog = false
                                },
                                title = { Text("Обновление «Киношки»") },
                                text = {
                                    Column {
                                        Text("Доступна версия ${release.versionName}.")
                                        if (release.changelog.isNotBlank()) {
                                            Text(release.changelog)
                                        }
                                        if (updateDownloading) {
                                            LinearProgressIndicator(
                                                progress = { updateProgress / 100f },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = { downloadAndInstallDesktopUpdate() },
                                        enabled = !updateDownloading
                                    ) {
                                        Text(
                                            if (updateDownloading) "Скачивание…"
                                            else "Скачать и установить"
                                        )
                                    }
                                },
                                dismissButton = {
                                    TextButton(
                                        onClick = { showUpdateDialog = false },
                                        enabled = !updateDownloading
                                    ) { Text("Позже") }
                                }
                            )
                        }
                    }
                    if (showShikimoriLogin) {
                        var code by remember { mutableStateOf("") }
                        val authUrl = "https://shiki-mori.com/oauth/authorize?client_id=" +
                            "${DesktopBuildInfo.shikimoriClientId}" +
                            "&redirect_uri=urn:ietf:wg:oauth:2.0:oob&response_type=code&scope=user_rates"
                        AlertDialog(
                            onDismissRequest = { showShikimoriLogin = false },
                            title = { Text("Вход в Shikimori") },
                            text = {
                                Column {
                                    Text("Откройте Shikimori, разрешите доступ и вставьте код.")
                                    TextButton(onClick = { openInBrowser(authUrl) }) {
                                        Text("Открыть Shikimori")
                                    }
                                    OutlinedTextField(
                                        value = code,
                                        onValueChange = { code = it },
                                        label = { Text("Код авторизации") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (DesktopBuildInfo.shikimoriClientId.isBlank()) {
                                        Text("OAuth-ключи не заданы при сборке.")
                                    }
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = code.isNotBlank() &&
                                        DesktopBuildInfo.shikimoriClientId.isNotBlank(),
                                    onClick = {
                                        viewModel.saveShikimoriToken(code.trim())
                                        showShikimoriLogin = false
                                    }
                                ) { Text("Войти") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showShikimoriLogin = false }) {
                                    Text("Отмена")
                                }
                            }
                        )
                    }
                    if (showAnixartLogin) {
                        var login by remember { mutableStateOf("") }
                        var password by remember { mutableStateOf("") }
                        var error by remember { mutableStateOf<String?>(null) }
                        var busy by remember { mutableStateOf(false) }
                        AlertDialog(
                            onDismissRequest = { if (!busy) showAnixartLogin = false },
                            title = { Text("Вход в Anixart") },
                            text = {
                                Column {
                                    OutlinedTextField(
                                        value = login,
                                        onValueChange = { login = it },
                                        label = { Text("Логин") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = password,
                                        onValueChange = { password = it },
                                        label = { Text("Пароль") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = !busy && login.isNotBlank() && password.isNotBlank(),
                                    onClick = {
                                        busy = true
                                        error = null
                                        viewModel.loginAnixart(login.trim(), password) { ok, message ->
                                            busy = false
                                            if (ok) showAnixartLogin = false
                                            else error = message ?: "Ошибка входа"
                                        }
                                    }
                                ) { Text(if (busy) "Вход…" else "Войти") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showAnixartLogin = false }) {
                                    Text("Отмена")
                                }
                            }
                        )
                    }
                    if (showRutrackerLogin) {
                        DesktopRutrackerLoginDialog(
                            onDismiss = { showRutrackerLogin = false },
                            onLoggedIn = { username ->
                                rutrackerUser = username.ifBlank {
                                    hd.kinoshka.app.data.source.RutrackerResolver.savedUsername()
                                }
                                showRutrackerLogin = false
                            }
                        )
                    }
                    if (showCloudConfig) {
                        var url by remember { mutableStateOf(cloudConfig.url) }
                        var user by remember { mutableStateOf(cloudConfig.user) }
                        var password by remember { mutableStateOf(cloudConfig.password) }
                        var auto by remember { mutableStateOf(cloudConfig.autoSync) }
                        AlertDialog(
                            onDismissRequest = { showCloudConfig = false },
                            title = { Text("Облако (WebDAV)") },
                            text = {
                                Column {
                                    OutlinedTextField(
                                        value = url,
                                        onValueChange = { url = it },
                                        label = { Text("Адрес WebDAV") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = user,
                                        onValueChange = { user = it },
                                        label = { Text("Пользователь") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = password,
                                        onValueChange = { password = it },
                                        label = { Text("Пароль") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    androidx.compose.foundation.layout.Row(
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("Автосинхронизация", modifier = Modifier.fillMaxWidth(0.7f))
                                        Switch(checked = auto, onCheckedChange = { auto = it })
                                    }
                                }
                            },
                            confirmButton = {
                                Button(onClick = {
                                    val next = DesktopCloudConfig(
                                        url = url.trim(),
                                        user = user,
                                        password = password,
                                        autoSync = auto,
                                    )
                                    DesktopCloudSync.save(desktopPrefs, next)
                                    cloudConfig = next
                                    cloudStatus = if (next.url.isBlank()) {
                                        "Облако отключено"
                                    } else "Облако настроено"
                                    showCloudConfig = false
                                }) { Text("Сохранить") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showCloudConfig = false }) {
                                    Text("Отмена")
                                }
                            }
                        )
                    }
                }
            }
        }
        }
    }

    // Окно плеера mpvEx-стиля: полноэкранное, поверх главного окна.
    playerArgs?.let { args ->
        PlayerWindow(
            args = args,
            userStateStore = userStateStore,
            parentBounds = playerParentBounds,
            parentFullscreen = playerParentFullscreen,
            onClose = {
                playerArgs = null
                viewModel.refreshAfterPlayerClosed()
            },
        )
    }
}

/** Стартовый экран + плеер дебаг-запуска (KINO_SCREEN=player). */
private fun initialScreenAndPlayer(args: Array<String>, repository: FilmsRepository): Pair<Screen, PlayerLaunchArgs?> {
    // Дебаг-прогон конкретного экрана: KINO_SCREEN=settings|about|calendar|feed|downloads
    // (или первым аргументом). Профиль — секция главной, отдельного экрана нет.
    when (flag(args)) {
        "settings" -> return Screen.Settings to null
        "sources" -> return Screen.Sources to null
        "about" -> return Screen.About to null
        "calendar" -> return Screen.Calendar to null
        "feed" -> return Screen.Feed to null
        "profile" -> return Screen.Home to null
        "downloads" -> return Screen.Downloads to null
    }
    if (flag(args) == "player") {
        // Для проверки реального потока нужен ВЫШЕДШИЙ фильм: у анонсов (год >= текущего)
        // Kodik ещё ничего не индексировал — резолвер честно вернёт NO_MATCHING_RESULTS.
        // KINO_KP_ID=<id> задаёт конкретный фильм.
        val popular = runCatching {
            kotlinx.coroutines.runBlocking { repository.popular(page = 1) }
        }.getOrNull().orEmpty()
        val picked = if (System.getenv("KINO_DEMO") == "1") {
            FilmItem(0, "Демо", null, null, null, null)
        } else {
            System.getenv("KINO_KP_ID")?.trim()?.toIntOrNull()?.let { kpId ->
                popular.firstOrNull { it.kinopoiskId == kpId } ?: runCatching {
                    kotlinx.coroutines.runBlocking { repository.details(kpId) }.let { d ->
                        FilmItem(d.kinopoiskId, d.nameRu, d.nameOriginal, d.posterUrlPreview, d.ratingKinopoisk, d.year)
                    }
                }.getOrNull()
            } ?: popular.firstOrNull { (it.year ?: 0) in 1950..2025 }
        }
        println("Kino: выбранный фильм = ${picked?.nameRu} (kp=${picked?.kinopoiskId}, ${picked?.year})")
        val film = picked ?: FilmItem(0, "Демо", null, null, null, null)
        val playerArgs = if (film.kinopoiskId > 0) {
            // Полный запрос резолва: детали дают год/imdb/оригинальное название — без них
            // identity-матч каталога Kodik не работает (NO_MATCHING_RESULTS).
            val details = runCatching {
                kotlinx.coroutines.runBlocking { repository.details(film.kinopoiskId) }
            }.getOrNull()
            PlayerLaunchArgs(
                streamUrl = "",
                title = details?.nameRu ?: film.nameRu ?: film.nameOriginal ?: "Демо",
                kinopoiskId = film.kinopoiskId,
                sourceType = "PENDING",
                imdbId = details?.imdbId,
                year = details?.year ?: details?.startYear ?: film.year,
                nameEn = details?.nameEn,
                originalTitle = details?.nameOriginal,
                seriesKind = details?.serial == true,
            )
        } else {
            PlayerLaunchArgs(
                streamUrl = "",
                title = film.nameRu ?: "Демо",
                sourceType = "DEMO"
            )
        }
        return Screen.Home to playerArgs
    }
    if (flag(args) == "details") {
        val first = runCatching {
            kotlinx.coroutines.runBlocking { repository.popular(page = 1) }
        }.getOrNull()?.firstOrNull()
        if (first != null) return Screen.Details(first) to null
    }
    // Локальный smoke без резолверов: KINO_PLAYER_URL=file:///... или https://...
    // Удобно для проверки дорожек/субтитров на тестовом MKV.
    val directUrl = System.getenv("KINO_PLAYER_URL")?.trim()
    if (!directUrl.isNullOrBlank()) {
        val title = System.getenv("KINO_PLAYER_TITLE")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: directUrl.substringAfterLast('/').ifBlank { "Локальный файл" }
        return Screen.Home to PlayerLaunchArgs(
            streamUrl = directUrl,
            title = title,
            sourceType = "DIRECT",
        )
    }
    return Screen.Home to null
}

private fun flag(args: Array<String>): String =
    args.firstOrNull() ?: System.getenv("KINO_SCREEN") ?: ""

private fun buildRepository(): FilmsRepository {
    // Рабочая директория у run-задачи — папка модуля desktopApp, поэтому ищем
    // local.properties и в корне проекта тоже.
    val localProperties = listOf(File("local.properties"), File("../local.properties"))
        .firstOrNull { it.exists() }
    val apiKey = System.getenv("KP_API_KEY")
        ?: localProperties?.inputStream()?.use { Properties().apply { load(it) } }
            ?.getProperty("KP_API_KEY")?.trim().orEmpty()
    val cacheDir = File(System.getProperty("user.home"), ".kino-desktop").apply { mkdirs() }
    return FilmsRepository(ApiClient.kinopoiskApi(cacheDir, apiKey))
}

private fun buildViewModel(
    repository: FilmsRepository,
    userStateStore: UserStateStoreBase,
    shikimoriAuthStore: DesktopShikimoriAuthStore,
    anixartAuthStore: DesktopAnixartAuthStore,
): FilmsViewModel {
    val cacheDir = File(System.getProperty("user.home"), ".kino-desktop").apply { mkdirs() }
    return FilmsViewModel(
        repository = repository,
        animeRepository = AnimeRepository(
            ApiClient.shikimoriApi(cacheDir),
            DesktopBuildInfo.shikimoriClientId,
            DesktopBuildInfo.shikimoriClientSecret,
        ),
        userStateStore = userStateStore,
        shikimoriAuthStore = shikimoriAuthStore,
        anixartRepository = hd.kinoshka.app.data.repo.AnixartRepository(
            ApiClient.anixartApi(cacheDir)
        ),
        anixartAuthStore = anixartAuthStore,
    )
}

private fun openInBrowser(url: String) {
    runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(url)) }
        .onFailure { println("[Kino] Не удалось открыть ссылку: $url — ${it.message}") }
}

/** Экспорт библиотеки в JSON через системный диалог. */
private fun exportLibraryFile(json: String) {
    runCatching {
        val chooser = JFileChooser()
        chooser.dialogTitle = "Экспорт библиотеки"
        chooser.selectedFile = File("kinoshka-library.json")
        chooser.fileFilter = FileNameExtensionFilter("JSON", "json")
        var path: String? = null
        java.awt.EventQueue.invokeAndWait {
            if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                path = chooser.selectedFile.absolutePath
            }
        }
        path?.let { p ->
            val file = if (p.endsWith(".json", true)) File(p) else File("$p.json")
            file.writeText(json, Charsets.UTF_8)
            println("[Kino] Библиотека экспортирована: ${file.absolutePath}")
        }
    }.onFailure { println("[Kino] Ошибка экспорта библиотеки: ${it.message}") }
}

/** Импорт библиотеки из JSON; null — диалог отменён. */
private fun importLibraryFile(): String? = runCatching {
    val chooser = JFileChooser()
    chooser.dialogTitle = "Импорт библиотеки"
    chooser.fileFilter = FileNameExtensionFilter("JSON", "json")
    var payload: String? = null
    java.awt.EventQueue.invokeAndWait {
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            payload = chooser.selectedFile.readText(Charsets.UTF_8)
        }
    }
    payload
}.onFailure { println("[Kino] Ошибка импорта библиотеки: ${it.message}") }
    .getOrNull()

/**
 * ПК-дополнение вкладки «Профиль» TV-главной: то, чего нет на Android, —
 * Rutracker, WebDAV-облако и приёмник трансляции с телефона. Живёт внутри
 * единственной страницы профиля, без вложенного ProfileScreen.
 */
@Composable
private fun DesktopProfileExtras(
    avatarUrl: String,
    rutrackerUser: String?,
    cloudUrl: String,
    cloudStatus: String?,
    castServer: PcCastServer?,
    castError: String?,
    onPickAvatar: () -> Unit,
    onRutrackerLogin: () -> Unit,
    onLogoutRutracker: () -> Unit,
    onConfigureCloud: () -> Unit,
    onCloudUpload: () -> Unit,
    onCloudRestore: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val rutrackerConnected = !rutrackerUser.isNullOrBlank()
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ProfileInfoCard(
            title = "Аватар профиля",
            subtitle = if (avatarUrl.isBlank()) "Не выбран" else "Установлен",
        ) {
            TvButton(text = "Выбрать файл", onClick = onPickAvatar)
        }
        ProfileInfoCard(
            title = "Rutracker",
            subtitle = rutrackerUser?.takeIf { it.isNotBlank() } ?: "Не подключено",
        ) {
            TvButton(
                text = if (rutrackerConnected) "Выйти" else "Войти",
                primary = !rutrackerConnected,
                onClick = if (rutrackerConnected) onLogoutRutracker else onRutrackerLogin,
            )
        }
        ProfileInfoCard(
            title = "Облако (WebDAV)",
            subtitle = cloudUrl.ifBlank { "Не настроено" },
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvButton(text = "Настроить", onClick = onConfigureCloud)
                if (cloudUrl.isNotBlank()) {
                    TvButton(text = "Выгрузить", onClick = onCloudUpload)
                    TvButton(text = "Восстановить", onClick = onCloudRestore)
                }
            }
            cloudStatus?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = cs.primary)
            }
        }
        ProfileInfoCard(
            title = "Трансляция с телефона",
            subtitle = when {
                castServer == null -> "Приёмник не запущен"
                else -> "Работает · ${castServer.receiverName}"
            },
        ) {
            val server = castServer
            if (server == null) {
                Text(
                    text = castError ?: "Не удалось запустить приёмник на порту ${PcCastServer.PORT}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.error,
                )
                Text(
                    text = "Закройте приложение, которое заняло порт, и перезапустите «Киношку».",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            } else {
                Text(
                    text = server.endpointUrl
                        ?: "IP не определён — введите адрес компьютера на телефоне вручную.",
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.primary,
                )
                Text(
                    text = "Введите этот адрес в телефоне: «Транслировать на» → «Не нашли компьютер? Введите IP».",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
                server.discoveryError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = cs.error)
                }
                Text(
                    text = "Телефон и ПК должны быть в одной Wi-Fi сети. При первом запуске " +
                        "разрешите «Киношку» в брандмауэре Windows (частные сети).",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvButton(text = "Настройки", onClick = onOpenSettings)
            TvButton(text = "О приложении", onClick = onOpenAbout)
        }
    }
}

@Composable
private fun ProfileInfoCard(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.68f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
        }
    }
}

private data class DesktopReleaseCheck(
    val tag: String? = null,
    val url: String? = null,
    val error: String? = null,
)

/** Minimal GitHub latest-release check for the PC build (no APK install APIs). */
private fun checkDesktopRelease(): DesktopReleaseCheck = runCatching {
    val connection = java.net.URI("https://api.github.com/repos/HalfDayka/Kinoshka/releases/latest")
        .toURL()
        .openConnection() as java.net.HttpURLConnection
    connection.connectTimeout = 10_000
    connection.readTimeout = 15_000
    connection.setRequestProperty("User-Agent", "Kinoshka-Desktop")
    connection.setRequestProperty("Accept", "application/vnd.github+json")
    try {
        if (connection.responseCode !in 200..299) {
            return@runCatching DesktopReleaseCheck(
                error = "HTTP ${connection.responseCode}"
            )
        }
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        val tag = Regex("""
            "tag_name"\s*:\s*"([^"]+)"
        """.trimIndent()).find(body)?.groupValues?.get(1)
        val url = Regex("""
            "html_url"\s*:\s*"([^"]+)"
        """.trimIndent()).find(body)?.groupValues?.get(1)
        if (tag == null) DesktopReleaseCheck(error = "в ответе нет tag_name")
        else DesktopReleaseCheck(tag = tag, url = url)
    } finally {
        connection.disconnect()
    }
}.getOrElse { DesktopReleaseCheck(error = it.message ?: it.javaClass.simpleName) }

/** True when [latest] is a newer semantic-ish version than [current]. */
private fun isVersionNewer(latest: String, current: String): Boolean {
    fun parts(value: String): List<Int> =
        value.removePrefix("v")
            .substringBefore('-')
            .split('.')
            .map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
    val a = parts(latest)
    val b = parts(current)
    for (i in 0 until maxOf(a.size, b.size)) {
        val av = a.getOrElse(i) { 0 }
        val bv = b.getOrElse(i) { 0 }
        if (av != bv) return av > bv
    }
    return false
}

/** Desktop avatar picker: copies the image into ~/.kino-desktop/avatars. */
private fun pickAvatarFile(): String? = runCatching {
    val chooser = JFileChooser()
    chooser.dialogTitle = "Выбрать аватар"
    chooser.fileFilter = FileNameExtensionFilter(
        "Изображения", "png", "jpg", "jpeg", "webp", "gif"
    )
    var selected: File? = null
    java.awt.EventQueue.invokeAndWait {
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            selected = chooser.selectedFile
        }
    }
    val source = selected ?: return@runCatching null
    val dir = File(System.getProperty("user.home"), ".kino-desktop/avatars").apply { mkdirs() }
    val extension = source.extension.ifBlank { "png" }
    val target = File(dir, "avatar_${System.currentTimeMillis()}.$extension")
    source.copyTo(target, overwrite = true)
    target.toURI().toString()
}.getOrNull()
