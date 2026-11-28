package hd.kinoshka.app.ui.screens

import androidx.activity.compose.BackHandler
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.material.icons.filled.Casino
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.feed.FeedChip
import hd.kinoshka.app.data.feed.FeedClipState
import hd.kinoshka.app.data.feed.FeedInlineStream
import hd.kinoshka.app.data.feed.FeedItem
import hd.kinoshka.app.data.feed.GenreOption
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.ui.components.BottomNavPill
import hd.kinoshka.app.ui.components.FeedTheaterState
import hd.kinoshka.app.ui.components.ScrollIntensityEffect
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import hd.kinoshka.app.ui.components.NavPillItem

/**
 * Тестовый экран-фид рекомендаций в духе TikTok.
 *
 * Свайп вверх/вниз листает карточки; фон карточки — каскад (полный постер с Ken Burns →
 * кадры из KP поверх блюра → Rutube HLS / YouTube-трейлер). Тап по левой трети экрана
 * листает кадры назад, по правой — вперёд, по центру — разворачивает описание.
 * «Смотреть» открывает страницу тайтла. Показанное во фиде не повторяется.
 */
@Composable
fun RecommendationFeedScreen(
    state: FeedUiState,
    onOpened: () -> Unit,
    onChipSelected: (FeedChip) -> Unit,
    onLoadMore: () -> Unit,
    onToggleExpanded: (Int) -> Unit,
    onReact: (FeedItem, Boolean) -> Unit,
    onItemShown: (List<FeedItem>, Int) -> Unit,
    onOpenDetails: (Int) -> Unit,
    onPreparePlayback: (FeedItem) -> Unit = {},
    onPlan: (FeedItem) -> Unit,
    onToggleSound: () -> Unit,
    onSelectHomeSection: (HomeTab) -> Unit,
    onAdultGateConfirm: () -> Unit,
    onAdultGateDismiss: () -> Unit,
    onSaveTastes: (FeedChip, List<String>) -> Unit,
    onSkipTastes: (FeedChip) -> Unit,
    onResetSeen: () -> Unit,
    onShareDiagnostics: () -> Unit,
    onLoadTastes: () -> List<Pair<String, Double>>,
    onLoadLiked: () -> List<hd.kinoshka.app.data.feed.LikedTitle>,
    onRemoveLiked: (hd.kinoshka.app.data.feed.LikedTitle) -> Unit,
    onSelectGenre: (String?) -> Unit,
    onSurprise: () -> Unit,
    onRetry: () -> Unit = onLoadMore,
    onHide: (FeedItem, String) -> Unit = { _, _ -> },
    onRefreshLibrary: () -> Unit = {},
    onToggleInlineMode: () -> Unit = {},
    onRefreshNoticeConsumed: () -> Unit = {},
    // Секция внутри HomeScreen: общая пилюля уже есть выше — свою не рисуем,
    // интенсивность скролла отдаём ей наружу для физики.
    showNavPill: Boolean = true,
    onScrollIntensity: (Float) -> Unit = {}
) {
    // Первый показ за сессию: обогащение интересов + визард вкусов.
    LaunchedEffect(Unit) { onOpened() }
    // Возврат из карточки/плеера: ON_RESUME пересобирает исключения и реакции,
    // даже если HomeScreen остался в композиции под details-маршрутом.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) onOpened()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var showTastes by remember { mutableStateOf(false) }
    var showLiked by remember { mutableStateOf(false) }
    var showGenres by remember { mutableStateOf(false) }
    var pendingTheaterItemId by remember { mutableStateOf<Int?>(null) }
    val context = LocalContext.current
    // Горизонтальный режим поверх ленты: только карточки, у которых уже есть поток.
    // Состояние живёт вне композиции: смена requestedOrientation может пересоздать
    // окно, и открытый плеер обязан это пережить.
    val theaterOpen = FeedTheaterState.open
    BackHandler(enabled = theaterOpen) { FeedTheaterState.open = false }
    val openTheater: () -> Unit = {
        val item = state.items.getOrNull(state.currentPageIndex)
        val stream = item?.let { state.inlineStreams[it.kinopoiskId] }
        if (item != null && stream != null) {
            pendingTheaterItemId = null
            onPreparePlayback(item)
            FeedTheaterState.startId = item.kinopoiskId
            FeedTheaterState.landscape = true
            FeedTheaterState.returnToFeed = true
            FeedTheaterState.open = true
        } else if (item != null && item.kinopoiskId in state.inlineLoading) {
            // The tap landed while the source is still resolving. Remember the
            // title and open the theater as soon as the stream appears.
            pendingTheaterItemId = item.kinopoiskId
            Toast.makeText(
                context,
                "Источник ещё ищется — откроем, как только найдём",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(
                context,
                "Для этого тайтла источник не найден",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    LaunchedEffect(pendingTheaterItemId, state.inlineStreams, state.inlineLoading) {
        val id = pendingTheaterItemId ?: return@LaunchedEffect
        val item = state.items.firstOrNull { it.kinopoiskId == id } ?: return@LaunchedEffect
        val stream = state.inlineStreams[id]
        if (stream != null) {
            pendingTheaterItemId = null
            onPreparePlayback(item)
            FeedTheaterState.startId = item.kinopoiskId
            FeedTheaterState.landscape = true
            FeedTheaterState.returnToFeed = true
            FeedTheaterState.open = true
        } else if (id !in state.inlineLoading) {
            pendingTheaterItemId = null
            Toast.makeText(context, "Для этого тайтла источник не найден", Toast.LENGTH_SHORT).show()
        }
    }
    // Свайп карточек оживляет нижнюю пилюлю силой пролистывания.
    var feedScrollIntensity by remember { mutableStateOf(0f) }
    // Отдельный маршрут со своей пилюлей, но выбор — глобальный: на этом экране
    // активна «Лента» с первого кадра. Раньше стартовали с невыбранной и поднимали
    // флаг первым кадром — круг выделения при КАЖДОМ входе видимо переезжал
    // с «Библиотеки» (indexOfFirst{selected} пуст → coerceAtLeast(0)), с какой бы
    // вкладки ни пришли. Такого переезда быть не должно: маршрут уже сменился.

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        when {
            state.errorMessage != null && state.items.isEmpty() -> FeedErrorState(
                message = state.errorMessage,
                onRetry = onRetry,
                onShareDiagnostics = onShareDiagnostics
            )
            state.loading && state.items.isEmpty() -> FeedSkeletonLoader(state.libraryStudy)
            state.items.isEmpty() -> FeedEmptyHint(onRetry = onRetry)
            else -> FeedPagerContent(
                state = state,
                onLoadMore = onLoadMore,
                onToggleExpanded = onToggleExpanded,
                onReact = onReact,
                onItemShown = onItemShown,
                onOpenDetails = onOpenDetails,
                onPlan = onPlan,
                onToggleSound = onToggleSound,
                onResetSeen = onResetSeen,
                onShareDiagnostics = onShareDiagnostics,
                onHide = onHide,
                onRefreshNoticeConsumed = onRefreshNoticeConsumed,
                theaterOpen = theaterOpen,
                onOpenTheater = { item, stream ->
                    onPreparePlayback(item)
                    FeedTheaterState.startId = item.kinopoiskId
                    FeedTheaterState.landscape = true
                    FeedTheaterState.returnToFeed = true
                    FeedTheaterState.open = true
                },
                onPagerScrolling = {
                    feedScrollIntensity = it
                    onScrollIntensity(it)
                }
            )
        }

        // Библиотека изучается фоном: отдельный ненавязчивый индикатор,
        // который не блокирует карточки и не путается с загрузкой ленты.
        if (state.libraryStudy.running && state.items.isNotEmpty()) {
            LibraryStudyBanner(
                study = state.libraryStudy,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 64.dp)
            )
        }

        FeedSectionDropdown(
            state = state,
            onChipSelected = onChipSelected,
            onShowTastes = { showTastes = true },
            onShowLiked = { showLiked = true },
            onShowGenres = { showGenres = true },
            onSurprise = onSurprise,
            onRefreshLibrary = onRefreshLibrary,
            onToggleInlineMode = onToggleInlineMode,
            onOpenPlayer = openTheater,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 6.dp)
        )

        if (showTastes) {
            val tastes = remember(state.libraryStudy.lastFinishedAt) { onLoadTastes() }
            TasteInsightsDialog(
                tastes = tastes,
                study = state.libraryStudy,
                onRefresh = onRefreshLibrary,
                onDismiss = { showTastes = false }
            )
        }

        // Sheet жанров раздела (справочник его источника) — срез ленты по жанру.
        if (showGenres) {
            FeedGenreSheet(
                title = "Жанры · ${state.selectedChip.title}",
                items = state.genreOptions,
                selectedKey = state.genreKey,
                onSelect = { key ->
                    showGenres = false
                    onSelectGenre(key)
                },
                onDismiss = { showGenres = false }
            )
        }

        // Плавающая навигация — только отдельным маршрутом (TV). Секция внутри
        // HomeScreen пользуется его общей пилюлей, своя поверх не нужна.
        if (showNavPill && !theaterOpen && !hd.kinoshka.app.ui.components.FeedChromeState.hidden) {
        BottomNavPill(
            items = listOf(
                NavPillItem(
                    contentDescription = "Библиотека",
                    selected = false,
                    onClick = { onSelectHomeSection(HomeTab.HISTORY) },
                    glyph = { sel ->
                        Icon(
                            painter = painterResource(
                                if (sel) hd.kinoshka.app.R.drawable.ic_nav_library_filled
                                else hd.kinoshka.app.R.drawable.ic_nav_library_outlined
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                ),
                NavPillItem(
                    contentDescription = "Обзор",
                    selected = false,
                    onClick = { onSelectHomeSection(HomeTab.CATALOG) },
                    glyph = { sel ->
                        Icon(
                            painter = painterResource(
                                if (sel) hd.kinoshka.app.R.drawable.ic_nav_discover_filled
                                else hd.kinoshka.app.R.drawable.ic_nav_discover_outlined
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                ),
                NavPillItem(
                    contentDescription = "Лента",
                    selected = true,
                    onClick = { },
                    glyph = { sel ->
                        Icon(
                            painter = painterResource(
                                if (sel) hd.kinoshka.app.R.drawable.ic_nav_feed_filled
                                else hd.kinoshka.app.R.drawable.ic_nav_feed_outlined
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                ),
                NavPillItem(
                    contentDescription = "Ещё",
                    selected = false,
                    onClick = { onSelectHomeSection(HomeTab.MORE) },
                    glyph = { sel ->
                        Icon(
                            painter = painterResource(
                                if (sel) hd.kinoshka.app.R.drawable.ic_nav_more_filled
                                else hd.kinoshka.app.R.drawable.ic_nav_more_outlined
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                )
            ),
            isAmoled = false,
            scrollIntensity = feedScrollIntensity,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
        }

        // Полноценная страница «Мои лайки»: разделы как в рекомендациях, сетка постеров.
        if (showLiked) {
            val entries = remember { onLoadLiked() }
            LikedFeedPage(
                entries = entries,
                adultUnlocked = state.adultUnlocked,
                onClose = { showLiked = false },
                onOpen = onOpenDetails,
                onRemove = onRemoveLiked
            )
        }

        if (state.showAdultGate) {
            AdultGateDialog(onConfirm = onAdultGateConfirm, onDismiss = onAdultGateDismiss)
        }

        // Первичный опрос вкусов — по одному разделу за шаг.
        state.onboardingChip?.let { chip ->
            TastesOnboardingDialog(
                chip = chip,
                onSave = { liked -> onSaveTastes(chip, liked) },
                onSkip = { onSkipTastes(chip) }
            )
        }

    }
}

/** Сколько карточек назад разрешено вернуться, не открывая всю историю заново. */
private const val BACK_SCROLL_LIMIT = 2

@Composable
private fun FeedPagerContent(
    state: FeedUiState,
    onLoadMore: () -> Unit,
    onToggleExpanded: (Int) -> Unit,
    onReact: (FeedItem, Boolean) -> Unit,
    onItemShown: (List<FeedItem>, Int) -> Unit,
    onOpenDetails: (Int) -> Unit,
    onPlan: (FeedItem) -> Unit,
    onToggleSound: () -> Unit,
    onResetSeen: () -> Unit,
    onShareDiagnostics: () -> Unit,
    onHide: (FeedItem, String) -> Unit,
    onRefreshNoticeConsumed: () -> Unit,
    theaterOpen: Boolean = false,
    onOpenTheater: (FeedItem, hd.kinoshka.app.data.feed.FeedInlineStream) -> Unit = { _, _ -> },
    onPagerScrolling: (Float) -> Unit = {}
) {
    val items = state.items
    val pagerState = rememberPagerState(pageCount = { items.size })
    var pagerReady by remember { mutableStateOf(false) }
    var refreshedVisible by remember { mutableStateOf(false) }
    LaunchedEffect(state.refreshNonce) {
        if (state.refreshNonce > 0) {
            refreshedVisible = true
            awaitFrames(2_600L)
            refreshedVisible = false
            onRefreshNoticeConsumed()
        }
    }
    // Лента только вперёд: уже просмотренные карточки сверху не листаем.
    // maxVisitedPage защищает от возврата на предыдущий экран; восстановленная
    // позиция сразу считается достигнутой.
    var maxVisitedPage by remember {
        mutableIntStateOf(state.currentPageIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)))
    }
    LaunchedEffect(
        pagerState.currentPage,
        pagerState.isScrollInProgress,
        items.size,
        pagerReady,
        theaterOpen
    ) {
        if (theaterOpen) return@LaunchedEffect
        if (!pagerReady || pagerState.isScrollInProgress || items.isEmpty()) return@LaunchedEffect
        val current = pagerState.currentPage.coerceIn(0, items.lastIndex)
        if (current > maxVisitedPage) {
            maxVisitedPage = current
        } else {
            // Немного назад — можно (2 карточки), всю историю — нельзя.
            val minAllowed = (maxVisitedPage - BACK_SCROLL_LIMIT).coerceAtLeast(0)
            if (current < minAllowed) {
                runCatching { pagerState.scrollToPage(minAllowed.coerceAtMost(items.lastIndex)) }
            }
        }
    }
    LaunchedEffect(state.currentPageIndex, items.size) {
        if (state.currentPageIndex > maxVisitedPage) maxVisitedPage = state.currentPageIndex
        maxVisitedPage = maxVisitedPage.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    }
    // Интенсивность свайпа по реальному смещению карточки: жест без движения не в счёт.
    ScrollIntensityEffect(
        positionIndex = pagerState.currentPage,
        positionOffset = (pagerState.currentPageOffsetFraction * 10000).toInt(),
        fullStrengthPxPerSec = 30000f,
        onIntensity = onPagerScrolling
    )

    // Позиция восстанавливается ДО первого onItemShown — иначе показ нулевой карточки
    // затрёт сохранённый индекс. Возврат на экран продолжает с места остановки.
    LaunchedEffect(items.isNotEmpty()) {
        if (items.isNotEmpty()) {
            val target = state.currentPageIndex.coerceIn(0, items.lastIndex)
            if (target > 0) runCatching { pagerState.scrollToPage(target) }
            pagerReady = true
        }
    }

    // Возврат из горизонтального плеера: подводим ленту к последнему показанному
    // там тайтлу, чтобы закрытие плеера не откатывало на старую карточку.
    LaunchedEffect(theaterOpen, items.size) {
        if (!theaterOpen && pagerReady && items.isNotEmpty()) {
            val target = state.currentPageIndex.coerceIn(0, items.lastIndex)
            if (pagerState.currentPage != target) {
                maxVisitedPage = target
                runCatching { pagerState.scrollToPage(target) }
            }
        }
    }

    // Текущая карточка: обогащение, клип, отметка показанного, прогрев соседей; добор заранее.
    LaunchedEffect(pagerState.currentPage, items.size, pagerReady, theaterOpen) {
        if (theaterOpen) return@LaunchedEffect
        if (!pagerReady || items.isEmpty()) return@LaunchedEffect
        onItemShown(items, pagerState.currentPage)
        if (pagerState.currentPage >= items.size - 5) {
            onLoadMore()
        }
    }

    // Отложенные удаления позади текущей карточки: переставляем пейджер на скорректированный
    // индекс — список под пальцем не сдвигается, позиция остаётся на том же тайтле.
    LaunchedEffect(state.dropCommitToken) {
        if (state.dropCommitToken > 0 && items.isNotEmpty()) {
            val target = state.currentPageIndex.coerceIn(0, items.lastIndex)
            maxVisitedPage = target
            runCatching { pagerState.scrollToPage(target) }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (items.isEmpty()) {
            FeedEmptyHint(onRetry = onLoadMore)
        } else {
            VerticalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                // Соседнюю страницу держим только одну: каждая удержанная карточка —
                // полноэкранная картинка с блюром; удержание четырёх с каждой стороны
                // давило компоновку main-потока вплоть до ANR на старте ленты.
                beyondViewportPageCount = 1,
                key = { page -> items[page].kinopoiskId },
                // Мягкое доводение: tween вместо пружины — свайп не «втыкается».
                flingBehavior = PagerDefaults.flingBehavior(
                    state = pagerState,
                    snapAnimationSpec = tween(320, easing = FastOutSlowInEasing)
                )
            ) { page ->
                val item = items[page]
                val isCurrent = page == pagerState.currentPage
                FeedCard(
                    item = item,
                    extras = state.extras[item.kinopoiskId],
                    clipState = state.clipStates[item.kinopoiskId] ?: FeedClipState.Idle,
                    inlineStream = if (theaterOpen) null else state.inlineStreams[item.kinopoiskId],
                    inlineLoading = !theaterOpen && item.kinopoiskId in state.inlineLoading,
                    expanded = item.kinopoiskId in state.expandedIds,
                    reaction = state.reactions[item.kinopoiskId],
                    planned = item.kinopoiskId in state.plannedIds,
                    soundOn = state.soundOn,
                    isActive = isCurrent && !theaterOpen,
                    onToggleExpanded = { onToggleExpanded(item.kinopoiskId) },
                    onReact = { liked -> onReact(item, liked) },
                    onOpenDetails = { onOpenDetails(item.kinopoiskId) },
                    onPlan = { onPlan(item) },
                    onToggleSound = onToggleSound,
                    onHide = { reason -> onHide(item, reason) },
                    onOpenPlayer = {
                        state.inlineStreams[item.kinopoiskId]?.let { stream ->
                            onOpenTheater(item, stream)
                        }
                    }
                )
            }

            // Тихая подгрузка: тонкая полоска прогресса внизу над пилюлей.
            if (state.loadingMore) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 108.dp)
                        .fillMaxWidth(0.4f),
                    color = Color.White.copy(alpha = 0.6f),
                    trackColor = Color.White.copy(alpha = 0.12f)
                )
            }

            // Конец ленты: показанное не повторяем — только явный сброс.
            if (state.exhausted && !state.loadingMore) {
                FeedEndCard(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 116.dp),
                    onResetSeen = onResetSeen,
                    onShareDiagnostics = onShareDiagnostics
                )
            }

            AnimatedVisibility(
                visible = refreshedVisible,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 112.dp),
                enter = fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 2 },
                exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { it / 2 }
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.92f)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Лента обновлена — листайте дальше",
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedEndCard(
    modifier: Modifier = Modifier,
    onResetSeen: () -> Unit,
    onShareDiagnostics: () -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(0.88f),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 8.dp
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
            ) {
                Icon(
                    Icons.Filled.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(14.dp).size(28.dp)
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "Вы дошли до конца",
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Обновите ленту — появятся новые рекомендации.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onResetSeen,
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Обновить ленту", fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = onShareDiagnostics,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Поделиться диагностикой")
            }
        }
    }
}

// ============================ выбор раздела ============================

/** Разделы выпадающего списка ленты. «Всё» убрано — каждый раздел со своей выдачей. */
private val SECTION_CHIPS = FeedChip.entries.filter { it != FeedChip.ALL }

@Composable
private fun FeedSectionDropdown(
    state: FeedUiState,
    onChipSelected: (FeedChip) -> Unit,
    onShowTastes: () -> Unit,
    onShowLiked: () -> Unit,
    onShowGenres: () -> Unit,
    onSurprise: () -> Unit,
    onRefreshLibrary: () -> Unit,
    onToggleInlineMode: () -> Unit,
    onOpenPlayer: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    var actionsExpanded by remember { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp)
    ) {
        Box {
            // Крупная пилюля раздела: минимум 48dp — как основные контролы приложения.
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.55f),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .clickable { expanded = true }
                    .semantics {
                        contentDescription = "Раздел: ${state.selectedChip.title}"
                        stateDescription = "Текущий раздел"
                    }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 16.dp, end = 8.dp)
                ) {
                    Text(
                        state.selectedChip.title,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Icon(
                        Icons.Filled.ArrowDropDown,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.9f),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                shadowElevation = 8.dp
            ) {
                SECTION_CHIPS.forEach { chip ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (chip == FeedChip.HENTAI) "${chip.title} · 18+" else chip.title,
                                fontWeight = if (chip == state.selectedChip) FontWeight.Bold else FontWeight.Normal
                            )
                        },
                        trailingIcon = {
                            if (chip == state.selectedChip) {
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        },
                        onClick = {
                            expanded = false
                            onChipSelected(chip)
                        }
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        if (state.selectedChip != FeedChip.ALL) {
            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.55f),
                modifier = Modifier.size(48.dp).clip(CircleShape).clickable { onShowGenres() }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Filled.FilterList,
                        contentDescription = "Жанры: ${state.selectedChip.title}",
                        tint = if (state.genreKey != null) MaterialTheme.colorScheme.primary
                        else Color.White.copy(alpha = 0.95f),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
        }
        Box {
            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.55f),
                modifier = Modifier.size(48.dp).clip(CircleShape).clickable { actionsExpanded = true }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Filled.MoreVert,
                        contentDescription = "Ещё",
                        tint = Color.White.copy(alpha = 0.95f),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            DropdownMenu(
                expanded = actionsExpanded,
                onDismissRequest = { actionsExpanded = false },
                shadowElevation = 8.dp
            ) {
                DropdownMenuItem(
                    text = { Text(if (state.inlineMode) "Смотреть в ленте: вкл" else "Смотреть в ленте") },
                    leadingIcon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                    trailingIcon = {
                        if (state.inlineMode) {
                            Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        }
                    },
                    onClick = { actionsExpanded = false; onToggleInlineMode() }
                )
                if (state.inlineMode) {
                    val currentItem = state.items.getOrNull(state.currentPageIndex)
                    val currentStream = currentItem?.let { state.inlineStreams[it.kinopoiskId] }
                    val loadingStream = currentItem?.let { it.kinopoiskId in state.inlineLoading } == true
                    DropdownMenuItem(
                        text = {
                            Text(
                                when {
                                    currentStream != null -> "Открыть плеер"
                                    loadingStream -> "Видео ещё ищется…"
                                    else -> "Видео не найдено"
                                }
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Filled.OpenInFull, contentDescription = null)
                        },
                        enabled = currentStream != null,
                        onClick = { actionsExpanded = false; onOpenPlayer() }
                    )
                }
                DropdownMenuItem(
                    text = { Text("Мне повезёт") },
                    leadingIcon = { Icon(Icons.Filled.Casino, contentDescription = null) },
                    onClick = { actionsExpanded = false; onSurprise() }
                )
                DropdownMenuItem(
                    text = { Text("Мои вкусы") },
                    leadingIcon = { Icon(Icons.Filled.Insights, contentDescription = null) },
                    onClick = { actionsExpanded = false; onShowTastes() }
                )
                DropdownMenuItem(
                    text = { Text("Мои лайки") },
                    leadingIcon = {
                        Icon(Icons.Filled.Favorite, contentDescription = null, tint = Color(0xFFEF5350))
                    },
                    onClick = { actionsExpanded = false; onShowLiked() }
                )
                DropdownMenuItem(
                    text = { Text("Обновить вкусы из библиотеки") },
                    onClick = { actionsExpanded = false; onRefreshLibrary() }
                )
            }
        }
    }
}

/**
 * Полноценная страница «Мои лайки» поверх ленты: та же структура разделов, что и в
 * рекомендациях («Все» + разделы с лайками, хентай — после подтверждения 18+),
 * сетка постеров как в библиотеке. Тап — страница тайтла, долгий тап — снять лайк.
 */
@Composable
private fun LikedFeedPage(
    entries: List<hd.kinoshka.app.data.feed.LikedTitle>,
    adultUnlocked: Boolean,
    onClose: () -> Unit,
    onOpen: (Int) -> Unit,
    onRemove: (hd.kinoshka.app.data.feed.LikedTitle) -> Unit
) {
    var list by remember(entries) { mutableStateOf(entries) }
    var pendingRemove by remember { mutableStateOf<hd.kinoshka.app.data.feed.LikedTitle?>(null) }

    // Разделы: «Все» + разделы рекомендаций, где есть лайки (порядок как в фиде).
    val sections = remember(list, adultUnlocked) {
        val bySection = list.groupBy { it.sectionOrNull() }
        buildList {
            add(null to list)
            FeedChip.ALL_MIX.forEach { chip -> bySection[chip]?.let { add(chip to it) } }
            if (adultUnlocked) bySection[FeedChip.HENTAI]?.let { add(FeedChip.HENTAI to it) }
        }
    }
    var selected by remember { mutableStateOf<FeedChip?>(null) }
    val shown = sections.firstOrNull { it.first == selected }?.second ?: list

    BackHandler(onBack = onClose)
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp)
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                }
                Text(
                    "Мои лайки · ${list.size}",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (sections.size > 1) {
                val selectedIndex = sections.indexOfFirst { it.first == selected }.coerceAtLeast(0)
                SecondaryScrollableTabRow(
                    selectedTabIndex = selectedIndex,
                    edgePadding = 10.dp,
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.primary,
                    divider = {},
                    modifier = Modifier.fillMaxWidth()
                ) {
                    sections.forEachIndexed { index, (chip, items) ->
                        val isSelected = index == selectedIndex
                        Tab(
                            selected = isSelected,
                            onClick = { selected = chip },
                            modifier = Modifier.heightIn(min = 48.dp),
                            text = {
                                Text(
                                    "${chip?.title ?: "Все"} · ${items.size}",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            selectedContentColor = MaterialTheme.colorScheme.primary,
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (shown.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(bottom = 80.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Пока нет лайков. Жмите «нравится» на карточках ленты — они соберутся здесь по разделам.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 32.dp)
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 32.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    gridItems(shown, key = { it.id }, contentType = { "liked_item" }) { entry ->
                        LikedGridCard(
                            entry = entry,
                            onOpen = { onOpen(entry.id) },
                            onLongPress = { pendingRemove = entry }
                        )
                    }
                }
            }
        }
    }

    pendingRemove?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            title = { Text("Убрать лайк?") },
            text = { Text("«${entry.title}» пропадёт из списка и перестанет влиять на рекомендации.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingRemove = null
                    list = list.filterNot { it.id == entry.id }
                    onRemove(entry)
                }) { Text("Убрать") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemove = null }) { Text("Отмена") }
            }
        )
    }
}

/** Карточка лайка: вид плитки библиотеки — постер 2:3, название и строка «год • ★рейтинг • жанры». */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LikedGridCard(
    entry: hd.kinoshka.app.data.feed.LikedTitle,
    onOpen: () -> Unit,
    onLongPress: () -> Unit
) {
    val genresText = remember(entry.genres) {
        entry.genres.take(2).joinToString(", ").takeIf { it.isNotBlank() }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center
        ) {
            if (entry.posterUrl.isNullOrBlank()) {
                Icon(
                    Icons.Filled.Favorite,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(32.dp)
                )
            } else {
                KinoshkaAsyncImage(
                    model = entry.posterUrl,
                    contentDescription = entry.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Column(
            modifier = Modifier.padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = entry.title,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (entry.year != null || entry.rating != null || genresText != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    entry.year?.let {
                        Text(
                            text = it.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    entry.rating?.let { rating ->
                        if (entry.year != null) {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = String.format(java.util.Locale.US, "%.1f", rating),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    genresText?.let {
                        if (entry.year != null || entry.rating != null) {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }
            }
        }
    }
}

/** Диалог «что система про вас поняла»: человекочитаемые вкусы и источник сигнала. */
@Composable
private fun TasteInsightsDialog(
    tastes: List<Pair<String, Double>>,
    study: LibraryStudyState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Ваши вкусы") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (study.running) {
                        "Изучаем библиотеку: ${study.processed}/${study.total}"
                    } else if (study.failed) {
                        "Не удалось изучить библиотеку — попробуйте обновить вкусы."
                    } else if (!study.done && study.total > study.processed && study.lastFinishedAt > 0L) {
                        "Продолжаем изучение: ${study.processed}/${study.total}"
                    } else if (study.learnedTitles > 0) {
                        "Библиотека изучена: ${study.learnedTitles} тайтлов"
                    } else if (study.lastFinishedAt > 0L) {
                        "Библиотека уже изучена — можно обновить вкусы."
                    } else {
                        "Поставьте несколько лайков или дизлайков — профиль станет точнее."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (study.running) {
                    LinearProgressIndicator(
                        progress = { study.progress },
                        modifier = Modifier.fillMaxWidth().height(3.dp)
                    )
                }
                val visible = tastes.filter { kotlin.math.abs(it.second) >= 0.05 }.take(12)
                if (visible.isEmpty()) {
                    Text("Пока пусто: изучение библиотеки и голоса появятся здесь.")
                } else {
                    visible.forEach { (dim, w) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(if (w >= 0) Color(0xFF66BB6A) else DislikeRedFallback)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                tasteDimensionLabel(dim),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                when {
                                    w >= 1.2 -> "очень нравится"
                                    w >= 0.35 -> "нравится"
                                    w <= -1.2 -> "избегаете"
                                    w <= -0.35 -> "реже"
                                    else -> "нейтрально"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (w >= 0) Color(0xFF66BB6A) else DislikeRedFallback,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onRefresh, enabled = true) {
                    Text("Обновить вкусы")
                }
                TextButton(onClick = onDismiss) { Text("Понятно") }
            }
        }
    )
}

private fun tasteDimensionLabel(dim: String): String {
    val name = dim.substringAfter(':', dim)
    return when (dim.substringBefore(':')) {
        "g" -> name.replaceFirstChar { it.uppercase() }
        "c" -> "$name (страна)".replaceFirstChar { it.uppercase() }
        "d" -> name
        "h" -> "Тег: $name"
        "t" -> when (name) {
            "ANIME" -> "Аниме"
            "MOVIE" -> "Фильмы"
            else -> "Сериалы"
        }
        else -> name
    }
}

private val DislikeRedFallback = Color(0xFFEF5350)

// ============================ диалог 18+ ============================

@Composable
private fun AdultGateDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Контент для взрослых") },
        text = { Text("Этот раздел содержит материалы категории 18+. Вам есть 18 лет?") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Да, мне 18+") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Нет") } }
    )
}

// ============================ визард вкусов ============================

/** Наборы жанров для первичного опроса — по разделу. */
private val FILM_TASTE_GENRES =
    listOf("Фантастика", "Боевик", "Комедия", "Драма", "Ужасы", "Триллер", "Мелодрама", "Детектив")
private val SERIES_TASTE_GENRES =
    listOf("Драма", "Криминал", "Фэнтези", "Детектив", "Триллер", "Исторический", "Биография", "Комедия")
private val ANIME_TASTE_GENRES =
    listOf("Сёнэн", "Романтика", "Исекай", "Повседневность", "Спорт", "Психологическое", "Фэнтези", "Комедия")

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun TastesOnboardingDialog(
    chip: FeedChip,
    onSave: (List<String>) -> Unit,
    onSkip: () -> Unit
) {
    val genres = when (chip) {
        FeedChip.SERIES -> SERIES_TASTE_GENRES
        FeedChip.ANIME -> ANIME_TASTE_GENRES
        else -> FILM_TASTE_GENRES
    }
    var selected by remember { mutableStateOf(setOf<String>()) }
    val sectionTitle = when (chip) {
        FeedChip.SERIES -> "сериалов"
        FeedChip.ANIME -> "аниме"
        else -> "фильмов"
    }

    AlertDialog(
        onDismissRequest = onSkip,
        title = { Text("Что вам нравится?") },
        text = {
            Column {
                Text(
                    "Выберите жанры $sectionTitle — подберём ленту под вас",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(14.dp))
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    genres.forEach { genre ->
                        val isSelected = genre in selected
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                selected = if (isSelected) selected - genre else selected + genre
                            },
                            label = { Text(genre) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected.isNotEmpty(),
                onClick = { onSave(selected.toList()) }
            ) { Text("Готово") }
        },
        dismissButton = {
            TextButton(onClick = onSkip) { Text("Пропустить") }
        }
    )
}

// ============================ заглушки ============================

/** Анимированный скелетон первой загрузки: пульсирующая «плёнка» в духе коротких видео. */
@Composable
private fun FeedSkeletonLoader(study: LibraryStudyState) {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "feed_skeleton")
    val pulse by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.7f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(750),
            androidx.compose.animation.core.RepeatMode.Reverse
        ),
        label = "skeleton_pulse"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 120.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // «Кадры плёнки»: три вертикальные карточки, средняя акцентная.
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SkeletonStrip(alpha = pulse * 0.5f)
                SkeletonStrip(alpha = 0.35f + pulse * 0.65f, highlighted = true)
                SkeletonStrip(alpha = pulse * 0.5f)
            }
            Spacer(Modifier.height(20.dp))
            Text(
                if (study.running) "Изучаем вашу библиотеку…" else "Подбираем рекомендации по вашим интересам…",
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodyMedium
            )
            if (study.running) {
                Spacer(Modifier.height(10.dp))
                Text(
                    if (study.total > 0) "${study.processed} из ${study.total} тайтлов" else "Собираем сигналы вкуса",
                    color = Color.White.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.labelMedium
                )
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { if (study.total > 0) study.progress else 0f },
                    modifier = Modifier.width(220.dp).height(4.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Color.White.copy(alpha = 0.15f)
                )
            }
        }
    }
}

