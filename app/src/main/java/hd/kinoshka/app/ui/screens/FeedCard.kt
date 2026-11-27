package hd.kinoshka.app.ui.screens

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.WebView
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.marlboroadvance.mpvex.preferences.AppearancePreferences
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.ui.player.controls.components.SeekbarWithTimers
import org.koin.compose.koinInject
import kotlinx.collections.immutable.persistentListOf
import dev.vivvvek.seeker.Segment
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import hd.kinoshka.app.data.feed.FeedClipState
import hd.kinoshka.app.data.feed.FeedInlineStream
import hd.kinoshka.app.data.feed.FeedItem
import hd.kinoshka.app.data.feed.FeedItemExtras
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Подсветка активного голоса на карточке. */
private val LikeGreen = Color(0xFF66BB6A)
private val DislikeRed = Color(0xFFEF5350)

/**
 * Запрос картинки с ЯВНЫМ размером экрана — тем же, каким греет кэш префетч.
 * Совпадение ключей memory-cache = мгновенный показ из памяти, без серого декода.
 */
@Composable
private fun sizedModel(url: String?): Any? {
    if (url.isNullOrBlank()) return null
    val context = androidx.compose.ui.platform.LocalContext.current
    val dm = context.resources.displayMetrics
    return remember(url, dm.widthPixels, dm.heightPixels) {
        coil.request.ImageRequest.Builder(context)
            .data(url)
            .size(dm.widthPixels, dm.heightPixels)
            .build()
    }
}

/**
 * Карточка фида на весь экран. Фон — каскад: полный постер (Ken Burns) → кадры из KP →
 * Rutube HLS / YouTube-трейлер. Тап-зоны: левая треть = кадр назад, правая = вперёд,
 * центр = развернуть описание. Нижний блок: свёрнутое описание + «Смотреть»/«Открыть».
 */
