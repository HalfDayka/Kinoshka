package hd.kinoshka.app.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import hd.kinoshka.app.data.feed.FeedInlineStream
import hd.kinoshka.app.data.feed.FeedItem
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.displaySourceName
import hd.kinoshka.app.data.model.qualityRank
import hd.kinoshka.app.ui.components.FeedTheaterState
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import app.marlboroadvance.mpvex.preferences.AppearancePreferences
import app.marlboroadvance.mpvex.preferences.BrowserPreferences
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.database.entities.PlaybackStateEntity
import app.marlboroadvance.mpvex.domain.playbackstate.repository.PlaybackStateRepository
import app.marlboroadvance.mpvex.ui.player.controls.components.SeekbarWithTimers
import dev.vivvvek.seeker.Segment
import hd.kinoshka.app.ui.player.KinoPlayerBottomSheet
import hd.kinoshka.app.ui.player.KinoPlayerControlButton
import hd.kinoshka.app.ui.player.KinoSpeedSheet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private data class TheaterOption(
    val title: String,
    val subtitle: String? = null,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val leadingIcon: ImageVector? = null,
    val onClick: () -> Unit
)

/**
 * Горизонтальный плеер ленты: полноэкранный видео-слой с вертикальным свайпом к
 * следующему ролику и выбором качества/серии/озвучки. Играет тот же ExoPlayer,
 * что и вертикальная карточка (см. [FeedPlayerPool]), поэтому при открытии видео
 * не начинается заново.
 */
