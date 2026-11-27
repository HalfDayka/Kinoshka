package hd.kinoshka.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import hd.kinoshka.app.data.local.AppThemeMode
import hd.kinoshka.app.data.local.UserStateStoreBase
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.source.KodikMovieParser
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.model.MovieSeriesPlaybackContext
import hd.kinoshka.app.data.model.MovieVoiceoverStreamStore
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import hd.kinoshka.app.data.model.PendingMovieRequestStore
import hd.kinoshka.app.data.playback.MovieNativeLauncher
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.streamproxy.StreamProxy
import hd.kinoshka.app.player.desktop.MpvChapter
import hd.kinoshka.app.player.desktop.MpvSession
import hd.kinoshka.app.player.desktop.MpvSessions
import hd.kinoshka.app.player.desktop.MpvTrack
import hd.kinoshka.app.player.desktop.parseMpvChapterList
import hd.kinoshka.app.player.desktop.parseMpvTrackList
import hd.kinoshka.app.ui.components.KinoLoadingIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.awt.Dialog
import java.awt.Rectangle
import java.awt.Toolkit
import kotlin.math.roundToInt

private const val DEMO_URL =
    "https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_1MB.mp4"

/** Порог реального просмотра до коммита в библиотеку/историю — как в Android-плеере. */
private const val MIN_WATCH_SECONDS_FOR_LIBRARY = 300

/** Заголовок окна плеера (по нему ищется HWND для z-порядка окна видео). */
const val PLAYER_WINDOW_TITLE = "Киношка — плеер"

/** Заголовок отдельного окна, в которое рендерит mpv; живёт ПОД окном плеера. */
private const val VIDEO_WINDOW_TITLE = "KinoVideoSurface"

/** Задержка автоскрытия контролов — как playerTimeToDisappear mpvEx по умолчанию. */
private const val CONTROLS_HIDE_DELAY_MS = 3500L

/** Шаг перемотки стрелками — как в mpvEx. */
private const val SEEK_STEP_SECONDS = 10.0

/** Payload запуска воспроизведения — зеркально onOpenNativePlayer общего DetailsScreen. */
data class PlayerLaunchArgs(
    val streamUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val qualities: Map<String, String> = emptyMap(),
    val title: String,
    val episodeNumber: Int = 1,
    val shikimoriId: Int = 0,
    val kinopoiskId: Int = 0,
    val sourceType: String = "DEMO",
    val episodes: List<AnimeEpisode> = emptyList(),
    val translations: List<FlatTranslation> = emptyList(),
    val currentTranslationId: String = "",
    val seriesContext: MovieSeriesPlaybackContext? = null,
    // Полнота запроса резолва: на Android их кладёт в PendingMovieRequestStore общий
    // DetailsScreen; для дебаг-запуска плеера напрямую (KINO_SCREEN=player) их же
    // заполняет Main из repository.details.
    val imdbId: String? = null,
    val year: Int? = null,
    val nameEn: String? = null,
    val originalTitle: String? = null,
    val seriesKind: Boolean = false,
    // Настройки плеера из общего Settings/UI state.
    val autoPlayNextEpisode: Boolean = true,
    val autoResumePlayback: Boolean = false,
)

private data class LoadCommand(val url: String, val headers: Map<String, String> = emptyMap())

/** Пункт dropdown'а серий: key — AnimeEpisode.number либо MovieEpisodeRef.playerEpisodeKey. */
private data class EpisodeChoice(val key: Int, val label: String)

private data class DropdownOption(val id: String, val label: String)

/**
 * Полноэкранное окно плеера в стиле mpvEx: безрамочное, прозрачное, с оверлей-контролами.
 * Видео рендерит mpv в отдельное окно, положенное ПОД это окно — поэтому Compose-контролы
 * остаются кликабельными поверх видео (SwingPanel такой режим не даёт).
 */