@Composable
internal fun FeedCard(
    item: FeedItem,
    extras: FeedItemExtras?,
    clipState: FeedClipState,
    inlineStream: FeedInlineStream? = null,
    inlineLoading: Boolean = false,
    expanded: Boolean,
    /** Голос по карточке: true = лайк, false = дизлайк, null = не голосовал. */
    reaction: Boolean?,
    soundOn: Boolean,
    isActive: Boolean,
    onToggleExpanded: () -> Unit,
    onReact: (Boolean) -> Unit,
    onOpenDetails: () -> Unit,
    onPlan: () -> Unit,
    planned: Boolean,
    onToggleSound: () -> Unit,
    onHide: (String) -> Unit,
    onOpenPlayer: () -> Unit = {}
) {
    val stills = extras?.stills.orEmpty()
    var stillIndex by remember(item.kinopoiskId) { mutableIntStateOf(0) }
    var manualStill by remember(item.kinopoiskId) { mutableStateOf(false) }
    var holdAutoUntil by remember(item.kinopoiskId) { mutableLongStateOf(0L) }
    var showCardMenu by remember(item.kinopoiskId) { mutableStateOf(false) }
    // TikTok-style pinch: zoom in hides the overlay, zoom out restores it. The
    // picture snaps back to 1x when fingers are released, the chrome state stays.
    var zoomScale by remember(item.kinopoiskId) { mutableFloatStateOf(1f) }
    var chromeHidden by remember(item.kinopoiskId) { mutableStateOf(false) }
    // Включение/выключение интерфейса плавно подтягивает видео к краям,
    // а не переключает размер одним кадром.
    val chromeScale by animateFloatAsState(
        targetValue = if (chromeHidden) 1.08f else 1f,
        animationSpec = tween(320, easing = FastOutSlowInEasing),
        label = "feed_chrome_scale"
    )
    // Pinch отвечает мгновенно, а возврат к 1x — плавный, чтобы вместе
    // с chromeScale не было рывка при скрытии/показе интерфейса.
    val displayZoom by animateFloatAsState(
        targetValue = zoomScale,
        animationSpec = tween(if (zoomScale == 1f) 320 else 0, easing = FastOutSlowInEasing),
        label = "feed_display_zoom"
    )
    LaunchedEffect(zoomScale) {
        if (zoomScale != 1f) {
            delay(260L)
            zoomScale = 1f
        }
    }
    LaunchedEffect(chromeHidden) { hd.kinoshka.app.ui.components.FeedChromeState.hidden = chromeHidden }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { hd.kinoshka.app.ui.components.FeedChromeState.hidden = false }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var lifecycleResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> lifecycleResumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> lifecycleResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Автокарусель кадров; после ручного листания пауза 12 секунд.
    LaunchedEffect(stills.size, isActive) {
        while (stills.size > 1 && isActive) {
            awaitFrames(4_000L)
            if (System.currentTimeMillis() >= holdAutoUntil) {
                stillIndex = (stillIndex + 1) % stills.size
            }
        }
    }

    fun stepStill(delta: Int) {
        if (stills.isEmpty()) return
        manualStill = true
        holdAutoUntil = System.currentTimeMillis() + 12_000
        stillIndex = (stillIndex + delta + stills.size) % stills.size
    }

    val rutubeReady = clipState is FeedClipState.RutubeReady
    val youtubeKey = (clipState as? FeedClipState.YouTubeReady)?.videoKey
    val inlineActive = isActive && lifecycleResumed && inlineStream != null
    // Видео скрывается, когда пользователь листает кадры вручную.
    val showRutube = isActive && lifecycleResumed && rutubeReady && !manualStill && inlineStream == null
    val showYouTube = isActive && lifecycleResumed && youtubeKey != null && !manualStill && inlineStream == null
    val showStills = stills.isNotEmpty() && !showRutube && !showYouTube && inlineStream == null
    val hasInline = inlineStream != null
    val backgroundPoster = extras?.fullPosterUrl ?: item.posterUrl
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.dp
    val screenHeightDp = LocalConfiguration.current.screenHeightDp.dp
    val compactWidth = screenWidthDp * 0.70f
    val mediaWidth by animateDpAsState(
        targetValue = if (showStills || hasInline) screenWidthDp else compactWidth,
        animationSpec = tween(320),
        label = "feed_media_width"
    )
    val mediaHeight by animateDpAsState(
        targetValue = when {
            showStills -> screenHeightDp
            hasInline -> screenWidthDp * 9f / 16f
            else -> compactWidth * 1.5f
        },
        animationSpec = tween(320),
        label = "feed_media_height"
    )
    val mediaTop by animateDpAsState(
        targetValue = when {
            showStills -> 0.dp
            hasInline -> (-64).dp
            else -> 80.dp
        },
        animationSpec = tween(320),
        label = "feed_media_top"
    )
    val mediaCorner by animateDpAsState(
        targetValue = if (showStills) 0.dp else 24.dp,
        animationSpec = tween(320),
        label = "feed_media_corner"
    )
    val mediaAlignment = if (hasInline) Alignment.Center else Alignment.TopCenter

    var inlinePlayer by remember(inlineStream?.url) { mutableStateOf<ExoPlayer?>(null) }
    var inlinePosition by remember(inlineStream?.url) { mutableLongStateOf(0L) }
    var inlineDuration by remember(inlineStream?.url) { mutableLongStateOf(0L) }
    var inlineIsPlaying by remember(inlineStream?.url) { mutableStateOf(false) }
    var inlineLongPressActive by remember(inlineStream?.url) { mutableStateOf(false) }
    var inlineSeekHint by remember(inlineStream?.url) { mutableStateOf<String?>(null) }
    var inlineDragging by remember(inlineStream?.url) { mutableStateOf(false) }
    var inlineDragPositionMs by remember(inlineStream?.url) { mutableLongStateOf(0L) }
    val inlineSeekbarStyle by koinInject<AppearancePreferences>().seekbarStyle.collectAsState()
    // Состояние «играло/пауза» переживает release при уходе в фон: возвращаемся
    // к тому же месту и тому же режиму, а не начинаем ролик заново.
    var inlineWasPlaying by remember(inlineStream?.url) { mutableStateOf(true) }
    LaunchedEffect(inlinePlayer, isActive) {
        while (isActive && inlinePlayer != null) {
            awaitFrames(500L)
            inlinePlayer?.let { player ->
                inlinePosition = player.currentPosition.coerceAtLeast(0L)
                inlineDuration = player.duration.coerceAtLeast(0L)
                inlineIsPlaying = player.isPlaying
                inlineWasPlaying = player.playWhenReady
            }
        }
    }
    LaunchedEffect(inlineSeekHint) {
        if (inlineSeekHint != null) {
            delay(900L)
            inlineSeekHint = null
        }
    }
    LaunchedEffect(inlinePlayer, isActive) {
        if (!isActive) {
            inlinePlayer?.setPlaybackSpeed(1f)
            inlineLongPressActive = false
        }
    }

    fun toggleInlinePlayback() {
        val player = inlinePlayer ?: return
        if (player.isPlaying) {
            player.pause()
            inlineIsPlaying = false
        } else {
            player.play()
            inlineIsPlaying = true
        }
        inlineWasPlaying = player.playWhenReady
    }

    fun seekInlineBy(deltaMs: Long) {
        val player = inlinePlayer ?: return
        val duration = player.duration.coerceAtLeast(0L)
        val target = (player.currentPosition + deltaMs).coerceAtLeast(0L)
            .let { if (duration > 0L) it.coerceAtMost(duration) else it }
        player.seekTo(target)
        inlinePosition = target
    }

    // clipToBounds: Ken Burns-зум и блюр кадра рисуются за края страницы —
    // без клипа соседние тайтлы в пейджере налазят друг на друга.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .background(Color.Black)
    ) {
        // Обложка плавно увеличивается до полноэкранного кадра; обратно — так же.
        Box(
            modifier = Modifier
                .width(mediaWidth)
                .height(mediaHeight)
                .align(mediaAlignment)
                .offset(y = mediaTop)
                .clip(RoundedCornerShape(mediaCorner))
                .graphicsLayer {
                    scaleX = displayZoom * chromeScale
                    scaleY = displayZoom * chromeScale
                }
                .background(Color.Black)
        ) {
            // Слой 0: постер с медленным зумом. В режиме «Смотреть в ленте»
            // фон строго чёрный — обложка не должна просвечивать за видео.
            if (inlineStream == null) {
                KenBurnsPoster(posterUrl = sizedModel(backgroundPoster))
            }

            // TikTok-режим: сам тайтл с начала, а не трейлер.
            if (inlineStream != null) {
                key(inlineStream.url) {
                    RutubeHlsPlayer(
                        url = inlineStream.url,
                        headers = inlineStream.headers,
                        soundOn = soundOn,
                        active = inlineActive,
                        startPositionMs = inlinePosition,
                        autoPlay = inlineWasPlaying,
                        onPlayerChanged = { inlinePlayer = it }
                    )
                    // Тап — пауза/воспроизведение, двойной — ±10 с, удержание — 2x.
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(inlineStream.url) {
                                detectFeedTapGestures(
                                    onTap = { toggleInlinePlayback() },
                                    onDoubleTap = { offset ->
                                        val seek = hd.kinoshka.app.ui.player.PlayerGestureRules
                                            .doubleTapSeekMs(size.width.toFloat(), offset.x)
                                        if (seek != null) {
                                            seekInlineBy(seek)
                                            inlineSeekHint = if (seek < 0L) "−10 с" else "+10 с"
                                        } else {
                                            toggleInlinePlayback()
                                        }
                                    },
                                    onLongPress = {
                                        inlineLongPressActive = true
                                        inlinePlayer?.setPlaybackSpeed(2f)
                                    },
                                    onRelease = {
                                        if (inlineLongPressActive) {
                                            inlineLongPressActive = false
                                            inlinePlayer?.setPlaybackSpeed(1f)
                                        }
                                    }
                                )
                            }
                            .pointerInput(item.kinopoiskId) {
                                detectFeedPinch { zoom ->
                                    zoomScale = (zoomScale * zoom).coerceIn(0.8f, 3f)
                                    hd.kinoshka.app.ui.player.PlayerGestureRules
                                        .chromeHiddenAfterZoom(zoomScale)
                                        ?.let { chromeHidden = it }
                                }
                            }
                    )
                    if (inlineLongPressActive) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 10.dp),
                            shape = RoundedCornerShape(50),
                            color = Color.Black.copy(alpha = 0.60f)
                        ) {
                            Text(
                                "2x",
                                color = Color.White,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                            )
                        }
                    }
                    inlineSeekHint?.let { hint ->
                        Surface(
                            modifier = Modifier.align(Alignment.Center),
                            shape = RoundedCornerShape(50),
                            color = Color.Black.copy(alpha = 0.62f)
                        ) {
                            Text(
                                hint,
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
            }



        // Слой 2: карусель кадров — кадр целиком (Fit) поверх размытого дубля той же картинки.
        if (showStills) {
            val currentStill = stills.getOrNull(stillIndex.coerceIn(0, stills.lastIndex)) ?: stills.first()
            var stillsReady by remember(item.kinopoiskId) { mutableStateOf(false) }
            Box(modifier = Modifier.fillMaxSize().background(if (stillsReady) Color.Black else Color.Transparent)) {
                // Размытый фон из того же кадра; до его загрузки просвечивает постер.
                KinoshkaAsyncImage(
                    model = sizedModel(currentStill),
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .blur(24.dp),
                    contentScale = ContentScale.Crop,
                    onSuccess = { _, _ -> stillsReady = true }
                )
                if (stillsReady) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.30f)))
                    // Сам кадр: без обрезки по краям.
                    Crossfade(
                        targetState = currentStill,
                        animationSpec = tween(400),
                        label = "still_crossfade"
                    ) { still ->
                        KinoshkaAsyncImage(
                            model = sizedModel(still),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    }
                }
                if (stills.size > 1 && stillsReady) {
                    StillDots(
                        count = stills.size,
                        current = stillIndex % stills.size,
                        // Без align ребёнок BoxScope прилипает к верху — точки уезжали на потолок.
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
            }

            // Стрелки листания: обе у самых краёв, симметрично.
            StillNavArrow(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 10.dp),
                icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = "Предыдущий кадр",
                onClick = { stepStill(-1) }
            )
            StillNavArrow(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 10.dp),
                icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "Следующий кадр",
                onClick = { stepStill(+1) }
            )

            // Видео найдено, но пользователь ушёл в кадры — вернуть одним тапом.
            if ((rutubeReady || youtubeKey != null)) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 16.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable { manualStill = false },
                    color = Color.Black.copy(alpha = 0.65f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("К видео", color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        // Слой 3a: Rutube HLS нативно.
        if (showRutube) {
            key(clipState.hlsUrl) {
                RutubeHlsPlayer(
                    url = clipState.hlsUrl,
                    soundOn = soundOn,
                    active = isActive
                )
            }
        }
        // Слой 3b: YouTube-трейлер.
        if (showYouTube) {
            key(youtubeKey) {
                YouTubeTrailerLayer(videoKey = youtubeKey)
            }
        }

        // Спиннер поиска клипа.
        if (isActive && (clipState is FeedClipState.Loading || inlineLoading)) {
            CircularProgressIndicator(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(bottom = 16.dp, end = 16.dp)
                    .size(20.dp),
                strokeWidth = 2.dp,
                color = Color.White.copy(alpha = 0.8f)
            )
        }
        }

        if (hasInline && !chromeHidden) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = mediaHeight / 2f + 12.dp - 64.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Видимая кнопка паузы/воспроизведения: тап по видео тоже работает,
                        // но у него нет ни цели 48dp, ни озвученного состояния для TalkBack.
                        IconButton(
                            onClick = { toggleInlinePlayback() },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                if (inlineIsPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (inlineIsPlaying) "Пауза" else "Воспроизвести",
                                tint = Color.White
                            )
                        }
                    }
                    if (inlineDuration > 0L) {
                        val shownInlinePosition =
                            if (inlineDragging) inlineDragPositionMs else inlinePosition
                        SeekbarWithTimers(
                            position = shownInlinePosition / 1000f,
                            duration = inlineDuration / 1000f,
                            onValueChange = { seconds ->
                                inlineDragging = true
                                inlineDragPositionMs = (seconds * 1000f).toLong()
                            },
                            onValueChangeFinished = {
                                inlinePlayer?.seekTo(inlineDragPositionMs)
                                inlinePosition = inlineDragPositionMs
                                inlineDragging = false
                            },
                            timersInverted = false to false,
                            positionTimerOnClick = {},
                            durationTimerOnCLick = {},
                            chapters = persistentListOf<Segment>(),
                            paused = !inlineIsPlaying,
                            seekbarStyle = inlineSeekbarStyle,
                            timerWidth = 44.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "Перемотка видео" }
                        )
                    }
                }
            }
        }

        // Скримы нужны только для постеров/кадров. В inline-режиме видео
        // остаётся чистым, а фон под ним — чёрным.
        if (!hasInline) {
            // Градиентные скримы для читаемости.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.4f),
                            0.22f to Color.Transparent,
                            0.55f to Color.Transparent,
                            1f to Color.Black.copy(alpha = 0.85f)
                        )
                    )
            )

            // Мягкие края: радиальное затемнение растворяет границы картинки в фоне.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            colors = listOf(Color.Transparent, Color.Transparent, Color.Black.copy(alpha = 0.5f)),
                            radius = 1400f
                        )
                    )
            )
        }

        // Тап-зоны поверх медиа-слоёв, но под кнопками. В inline-режиме
        // они отключены: иначе перехватывают паузу, удержание и слайдер.
        if (!hasInline) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(item.kinopoiskId) {
                        detectFeedTapGestures(
                            onTap = { offset ->
                                val fraction = offset.x / size.width.toFloat()
                                when {
                                    fraction < 0.33f -> stepStill(-1)
                                    fraction > 0.66f -> stepStill(+1)
                                    else -> onToggleExpanded()
                                }
                            }
                        )
                    }
                    .pointerInput(item.kinopoiskId) {
                        detectFeedPinch { zoom ->
                            zoomScale = (zoomScale * zoom).coerceIn(0.8f, 3f)
                            hd.kinoshka.app.ui.player.PlayerGestureRules
                                .chromeHiddenAfterZoom(zoomScale)
                                ?.let { chromeHidden = it }
                        }
                    }
            )
        }

        // Pinch-to-zoom hides the TikTok chrome but keeps it hidden after release;
        // pinching back out restores it. The video itself snaps to 1x on release.
        if (!chromeHidden) {
        // Правая панель реакций — крупные кнопки 52dp, как основные действия приложения.
        // Карточка не удаляется по голосу: можно вернуться и переголосовать.
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 12.dp, bottom = 150.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            FeedActionButton(
                icon = { tint ->
                    Icon(
                        Icons.Filled.ThumbUp, "Нравится",
                        tint = if (reaction == true) LikeGreen else tint,
                        modifier = Modifier.size(26.dp)
                    )
                },
                onClick = { onReact(true) },
                selected = reaction == true,
                stateDescription = if (reaction == true) "Выбрано" else "Не выбрано"
            )
            FeedActionButton(
                icon = { tint ->
                    Icon(
                        Icons.Filled.ThumbDown, "Не нравится",
                        tint = if (reaction == false) DislikeRed else tint,
                        modifier = Modifier.size(26.dp)
                    )
                },
                onClick = { onReact(false) },
                selected = reaction == false,
                stateDescription = if (reaction == false) "Выбрано" else "Не выбрано"
            )
            // «В планах» под голосами: тумблер, активная — залита акцентом.
            FeedActionButton(
                icon = { tint ->
                    Icon(
                        if (planned) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                        "В планы",
                        tint = if (planned) MaterialTheme.colorScheme.primary else tint,
                        modifier = Modifier.size(26.dp)
                    )
                },
                onClick = onPlan,
                selected = planned,
                stateDescription = if (planned) "Добавлено в планы" else "Не в планах"
            )
            if (rutubeReady) {
                FeedActionButton(icon = { tint ->
                    Icon(
                        if (soundOn) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                        "Звук",
                        tint = tint,
                        modifier = Modifier.size(26.dp)
                    )
                }, onClick = onToggleSound)
            }
            // Ротация вместо прежней текстовой кнопки «Плеер»: открывает видео
            // сразу в landscape, свайп вверх листает следующие ролики.
            if (inlineStream != null) {
                FeedActionButton(icon = { tint ->
                    Icon(
                        Icons.Filled.ScreenRotation,
                        "Повернуть и смотреть",
                        tint = tint,
                        modifier = Modifier.size(26.dp)
                    )
                }, onClick = onOpenPlayer)
            }
            Box {
                FeedActionButton(icon = { tint ->
                    Icon(
                        Icons.Filled.MoreVert,
                        "Ещё",
                        tint = tint,
                        modifier = Modifier.size(26.dp)
                    )
                }, onClick = { showCardMenu = true })
                DropdownMenu(
                    expanded = showCardMenu,
                    onDismissRequest = { showCardMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("Скрыть из ленты") },
                        leadingIcon = { Icon(Icons.Filled.VisibilityOff, contentDescription = null) },
                        onClick = {
                            showCardMenu = false
                            onHide("не интересно")
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Уже смотрел") },
                        leadingIcon = { Icon(Icons.Filled.CheckCircle, contentDescription = null) },
                        onClick = {
                            showCardMenu = false
                            onHide("уже смотрел")
                        }
                    )
                }
            }
        }

        // Нижний блок: свёрнутая информация + «Смотреть» (всегда страница тайтла).
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 14.dp, end = 76.dp, bottom = 118.dp)
        ) {
            // Инфо-блок НАД кнопкой: при раскрытии описания растёт вверх,
            // кнопка «Смотреть» стоит на месте.
            FeedInfoBlock(
                item = item,
                extras = extras,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onOpenDetails,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(6.dp))
                Text("Смотреть", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            }
        }
        }
    }
}