@Composable
internal fun FeedTheater(
    items: List<FeedItem>,
    streams: Map<Int, FeedInlineStream>,
    startItemId: Int,
    soundOn: Boolean,
    onClose: () -> Unit,
    onToggleSound: () -> Unit,
    onOpenDetails: (Int) -> Unit,
    enrichingIds: Set<Int> = emptySet(),
    onLoadMore: () -> Unit = {},
    onItemShown: (Int) -> Unit = {},
    onEnsureStream: (FeedItem) -> Unit = {},
    onResolveEpisode: suspend (FeedItem, FlatTranslation?, AnimeEpisode) -> FeedInlineStream? =
        { _, _, _ -> null }
) {
    // The pager list is live: newly resolved feeds append at the end, so swiping
    // never stops at the snapshot that existed when the player was opened.
    val playable = remember(items, streams) {
        items.filter { streams[it.kinopoiskId] != null }
    }
    if (playable.isEmpty()) return
    val startIndex = playable.indexOfFirst { it.kinopoiskId == startItemId }
        .takeIf { it >= 0 } ?: 0
    val pagerState = rememberPagerState(initialPage = startIndex, pageCount = { playable.size })
    var resumed by remember { mutableStateOf(true) }

    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    // Полноэкранный плеер — всегда landscape. Вертикальный режим дублировал
    // саму ленту, поэтому переключателя больше нет.
    LaunchedEffect(Unit) { FeedTheaterState.landscape = true }
    DisposableEffect(activity) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val isTv = context.packageManager.hasSystemFeature(
            android.content.pm.PackageManager.FEATURE_LEANBACK
        )
        onDispose {
            activity?.requestedOrientation = if (isTv) {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }
    }

    // Immersive playback: no status/navigation bars over the video.
    DisposableEffect(activity) {
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Keep feeding the pager: resolve the next few titles, request another feed
    // page near the end, and remember where the user is for returning to the feed.
    LaunchedEffect(
        pagerState.currentPage,
        pagerState.isScrollInProgress,
        playable.size,
        items.size
    ) {
        val current = playable.getOrNull(pagerState.currentPage) ?: return@LaunchedEffect
        val feedIndex = items.indexOfFirst { it.kinopoiskId == current.kinopoiskId }
        if (feedIndex < 0) return@LaunchedEffect
        items.drop(feedIndex + 1).take(6).forEach(onEnsureStream)
        if (feedIndex >= items.size - 5) onLoadMore()
        if (!pagerState.isScrollInProgress) {
            // Keep the singleton's start id on the title the user is actually on:
            // a rotation re-creates the overlay and must resume here, not on the
            // title that opened the theater ten swipes ago.
            FeedTheaterState.startId = current.kinopoiskId
            onItemShown(feedIndex)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        VerticalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            key = { page -> playable.getOrNull(page)?.kinopoiskId ?: (-1 - page) }
        ) { page ->
            val item = playable.getOrNull(page) ?: return@VerticalPager
            val stream = streams[item.kinopoiskId] ?: return@VerticalPager
            TheaterPage(
                item = item,
                stream = stream,
                pageNumber = page + 1,
                pageCount = playable.size,
                active = page == pagerState.currentPage && resumed,
                soundOn = soundOn,
                enriching = item.kinopoiskId in enrichingIds,
                onToggleSound = onToggleSound,
                onOpenDetails = { onOpenDetails(item.kinopoiskId) },
                onResolveEpisode = onResolveEpisode,
                onClose = onClose
            )
        }
    }
}

@Composable
private fun TheaterPage(
    item: FeedItem,
    stream: FeedInlineStream,
    pageNumber: Int,
    pageCount: Int,
    active: Boolean,
    soundOn: Boolean,
    enriching: Boolean,
    onToggleSound: () -> Unit,
    onOpenDetails: () -> Unit,
    onResolveEpisode: suspend (FeedItem, FlatTranslation?, AnimeEpisode) -> FeedInlineStream?,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val accessibilityManager = remember(context) {
        context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
    }
    val accessibilityOn = accessibilityManager?.isEnabled == true ||
        accessibilityManager?.isTouchExplorationEnabled == true
    val scope = rememberCoroutineScope()
    // Тот же стиль таймлайна, что выбран в MPVEX: театр не должен выглядеть
    // отдельным плеером с другим seekbar.
    val seekbarStyle by koinInject<AppearancePreferences>().seekbarStyle.collectAsState()
    var activeUrl by remember(stream.url) { mutableStateOf(stream.url) }
    var activeHeaders by remember(stream.url) { mutableStateOf(stream.headers) }
    var activeEpisode by remember(stream.url) { mutableIntStateOf(stream.episodeNumber) }
    var activeEpisodeTitle by remember(stream.url) { mutableStateOf(stream.episodeTitle) }
    var activeTranslationId by remember(stream.url) { mutableStateOf(stream.translationId) }
    var activeEpisodes by remember(stream.url) { mutableStateOf(stream.episodes) }
    var activeQualities by remember(stream.url) { mutableStateOf(stream.qualities) }
    var activeQuality by remember(stream.url) { mutableStateOf<String?>(null) }
    var switching by remember { mutableStateOf(false) }
    var pendingSeekMs by remember(stream.url) { mutableLongStateOf(0L) }
    var reloadKey by remember(stream.url) { mutableIntStateOf(0) }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var controlsVisible by remember { mutableStateOf(true) }
    var userPaused by remember(stream.url) { mutableStateOf(false) }
    var ended by remember(stream.url) { mutableStateOf(false) }
    var isPlaying by remember(stream.url) { mutableStateOf(false) }
    var positionMs by remember(stream.url) { mutableLongStateOf(0L) }
    var durationMs by remember(stream.url) { mutableLongStateOf(0L) }
    var buffering by remember(stream.url) { mutableStateOf(false) }
    var speed by remember(stream.url) { mutableStateOf(1f) }
    var errorText by remember(stream.url) { mutableStateOf<String?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableLongStateOf(0L) }
    var showQuality by remember { mutableStateOf(false) }
    var showEpisodes by remember { mutableStateOf(false) }
    var showVoices by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    var showSpeed by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var longPressActive by remember { mutableStateOf(false) }
    var seekHint by remember { mutableStateOf<String?>(null) }
    val feedPlaybackStateRepository = koinInject<PlaybackStateRepository>()
    val feedWatchedThresholdPercent = koinInject<BrowserPreferences>().watchedThreshold.get()

    /**
     * Сохраняет прогресс просмотра из ленты в тот же PlaybackState, что и mpvEx:
     * без этого серия, досмотренная в театре ленты, не получала галочку и не
     * двигала прогресс в списке серий. Ключ совпадает с picker/player:
     * `ks_anime_{kinopoiskId}_e{номер}` (kinopoiskId уже с ANIME_ID_OFFSET).
     */
    fun saveFeedProgress(
        episode: Int = activeEpisode,
        position: Long = player?.currentPosition ?: positionMs,
        duration: Long = player?.duration ?: durationMs,
        forceWatched: Boolean = false
    ) {
        if (!item.isAnime || episode <= 0) return
        val posSec = (position.coerceAtLeast(0L) / 1000L).toInt()
        val durSec = (duration.coerceAtLeast(0L) / 1000L).toInt()
        if (!forceWatched && posSec <= 0) return
        val watchedByThreshold = durSec > 0 && posSec >= durSec * (feedWatchedThresholdPercent / 100f)
        val watched = forceWatched || watchedByThreshold
        val key = "ks_anime_${item.kinopoiskId}_e$episode"
        val remaining = (durSec - posSec).coerceAtLeast(0)
        // Fire-and-forget: onDispose отменяет composition scope, а прогресс нужен
        // и при выходе из театра.
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val existing = feedPlaybackStateRepository.getVideoDataByTitle(key)
                feedPlaybackStateRepository.upsert(
                    PlaybackStateEntity(
                        mediaTitle = key,
                        lastPosition = posSec,
                        playbackSpeed = speed.toDouble(),
                        sid = 0,
                        subDelay = 0,
                        subSpeed = 1.0,
                        aid = 0,
                        audioDelay = 0,
                        timeRemaining = remaining,
                        hasBeenWatched = watched || existing?.hasBeenWatched == true
                    )
                )
                if (watched) {
                    hd.kinoshka.app.data.local.UserStateStore(context)
                        .updateWatchedEpisodeByKey(
                            kinopoiskId = item.kinopoiskId,
                            animeTitle = item.title,
                            episodeNum = episode,
                            totalEpisodes = activeEpisodes.maxOfOrNull { it.number } ?: 0
                        )
                    hd.kinoshka.app.data.cloud.CloudBackupManager.onLibraryChanged(context)
                }
            }
        }
    }

    // Периодический коммит: выход из театра/смена серии не должны терять позицию.
    LaunchedEffect(player, active, activeUrl, activeEpisode) {
        while (active && player != null) {
            delay(5_000L)
            saveFeedProgress()
        }
    }

    // Возврат к недосмотренной серии: тот же resume, что у mpvEx.
    LaunchedEffect(player, activeUrl, activeEpisode) {
        if (!item.isAnime || activeEpisode <= 0 || pendingSeekMs > 0L) return@LaunchedEffect
        val key = "ks_anime_${item.kinopoiskId}_e$activeEpisode"
        val state = withContext(Dispatchers.IO) {
            runCatching { feedPlaybackStateRepository.getVideoDataByTitle(key) }.getOrNull()
        } ?: return@LaunchedEffect
        if (state.hasBeenWatched || state.lastPosition <= 0 || state.timeRemaining <= 0) {
            return@LaunchedEffect
        }
        delay(500L)
        player?.seekTo(state.lastPosition * 1000L)
        positionMs = state.lastPosition * 1000L
    }

    // Смена серии/выбор другого потока: фиксируем позицию уходящей серии.
    DisposableEffect(activeUrl, activeEpisode) {
        val episodeAtStart = activeEpisode
        onDispose { saveFeedProgress(episode = episodeAtStart) }
    }

    LaunchedEffect(stream.episodes, stream.translationId) {
        if (activeEpisodes.isEmpty() || activeTranslationId == stream.translationId) {
            activeEpisodes = stream.episodes
            if (activeTranslationId == null) activeTranslationId = stream.translationId
        }
    }
    LaunchedEffect(stream.qualities, stream.translationQualities, activeTranslationId) {
        val ladder = stream.translationQualities[activeTranslationId].orEmpty()
        if (ladder.isNotEmpty()) {
            activeQualities = ladder
        } else if (activeQualities.isEmpty()) {
            activeQualities = stream.qualities
        }
        if (activeQuality == null || activeQuality !in activeQualities) {
            activeQuality = bestQualityLabel(activeQualities)
        }
    }

    LaunchedEffect(player, active) {
        while (active && player != null) {
            val exo = player ?: break
            isPlaying = exo.isPlaying
            positionMs = exo.currentPosition.coerceAtLeast(0L)
            durationMs = exo.duration.coerceAtLeast(0L)
            buffering = exo.playbackState == Player.STATE_BUFFERING
            errorText = exo.playerError?.let { "Не удалось воспроизвести" }
            delay(250L)
        }
        if (!active) {
            player?.setPlaybackSpeed(1f)
            longPressActive = false
        }
    }
    LaunchedEffect(player, active) {
        // Keep the chosen speed per theater page while active; an inactive pooled
        // player must not keep 2x for its next owner.
        player?.setPlaybackSpeed(if (active) speed else 1f)
    }
    LaunchedEffect(zoomScale) {
        if (zoomScale != 1f) {
            delay(280L)
            zoomScale = 1f
        }
    }
    LaunchedEffect(seekHint) {
        if (seekHint != null) {
            delay(900L)
            seekHint = null
        }
    }
    LaunchedEffect(
        controlsVisible,
        isPlaying,
        active,
        showQuality,
        showEpisodes,
        showVoices,
        showMore,
        showSpeed,
        longPressActive,
        accessibilityOn
    ) {
        if (controlsVisible && isPlaying && active && !showQuality && !showEpisodes &&
            !showVoices && !showMore && !showSpeed && !longPressActive &&
            !accessibilityOn
        ) {
            delay(3_500L)
            controlsVisible = false
        }
    }

    fun togglePlay() {
        val exo = player ?: return
        if (ended) {
            exo.seekTo(0L)
            ended = false
            userPaused = false
            exo.play()
        } else if (exo.isPlaying) {
            exo.pause()
            userPaused = true
        } else {
            exo.play()
            userPaused = false
        }
        controlsVisible = true
    }

    fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val duration = exo.duration.coerceAtLeast(0L)
        val target = (exo.currentPosition + deltaMs)
            .coerceAtLeast(0L)
            .let { if (duration > 0L) it.coerceAtMost(duration) else it }
        exo.seekTo(target)
        positionMs = target
        ended = false
    }

    fun seekTo(position: Long) {
        val exo = player ?: return
        val duration = exo.duration.coerceAtLeast(0L)
        val target = if (duration > 0L) {
            position.coerceIn(0L, duration)
        } else {
            position.coerceAtLeast(0L)
        }
        exo.seekTo(target)
        positionMs = target
        ended = false
    }

    fun switchTo(url: String, headers: Map<String, String>, seekToMs: Long) {
        if (url.isBlank()) return
        pendingSeekMs = seekToMs
        activeHeaders = headers
        if (url == activeUrl) {
            player?.let { exo ->
                FeedPlayerPool.switchSource(context, exo, url, headers, seekToMs)
                pendingSeekMs = 0L
            }
        } else {
            activeUrl = url
        }
    }

    fun selectQuality(quality: String) {
        val url = activeQualities[quality] ?: return
        activeQuality = quality
        switchTo(url, activeHeaders, player?.currentPosition ?: positionMs)
        showQuality = false
    }

    fun selectEpisode(number: Int, episode: AnimeEpisode) {
        if (switching) return
        val translation = stream.translations.firstOrNull {
            it.translationId == activeTranslationId
        }
        switching = true
        scope.launch {
            val resolved = onResolveEpisode(item, translation, episode)
            switching = false
            if (resolved == null) {
                errorText = "Не удалось открыть эту серию — попробуйте «Все источники»"
            } else {
                activeEpisode = number
                activeEpisodeTitle = episode.title ?: "Серия $number"
                if (resolved.qualities.isNotEmpty()) {
                    activeQualities = resolved.qualities
                    activeQuality = bestQualityLabel(resolved.qualities)
                }
                switchTo(resolved.url, resolved.headers, 0L)
            }
            showEpisodes = false
        }
    }

    fun selectTranslation(translation: FlatTranslation) {
        if (switching) return
        val episode = translation.episodes.firstOrNull { it.number == activeEpisode }
            ?: translation.episodes.firstOrNull()
            ?: return
        switching = true
        scope.launch {
            val resolved = onResolveEpisode(item, translation, episode)
            switching = false
            if (resolved == null) {
                errorText = "Не удалось включить эту озвучку — попробуйте «Все источники»"
            } else {
                activeTranslationId = translation.translationId
                activeEpisodes = translation.episodes
                activeEpisode = episode.number
                activeEpisodeTitle = episode.title ?: "Серия ${episode.number}"
                if (resolved.qualities.isNotEmpty()) {
                    activeQualities = resolved.qualities
                    activeQuality = bestQualityLabel(resolved.qualities)
                }
                switchTo(resolved.url, resolved.headers, 0L)
            }
            showVoices = false
        }
    }

    /** Предыдущая/следующая серия вокруг центральной кнопки play, как в MPVEX. */
    fun stepEpisode(delta: Int) {
        if (activeEpisodes.size <= 1) return
        val index = activeEpisodes.indexOfFirst { it.number == activeEpisode }
        if (index < 0) return
        val target = activeEpisodes.getOrNull(index + delta) ?: return
        selectEpisode(target.number, target)
    }

    val activeTranslationName = stream.translations
        .firstOrNull { it.translationId == activeTranslationId }
        ?.let { translation ->
            translation.title.takeIf { it.isNotBlank() }
                ?: translation.displaySourceName()
        }
        ?.takeIf { it.isNotBlank() }
    val currentEpisode = activeEpisodes.firstOrNull { it.number == activeEpisode }
    val episodeLabel = currentEpisode?.season?.let { "S${it}E$activeEpisode" }
        ?: "Серия $activeEpisode"
    val hasTopChips = activeEpisodes.size > 1 || stream.translations.isNotEmpty()

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        val compact = maxWidth > maxHeight
        // Верхняя панель MPVEX — back + чипы серии/озвучки или title pill.
        val topInset = when {
            compact -> 96.dp
            hasTopChips -> 190.dp
            else -> 132.dp
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .graphicsLayer {
                    scaleX = zoomScale
                    scaleY = zoomScale
                }
        ) {
            androidx.compose.runtime.key(activeUrl, reloadKey) {
                FeedVideoSurface(
                    url = activeUrl,
                    headers = activeHeaders,
                    active = active,
                    soundOn = soundOn,
                    startPositionMs = pendingSeekMs,
                    autoPlay = !userPaused && !ended,
                    loop = false,
                    resizeMode = resizeMode,
                    onPlayerChanged = { exo ->
                        player = exo
                        if (exo != null && pendingSeekMs > 0L) {
                            exo.seekTo(pendingSeekMs)
                            pendingSeekMs = 0L
                        }
                    },
                    onEnded = {
                        ended = true
                        controlsVisible = true
                        saveFeedProgress(
                            position = durationMs,
                            duration = durationMs,
                            forceWatched = true
                        )
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Полноэкранное поле жестов: тап по любому месту видео скрывает/показывает
        // интерфейс. Свайп вверх по-прежнему листает ролики — detectFeedPinch не
        // потребляет одиночный палец, а detectFeedTapGestures не потребляет down.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(activeUrl) {
                    detectFeedTapGestures(
                        onTap = { controlsVisible = !controlsVisible },
                        onDoubleTap = { offset ->
                            val seek = hd.kinoshka.app.ui.player.PlayerGestureRules
                                .doubleTapSeekMs(size.width.toFloat(), offset.x)
                            if (seek != null) {
                                seekBy(seek)
                                seekHint = if (seek < 0L) "−10 с" else "+10 с"
                            } else {
                                togglePlay()
                            }
                            controlsVisible = true
                        },
                        onLongPress = {
                            longPressActive = true
                            player?.setPlaybackSpeed(2f)
                        },
                        onRelease = {
                            if (longPressActive) {
                                longPressActive = false
                                player?.setPlaybackSpeed(speed)
                            }
                        }
                    )
                }
                .pointerInput(activeUrl) {
                    detectFeedPinch { zoom ->
                        zoomScale = (zoomScale * zoom).coerceIn(0.8f, 3f)
                        if (zoomScale > 1.04f) {
                            controlsVisible = false
                        } else if (zoomScale < 0.96f) {
                            controlsVisible = true
                        }
                    }
                }
        )

        if (longPressActive) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topInset + 10.dp),
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.60f)
            ) {
                Text(
                    "2x",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
        }

        seekHint?.let { hint ->
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.62f)
            ) {
                Text(
                    hint,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                )
            }
        }

        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(180))
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (compact) 172.dp else 248.dp)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.86f), Color.Transparent)
                            )
                        )
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(top = 28.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TheaterIconButton(
                            icon = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Назад",
                            onClick = onClose
                        )
                        Spacer(Modifier.width(8.dp))
                        if (compact) {
                            if (activeEpisodes.size > 1) {
                                TheaterMenuChip(
                                    text = episodeLabel,
                                    icon = Icons.Filled.Subtitles,
                                    onClick = { showEpisodes = true }
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            if (stream.translations.isNotEmpty() || enriching) {
                                TheaterMenuChip(
                                    text = activeTranslationName ?: "Озвучки",
                                    icon = Icons.Filled.Audiotrack,
                                    onClick = {
                                        if (stream.translations.isNotEmpty()) showVoices = true
                                    }
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        TheaterIconButton(
                            icon = Icons.Filled.Speed,
                            contentDescription = "Скорость ${speed}x",
                            onClick = { showSpeed = true }
                        )
                        Spacer(Modifier.width(4.dp))
                        TheaterIconButton(
                            icon = Icons.Filled.MoreVert,
                            contentDescription = "Ещё",
                            onClick = { showMore = true }
                        )
                    }
                    if (!compact && hasTopChips) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 58.dp, end = 10.dp, top = 2.dp)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (activeEpisodes.size > 1) {
                                TheaterMenuChip(
                                    text = episodeLabel,
                                    icon = Icons.Filled.Subtitles,
                                    onClick = { showEpisodes = true }
                                )
                            }
                            if (stream.translations.isNotEmpty() || enriching) {
                                TheaterMenuChip(
                                    text = activeTranslationName ?: "Озвучки",
                                    icon = Icons.Filled.Audiotrack,
                                    onClick = {
                                        if (stream.translations.isNotEmpty()) showVoices = true
                                    }
                                )
                            }
                        }
                    }
                }
                if (seekHint == null) {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (activeEpisodes.size > 1) {
                            TheaterIconButton(
                                icon = Icons.Filled.SkipPrevious,
                                contentDescription = "Предыдущая серия",
                                size = if (compact) 52.dp else 48.dp,
                                containerColor = Color.Black.copy(alpha = 0.40f),
                                onClick = { stepEpisode(-1) }
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.48f),
                            modifier = Modifier.size(if (compact) 62.dp else 76.dp)
                        ) {
                            IconButton(onClick = { togglePlay() }) {
                                Icon(
                                    imageVector = when {
                                        isPlaying -> Icons.Filled.Pause
                                        ended -> Icons.Filled.Replay
                                        else -> Icons.Filled.PlayArrow
                                    },
                                    contentDescription = when {
                                        isPlaying -> "Пауза"
                                        ended -> "Повторить"
                                        else -> "Воспроизвести"
                                    },
                                    tint = Color.White,
                                    modifier = Modifier.size(if (compact) 32.dp else 40.dp)
                                )
                            }
                        }
                        if (activeEpisodes.size > 1) {
                            TheaterIconButton(
                                icon = Icons.Filled.SkipNext,
                                contentDescription = "Следующая серия",
                                size = if (compact) 52.dp else 48.dp,
                                containerColor = Color.Black.copy(alpha = 0.40f),
                                onClick = { stepEpisode(+1) }
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(if (compact) 260.dp else 300.dp)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.92f))
                            )
                        )
                )
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 8.dp)
                ) {
                    // Название и обложка — в одной строке с качеством/звуком,
                    // поэтому блок стоит ниже, а не над пустой кнопкой скорости.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        TheaterBottomTitle(
                            item = item,
                            episodeTitle = activeEpisodeTitle,
                            translationName = activeTranslationName,
                            episodeNumber = activeEpisode,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Качество — в правом нижнем углу, как в MPVEX.
                            if (activeQualities.isNotEmpty()) {
                                Box {
                                    TheaterMenuChip(
                                        text = activeQuality ?: "HD",
                                        icon = Icons.Filled.HighQuality,
                                        onClick = { showQuality = true }
                                    )
                                    DropdownMenu(
                                        expanded = showQuality,
                                        onDismissRequest = { showQuality = false },
                                        modifier = Modifier
                                            .padding(12.dp)
                                            .heightIn(max = 300.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                    ) {
                                        activeQualities.keys
                                            .sortedByDescending {
                                                it.removeSuffix("p").toIntOrNull() ?: 0
                                            }
                                            .forEach { quality ->
                                                val selected = quality == activeQuality
                                                DropdownMenuItem(
                                                    modifier = Modifier
                                                        .padding(horizontal = 4.dp)
                                                        .clip(RoundedCornerShape(8.dp)),
                                                    text = {
                                                        Text(
                                                            text = quality,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            fontWeight = if (selected) {
                                                                FontWeight.Bold
                                                            } else {
                                                                FontWeight.Normal
                                                            }
                                                        )
                                                    },
                                                    leadingIcon = {
                                                        RadioButton(
                                                            selected = selected,
                                                            onClick = null
                                                        )
                                                    },
                                                    onClick = { selectQuality(quality) }
                                                )
                                            }
                                    }
                                }
                                Spacer(Modifier.width(4.dp))
                            }
                            TheaterIconButton(
                                icon = if (soundOn) {
                                    Icons.AutoMirrored.Filled.VolumeUp
                                } else {
                                    Icons.AutoMirrored.Filled.VolumeOff
                                },
                                contentDescription = if (soundOn) "Выключить звук" else "Включить звук",
                                onClick = onToggleSound
                            )
                        }
                    }
                    if (buffering) {
                        Text(
                            text = "Буферизация…",
                            color = Color.White.copy(alpha = 0.55f),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    val shownPosition = if (dragging) dragPositionMs else positionMs
                    SeekbarWithTimers(
                        // MPVEX-сикбар работает в секундах, ExoPlayer — в миллисекундах.
                        position = shownPosition / 1000f,
                        duration = durationMs / 1000f,
                        onValueChange = { newPositionSeconds ->
                            dragging = true
                            dragPositionMs = (newPositionSeconds * 1000f).toLong()
                        },
                        onValueChangeFinished = {
                            seekTo(dragPositionMs)
                            dragging = false
                        },
                        timersInverted = false to false,
                        positionTimerOnClick = {},
                        durationTimerOnCLick = {},
                        chapters = persistentListOf<Segment>(),
                        paused = !isPlaying,
                        seekbarStyle = seekbarStyle,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                errorText?.let { message ->
                    Surface(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 28.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        shape = RoundedCornerShape(20.dp),
                        color = Color.Black.copy(alpha = 0.82f)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                message,
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                TextButton(onClick = {
                                    errorText = null
                                    player?.let { exo ->
                                        FeedPlayerPool.switchSource(context, exo, activeUrl, activeHeaders)
                                    }
                                    reloadKey++
                                }) { Text("Повторить") }
                                TextButton(onClick = onOpenDetails) { Text("Все источники") }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEpisodes) {
        TheaterEpisodesPanel(
            episodes = activeEpisodes,
            currentEpisode = activeEpisode,
            onSelect = { episode -> selectEpisode(episode.number, episode) },
            onDismiss = { showEpisodes = false }
        )
    }
    if (showVoices) {
        TheaterVoicesPanel(
            translations = stream.translations,
            currentTranslationId = activeTranslationId,
            onSelect = { translation -> selectTranslation(translation) },
            onDismiss = { showVoices = false }
        )
    }
    if (showMore) {
        // Dialog-шторка вместо DropdownMenu: в иммерсивном театре popup
        // оказывается под SurfaceView и визуально не появляется.
        TheaterOptionsSheet(
            title = "Ещё",
            options = listOf(
                TheaterOption(
                    title = "Все источники",
                    subtitle = "Открыть карточку тайтла",
                    leadingIcon = Icons.Filled.Info,
                    onClick = {
                        showMore = false
                        onOpenDetails()
                    }
                ),
                TheaterOption(
                    title = "Скорость",
                    subtitle = "${speed}x",
                    leadingIcon = Icons.Filled.Speed,
                    onClick = {
                        showMore = false
                        showSpeed = true
                    }
                ),
                TheaterOption(
                    title = if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT) {
                        "Заполнить экран"
                    } else {
                        "Вписать в экран"
                    },
                    subtitle = if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT) {
                        "Растянуть видео без полей"
                    } else {
                        "Показывать целиком с чёрными полями"
                    },
                    leadingIcon = Icons.Filled.AspectRatio,
                    onClick = {
                        resizeMode = if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT) {
                            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        } else {
                            AspectRatioFrameLayout.RESIZE_MODE_FIT
                        }
                        showMore = false
                    }
                )
            ),
            onDismiss = { showMore = false }
        )
    }
    if (showSpeed) {
        KinoSpeedSheet(
            speed = speed,
            onSpeedChange = {
                speed = it
                player?.setPlaybackSpeed(it)
            },
            onDismiss = { showSpeed = false }
        )
    }
}