@Composable
fun PlayerWindow(
    args: PlayerLaunchArgs,
    userStateStore: UserStateStoreBase?,
    parentBounds: java.awt.Rectangle? = null,
    parentFullscreen: Boolean = false,
    onClose: () -> Unit,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val monitor = remember {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
            .defaultScreenDevice.defaultConfiguration.bounds
    }
    val insets = remember {
        runCatching {
            Toolkit.getDefaultToolkit().getScreenInsets(
                java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .defaultScreenDevice.defaultConfiguration
            )
        }.getOrDefault(java.awt.Insets(0, 0, 0, 0))
    }
    val workW = (monitor.width - insets.left - insets.right).coerceAtLeast(960)
    val workH = (monitor.height - insets.top - insets.bottom).coerceAtLeast(540)
    // Не разворачиваем плеер на весь монитор: если главное окно было windowed,
    // открываем 16:9 примерно по его ширине; иначе — 80% рабочей области.
    val baseWidth = if (!parentFullscreen && parentBounds != null) {
        parentBounds.width
    } else {
        (workW * 0.8f).toInt()
    }
    var targetW = baseWidth.coerceIn(960, (workW * 0.94f).toInt())
    var targetH = (targetW * 9 / 16)
    if (targetH > workH * 0.92f) {
        targetH = (workH * 0.92f).toInt()
        targetW = (targetH * 16 / 9)
    }
    val targetX = if (!parentFullscreen && parentBounds != null) {
        parentBounds.x
    } else {
        monitor.x + insets.left + (workW - targetW) / 2
    }
    val targetY = if (!parentFullscreen && parentBounds != null) {
        parentBounds.y + (parentBounds.height - targetH) / 2
    } else {
        monitor.y + insets.top + (workH - targetH) / 2
    }
    val widthDp = with(density) { targetW.toFloat().toDp() }
    val heightDp = with(density) { targetH.toFloat().toDp() }
    val xDp = with(density) { targetX.toFloat().toDp() }
    val yDp = with(density) { targetY.toFloat().toDp() }
    val state = remember(widthDp, heightDp, xDp, yDp) {
        WindowState(width = widthDp, height = heightDp, position = WindowPosition(xDp, yDp))
    }
    Window(
        onCloseRequest = onClose,
        title = PLAYER_WINDOW_TITLE,
        state = state,
        undecorated = true,
        transparent = true,
        resizable = true,
    ) {
        // Тот же 10-foot/адаптивный масштаб, что у главного окна: иначе HUD
        // остаётся 45dp/12sp и теряется на 1440p/4K.
        val baseDensity = androidx.compose.ui.platform.LocalDensity.current
        val widthPx = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width
        val scale = ((widthPx / baseDensity.density) / 1100f).coerceIn(1f, 1.7f)
        val scaledDensity = androidx.compose.ui.unit.Density(
            density = baseDensity.density * scale,
            fontScale = baseDensity.fontScale
        )
        val isFloating = state.placement != WindowPlacement.Fullscreen
        val cornerRadiusDp = if (isFloating) 16.dp else 0.dp
        val cornerRadiusPx = with(scaledDensity) { cornerRadiusDp.roundToPx() }
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.ui.platform.LocalDensity provides scaledDensity
        ) {
            KinoDesktopTheme(themeMode = AppThemeMode.DARK) {
                androidx.compose.foundation.layout.Box(
                    modifier = androidx.compose.ui.Modifier
                        .fillMaxSize()
                        // Crisp window outline: rounded window mode, square fullscreen.
                        .clip(RoundedCornerShape(cornerRadiusDp))
                ) {
                    PlayerScreen(
                        args = args,
                        userStateStore = userStateStore,
                        cornerRadiusPx = cornerRadiusPx,
                        isFullscreen = !isFloating,
                        onToggleFullscreen = {
                            state.placement =
                                if (state.placement == WindowPlacement.Fullscreen) {
                                    WindowPlacement.Floating
                                } else {
                                    WindowPlacement.Fullscreen
                                }
                        },
                        onBack = onClose
                    )
                    if (isFloating) {
                        var dragStartCursor by remember { mutableStateOf<java.awt.Point?>(null) }
                        var dragStartWindow by remember { mutableStateOf<java.awt.Rectangle?>(null) }
                        // Drag zone is kept inside the outer 8 dp resize border,
                        // otherwise dragging the top edge resized the window.
                        androidx.compose.foundation.layout.Box(
                            modifier = androidx.compose.ui.Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 10.dp)
                                .width(360.dp)
                                .height(28.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.Black.copy(alpha = 0.12f))
                                .pointerInput(Unit) {
                                    detectDragGestures(
                                        onDragStart = {
                                            dragStartCursor =
                                                java.awt.MouseInfo.getPointerInfo()?.location
                                            dragStartWindow = Win32
                                                .findWindowHwnd(PLAYER_WINDOW_TITLE)
                                                ?.let(Win32::windowRect)
                                            playerWindowDragging.set(true)
                                        },
                                        onDragEnd = { playerWindowDragging.set(false) },
                                        onDragCancel = { playerWindowDragging.set(false) },
                                        onDrag = { change, _ ->
                                            change.consume()
                                            val cursor = java.awt.MouseInfo
                                                .getPointerInfo()?.location
                                                ?: return@detectDragGestures
                                            val startCursor = dragStartCursor
                                                ?: return@detectDragGestures
                                            val startWindow = dragStartWindow
                                                ?: return@detectDragGestures
                                            val hwnd = Win32
                                                .findWindowHwnd(PLAYER_WINDOW_TITLE)
                                                ?: return@detectDragGestures
                                            // Move via SetWindowPos, not AWT window.location:
                                            // no AWT bounds event and no video lag.
                                            Win32.moveWindowTo(
                                                hwnd,
                                                startWindow.x + (cursor.x - startCursor.x),
                                                startWindow.y + (cursor.y - startCursor.y),
                                            )
                                            Win32.syncVideoWindow(
                                                PLAYER_WINDOW_TITLE,
                                                VIDEO_WINDOW_TITLE,
                                                cornerRadiusPx,
                                            )
                                        },
                                    )
                                }
                        ) {
                            androidx.compose.foundation.layout.Box(
                                modifier = androidx.compose.ui.Modifier
                                    .align(Alignment.Center)
                                    .width(52.dp)
                                    .height(4.dp)
                                    .background(
                                        Color.White.copy(alpha = 0.55f),
                                        RoundedCornerShape(2.dp)
                                    )
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Отдельное AWT-окно под окном плеера, в которое mpv пишет картинку (wid).
 * Каждую секунду переподтверждает z-порядок (видео ниже окна плеера) и геометрию.
 */
/** Windows встраивает mpv в AWT-окно через HWND; остальные ОС — внешнее окно mpv. */
private fun usesExternalVideoWindow(): Boolean =
    System.getProperty("kino.desktop.externalVideo") == "true" ||
        !System.getProperty("os.name").lowercase().contains("win")

@Composable
private fun VideoBehindSurface(
    cornerRadiusPx: Int = 0,
    onPlayer: (MpvSession) -> Unit,
    onError: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    if (usesExternalVideoWindow()) {
        DisposableEffect(Unit) {
            var player: MpvSession? = null
            val job = scope.launch(Dispatchers.IO) {
                val created = runCatching { MpvSessions.create(0L) }.getOrNull()
                if (created == null) {
                    withContext(Dispatchers.Main) {
                        onError("Не удалось открыть внешнее окно mpv")
                    }
                    return@launch
                }
                player = created
                withContext(Dispatchers.Main) { onPlayer(created) }
            }
            onDispose {
                job.cancel()
                runCatching { player?.close() }
            }
        }
        return
    }
    DisposableEffect(Unit) {
        // Диалог без рамки с уникальным заголовком: FindWindow находит его HWND,
        // при этом диалог не появляется в панели задач и не забирает фокус.
        val videoWindow = Dialog(null as Dialog?, VIDEO_WINDOW_TITLE)
        videoWindow.isUndecorated = true
        videoWindow.focusableWindowState = false
        videoWindow.background = java.awt.Color.BLACK
        // 1x1 до первого sync: окно плеера теперь windowed, нельзя на миг
        // закрывать весь монитор чёрным прямоугольником.
        videoWindow.bounds = Rectangle(0, 0, 1, 1)
        videoWindow.isVisible = true

        var player: MpvSession? = null
        val attachJob = scope.launch(Dispatchers.IO) {
            var hwnd: Long? = null
            var waited = 0
            while (hwnd == null && waited < 50) {
                hwnd = Win32.findWindowHwnd(VIDEO_WINDOW_TITLE)
                if (hwnd == null) {
                    delay(100)
                    waited++
                }
            }
            val handle = hwnd ?: run {
                withContext(Dispatchers.Main) { onError("Окно видео не найдено") }
                return@launch
            }
            println("MPV: video window hwnd=$handle")
            try {
                val created = MpvSessions.create(handle)
                player = created
                withContext(Dispatchers.Main) { onPlayer(created) }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { onError(t.message ?: "не удалось запустить mpv") }
            }
        }
        val syncJob = scope.launch(Dispatchers.IO) {
            while (true) {
                Win32.syncVideoWindow(
                    PLAYER_WINDOW_TITLE,
                    VIDEO_WINDOW_TITLE,
                    cornerRadiusPx = cornerRadiusPx
                )
                delay(if (playerWindowDragging.get()) 16 else 200)
            }
        }
        onDispose {
            attachJob.cancel()
            syncJob.cancel()
            runCatching { player?.close() }
            videoWindow.dispose()
        }
    }
}

@Composable
fun PlayerScreen(
    args: PlayerLaunchArgs,
    userStateStore: UserStateStoreBase? = null,
    cornerRadiusPx: Int = 0,
    isFullscreen: Boolean = false,
    onToggleFullscreen: () -> Unit = {},
    onBack: () -> Unit,
) {
    var player by remember { mutableStateOf<MpvSession?>(null) }
    var pending by remember { mutableStateOf<LoadCommand?>(null) }
    var loadedKey by remember { mutableStateOf<String?>(null) }
    var attachError by remember { mutableStateOf<String?>(null) }
    var resolveError by remember { mutableStateOf<String?>(null) }
    var resolving by remember { mutableStateOf(false) }
    var resolveRetry by remember { mutableStateOf(0) }
    var paused by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0.0) }
    var duration by remember { mutableStateOf(0.0) }
    // Озвучки: приходят из Details (или из resolve для PENDING); выбор = ленивое извлечение
    // потока + перемотка на текущую позицию.
    var translations by remember { mutableStateOf(args.translations) }
    var currentTranslationId by remember { mutableStateOf(args.currentTranslationId) }
    // Качества активного потока (ladder от резолвера); выбор = смена URL + resume.
    var qualities by remember { mutableStateOf(args.qualities) }
    // Заголовки активного потока: переключение качества должно идти с теми же
    // Referer/UA, что и текущий поток (у сериалов/PENDING они отличаются от args).
    var activeHeaders by remember { mutableStateOf(args.headers) }
    var currentQuality by remember { mutableStateOf<String?>(null) }
    var resumeAt by remember { mutableStateOf(0.0) }
    var volume by remember { mutableStateOf(100) }
    var muted by remember { mutableStateOf(false) }
    var speed by remember { mutableStateOf(1f) }
    // A-B повтор: точки живут в состоянии экрана и дублируются в mpv-свойства.
    var abLoop by remember { mutableStateOf(PlayerLoopTimer.AbState()) }
    // Sleep-таймер: выбранный интервал и остаток для подписи; сбрасывается при
    // пересоздании процесса, но переживает рекомпозицию.
    var sleepTimerMinutes by remember { mutableStateOf<Int?>(null) }
    var sleepTimerRemainingSeconds by remember { mutableStateOf(0L) }
    // Дорожки из mpv track-list: сами списки и выбранные id.
    var audioTracks by remember { mutableStateOf<List<MpvTrack>>(emptyList()) }
    var subtitleTracks by remember { mutableStateOf<List<MpvTrack>>(emptyList()) }
    var currentAudioId by remember { mutableStateOf<Int?>(null) }
    var currentSubtitleId by remember { mutableStateOf<Int?>(null) }
    // Главы из mpv chapter-list и текущий индекс (0-based, как свойство `chapter`).
    var chapters by remember { mutableStateOf<List<MpvChapter>>(emptyList()) }
    var currentChapterIndex by remember { mutableStateOf<Int?>(null) }
    // mpvEx-контролы: оверлей с автоскрытием, меню, перемотка.
    var controlsVisible by remember { mutableStateOf(true) }
    var lastInteractionMs by remember { mutableStateOf(0L) }
    var isSeeking by remember { mutableStateOf(false) }
    var anyMenuOpen by remember { mutableStateOf(false) }
    var volumePopupOpen by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    // Клики A-B сериализуем: быстрый double-click не должен дважды поставить A.
    val abLoopClickLock = remember { Mutex() }
    // Актуальный player для долгоживущих LaunchedEffect: attach/re-attach не должен
    // перезапускать sleep-таймер.
    val currentPlayer by rememberUpdatedState(player)

    fun poke() {
        lastInteractionMs = System.currentTimeMillis()
        controlsVisible = true
    }

    /** Снять A-B и локально, и в mpv (смена файла/ручной clear). */
    fun resetAbLoop() {
        abLoop = PlayerLoopTimer.AbState()
        scope.launch(Dispatchers.IO) { player?.clearAbLoop() }
    }

    // Автоскрытие контролов: как в mpvEx — при паузе и открытых меню не прячем.
    LaunchedEffect(controlsVisible, paused, isSeeking, anyMenuOpen, volumePopupOpen, lastInteractionMs) {
        if (controlsVisible && paused == false && !isSeeking && !anyMenuOpen && !volumePopupOpen) {
            delay(CONTROLS_HIDE_DELAY_MS)
            controlsVisible = false
        }
    }

    // Sleep-таймер: один delay на выбранный интервал. Смена опции меняет ключ
    // LaunchedEffect и отменяет предыдущий отсчёт; по истечении — пауза и сброс.
    LaunchedEffect(sleepTimerMinutes) {
        val minutes = sleepTimerMinutes
        if (minutes == null) {
            sleepTimerRemainingSeconds = 0L
            return@LaunchedEffect
        }
        var remaining = minutes * 60L
        sleepTimerRemainingSeconds = remaining
        while (remaining > 0L) {
            delay(1_000)
            remaining -= 1L
            sleepTimerRemainingSeconds = remaining
        }
        withContext(Dispatchers.IO) { currentPlayer?.setPaused(true) }
        paused = true
        sleepTimerRemainingSeconds = 0L
        sleepTimerMinutes = null
        poke()
    }

    // Фокус окна плеера: клавиатура (пробел/стрелки/M/Esc) приходит в корень контента.
    LaunchedEffect(Unit) {
        while (true) {
            if (runCatching { focusRequester.requestFocus() }.isSuccess) break
            delay(100)
        }
    }

    fun scheduleLoad(url: String, headers: Map<String, String>, resume: Boolean) {
        // resume=false — новый файл (серия/другой тайтл): старый resumeAt от смены
        // озвучки/качества не должен переехать в следующую серию.
        if (resume && duration > 1.0) resumeAt = position else if (!resume) resumeAt = 0.0
        activeHeaders = headers
        // Главы старого файла не должны висеть в меню до прихода нового
        // chapter-list (mpv присылает его ещё до file-loaded).
        chapters = emptyList()
        currentChapterIndex = null
        // A-B привязан к таймлайну файла: при смене качества/озвучки/серии
        // точки снимаем сразу, не дожидаясь file-loaded.
        resetAbLoop()
        pending = LoadCommand(url, headers)
    }

    // Список серий: movie-series контекст (готовые playerUrl) либо anime-эпизоды
    // (ленивый resolveStream по выбранной озвучке).
    val seriesEpisodes = args.seriesContext?.episodes
    val episodeChoices: List<EpisodeChoice> = when {
        seriesEpisodes != null -> seriesEpisodes.map { ep ->
            EpisodeChoice(
                ep.playerEpisodeKey,
                "S%02dE%02d".format(ep.seasonNumber, ep.episodeNumber) +
                    (ep.title?.let { " — $it" } ?: "")
            )
        }
        args.episodes.isNotEmpty() -> args.episodes.map { ep ->
            EpisodeChoice(
                ep.number,
                if ((ep.season ?: 0) > 1) "Сезон ${ep.season}, серия ${ep.number}" else "Серия ${ep.number}"
            )
        }
        else -> emptyList()
    }
    var currentEpisodeKey by remember(args.title) { mutableStateOf(args.episodeNumber) }

    // Per-title ключ памяти озвучек — как dubMemoryMediaKey в Android-плеере:
    // kp:<kinopoiskId> для фильмов/сериалов, sh:<shikimoriId> для аниме.
    val dubMediaKey: String? = when {
        args.kinopoiskId > 0 -> "kp:${args.kinopoiskId}"
        args.shikimoriId > 0 -> "sh:${args.shikimoriId}"
        else -> null
    }

    fun recordDubChoice(title: String) {
        val store = userStateStore ?: return
        val dubKey = MovieNativeLauncher.splitDubTrack(title).first
        store.recordDubUsage(dubKey)
        dubMediaKey?.let { store.recordTitleDubUsage(it, dubKey) }
    }

    // Стабильный идентификатор media-файла для resume-позиции — те же схемы, что
    // stableKinoshkaIdentifier в Android-плеере: URL потоков ротируются, позиция
    // ключуется тайтлом/серией.
    fun mediaIdFor(episodeKey: Int): String? = when {
        seriesEpisodes != null -> seriesEpisodes
            .firstOrNull { it.playerEpisodeKey == episodeKey }
            ?.let { "ks_series_${args.kinopoiskId}_s${it.seasonNumber}e${it.episodeNumber}" }
        args.episodes.isNotEmpty() -> {
            val key = args.shikimoriId.takeIf { it > 0 } ?: args.kinopoiskId.takeIf { it > 0 }
            key?.let { "ks_anime_${it}_e$episodeKey" }
        }
        args.kinopoiskId > 0 -> "ks_movie_${args.kinopoiskId}"
        else -> null
    }

    fun currentMediaId(): String? = mediaIdFor(currentEpisodeKey)

    fun savedResumeFor(episodeKey: Int): Double =
        userStateStore?.let { store -> mediaIdFor(episodeKey)?.let { store.getPlaybackPosition(it) } } ?: 0.0

    /** Auto-resume preference: off means every episode starts from the beginning. */
    fun initialResumeFor(episodeKey: Int): Double =
        if (args.autoResumePlayback) savedResumeFor(episodeKey) else 0.0

    /** Сохранить позицию текущей серии: перед переключением, в периодическом тике и при закрытии. */
    fun flushPlaybackPosition(pos: Double = position, dur: Double = duration) {
        val store = userStateStore ?: return
        val id = currentMediaId() ?: return
        if (pos >= 10.0) store.savePlaybackPosition(id, pos, dur)
    }

    fun switchEpisode(choice: EpisodeChoice) {
        scope.launch {
            val contextEpisodes = seriesEpisodes
            if (contextEpisodes != null) {
                val ep = contextEpisodes.firstOrNull { it.playerEpisodeKey == choice.key } ?: return@launch
                // flush уходящей серии ДО переустановки currentEpisodeKey — идентификатор ещё старый.
                flushPlaybackPosition()
                currentEpisodeKey = choice.key
                val headers = if (args.seriesContext?.isDirectSource == true) {
                    args.seriesContext?.directHeaders ?: args.headers
                } else {
                    args.headers
                }
                scheduleLoad(ep.playerUrl, headers, resume = false)
            } else {
                val ep = args.episodes.firstOrNull { it.number == choice.key } ?: return@launch
                val sourceType = AnimeSourceType.entries.firstOrNull { it.name == args.sourceType }
                    ?: AnimeSourceType.KODIK
                val trId = currentTranslationId.ifEmpty { args.currentTranslationId }
                val stream = withContext(Dispatchers.IO) {
                    AnimeStreamResolver.resolveStream(args.shikimoriId, args.title, sourceType, trId, ep.number)
                }
                if (stream == null) {
                    resolveError = "Не удалось открыть ${choice.label.lowercase()}"
                    return@launch
                }
                flushPlaybackPosition()
                currentEpisodeKey = choice.key
                qualities = stream.qualities
                currentQuality = stream.quality
                scheduleLoad(stream.url, stream.headers, resume = false)
            }
        }
    }

    fun switchQuality(name: String) {
        val url = qualities[name] ?: return
        currentQuality = name
        scheduleLoad(url, activeHeaders, resume = true)
    }

    fun switchTranslation(translation: FlatTranslation) {
        // The picker already resolved direct sources (Turbo/VideoCDN/Alloha/VideoHub)
        // into MovieVoiceoverStreamStore. Re-extracting every row as Kodik HLS made
        // those dropdown entries fail on desktop.
        val prepared = MovieVoiceoverStreamStore.get(args.kinopoiskId)[translation.translationId]
        if (prepared != null) {
            currentTranslationId = translation.translationId
            recordDubChoice(translation.title)
            scheduleLoad(prepared.url, prepared.headers, resume = true)
            return
        }
        val link = translation.episodes.firstOrNull()?.link ?: return
        scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                runCatching {
                    val ladder = AnimeStreamResolver.resolveKodikHls(
                        AnimeStreamResolver.absoluteKodikUrl(link)
                    )
                    val best = QUALITY_PREFERENCE_DESC.firstOrNull { ladder.containsKey(it) }
                        ?: ladder.keys.firstOrNull()
                    best?.let { ladder.getValue(it) }
                }.getOrNull()
            }
            if (resolved == null) {
                resolveError = "Не удалось извлечь поток озвучки «${translation.title}»"
                return@launch
            }
            currentTranslationId = translation.translationId
            recordDubChoice(translation.title)
            scheduleLoad(resolved, AnimeStreamResolver.kodikPlaybackHeaders(), resume = true)
        }
    }

    fun togglePause() {
        scope.launch(Dispatchers.IO) { player?.let { paused = it.togglePause() } }
    }

    /**
     * Клик A-B: A → B (только если B позже A) → clear. Позицию читаем из mpv
     * в момент клика (polled-состояние может отставать), а не из UI-снимка.
     * Валидацию и переходы делает [PlayerLoopTimer].
     */
    fun handleAbLoopClick() {
        scope.launch {
            abLoopClickLock.withLock {
                val seconds = withContext(Dispatchers.IO) { player?.positionSeconds() } ?: position
                when (val click = PlayerLoopTimer.onAbClick(abLoop, seconds)) {
                    is PlayerLoopTimer.AbClick.SetA -> {
                        abLoop = abLoop.copy(a = click.seconds, b = null)
                        withContext(Dispatchers.IO) { player?.setAbLoopA(click.seconds) }
                    }
                    is PlayerLoopTimer.AbClick.SetB -> {
                        // Небольшой запас вперёд: mpv перестаёт clip'ить loop,
                        // если B к моменту записи свойства уже позади кадра.
                        val b = PlayerLoopTimer.bPointForClick(click.seconds)
                        abLoop = abLoop.copy(b = b)
                        withContext(Dispatchers.IO) { player?.setAbLoopB(b) }
                    }
                    PlayerLoopTimer.AbClick.Clear -> {
                        abLoop = PlayerLoopTimer.AbState()
                        withContext(Dispatchers.IO) { player?.clearAbLoop() }
                    }
                    // B не позже A: диапазон не отправляем, точка A остаётся.
                    PlayerLoopTimer.AbClick.RejectedB -> Unit
                }
            }
        }
    }

    fun seekBy(delta: Double) {
        scope.launch(Dispatchers.IO) {
            val current = player ?: return@launch
            val target = (current.positionSeconds() ?: 0.0) + delta
            current.seekTo(target)
            position = target
        }
    }

    fun changeVolume(delta: Int) {
        volume = (volume + delta).coerceIn(0, 130)
        if (muted) {
            muted = false
            scope.launch(Dispatchers.IO) { player?.setMuted(false) }
        }
        val v = volume
        scope.launch(Dispatchers.IO) { player?.setVolume(v) }
    }

    fun toggleMute() {
        val next = !muted
        muted = next
        scope.launch(Dispatchers.IO) { player?.setMuted(next) }
    }

    // Стартовый поток: прямой (anime/quality-only/трейлер/серия контекста), демо-клип,
    // либо PENDING — полный резолв гонкой Kodik↔ddbb (общий MovieNativeLauncher).
    // Полный request берём из PendingMovieRequestStore (его кладёт общий DetailsScreen —
    // год/imdb/оригинальное название нужны для identity-матча каталога), иначе собираем
    // из аргументов.
    LaunchedEffect(args.title, args.kinopoiskId, args.sourceType, resolveRetry) {
        when {
            args.sourceType == "DEMO" -> {
                activeHeaders = emptyMap()
                pending = LoadCommand(DEMO_URL)
            }
            args.streamUrl.isNotBlank() -> {
                currentQuality = args.qualities.entries
                    .firstOrNull { it.value == args.streamUrl }?.key
                if (seriesEpisodes != null) {
                    // Контекст сериала: ключ стартовой серии — из контекста, не args.episodeNumber.
                    currentEpisodeKey = args.seriesContext?.currentEpisode?.playerEpisodeKey
                        ?: args.episodeNumber
                }
                resumeAt = initialResumeFor(currentEpisodeKey)
                activeHeaders = args.headers
                pending = LoadCommand(args.streamUrl, args.headers)
            }
            args.sourceType == "PENDING" -> withContext(Dispatchers.IO) {
                resolving = true
                resolveError = null
                println("MPV: PENDING resolve kp=${args.kinopoiskId} (retry=$resolveRetry)")
                val stored = PendingMovieRequestStore.get(args.kinopoiskId)
                val request = stored?.request ?: MoviePlaybackRequest(
                    kinopoiskId = args.kinopoiskId.takeIf { it > 0 },
                    imdbId = KodikMovieParser.normalizeImdb(args.imdbId),
                    titles = listOfNotNull(args.title, args.nameEn, args.originalTitle)
                        .map(String::trim).filter(String::isNotEmpty),
                    year = args.year,
                    kind = if (args.seriesKind) MovieContentKind.SERIES else MovieContentKind.MOVIE,
                )
                when (val payload = MovieNativeLauncher.resolve(
                    request,
                    profile = null,
                    stateStore = userStateStore
                )) {
                    is MovieNativeLauncher.NativeLaunchPayload.QualityOnlyMovie -> {
                        println("MPV: PENDING → QualityOnlyMovie: ${payload.stream.url.take(90)}")
                        translations = payload.translations
                        qualities = payload.stream.qualities
                        currentQuality = payload.stream.quality
                        resumeAt = initialResumeFor(currentEpisodeKey)
                        activeHeaders = payload.stream.headers
                        pending = LoadCommand(payload.stream.url, payload.stream.headers)
                    }
                    is MovieNativeLauncher.NativeLaunchPayload.MovieSeries -> {
                        val episode = payload.context.currentEpisode
                        println("MPV: PENDING → MovieSeries ep=${episode.playerEpisodeKey}")
                        currentEpisodeKey = episode.playerEpisodeKey
                        qualities = payload.stream.qualities
                        currentQuality = payload.stream.quality
                        resumeAt = initialResumeFor(episode.playerEpisodeKey)
                        activeHeaders = payload.stream.headers
                        pending = LoadCommand(episode.playerUrl, payload.stream.headers)
                    }
                    is MovieNativeLauncher.NativeLaunchPayload.Failed -> {
                        println("MPV: PENDING resolve failed: ${payload.reason}")
                        resolveError = "Поток недоступен: ${payload.reason}"
                    }
                }
                resolving = false
            }
            else -> resolveError = "Нет потока для воспроизведения"
        }
    }

    // Загрузка: когда есть и плеер, и что грузить. Переключения озвучки/качества
    // resume-ятся на позицию, где стояли.
    LaunchedEffect(player, pending) {
        val current = player ?: return@LaunchedEffect
        val command = pending ?: return@LaunchedEffect
        if (loadedKey == command.url) return@LaunchedEffect
        loadedKey = command.url
        withContext(Dispatchers.IO) {
            // HLS с заголовками провайдера уходит через локальный Rust-прокси;
            // mp4/edl/file и потоки без заголовков остаются direct как раньше.
            val target = StreamProxy.prepare(command.url, command.headers)
            current.setHeaders(target.headers)
            val rc = current.load(target.url)
            println("MPV: loadfile rc=$rc proxied=${target.proxied}")
            val resume = resumeAt
            resumeAt = 0.0
            if (resume > 1.0) {
                // Ждём, пока mpv распознает файл (появится duration), затем перематываем.
                var waited = 0
                while (waited < 40 && (current.durationSeconds() ?: 0.0) <= 0.0) {
                    delay(250)
                    waited++
                }
                current.seekTo(resume)
                println("MPV: resume на $resume c после переключения")
            }
        }
    }

    // Опрос позиции/длительности для полосы прогресса.
    LaunchedEffect(player) {
        while (player != null) {
            val current = player
            if (current != null) {
                withContext(Dispatchers.IO) {
                    position = current.positionSeconds() ?: 0.0
                    duration = current.durationSeconds() ?: 0.0
                }
            }
            delay(500)
        }
    }

    // События Rust-ядра: event-driven обновление состояния. Polling выше остаётся
    // fallback'ом для JNA-плеера, где events() == emptyFlow. Ключ LaunchedEffect —
    // сам player, поэтому рекомпозиция не запускает второй collector.
    LaunchedEffect(player) {
        val current = player ?: return@LaunchedEffect
        // С keep-open=always mpv не выгружает файл на EOF и не шлёт end-file,
        // поэтому EOF дополнительно распознаём по pause=true у конца файла.
        // Один терминальный исход (EOF/ошибка) на файл; сбрасывается на file-loaded.
        var terminalHandled = false

        fun handleEndFile(reason: Int?, errorCode: Int?) {
            val nextKey = PlayerEventReducer.nextEpisodeKey(
                currentEpisodeKey,
                episodeChoices.map { it.key },
            )
            val action = PlayerEventReducer.endFileAction(reason, errorCode, nextKey)
                .let { raw ->
                    if (!args.autoPlayNextEpisode &&
                        raw is PlayerEventReducer.EndFileAction.PlayNext
                    ) {
                        PlayerEventReducer.EndFileAction.Finished
                    } else {
                        raw
                    }
                }
            if (action != PlayerEventReducer.EndFileAction.Ignore) terminalHandled = true
            when (action) {
                is PlayerEventReducer.EndFileAction.PlayNext -> {
                    episodeChoices.firstOrNull { it.key == action.episodeKey }?.let { next ->
                        println("MPV: EOF → следующая серия ${next.label}")
                        switchEpisode(next)
                    } ?: run {
                        println("MPV: EOF — следующая серия не найдена")
                        paused = true
                    }
                }
                is PlayerEventReducer.EndFileAction.ShowError -> {
                    println("MPV: end-file error reason=$reason error=$errorCode")
                    resolveError = action.message
                    paused = true
                }
                PlayerEventReducer.EndFileAction.Finished -> {
                    println("MPV: EOF — следующей серии нет, остаёмся в конце")
                    paused = true
                    if (duration > 0.0) position = duration
                    poke()
                }
                PlayerEventReducer.EndFileAction.Ignore -> {
                    println("MPV: event end-file reason=$reason — нормальная остановка")
                }
            }
        }

        current.events().collect { event ->
            when (event.name) {
                "property-change" -> when (event.property) {
                    "time-pos" -> if (PlayerEventReducer.shouldApplyTimePos(isSeeking)) {
                        PlayerEventReducer.numberOrNull(event.value)?.let { position = it }
                    }
                    "duration" -> PlayerEventReducer.numberOrNull(event.value)?.let { duration = it }
                    "pause" -> PlayerEventReducer.flagOrNull(event.value)?.let { isPaused ->
                        paused = isPaused
                        if (isPaused && !terminalHandled && !isSeeking &&
                            PlayerEventReducer.isEofPosition(position, duration)
                        ) {
                            println("MPV: EOF по pause (keep-open) pos=$position dur=$duration")
                            terminalHandled = true
                            handleEndFile(PlayerEventReducer.END_FILE_REASON_EOF, null)
                        }
                    }
                    "volume" -> PlayerEventReducer.numberOrNull(event.value)?.let {
                        volume = it.roundToInt().coerceIn(0, 130)
                    }
                    "mute" -> PlayerEventReducer.flagOrNull(event.value)?.let { muted = it }
                    "track-list" -> {
                        val parsed = parseMpvTrackList(
                            PlayerEventReducer.trackListJsonOrNull(event.value)
                        )
                        audioTracks = parsed.filter { it.isAudio }
                        subtitleTracks = parsed.filter { it.isSubtitle }
                        currentAudioId = audioTracks.firstOrNull { it.selected }?.id
                        currentSubtitleId = subtitleTracks.firstOrNull { it.selected }?.id
                    }
                    "chapter-list" -> {
                        val parsed = parseMpvChapterList(
                            PlayerEventReducer.chapterListJsonOrNull(event.value)
                        )
                        chapters = parsed
                        // После смены файла старый индекс может выйти за границы.
                        currentChapterIndex?.let { if (it !in parsed.indices) currentChapterIndex = null }
                    }
                    "chapter" -> currentChapterIndex =
                        PlayerEventReducer.intOrNull(event.value)?.takeIf { it >= 0 }
                    // Rust-ядро пока не наблюдает speed; ветка готова к этому событию,
                    // локальный state остаётся источником правды при выборе скорости.
                    "speed" -> PlayerEventReducer.numberOrNull(event.value)?.let { speed = it.toFloat() }
                }

                "file-loaded" -> {
                    // Новый файл — чистое состояние: старые ошибки и позиция
                    // предыдущего потока не должны протекать в новый.
                    println("MPV: event file-loaded")
                    terminalHandled = false
                    attachError = null
                    resolveError = null
                    position = 0.0
                    duration = 0.0
                    paused = false
                    seekPreviewPosition = 0.0
                    // A-B привязан к старому файлу: снимаем и состояние, и свойства mpv.
                    abLoop = PlayerLoopTimer.AbState()
                    current.clearAbLoop()
                    // chapter-list приходит ДО file-loaded, поэтому главы здесь
                    // не сбрасываем — иначе свежий список будет затёрт.
                }

                "end-file" -> {
                    if (PlayerEventReducer.isEof(event.reason)) {
                        // end-file мог прийти после EOF-фолбэка по pause — не дублируем.
                        if (terminalHandled) return@collect
                    }
                    handleEndFile(event.reason, event.error)
                }
            }
        }
    }

    // Прогресс просмотра — зеркало startPlaybackProgressLoop Android-плеера: после
    // MIN_WATCH_SECONDS_FOR_LIBRARY реального просмотра тайтл уходит в библиотеку и историю
    // (commitRealPlayback), сериал/аниме дополнительно фиксирует текущую серию. Один коммит
    // на media+серию: смена серии перевзводит, но новая должна сама досмотреть свои 5 минут.
    LaunchedEffect(player, userStateStore, dubMediaKey) {
        val store = userStateStore ?: return@LaunchedEffect
        var committedFor: String? = null
        var lastPositionSaveAt = 0L
        while (true) {
            delay(5000)
            val current = player ?: continue
            val mediaKey = dubMediaKey ?: continue
            val pos = withContext(Dispatchers.IO) { current.positionSeconds() } ?: continue
            // Периодический автосейв resume-позиции (раз в ~30 c), независимо от порога коммита.
            if (pos > 10.0) {
                val now = System.currentTimeMillis()
                if (now - lastPositionSaveAt >= 30_000) {
                    lastPositionSaveAt = now
                    val dur = withContext(Dispatchers.IO) { current.durationSeconds() } ?: 0.0
                    currentMediaId()?.let { id -> store.savePlaybackPosition(id, pos, dur) }
                }
            }
            val watchId = "$mediaKey#${currentEpisodeKey}"
            if (watchId == committedFor) continue
            if (pos < MIN_WATCH_SECONDS_FOR_LIBRARY) continue
            committedFor = watchId
            val libraryKey = if (args.shikimoriId > 0) args.shikimoriId + ANIME_ID_OFFSET else args.kinopoiskId
            withContext(Dispatchers.IO) {
                val contextEpisodes = seriesEpisodes
                if (contextEpisodes != null) {
                    contextEpisodes.firstOrNull { it.playerEpisodeKey == currentEpisodeKey }?.let { ep ->
                        store.updateSeriesProgress(args.kinopoiskId, ep.seasonNumber, ep.episodeNumber)
                    }
                } else if (args.shikimoriId > 0) {
                    store.updateWatchedEpisodeByKey(
                        kinopoiskId = libraryKey,
                        animeTitle = args.title,
                        episodeNum = currentEpisodeKey,
                        totalEpisodes = args.episodes.maxOfOrNull { it.number } ?: 0,
                        allowComplete = false,
                    )
                }
                store.commitRealPlayback(libraryKey)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { flushPlaybackPosition() }
    }

    // mpv привязывается к окну видео из VideoBehindSurface ниже.

    val keyboardHandler: (KeyEvent) -> Boolean = { event ->
        if (event.type != KeyEventType.KeyDown) {
            false
        } else {
            when (event.key) {
                Key.Spacebar -> { poke(); togglePause(); true }
                Key.DirectionLeft -> { poke(); seekBy(-SEEK_STEP_SECONDS); true }
                Key.DirectionRight -> { poke(); seekBy(SEEK_STEP_SECONDS); true }
                Key.DirectionUp -> { poke(); changeVolume(10); true }
                Key.DirectionDown -> { poke(); changeVolume(-10); true }
                Key.M -> { poke(); toggleMute(); true }
                Key.F -> { poke(); onToggleFullscreen(); true }
                Key.Escape -> { onBack(); true }
                else -> false
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // Пока mpv не подключён (или упал) — фон чёрный; с живым видео окно
            // прозрачное: картинка приходит из окна, положенного под это.
            .background(if (player == null || attachError != null) Color.Black else Color.Transparent)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent(keyboardHandler)
            .pointerInput(Unit) {
                detectTapGestures(onTap = {
                    controlsVisible = !controlsVisible
                    lastInteractionMs = System.currentTimeMillis()
                })
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Move) poke()
                    }
                }
            },
    ) {
        // resolveRetry пересоздаёт поверхность видео: «Повторить» после ошибки attach.
        key(resolveRetry) {
            VideoBehindSurface(
                cornerRadiusPx = cornerRadiusPx,
                onPlayer = { player = it },
                onError = { attachError = it }
            )
        }

        val error = attachError ?: resolveError
        if (error != null) {
            // mpvEx pendingOverlay: тёмный фон, причина, «Повторить»/«Назад».
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.65f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(horizontal = 40.dp),
                ) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(44.dp))
                    Text("Не удалось открыть поток", style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color.White)
                    Text(error, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.7f), textAlign = TextAlign.Center)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clip(RoundedCornerShape(50)).clickable {
                                // Перезапуск: пересоздаёт поверхность видео (attach-ошибка)
                                // и повторяет PENDING-резолв.
                                attachError = null
                                resolveError = null
                                resolveRetry++
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(Icons.Filled.Refresh, null, tint = Color.White, modifier = Modifier.size(16.dp))
                                Text("Повторить", color = Color.White, fontSize = 13.sp)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color.White.copy(alpha = 0.12f),
                            modifier = Modifier.clip(RoundedCornerShape(50)).clickable { onBack() },
                        ) {
                            Text(
                                "Назад",
                                color = Color.White,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }
        } else if (resolving) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                KinoLoadingIndicator(color = MaterialTheme.colorScheme.primary)
            }
        }

        // Оверлей контролов в стиле mpvEx.
        AnimatedVisibility(
            visible = controlsVisible && error == null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.8f),
                            0.35f to Color.Transparent,
                            0.55f to Color.Transparent,
                            1f to Color.Black.copy(alpha = 0.85f),
                        )
                    ),
            ) {
                // Верхняя строка: назад, серии, озвучки, название | скорость.
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = 900.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlayerIconButton(Icons.AutoMirrored.Filled.ArrowBack, "Назад", onClick = onBack)
                    if (episodeChoices.isNotEmpty()) {
                        PlayerDropdownPill(
                            prefix = null,
                            options = episodeChoices.map { DropdownOption(it.key.toString(), it.label) },
                            selectedId = currentEpisodeKey.toString(),
                            onOpenChange = { anyMenuOpen = it },
                            onSelect = { id -> episodeChoices.firstOrNull { it.key.toString() == id }?.let(::switchEpisode) },
                        )
                    }
                    if (translations.size > 1) {
                        PlayerDropdownPill(
                            prefix = null,
                            options = translations.map { DropdownOption(it.translationId, it.title) },
                            selectedId = currentTranslationId.ifEmpty { translations.firstOrNull()?.translationId },
                            onOpenChange = { anyMenuOpen = it },
                            onSelect = { id ->
                                translations.firstOrNull { it.translationId == id }?.let(::switchTranslation)
                            },
                        )
                    }
                    if (audioTracks.size > 1) {
                        PlayerDropdownPill(
                            prefix = "Аудио",
                            options = audioTracks.map { DropdownOption(it.id.toString(), trackLabel(it)) },
                            selectedId = currentAudioId?.toString(),
                            onOpenChange = { anyMenuOpen = it },
                            onSelect = { id ->
                                val trackId = id.toIntOrNull() ?: return@PlayerDropdownPill
                                scope.launch(Dispatchers.IO) { player?.setAudioTrack(trackId) }
                            },
                        )
                    }
                    if (subtitleTracks.isNotEmpty()) {
                        PlayerDropdownPill(
                            prefix = "Субтитры",
                            options = buildList {
                                add(DropdownOption(SUBTITLE_OFF_ID, "Выкл"))
                                subtitleTracks.forEach {
                                    add(DropdownOption(it.id.toString(), trackLabel(it)))
                                }
                            },
                            selectedId = currentSubtitleId?.toString() ?: SUBTITLE_OFF_ID,
                            onOpenChange = { anyMenuOpen = it },
                            onSelect = { id ->
                                val trackId = id.toIntOrNull()
                                scope.launch(Dispatchers.IO) { player?.setSubtitleTrack(trackId) }
                            },
                        )
                    }
                    if (chapters.size > 1) {
                        PlayerDropdownPill(
                            prefix = "Главы",
                            options = chapters.map { DropdownOption(it.index.toString(), chapterLabel(it)) },
                            selectedId = currentChapterIndex?.toString(),
                            onOpenChange = { anyMenuOpen = it },
                            onSelect = { id ->
                                val index = id.toIntOrNull() ?: return@PlayerDropdownPill
                                // Сразу отражаем выбор; событие `chapter` подтвердит индекс.
                                currentChapterIndex = index
                                scope.launch(Dispatchers.IO) { player?.setChapter(index) }
                            },
                        )
                    }
                    PlayerTitlePill(title = args.title)
                    Spacer(Modifier.weight(1f))
                    PlayerDropdownPill(
                        prefix = null,
                        options = SPEED_OPTIONS.map { DropdownOption(it.toString(), "%.2fx".format(it)) },
                        selectedId = speed.toString(),
                        onOpenChange = { anyMenuOpen = it },
                        onSelect = { id ->
                            val next = id.toFloatOrNull() ?: 1f
                            speed = next
                            scope.launch(Dispatchers.IO) { player?.setSpeed(next) }
                        },
                    )
                    PlayerIconButton(
                        icon = if (isFullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                        contentDescription = if (isFullscreen) "Обычное окно" else "Полный экран",
                        onClick = onToggleFullscreen,
                    )
                    PlayerIconButton(
                        icon = Icons.Filled.Close,
                        contentDescription = "Закрыть",
                        onClick = onBack,
                    )
                }

                // Центр: ±10 c и пауза/плей, как в мобильных контролах.
                // Пред./след. серия — только когда есть список серий.
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        val episodeIdx = episodeChoices.indexOfFirst { it.key == currentEpisodeKey }
                        val episodeNav = episodeChoices.size > 1
                        val canPrev = episodeNav && episodeIdx > 0
                        val canNext = episodeNav && episodeIdx < episodeChoices.lastIndex
                        if (episodeNav) {
                            PlayerRoundButton(
                                icon = Icons.Filled.SkipPrevious,
                                contentDescription = "Предыдущая серия",
                                size = 56.dp,
                                enabled = canPrev,
                                onClick = { if (canPrev) switchEpisode(episodeChoices[episodeIdx - 1]) },
                            )
                        }
                        PlayerRoundButton(
                            icon = Icons.Filled.Replay10,
                            contentDescription = "Назад на 10 секунд",
                            size = 64.dp,
                            enabled = true,
                            onClick = { seekBy(-SEEK_STEP_SECONDS) },
                        )
                        PlayerRoundButton(
                            icon = if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                            contentDescription = if (paused) "Играть" else "Пауза",
                            size = 76.dp,
                            enabled = true,
                            onClick = ::togglePause,
                        )
                        PlayerRoundButton(
                            icon = Icons.Filled.Forward10,
                            contentDescription = "Вперёд на 10 секунд",
                            size = 64.dp,
                            enabled = true,
                            onClick = { seekBy(SEEK_STEP_SECONDS) },
                        )
                        if (episodeNav) {
                            PlayerRoundButton(
                                icon = Icons.Filled.SkipNext,
                                contentDescription = "Следующая серия",
                                size = 56.dp,
                                enabled = canNext,
                                onClick = { if (canNext) switchEpisode(episodeChoices[episodeIdx + 1]) },
                            )
                        }
                    }
                }

                // Низ: ряд кнопок над полосой прогресса с таймерами (SeekbarWithTimers).
                Column(
                    modifier = Modifier
                        .widthIn(max = 900.dp)
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val sleepTimerOptions = buildList {
                        add(DropdownOption(SLEEP_TIMER_OFF_ID, PlayerLoopTimer.sleepTimerLabel(null)))
                        PlayerLoopTimer.SLEEP_TIMER_OPTIONS.forEach { minutes ->
                            val countdown = if (minutes == sleepTimerMinutes && sleepTimerRemainingSeconds > 0L) {
                                " · ${PlayerLoopTimer.formatCountdown(sleepTimerRemainingSeconds)}"
                            } else {
                                ""
                            }
                            add(DropdownOption(minutes.toString(), PlayerLoopTimer.sleepTimerLabel(minutes) + countdown))
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box {
                            PlayerIconButton(
                                if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                                "Звук",
                                onClick = { volumePopupOpen = !volumePopupOpen },
                            )
                            if (volumePopupOpen) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = Color(0xFF1C1C22).copy(alpha = 0.95f),
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 52.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        androidx.compose.material3.Slider(
                                            value = volume / 130f,
                                            onValueChange = {
                                                volume = (it * 130).toInt()
                                                if (muted) {
                                                    muted = false
                                                    scope.launch(Dispatchers.IO) { player?.setMuted(false) }
                                                }
                                                val v = volume
                                                scope.launch(Dispatchers.IO) { player?.setVolume(v) }
                                            },
                                            valueRange = 0f..1f,
                                            modifier = Modifier.width(160.dp),
                                        )
                                        Text("$volume%", color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                                    }
                                }
                            }
                        }
                        PlayerIconButton(
                            if (muted) Icons.Filled.VolumeUp else Icons.Filled.VolumeOff,
                            if (muted) "Включить звук" else "Без звука",
                            onClick = ::toggleMute,
                        )
                        PlayerPillButton(
                            icon = Icons.Filled.Repeat,
                            label = PlayerLoopTimer.abLabel(abLoop),
                            contentDescription = "A-B повтор",
                            active = abLoop.isActive,
                            onClick = ::handleAbLoopClick,
                        )
                        PlayerDropdownPill(
                            prefix = "Таймер",
                            options = sleepTimerOptions,
                            selectedId = sleepTimerMinutes?.toString() ?: SLEEP_TIMER_OFF_ID,
                            onOpenChange = { anyMenuOpen = it },
                            onSelect = { id ->
                                sleepTimerMinutes = id.takeUnless { it == SLEEP_TIMER_OFF_ID }?.toIntOrNull()
                                poke()
                            },
                        )
                        Spacer(Modifier.weight(1f))
                        if (qualities.keys.size > 1) {
                            PlayerDropdownPill(
                                prefix = null,
                                options = qualities.keys.map { DropdownOption(it, it) },
                                selectedId = currentQuality,
                                onOpenChange = { anyMenuOpen = it },
                                onSelect = { id -> switchQuality(id) },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = formatTime(if (isSeeking) seekPreviewPosition else position),
                            color = Color.White,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        PlayerSeekbar(
                            position = (if (isSeeking) seekPreviewPosition else position).toFloat(),
                            duration = duration.toFloat().coerceAtLeast(0.1f),
                            onSeekStart = {
                                isSeeking = true
                                if (!paused) scope.launch(Dispatchers.IO) { player?.setPaused(true) }
                            },
                            onSeek = { target ->
                                seekPreviewPosition = target.toDouble()
                                lastInteractionMs = System.currentTimeMillis()
                            },
                            onSeekEnd = { target ->
                                scope.launch(Dispatchers.IO) {
                                    player?.seekTo(target.toDouble())
                                    if (!paused) player?.setPaused(false)
                                }
                                position = target.toDouble()
                                isSeeking = false
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "-${formatTime((duration - if (isSeeking) seekPreviewPosition else position).coerceAtLeast(0.0))}",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

private val SPEED_OPTIONS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)

/** Служебный id пункта «Выкл» в меню sleep-таймера. */
private const val SLEEP_TIMER_OFF_ID = "off"

/** Служебный id пункта «Выкл» в меню субтитров: mpv `sid=no`. */
private const val SUBTITLE_OFF_ID = "off"

/** Подпись главы: «1. Intro» либо «Глава 1», если названия нет. */
private fun chapterLabel(chapter: MpvChapter): String {
    val title = chapter.title?.takeIf { it.isNotBlank() }
    return if (title != null) "${chapter.index + 1}. $title" else "Глава ${chapter.index + 1}"
}

/** Подпись дорожки: заголовок, язык, каналы, признак внешнего файла. */
private fun trackLabel(track: MpvTrack): String {
    val parts = buildList {
        track.title?.takeIf { it.isNotBlank() }?.let(::add)
        track.lang?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
            ?.let { add(it.uppercase()) }
        if (track.isAudio) {
            track.channels?.takeIf { it > 0 }?.let { add(if (it == 1) "моно" else "$it ch") }
        }
        if (track.external) add("внешняя")
    }
    return parts.joinToString(" · ").ifEmpty {
        if (track.isAudio) "Аудио ${track.id}" else "Субтитры ${track.id}"
    }
}

/**
 * Чистая логика событий mpv, отделённая от Compose: решения по `end-file`,
 * выбору следующей серии и применению `time-pos`. UI-слой только выполняет
 * действия, поэтому это поведение тестируется без окна и плеера.
 */
internal object PlayerEventReducer {

    /** mpv_end_file_reason из client.h. */
    const val END_FILE_REASON_EOF = 0
    const val END_FILE_REASON_STOP = 2
    const val END_FILE_REASON_QUIT = 3
    const val END_FILE_REASON_ERROR = 4
    const val END_FILE_REASON_REDIRECT = 5

    sealed interface EndFileAction {
        /** EOF, следующая серия найдена — переключить. */
        data class PlayNext(val episodeKey: Int) : EndFileAction

        /** Поток оборвался с ошибкой — показать error-card. */
        data class ShowError(val message: String) : EndFileAction

        /** EOF без следующей серии — остаться в конце, не падать. */
        data object Finished : EndFileAction

        /** Штатная остановка (loadfile replace/stop/quit/redirect). */
        data object Ignore : EndFileAction
    }

    /**
     * Ключ следующей серии или null, если текущая последняя/не найдена.
     * Список ключей берётся из episodeChoices в порядке отображения.
     */
    fun nextEpisodeKey(currentEpisodeKey: Int, episodeKeys: List<Int>): Int? {
        val index = episodeKeys.indexOf(currentEpisodeKey)
        return if (index in 0 until episodeKeys.lastIndex) episodeKeys[index + 1] else null
    }

    fun isEof(reason: Int?): Boolean = reason == END_FILE_REASON_EOF

    /**
     * EOF (reason=0) уходит в PlayNext/Finished. Ошибкой считается только
     * MPV_END_FILE_REASON_ERROR: reason!=0 бывает и у штатной остановки —
     * loadfile replace приходит как STOP, а quit/redirect ошибкой не являются.
     */
    fun endFileAction(reason: Int?, errorCode: Int?, nextEpisodeKey: Int?): EndFileAction = when {
        reason == END_FILE_REASON_EOF && nextEpisodeKey != null ->
            EndFileAction.PlayNext(nextEpisodeKey)
        reason == END_FILE_REASON_EOF -> EndFileAction.Finished
        reason == END_FILE_REASON_ERROR -> EndFileAction.ShowError(endFileErrorMessage(errorCode))
        else -> EndFileAction.Ignore
    }

    /** Понятный текст для error-card; код mpv сохраняем для диагностики. */
    fun endFileErrorMessage(errorCode: Int?): String = when (errorCode) {
        -10 -> "Не удалось загрузить поток (mpv: loading failed)"
        -11 -> "Не удалось инициализировать аудиовыход (mpv: ao init failed)"
        -12 -> "Не удалось инициализировать видеовыход (mpv: vo init failed)"
        -13 -> "В потоке нет воспроизводимого содержимого (mpv: nothing to play)"
        -14 -> "Неизвестный формат потока (mpv: unknown format)"
        -15 -> "Формат потока не поддерживается (mpv: unsupported)"
        -16 -> "Операция не поддерживается плеером (mpv: not implemented)"
        else -> "Воспроизведение прервано (mpv error ${errorCode ?: "unknown"})"
    }

    /** Допуск у конца файла: pause там означает EOF при keep-open. */
    const val EOF_POSITION_EPSILON_SECONDS = 0.5

    /**
     * С keep-open=always mpv не выгружает файл на EOF, поэтому end-file
     * не приходит. В этот момент mpv сам ставит pause=true у последнего кадра —
     * такой pause считаем EOF-сигналом, чтобы работали next episode/конец.
     */
    fun isEofPosition(position: Double, duration: Double): Boolean =
        duration > 0.0 && position > 0.0 &&
            position >= duration - EOF_POSITION_EPSILON_SECONDS

    /** Пока пользователь тянет полосу, time-pos не должен затирать drag. */
    fun shouldApplyTimePos(isSeeking: Boolean): Boolean = !isSeeking

    /** Значение numeric property-change; null/unavailable и строки игнорируются. */
    fun numberOrNull(value: JsonElement?): Double? {
        val primitive = value as? JsonPrimitive ?: return null
        return if (primitive.isNumber) primitive.asDouble else null
    }

    /** Значение flag property-change (pause/mute) с запасом под number/string. */
    fun flagOrNull(value: JsonElement?): Boolean? {
        val primitive = value as? JsonPrimitive ?: return null
        return when {
            primitive.isBoolean -> primitive.asBoolean
            primitive.isNumber -> primitive.asInt != 0
            primitive.isString -> when (primitive.asString.lowercase()) {
                "yes", "true", "1" -> true
                "no", "false", "0" -> false
                else -> null
            }
            else -> null
        }
    }

    /**
     * JSON track-list из `property-change`. Обычно value — primitive-строка
     * с JSON-массивом, но при нестандартном наблюдении может прийти готовый
     * массив; оба варианта приводим к строке для [parseMpvTrackList].
     */
    fun trackListJsonOrNull(value: JsonElement?): String? = nodeJsonOrNull(value)

    /**
     * JSON chapter-list из `property-change` — та же форма, что у track-list:
     * строка с JSON-массивом либо готовый JSON-массив.
     */
    fun chapterListJsonOrNull(value: JsonElement?): String? = nodeJsonOrNull(value)

    private fun nodeJsonOrNull(value: JsonElement?): String? = when {
        value == null || value.isJsonNull -> null
        value.isJsonPrimitive -> value.asString
        else -> value.toString()
    }

    /** Целочисленное значение свойства (mpv `chapter` приходит int64); строки тоже принимаем. */
    fun intOrNull(value: JsonElement?): Int? {
        val primitive = value as? JsonPrimitive ?: return null
        return when {
            primitive.isNumber -> runCatching { primitive.asInt }.getOrNull()
            primitive.isString -> primitive.asString.trim().toIntOrNull()
            else -> null
        }
    }
}

/**
 * Чистая логика A-B повтора и sleep-таймера: переходы по клику, валидация
 * диапазона и подписи. UI только выполняет команды mpv, поэтому поведение
 * тестируется без Compose и нативного плеера.
 */
internal object PlayerLoopTimer {

    /** Точки A-B в секундах; null — точка ещё не поставлена. */
    data class AbState(val a: Double? = null, val b: Double? = null) {
        val isActive: Boolean get() = a != null
    }

    sealed interface AbClick {
        /** Поставить A в текущую позицию. */
        data class SetA(val seconds: Double) : AbClick

        /** Поставить B — только если она строго позже A. */
        data class SetB(val seconds: Double) : AbClick

        /** Обе точки стоят: третий клик снимает повтор. */
        data object Clear : AbClick

        /** B не позже A: mpv не должен получить вывернутый диапазон. */
        data object RejectedB : AbClick
    }

    /**
     * Запас для B: mpv зацикливает, только пока текущая позиция не прошла B.
     * Свойство доезжает до mpv на несколько миллисекунд позже клика, поэтому
     * B без запаса может оказаться уже позади и loop не сработает.
     */
    const val AB_LOOP_B_MARGIN_SECONDS = 0.25

    /** Точка B для mpv: клик + небольшой запас на задержку записи свойства. */
    fun bPointForClick(positionSeconds: Double): Double =
        positionSeconds + AB_LOOP_B_MARGIN_SECONDS

    /**
     * Следующий шаг по клику: A → B → clear. Если B не позже A, состояние
     * не меняется ([AbClick.RejectedB]), чтобы пользователь мог перемотать
     * и кликнуть снова.
     */
    fun onAbClick(state: AbState, positionSeconds: Double): AbClick {
        val a = state.a
        val b = state.b
        return when {
            a == null -> AbClick.SetA(positionSeconds)
            b == null -> if (positionSeconds > a) AbClick.SetB(positionSeconds) else AbClick.RejectedB
            else -> AbClick.Clear
        }
    }

    /** Подпись пилюли: `A-B`, `A-B: 00:12–…`, `A-B: 00:12–00:45`. */
    fun abLabel(state: AbState): String {
        val a = state.a ?: return "A-B"
        val b = state.b ?: return "A-B: ${formatTimestamp(a)}–…"
        return "A-B: ${formatTimestamp(a)}–${formatTimestamp(b)}"
    }

    /** mm:ss, а с часа — h:mm:ss; некорректные/отрицательные значения — 00:00. */
    fun formatTimestamp(seconds: Double): String {
        val total = when {
            !seconds.isFinite() || seconds <= 0.0 -> 0L
            else -> seconds.toLong()
        }
        return formatClock(total)
    }

    /** Варианты sleep-таймера в минутах, как в mpvEx. */
    val SLEEP_TIMER_OPTIONS = listOf(15, 30, 60, 90)

    /** Подпись опции: `Выкл` либо `15 мин`. */
    fun sleepTimerLabel(minutes: Int?): String =
        if (minutes == null || minutes <= 0) "Выкл" else "$minutes мин"

    /** Остаток sleep-таймера для подписи: mm:ss, с часа — h:mm:ss. */
    fun formatCountdown(seconds: Long): String = formatClock(seconds.coerceAtLeast(0L))

    private fun formatClock(totalSeconds: Long): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) {
            "$h:${m.pad2()}:${s.pad2()}"
        } else {
            "${m.pad2()}:${s.pad2()}"
        }
    }

    private fun Long.pad2(): String = toString().padStart(2, '0')
}

/** Целевая позиция во время перетаскивания полосы (отображается вместо текущей). */
private var seekPreviewPosition by mutableStateOf(0.0)

/** True while the native Windows move loop is active: video follows at ~60 Hz. */
private val playerWindowDragging = java.util.concurrent.atomic.AtomicBoolean(false)

/** Круглая кнопка контролов mpvEx: Surface CircleShape surfaceContainer 0.55, иконка 20dp. */
@Composable
private fun PlayerIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .size(52.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = true),
                onClick = onClick,
            ),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
        contentColor = Color.White,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Icon(imageVector = icon, contentDescription = contentDescription, tint = Color.White, modifier = Modifier.padding(14.dp).size(24.dp))
    }
}