// ============================ слои фона ============================

@Composable
private fun KenBurnsPoster(posterUrl: Any?) {
    val transition = rememberInfiniteTransition(label = "ken_burns")
    val scale by transition.animateFloat(
        initialValue = 1f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(tween(9000), RepeatMode.Reverse),
        label = "poster_scale"
    )
    KinoshkaAsyncImage(
        model = posterUrl,
        contentDescription = null,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        contentScale = ContentScale.Crop
    )
}

@Composable
private fun StillDots(count: Int, current: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 168.dp),
        horizontalArrangement = Arrangement.Center
    ) {
        repeat(count.coerceAtMost(6)) { dot ->
            val isCurrent = dot == current % count.coerceAtMost(6)
            Box(
                modifier = Modifier
                    .padding(horizontal = 3.dp)
                    .size(if (isCurrent) 7.dp else 5.dp)
                    .clip(CircleShape)
                    .background(if (isCurrent) Color.White else Color.White.copy(alpha = 0.4f))
            )
        }
    }
}

/** Нативный плеер Rutube HLS: зациклен, звук управляется кнопкой панели. */
@Composable
private fun RutubeHlsPlayer(
    url: String,
    headers: Map<String, String> = emptyMap(),
    soundOn: Boolean,
    active: Boolean,
    startPositionMs: Long = 0L,
    autoPlay: Boolean = true,
    onPlayerChanged: (ExoPlayer?) -> Unit = {}
) {
    FeedVideoSurface(
        url = url,
        headers = headers,
        active = active,
        soundOn = soundOn,
        startPositionMs = startPositionMs,
        autoPlay = autoPlay,
        loop = true,
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        onPlayerChanged = onPlayerChanged,
        modifier = Modifier.fillMaxSize()
    )
}