/** Название и обложка отдельной читаемой строкой над прогрессом. */
@Composable
private fun TheaterBottomTitle(
    item: FeedItem,
    episodeTitle: String,
    translationName: String?,
    episodeNumber: Int,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        KinoshkaAsyncImage(
            model = item.posterUrl,
            contentDescription = null,
            modifier = Modifier
                .size(width = 46.dp, height = 64.dp)
                .clip(RoundedCornerShape(8.dp)),
            contentScale = ContentScale.Crop
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (item.year != null || item.rating != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    item.year?.let {
                        Text(
                            text = it.toString(),
                            color = Color.White.copy(alpha = 0.72f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (item.year != null && item.rating != null) {
                        Text(
                            text = "·",
                            color = Color.White.copy(alpha = 0.72f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    item.rating?.let { rating ->
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = null,
                            tint = Color(0xFFFFC94A),
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = String.format(java.util.Locale.US, "%.1f", rating),
                            color = Color.White.copy(alpha = 0.72f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
            val meta = buildString {
                if (episodeNumber > 0 &&
                    episodeTitle.isNotBlank() &&
                    !episodeTitle.equals("Фильм", ignoreCase = true)
                ) {
                    append(episodeTitle)
                }
                translationName?.takeIf { it.isNotBlank() }?.let {
                    if (isNotEmpty()) append(" · ")
                    append(it)
                }
            }
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    color = Color.White.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Чип-дропдаун как у MPVEX: иконка + значение + стрелка. */
@Composable
private fun TheaterMenuChip(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
        modifier = Modifier
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(start = 11.dp, end = 7.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(17.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = text,
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 140.dp)
            )
            Icon(
                imageVector = Icons.Filled.ArrowDropDown,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** Левая полноэкранная панель выбора серии — как AnimeSeriesDropdown в MPVEX. */
@Composable
private fun TheaterEpisodesPanel(
    episodes: List<AnimeEpisode>,
    currentEpisode: Int,
    onSelect: (AnimeEpisode) -> Unit,
    onDismiss: () -> Unit
) {
    val seasons = remember(episodes) {
        episodes.mapNotNull { it.season }.distinct().sorted()
    }
    var selectedSeason by remember(episodes) {
        mutableStateOf(episodes.firstOrNull { it.number == currentEpisode }?.season)
    }
    LaunchedEffect(currentEpisode, episodes) {
        episodes.firstOrNull { it.number == currentEpisode }?.season?.let { selectedSeason = it }
    }
    val visibleEpisodes = remember(episodes, selectedSeason) {
        val season = selectedSeason
        if (season == null) episodes
        else episodes.filter { it.season == null || it.season == season }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { onDismiss() }
        ) {
            Surface(
                shape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxHeight()
                    .width(360.dp)
                    .pointerInput(Unit) { detectTapGestures { } }
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
                    Text(
                        "Выберите серию",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                    if (seasons.size > 1) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(bottom = 12.dp)
                        ) {
                            items(seasons) { season ->
                                val isSelected = season == selectedSeason
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                                    },
                                    contentColor = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { selectedSeason = season }
                                ) {
                                    Text(
                                        "Сезон $season",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(visibleEpisodes) { ep ->
                            val isSelected = ep.number == currentEpisode
                            val number = ep.number % 100_000
                            val label = ep.season?.let { "Сезон $it, серия $number" } ?: "Серия $number"
                            val subtitle = ep.title
                                ?.takeIf { it.isNotBlank() && !it.equals(label, ignoreCase = true) }
                                ?: "Смотреть серию"
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelect(ep) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            }
                                        )
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                    if (isSelected) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = "Выбрано",
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Левая полноэкранная панель выбора озвучки — как AnimeTranslationDropdown в MPVEX. */
@Composable
private fun TheaterVoicesPanel(
    translations: List<FlatTranslation>,
    currentTranslationId: String?,
    onSelect: (FlatTranslation) -> Unit,
    onDismiss: () -> Unit
) {
    val sources = remember(translations) { translations.map { it.source }.distinct() }
    var selectedSource by remember(translations) { mutableStateOf<AnimeSourceType?>(null) }
    val visible = remember(translations, selectedSource) {
        if (selectedSource == null) translations
        else translations.filter { it.source == selectedSource }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { onDismiss() }
        ) {
            Surface(
                shape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxHeight()
                    .width(360.dp)
                    .pointerInput(Unit) { detectTapGestures { } }
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
                    Text(
                        "Варианты озвучки",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                    if (sources.size > 1) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(bottom = 12.dp)
                        ) {
                            item {
                                SourceFilterChip(
                                    text = "Все",
                                    selected = selectedSource == null,
                                    onClick = { selectedSource = null }
                                )
                            }
                            items(sources) { source ->
                                SourceFilterChip(
                                    text = source.displayName,
                                    selected = selectedSource == source,
                                    onClick = { selectedSource = source }
                                )
                            }
                        }
                    }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(visible) { translation ->
                            val isSelected = translation.translationId == currentTranslationId
                            val typeLabel = when (translation.type) {
                                "voice" -> "Озвучка"
                                "orig" -> "Оригинал (без перевода)"
                                else -> "Субтитры"
                            }
                            val bestQuality = translation.episodes
                                .maxByOrNull { qualityRank(it.maxQuality) }
                                ?.maxQuality
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelect(translation) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            translation.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            }
                                        )
                                        Text(
                                            "${translation.displaySourceName()} • $typeLabel",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                    if (bestQuality != null) {
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                                        ) {
                                            Text(
                                                bestQuality,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    if (isSelected) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = "Выбрано",
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceFilterChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun TheaterIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    size: Dp = 45.dp,
    containerColor: Color? = null
) {
    KinoPlayerControlButton(
        icon = icon,
        contentDescription = contentDescription,
        onClick = onClick,
        size = size,
        containerColor = containerColor
            ?: MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f)
    )
}

@Composable
private fun TheaterRoundButton(
    icon: @Composable () -> Unit,
    onClick: () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.4f),
        modifier = Modifier.size(56.dp)
    ) {
        IconButton(onClick = onClick) { icon() }
    }
}

@Composable
private fun TheaterOptionsSheet(
    title: String,
    options: List<TheaterOption>,
    onDismiss: () -> Unit
) {
    hd.kinoshka.app.ui.player.KinoPlayerBottomSheet(title = title, onDismiss = onDismiss) {
        LazyColumn(modifier = Modifier.heightIn(max = 460.dp)) {
            items(options) { option ->
                hd.kinoshka.app.ui.player.KinoPlayerOptionRow(
                    title = option.title,
                    subtitle = option.subtitle,
                    selected = option.selected,
                    enabled = option.enabled,
                    leadingIcon = option.leadingIcon,
                    onClick = option.onClick
                )
            }
        }
    }
}

private fun bestQualityLabel(qualities: Map<String, String>): String? =
    qualities.keys.maxByOrNull { it.removeSuffix("p").toIntOrNull() ?: 0 }

private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}