/**
 * Пилюля-кнопка с иконкой и подписью (A-B повтор): высота как у остальных
 * контролов, accent-цвет при активном состоянии.
 */
@Composable
private fun PlayerPillButton(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
        contentColor = Color.White,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .height(50.dp)
            .clip(RoundedCornerShape(50))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = true),
                onClick = onClick,
            ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (active) accent else Color.White,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                color = if (active) accent else Color.White,
                fontSize = 14.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
        }
    }
}

/** Центральная круглая кнопка (play/pause/prev/next) — mpvEx размеры 56/64dp. */
@Composable
private fun PlayerRoundButton(
    icon: ImageVector,
    contentDescription: String,
    size: androidx.compose.ui.unit.Dp,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = true),
                onClick = onClick,
            ),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
        contentColor = Color.White,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) Color.White else Color.White.copy(alpha = 0.38f),
            modifier = Modifier.fillMaxSize().padding(size / 4f),
        )
    }
}

/** Пилюля названия в стиле mpvEx: monospace, полупрозрачный фон. */
@Composable
private fun PlayerTitlePill(title: String) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
        contentColor = Color.White,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.height(45.dp).widthIn(max = 320.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                color = Color.White,
            )
        }
    }
}

/** Dropdown-пилюля mpvEx (серии/озвучки/качество/скорость): полупрозрачная, monospace. */
@Composable
private fun PlayerDropdownPill(
    prefix: String?,
    options: List<DropdownOption>,
    selectedId: String?,
    onOpenChange: (Boolean) -> Unit,
    onSelect: (String) -> Unit,
) {
    if (options.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(open) { onOpenChange(open) }
    DisposableEffect(Unit) { onDispose { onOpenChange(false) } }
    val selected = options.firstOrNull { it.id == selectedId }
    Box {
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
            contentColor = Color.White,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier
                .height(45.dp)
                .clip(RoundedCornerShape(50))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(bounded = true),
                    onClick = { open = !open },
                ),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.padding(horizontal = 12.dp),
            ) {
                if (prefix != null) {
                    Text(prefix, color = Color.White.copy(alpha = 0.65f), fontSize = 12.sp, maxLines = 1)
                }
                Text(
                    text = selected?.label ?: options.first().label,
                    color = if (selected == null) Color.White.copy(alpha = 0.85f) else Color.White,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            option.label,
                            color = if (option.id == selectedId) MaterialTheme.colorScheme.primary else Color.White,
                            fontSize = 13.sp,
                            maxLines = 1,
                        )
                    },
                    onClick = {
                        open = false
                        onSelect(option.id)
                    },
                )
            }
        }
    }
}