/** Официальный трейлер через YouTube iframe: HTML грузится один раз в factory. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun YouTubeTrailerLayer(videoKey: String) {
    // Без destroy() каждый свайп/уход с ленты оставлял живой WebView с iframe-автоплеем:
    // они держат Activity-контекст и GPU-сурфейсы — чёрный экран и фризы при спаме навигацией.
    var webView by remember(videoKey) { mutableStateOf<WebView?>(null) }
    DisposableEffect(videoKey) {
        onDispose {
            webView?.apply {
                loadUrl("about:blank")
                removeAllViews()
                destroy()
            }
            webView = null
        }
    }
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                webView = this
                settings.javaScriptEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                setBackgroundColor(android.graphics.Color.BLACK)
                loadDataWithBaseURL(
                    "https://www.youtube.com",
                    buildYouTubeEmbedHtml(videoKey),
                    "text/html",
                    "utf-8",
                    null
                )
            }
        },
        update = { /* пусто: перезагрузка только через пересоздание по key(videoKey) */ },
        modifier = Modifier.fillMaxSize()
    )
}

private fun buildYouTubeEmbedHtml(videoKey: String): String =
    """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
       <style>html,body{margin:0;padding:0;background:#000;height:100%;overflow:hidden}
       iframe{position:absolute;top:50%;left:50%;width:100vw;height:56.25vw;min-height:100vh;
       min-width:177.78vh;transform:translate(-50%,-50%);border:0}</style></head>
       <body><iframe src="https://www.youtube.com/embed/$videoKey?autoplay=1&mute=1&controls=0&loop=1&playlist=$videoKey&playsinline=1&modestbranding=1&rel=0&iv_load_policy=3"
       allow="autoplay; encrypted-media; playsinline" allowfullscreen></iframe></body></html>"""