@Composable
private fun LibraryStudyBanner(study: LibraryStudyState, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = Color.Black.copy(alpha = 0.72f)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(10.dp))
            Text(
                if (study.total > 0) "Изучаем библиотеку · ${study.processed}/${study.total}"
                else "Изучаем библиотеку…",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge
            )
        }
    }
}

@Composable
private fun FeedErrorState(
    message: String,
    onRetry: () -> Unit,
    onShareDiagnostics: () -> Unit
) {
    Box(
        modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 10.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 24.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                ) {
                    Icon(
                        Icons.Filled.WifiOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(16.dp).size(30.dp)
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    "Не удалось загрузить ленту",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    message,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Проверьте Wi-Fi или мобильную сеть и попробуйте снова.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = onRetry,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Повторить", fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onShareDiagnostics,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Поделиться диагностикой")
                }
            }
        }
    }
}

@Composable
private fun SkeletonStrip(alpha: Float, highlighted: Boolean = false) {
    Box(
        modifier = Modifier
            .width(72.dp)
            .height(if (highlighted) 128.dp else 104.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = alpha)),
        contentAlignment = Alignment.Center
    ) {
        if (highlighted) {
            Icon(
                Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = Color.Black.copy(alpha = alpha.coerceAtMost(1f)),
                modifier = Modifier.size(34.dp)
            )
        }
    }
}