/** Полоса прогресса mpvEx: тонкий трек, круглая ручка, драг с паузой и возвратом. */
@Composable
private fun PlayerSeekbar(
    position: Float,
    duration: Float,
    onSeekStart: () -> Unit,
    onSeek: (Float) -> Unit,
    onSeekEnd: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    var dragTarget by remember { mutableStateOf<Float?>(null) }
    var trackWidthPx by remember { mutableStateOf(0f) }
    val thumbPx = with(androidx.compose.ui.platform.LocalDensity.current) { 18.dp.toPx() }
    val progress = ((dragTarget ?: position) / duration).coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .height(40.dp)
            .onSizeChanged { trackWidthPx = it.width.toFloat() }
            .pointerInput(duration) {
                detectTapGestures(
                    onTap = { offset ->
                        val ratio = (offset.x / trackWidthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        onSeekStart()
                        onSeek(ratio * duration)
                        onSeekEnd(ratio * duration)
                    }
                )
            }
            .pointerInput(duration) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        onSeekStart()
                        dragTarget = (offset.x / trackWidthPx.coerceAtLeast(1f)).coerceIn(0f, 1f) * duration
                    },
                    onDragEnd = {
                        dragTarget?.let(onSeekEnd)
                        dragTarget = null
                    },
                    onDragCancel = { dragTarget = null },
                ) { change, _ ->
                    val ratio = (change.position.x / trackWidthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    dragTarget = ratio * duration
                    onSeek(ratio * duration)
                    change.consume()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.White.copy(alpha = 0.28f)),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth(progress)
                .height(7.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(cs.primary),
        )
        Box(
            modifier = Modifier
                .offset { IntOffset((progress * trackWidthPx).roundToInt() - (thumbPx / 2f).roundToInt(), 0) }
                .size(18.dp)
                .clip(CircleShape)
                .background(cs.primary),
        )
    }
}

private fun formatTime(seconds: Double): String {
    if (seconds <= 0.0 || seconds.isNaN()) return "0:00"
    val total = seconds.toLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        "$h:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
    } else {
        "$m:${s.toString().padStart(2, '0')}"
    }
}