/**
 * Tap / double-tap / long-press без потребления одиночного указателя.
 *
 * Вертикальный Pager ленты должен получать свайп, начатый поверх видео. Обычный
 * `detectTapGestures` потребляет down и в этой связке оставляет pager без жеста;
 * здесь мы только наблюдаем, а жест отдаём родителю, если он начал drag.
 *
 * Одиночный tap откладывается на double-tap timeout: иначе двойной tap успевал
 * сработать как пауза + перемотка.
 */
private data class FeedTapResult(
    val position: Offset,
    val upTimeMillis: Long,
    val longPressFired: Boolean
)

private suspend fun AwaitPointerEventScope.awaitFeedTap(
    down: PointerInputChange? = null,
    onLongPress: (() -> Unit)? = null
): FeedTapResult? {
    val firstDown = down ?: awaitFirstDown(requireUnconsumed = false)
    val slop = viewConfiguration.touchSlop
    val longPressTimeout = viewConfiguration.longPressTimeoutMillis
    var longPressFired = false
    var lastUptime = firstDown.uptimeMillis

    while (true) {
        val waitMs = if (!longPressFired && onLongPress != null) {
            (longPressTimeout - (lastUptime - firstDown.uptimeMillis)).coerceAtLeast(1L)
        } else {
            Long.MAX_VALUE
        }
        val event = if (waitMs == Long.MAX_VALUE) {
            awaitPointerEvent()
        } else {
            withTimeoutOrNull(waitMs) { awaitPointerEvent() }
        }
        if (event == null) {
            // Палец стоит на месте: сработал long-press, дальше ждём отпускание.
            longPressFired = true
            onLongPress?.invoke()
            continue
        }

        val change = event.changes.firstOrNull { it.id == firstDown.id } ?: return null
        lastUptime = change.uptimeMillis
        if (change.changedToUpIgnoreConsumed()) {
            return FeedTapResult(change.position, change.uptimeMillis, longPressFired)
        }
        // Родитель (Pager) забрал жест на свайп — тап не засчитываем.
        if (change.isConsumed) return null
        if ((change.position - firstDown.position).getDistance() > slop) return null
    }
}