/** Sheet жанров раздела ленты: срез по справочнику источника, «Все жанры» — обычная выдача. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun FeedGenreSheet(
    title: String,
    items: List<GenreOption>,
    selectedKey: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp)
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 32.dp)
        ) {
            item(key = "all") {
                GenreRow(
                    title = "Все жанры",
                    selected = selectedKey == null,
                    onClick = { onSelect(null) }
                )
            }
            if (items.isEmpty()) {
                item(key = "loading") {
                    Text(
                        "Загружаем справочник жанров…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }
            } else {
                listItems(items, key = { it.key }) { option ->
                    GenreRow(
                        title = option.title,
                        selected = option.key == selectedKey,
                        onClick = { onSelect(option.key) }
                    )
                }
            }
        }
    }
}

@Composable
private fun GenreRow(title: String, selected: Boolean, onClick: () -> Unit) {
    val isSelected = selected
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.RadioButton) { onClick() }
            .semantics { this.selected = isSelected }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        if (selected) {
            Icon(
                Icons.Filled.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun FeedEmptyHint(onRetry: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 130.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "Здесь пока пусто",
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Попробуйте обновить ленту или выбрать другой раздел.",
                color = Color.White.copy(alpha = 0.6f),
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onRetry, modifier = Modifier.height(48.dp)) {
                Text("Обновить")
            }
        }
    }
}

/** Пауза через кадры: не поднимает DefaultExecutor и лишний поток. */
private suspend fun awaitFrames(millis: Long) {
    val start = withFrameNanos { it }
    var now = start
    val target = millis.coerceAtLeast(1L) * 1_000_000L
    while (now - start < target) {
        withFrameNanos { now = it }
    }
}