internal suspend fun PointerInputScope.detectFeedTapGestures(
    onTap: (Offset) -> Unit,
    onDoubleTap: ((Offset) -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onRelease: (() -> Unit)? = null
) {
    awaitEachGesture {
        val first = awaitFeedTap(onLongPress = onLongPress)
        if (first == null) {
            onRelease?.invoke()
            return@awaitEachGesture
        }
        if (first.longPressFired) {
            onRelease?.invoke()
            return@awaitEachGesture
        }
        if (onDoubleTap == null) {
            onTap(first.position)
            onRelease?.invoke()
            return@awaitEachGesture
        }

        // Ждём второе касание. Если его нет — это обычный tap.
        val secondDown = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
            awaitFirstDown(requireUnconsumed = false)
        }
        if (secondDown == null) {
            onTap(first.position)
        } else {
            val second = awaitFeedTap(down = secondDown, onLongPress = null)
            if (second != null && !second.longPressFired) {
                onDoubleTap(second.position)
            } else {
                onTap(first.position)
            }
        }
        onRelease?.invoke()
    }
}

/**
 * Щипок без реакции на одиночный палец. Обычный `detectTransformGestures`
 * потребляет и вертикальный drag, из-за чего pager не листал поверх видео.
 */
internal suspend fun PointerInputScope.detectFeedPinch(onZoom: (Float) -> Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.count { it.pressed }
            if (pressed == 0) break
            if (pressed < 2) continue
            val zoom = event.calculateZoom()
            if (zoom != 1f) {
                event.changes.forEach { it.consume() }
                onZoom(zoom)
            }
        }
    }
}

// ============================ инфо-блок и панель ============================

@Composable
private fun FeedInfoBlock(
    item: FeedItem,
    extras: FeedItemExtras?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit
) {
    Row(verticalAlignment = Alignment.Bottom) {
        KinoshkaAsyncImage(
            model = sizedModel(extras?.fullPosterUrl ?: item.posterUrl),
            contentDescription = null,
            modifier = Modifier
                .width(80.dp)
                .height(118.dp)
                .clip(RoundedCornerShape(12.dp)),
            contentScale = ContentScale.Crop
        )
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.fillMaxWidth()) {
            // Заголовок крупный, как в коротких видео.
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
                maxLines = if (expanded) 3 else 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item.rating?.let { rating ->
                    Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFF5C518)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Star,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = String.format(java.util.Locale.US, "%.1f", rating),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color.Black
                            )
                        }
                    }
                }
                val typeLabel = when {
                    item.isAdultContent -> "18+"
                    item.isAnime -> "Аниме"
                    item.genres.any { it.contains("мульт", ignoreCase = true) } -> "Мультик"
                    item.isSeriesLike -> "Сериал"
                    item.contentType == "MOVIE" -> "Фильм"
                    else -> null
                }
                typeLabel?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White.copy(alpha = 0.8f)
                    )
                }
                item.year?.let {
                    Text(
                        text = "• $it",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.7f)
                    )
                }
            }
            val genresLine = (extras?.genres?.takeIf { it.isNotEmpty() } ?: item.genres)
                .take(if (expanded) 6 else 3).joinToString(" · ")
            if (!genresLine.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = genresLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.95f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // Теги хентая — отдельной строкой другим цветом, чтобы не путались с жанрами.
            val tagsLine = item.tags.ifEmpty { extras?.hentaiTags.orEmpty() }
                .take(if (expanded) 6 else 3).joinToString(" · ")
            if (item.isAdultContent && tagsLine.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = tagsLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.95f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val description = extras?.description ?: item.shortDescription
            if (!description.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.85f),
                    maxLines = if (expanded) 10 else 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (expanded) "Свернуть" else "Ещё",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White.copy(alpha = 0.72f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(
                            onClickLabel = if (expanded) "Свернуть описание" else "Развернуть описание"
                        ) { onToggleExpanded() }
                        .semantics {
                            stateDescription = if (expanded) "Описание развёрнуто" else "Описание свёрнуто"
                        }
                )
            }
        }
    }
}

@Composable
private fun StillNavArrow(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.35f)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription,
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

@Composable
private fun FeedActionButton(
    icon: @Composable (Color) -> Unit,
    onClick: () -> Unit,
    selected: Boolean? = null,
    stateDescription: String? = null
) {
    val selectedState = selected
    val stateText = stateDescription
    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.50f)) {
        androidx.compose.material3.IconButton(
            onClick = onClick,
            modifier = Modifier
                .size(52.dp)
                .semantics {
                    if (selectedState != null) this.selected = selectedState
                    if (stateText != null) this.stateDescription = stateText
                }
        ) {
            icon(Color.White)
        }
    }
}

/** Пауза в кадрах вместо delay: не поднимает DefaultExecutor и лишний поток. */
private suspend fun awaitFrames(millis: Long) {
    val start = withFrameNanos { it }
    var now = start
    val target = millis.coerceAtLeast(1L) * 1_000_000L
    while (now - start < target) {
        withFrameNanos { now = it }
    }
}
