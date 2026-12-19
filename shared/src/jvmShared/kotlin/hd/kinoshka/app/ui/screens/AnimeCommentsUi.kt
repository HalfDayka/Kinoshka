package hd.kinoshka.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import hd.kinoshka.app.data.api.ApiClient
import hd.kinoshka.app.data.model.FilmImageItem
import hd.kinoshka.app.data.model.ShikimoriComment
import hd.kinoshka.app.data.model.ShikimoriWhoami
import hd.kinoshka.app.data.model.displayAvatarUrl
import hd.kinoshka.app.data.model.parentCommentId
import hd.kinoshka.app.data.repo.AnimeRepository
import hd.kinoshka.app.ui.components.KinoLoadingIndicator
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import hd.kinoshka.app.ui.platform.KinoBackHandler
import hd.kinoshka.app.ui.platform.rememberKinoPlatformActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Состояние комментариев аниме: топик обсуждения Shikimori, первая страница
 * для превью и подгрузка следующих страниц в полноэкранном списке.
 * Живёт в композиции DetailsScreen и переживает открытие/закрытие списка.
 */
internal class AnimeCommentsState(
    private val shikimoriId: Int,
    private val cacheDir: File,
    private val scope: CoroutineScope
) {
    companion object {
        const val PAGE_SIZE = 30
    }

    private val repository by lazy { AnimeRepository(ApiClient.shikimoriApi(cacheDir)) }

    var topicId by mutableStateOf<Int?>(null)
        private set
    var totalCount by mutableIntStateOf(0)
        private set
    var comments by mutableStateOf<List<ShikimoriComment>>(emptyList())
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isLoadingMore by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var hasMore by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set

    private var page = 0
    private var started = false
    private var job: Job? = null
    private var parentJob: Job? = null

    /** Нет топика — блок скрыт; ошибка и загрузка — блок виден с состоянием. */
    val shouldShowPreview: Boolean
        get() = !loaded || isLoading || error != null || topicId != null

    fun loadOnce() {
        if (started) return
        started = true
        refresh()
    }

    fun refresh() {
        if (shikimoriId <= 0) {
            loaded = true
            return
        }
        job?.cancel()
        parentJob?.cancel()
        isLoadingMore = false
        isLoading = true
        error = null
        job = scope.launch {
            repository.animeCommentsPage(shikimoriId, page = 1, limit = PAGE_SIZE)
                .onSuccess { data ->
                    loaded = true
                    if (data == null) {
                        topicId = null
                        comments = emptyList()
                        totalCount = 0
                        hasMore = false
                        page = 0
                    } else {
                        val pageComments = data.comments.distinctBy { it.id }
                        topicId = data.topicId
                        comments = pageComments
                        totalCount = data.totalCount
                        page = 1
                        hasMore = pageComments.size >= PAGE_SIZE && pageComments.size < data.totalCount
                    }
                }
                .onFailure {
                    loaded = true
                    error = "Не удалось загрузить комментарии"
                }
            isLoading = false
            resolveMissingParents()
        }
    }

    fun loadMore() {
        val topic = topicId ?: return
        if (!hasMore || isLoading || isLoadingMore) return
        val nextPage = page + 1
        isLoadingMore = true
        job = scope.launch {
            repository.topicCommentsPage(topic, nextPage, PAGE_SIZE)
                .onSuccess { fresh ->
                    comments = (comments + fresh)
                        .distinctBy { it.id }
                    page = nextPage
                    hasMore = fresh.size >= PAGE_SIZE && comments.size < totalCount
                    error = null
                }
                .onFailure {
                    error = "Не удалось загрузить ещё"
                }
            isLoadingMore = false
            resolveMissingParents()
        }
    }

    /**
     * Родитель ответа часто лежит на более старой странице: подтягиваем такие
     * комментарии точечно, чтобы ответ сразу был вложенным, а не висел с @ник.
     * Два прохода закрывают и родителя, и его собственный контекст.
     */
    private fun resolveMissingParents() {
        parentJob?.cancel()
        parentJob = scope.launch {
            repeat(2) {
                val knownIds = comments.mapTo(HashSet()) { it.id }
                val missing = comments.asSequence()
                    .mapNotNull { it.parentCommentId() }
                    .filter { it !in knownIds }
                    .distinct()
                    .take(8)
                    .toList()
                if (missing.isEmpty()) return@launch
                val fetched = missing.mapNotNull { id ->
                    repository.comment(id)?.takeIf { it.id == id }
                }
                if (fetched.isEmpty()) return@launch
                comments = (comments + fetched.distinctBy { it.id })
                    .distinctBy { it.id }
            }
        }
    }

    fun retry() {
        if (comments.isEmpty()) refresh() else loadMore()
    }
}

@Composable
internal fun rememberAnimeCommentsState(shikimoriId: Int): AnimeCommentsState {
    val scope = rememberCoroutineScope()
    val cacheDir = rememberKinoPlatformActions().cacheDir
    val state = remember(shikimoriId, cacheDir) {
        AnimeCommentsState(shikimoriId = shikimoriId, cacheDir = cacheDir, scope = scope)
    }
    LaunchedEffect(state) { state.loadOnce() }
    return state
}

/** Превью как на YouTube: заголовок со счётчиком, аватар и две строки последнего комментария. */
@Composable
internal fun AnimeCommentsPreviewCard(
    state: AnimeCommentsState,
    onOpen: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    val interaction = remember { MutableInteractionSource() }
    val linkColor = MaterialTheme.colorScheme.primary
    val preview = state.comments.firstOrNull()

    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onOpen
            ),
        shape = shape
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Комментарии",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (state.loaded && state.topicId != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = formatCommentsCount(state.totalCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            when {
                preview != null -> {
                    val text = remember(preview.id, preview.htmlBody, preview.body, linkColor) {
                        commentPreviewText(preview, linkColor)
                    }.ifBlank { "Открыть комментарии" }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        CommentAvatar(user = preview.user, size = 34.dp)
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                state.isLoading || !state.loaded -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Загрузка комментариев…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                state.error != null -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Комментарии недоступны",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { state.refresh() }) {
                            Text("Повторить")
                        }
                    }
                }

                else -> {
                    Text(
                        text = "Пока нет комментариев — откройте, чтобы посмотреть обсуждение",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** Полноэкранные комментарии топика Shikimori с деревом ответов и медиа. */
@Composable
internal fun AnimeCommentsScreen(
    state: AnimeCommentsState,
    shikimoriId: Int,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val listState = rememberLazyListState()
    val pullState = rememberPullToRefreshState()
    val interaction = remember { MutableInteractionSource() }
    val linkStyle = SpanStyle(
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold
    )
    val animeUrl = "https://shiki-mori.com/animes/$shikimoriId"
    val threads = remember(state.comments) { buildCommentThreads(state.comments) }
    var viewerImages by remember { mutableStateOf<List<String>>(emptyList()) }
    var viewerIndex by remember { mutableIntStateOf(-1) }

    // Сначала закрываем просмотрщик фото, только потом сами комментарии.
    KinoBackHandler(enabled = viewerIndex >= 0) { viewerIndex = -1 }

    // Догрузка, когда пользователь доходит до последних карточек.
    // Считаем корневые ветки, а не все комментарии: ответы вложены и не занимают
    // отдельные строки LazyColumn.
    LaunchedEffect(state.hasMore, state.isLoading, threads.size, state.comments.size) {
        if (!state.hasMore || state.isLoading) return@LaunchedEffect
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        }
            .distinctUntilChanged()
            .collect { lastVisible ->
                if (lastVisible >= threads.size - 2 && state.hasMore) {
                    state.loadMore()
                }
            }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = interaction,
                    indication = null
                ) { },
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Назад",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        Text(
                            text = "Комментарии",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    if (shikimoriId > 0) onOpenUrl(animeUrl)
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = buildString {
                                    if (state.loaded && state.topicId != null) {
                                        append(formatCommentsCount(state.totalCount))
                                        append(" · ")
                                    }
                                    append("Shikimori")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Icon(
                                imageVector = Icons.Filled.OpenInNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(11.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                )

                PullToRefreshBox(
                    isRefreshing = state.isLoading && state.loaded,
                    onRefresh = { if (!state.isLoading) state.refresh() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    state = pullState
                ) {
                    when {
                        state.isLoading && state.comments.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                KinoLoadingIndicator(color = MaterialTheme.colorScheme.primary)
                            }
                        }

                        state.error != null && state.comments.isEmpty() -> {
                            CommentsMessage(
                                title = "Не удалось загрузить комментарии",
                                subtitle = "Shikimori не ответил. Проверьте соединение и попробуйте ещё раз.",
                                actionLabel = "Повторить",
                                onAction = { state.refresh() },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                            )
                        }

                        state.comments.isEmpty() -> {
                            CommentsMessage(
                                title = "Пока нет комментариев",
                                subtitle = "На Shikimori ещё никто не написал об этом тайтле.",
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                            )
                        }

                        else -> {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .navigationBarsPadding(),
                                contentPadding = PaddingValues(top = 6.dp, bottom = 28.dp)
                            ) {
                                items(threads, key = { it.comment.id }) { node ->
                                    CommentThread(
                                        node = node,
                                        linkStyle = linkStyle,
                                        compact = false,
                                        rootStartPadding = 16.dp,
                                        endPadding = 16.dp,
                                        onOpenVideo = { video -> onOpenUrl(video.url) },
                                        onOpenImage = { urls, index ->
                                            viewerImages = urls
                                            viewerIndex = index
                                        }
                                    )
                                }
                                item(key = "comments_footer") {
                                    CommentsFooter(state = state)
                                }
                            }
                        }
                    }
                }
            }
        }

        if (viewerIndex >= 0 && viewerImages.isNotEmpty()) {
            val viewerItems = remember(viewerImages) {
                viewerImages.map { FilmImageItem(imageUrl = it, previewUrl = it) }
            }
            ImagesViewerDialog(
                images = viewerItems,
                startIndex = viewerIndex,
                onDismiss = { viewerIndex = -1 }
            )
        }
    }
}

private data class CommentThreadNode(
    val comment: ShikimoriComment,
    val depth: Int,
    val children: List<CommentThreadNode>
)

@Composable
internal fun ShikimoriCommentThreadList(
    comments: List<ShikimoriComment>,
    linkStyle: SpanStyle,
    compact: Boolean,
    onOpenImage: (List<String>, Int) -> Unit,
    onOpenVideo: (TopicVideo) -> Unit,
    modifier: Modifier = Modifier
) {
    if (comments.isEmpty()) return
    val threads = remember(comments) { buildCommentThreads(comments) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)
    ) {
        threads.forEach { node ->
            CommentThread(
                node = node,
                linkStyle = linkStyle,
                compact = compact,
                rootStartPadding = if (compact) 0.dp else 16.dp,
                endPadding = if (compact) 0.dp else 16.dp,
                onOpenImage = onOpenImage,
                onOpenVideo = onOpenVideo
            )
        }
    }
}

@Composable
private fun CommentThread(
    node: CommentThreadNode,
    linkStyle: SpanStyle,
    compact: Boolean,
    rootStartPadding: Dp,
    endPadding: Dp,
    onOpenImage: (List<String>, Int) -> Unit,
    onOpenVideo: (TopicVideo) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        var repliesExpanded by rememberSaveable(node.comment.id) { mutableStateOf(false) }
        AnimeCommentRow(
            comment = node.comment,
            isRoot = node.depth == 0,
            parentKnown = node.depth > 0,
            linkStyle = linkStyle,
            compact = compact,
            startPadding = if (node.depth == 0) rootStartPadding else 0.dp,
            endPadding = endPadding,
            repliesCount = node.children.size,
            repliesExpanded = repliesExpanded,
            onToggleReplies = { repliesExpanded = !repliesExpanded },
            onOpenImage = onOpenImage,
            onOpenVideo = onOpenVideo
        )
        if (repliesExpanded && node.children.isNotEmpty()) {
            val lineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            val lineGap = if (compact) 6.dp else 8.dp
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = when {
                            node.depth >= 2 -> 0.dp
                            node.depth == 0 -> if (compact) 16.dp else 24.dp
                            else -> if (compact) 8.dp else 12.dp
                        }
                    )
                    .drawBehind {
                        val x = 1.dp.toPx()
                        drawLine(
                            color = lineColor,
                            start = androidx.compose.ui.geometry.Offset(x, 0f),
                            end = androidx.compose.ui.geometry.Offset(x, size.height),
                            strokeWidth = 2.dp.toPx()
                        )
                    }
                    .padding(start = lineGap)
            ) {
                node.children.forEach { child ->
                    CommentThread(
                        node = child,
                        linkStyle = linkStyle,
                        compact = compact,
                        rootStartPadding = rootStartPadding,
                        endPadding = endPadding,
                        onOpenImage = onOpenImage,
                        onOpenVideo = onOpenVideo
                    )
                }
            }
        }
    }
}

@Composable
private fun AnimeCommentRow(
    comment: ShikimoriComment,
    isRoot: Boolean,
    parentKnown: Boolean,
    linkStyle: SpanStyle,
    compact: Boolean,
    startPadding: Dp,
    endPadding: Dp,
    repliesCount: Int,
    repliesExpanded: Boolean,
    onToggleReplies: () -> Unit,
    onOpenImage: (List<String>, Int) -> Unit,
    onOpenVideo: (TopicVideo) -> Unit
) {
    val avatarSize = when {
        compact && isRoot -> 28.dp
        compact -> 24.dp
        isRoot -> 38.dp
        else -> 30.dp
    }
    val parentId = remember(comment.id, comment.body) { comment.parentCommentId() }
    val rowGap = if (compact) 8.dp else if (isRoot) 12.dp else 10.dp
    val verticalPaddingTop = when {
        compact && isRoot -> 6.dp
        compact -> 4.dp
        isRoot -> 10.dp
        else -> 6.dp
    }
    val verticalPaddingBottom = when {
        compact && isRoot -> 4.dp
        compact -> 3.dp
        isRoot -> 8.dp
        else -> 6.dp
    }
    val bodyStyle = if (compact) {
        MaterialTheme.typography.bodySmall
    } else {
        MaterialTheme.typography.bodyMedium
    }
    val nameStyle = when {
        compact && isRoot -> MaterialTheme.typography.labelMedium
        compact -> MaterialTheme.typography.labelSmall
        isRoot -> MaterialTheme.typography.labelLarge
        else -> MaterialTheme.typography.labelMedium
    }
    val textColor = if (compact) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = startPadding,
                end = endPadding,
                top = verticalPaddingTop,
                bottom = verticalPaddingBottom
            ),
        horizontalArrangement = Arrangement.spacedBy(rowGap),
        verticalAlignment = Alignment.Top
    ) {
        CommentAvatar(user = comment.user, size = avatarSize)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
            ) {
                Text(
                    text = comment.user?.nickname ?: "Shikimori",
                    style = nameStyle,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                formatCommentTime(comment.createdAt)?.let { time ->
                    Text(
                        text = time,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                if (comment.isOfftopic) {
                    Text(
                        text = "оффтоп",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }

            val mentionColor = MaterialTheme.colorScheme.primary
            val mentionStyle = remember(compact, mentionColor) {
                SpanStyle(
                    color = mentionColor,
                    fontWeight = FontWeight.SemiBold,
                    background = mentionColor.copy(
                        alpha = if (compact) 0.16f else 0.12f
                    )
                )
            }
            val segments = remember(
                comment.id,
                comment.htmlBody,
                comment.body,
                parentKnown,
                parentId,
                linkStyle,
                mentionStyle
            ) {
                val sources = cleanCommentSources(
                    comment = comment,
                    parentId = parentId,
                    parentKnown = parentKnown,
                    stripVideo = true,
                    stripSpoilers = false
                )
                splitCommentSegments(
                    html = sources.html,
                    body = sources.body,
                    linkStyle = linkStyle,
                    mentionStyle = mentionStyle
                )
            }
            segments.forEach { segment ->
                when (segment) {
                    is CommentContentSegment.Text -> {
                        if (segment.rich.blocks.isNotEmpty() || segment.rich.inlineMedia.isNotEmpty()) {
                            TopicBlocks(
                                rich = segment.rich,
                                expanded = true,
                                textStyle = bodyStyle,
                                gap = if (compact) 6.dp else 8.dp,
                                textColor = textColor,
                                inlineMediaSize = if (compact) 16.sp else 18.sp
                            )
                        }
                    }

                    is CommentContentSegment.Spoiler -> {
                        CommentSpoilerBlock(
                            segment = segment,
                            compact = compact,
                            textStyle = bodyStyle,
                            textColor = textColor,
                            onOpenImage = onOpenImage,
                            onOpenVideo = onOpenVideo
                        )
                    }
                }
            }

            val images = remember(
                comment.id,
                comment.htmlBody,
                comment.body,
                parentKnown,
                parentId
            ) {
                val sources = cleanCommentSources(
                    comment = comment,
                    parentId = parentId,
                    parentKnown = parentKnown,
                    stripVideo = false,
                    stripSpoilers = true
                )
                extractTopicImages(sources.html, sources.body, null)
            }
            val videos = remember(
                comment.id,
                comment.htmlBody,
                comment.body,
                parentKnown,
                parentId
            ) {
                val sources = cleanCommentSources(
                    comment = comment,
                    parentId = parentId,
                    parentKnown = parentKnown,
                    stripVideo = false,
                    stripSpoilers = true
                )
                extractTopicVideos(sources.html, sources.body, null)
            }
            val hasContent = segments.any { segment ->
                when (segment) {
                    is CommentContentSegment.Text ->
                        segment.rich.blocks.isNotEmpty() || segment.rich.inlineMedia.isNotEmpty()
                    is CommentContentSegment.Spoiler -> true
                }
            }
            if (!hasContent && images.isEmpty() && videos.isEmpty()) {
                Text(
                    text = "Комментарий без текста",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            CommentMedia(
                images = images,
                videos = videos,
                compact = compact,
                onOpenImage = onOpenImage,
                onOpenVideo = onOpenVideo
            )

            if (repliesCount > 0) {
                Row(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onToggleReplies() }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = if (repliesExpanded) {
                            Icons.Filled.ExpandLess
                        } else {
                            Icons.Filled.ExpandMore
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(if (compact) 14.dp else 16.dp)
                    )
                    Text(
                        text = if (repliesExpanded) {
                            "Скрыть ответы"
                        } else {
                            "Ответы ($repliesCount)"
                        },
                        style = if (compact) {
                            MaterialTheme.typography.labelSmall
                        } else {
                            MaterialTheme.typography.labelMedium
                        },
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun CommentMedia(
    images: List<String>,
    videos: List<TopicVideo>,
    compact: Boolean,
    onOpenImage: (List<String>, Int) -> Unit,
    onOpenVideo: (TopicVideo) -> Unit
) {
    if (images.isEmpty() && videos.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
    ) {
        if (images.size == 1) {
            KinoshkaAsyncImage(
                model = images.first(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = if (compact) 220.dp else 320.dp)
                    .clip(RoundedCornerShape(if (compact) 12.dp else 14.dp))
                    .clickable { onOpenImage(images, 0) }
            )
        } else if (images.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
                itemsIndexed(images) { index, url ->
                    KinoshkaAsyncImage(
                        model = url,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .width(if (compact) 160.dp else 208.dp)
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(if (compact) 10.dp else 12.dp))
                            .clickable { onOpenImage(images, index) }
                    )
                }
            }
        }
        videos.forEach { video ->
            TopicVideoCard(
                video = video,
                onClick = { onOpenVideo(video) }
            )
        }
    }
}

private data class CommentSources(
    val html: String?,
    val body: String?
)

private sealed interface CommentContentSegment {
    data class Text(val rich: RichTopicText) : CommentContentSegment
    data class Spoiler(
        val title: String,
        val rich: RichTopicText,
        val images: List<String>,
        val videos: List<TopicVideo>
    ) : CommentContentSegment
}

private val htmlInlineSpoilerRe = Regex(
    """<span[^>]*class=["'][^"']*\bb-spoiler_inline\b[^"']*["'][^>]*>\s*<span[^>]*>(.*?)</span>\s*</span>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)
private val htmlBlockSpoilerRe = Regex(
    """<div[^>]*class=["'][^"']*\bb-spoiler_block\b[^"']*["'][^>]*>.*?<div[^>]*>(.*?)</div>\s*</div>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)
private val bbSpoilerRe = Regex(
    """\[spoiler(?:=([^\]]+))?\](.*?)\[/spoiler]""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)
private val imageMarkerTextRe = Regex(
    """<span[^>]*class=["'][^"']*\bmarker-text\b[^"']*["'][^>]*>.*?</span>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)

private fun stripImageMarkerText(html: String?): String? =
    html?.replace(imageMarkerTextRe, "")

private fun stripSpoilersHtml(html: String?): String? {
    if (html.isNullOrBlank()) return html
    return htmlBlockSpoilerRe.replace(htmlInlineSpoilerRe.replace(html, ""), "")
}

private fun stripSpoilersBb(body: String?): String? =
    body?.replace(bbSpoilerRe, "")

private fun cleanCommentSources(
    comment: ShikimoriComment,
    parentId: Int?,
    parentKnown: Boolean,
    stripVideo: Boolean,
    stripSpoilers: Boolean
): CommentSources {
    var html = stripImageMarkerText(stripCommentRepliesHtml(comment.htmlBody))
    var body = stripCommentRepliesBb(comment.body)
    if (parentKnown && parentId != null) {
        html = html?.let { stripParentContextHtml(it, parentId) }
        body = body?.let { stripParentContextBb(it, parentId) }
    }
    if (stripVideo) html = stripCommentVideoHtml(html)
    if (stripSpoilers) {
        html = stripSpoilersHtml(html)
        body = stripSpoilersBb(body)
    }
    return CommentSources(html, body)
}

private fun addTextSegment(
    out: MutableList<CommentContentSegment>,
    html: String?,
    body: String?,
    linkStyle: SpanStyle,
    mentionStyle: SpanStyle?
) {
    if (html.isNullOrBlank() && body.isNullOrBlank()) return
    val rich = parseTopicRichText(
        htmlBody = html,
        body = body,
        linkStyle = linkStyle,
        mentionStyle = mentionStyle
    )
    if (rich.blocks.isNotEmpty() || rich.inlineMedia.isNotEmpty()) {
        out += CommentContentSegment.Text(rich)
    }
}

private fun splitCommentSegments(
    html: String?,
    body: String?,
    linkStyle: SpanStyle,
    mentionStyle: SpanStyle?
): List<CommentContentSegment> {
    if (!html.isNullOrBlank()) {
        data class SpoilerMatch(
            val start: Int,
            val end: Int,
            val inner: String,
            val title: String
        )

        val matches = buildList {
            htmlInlineSpoilerRe.findAll(html).forEach { match ->
                add(
                    SpoilerMatch(
                        start = match.range.first,
                        end = match.range.last + 1,
                        inner = match.groupValues.getOrNull(1).orEmpty(),
                        title = "Спойлер"
                    )
                )
            }
            htmlBlockSpoilerRe.findAll(html).forEach { match ->
                add(
                    SpoilerMatch(
                        start = match.range.first,
                        end = match.range.last + 1,
                        inner = match.groupValues.getOrNull(1).orEmpty(),
                        title = "Спойлер"
                    )
                )
            }
        }.sortedBy { it.start }

        val result = mutableListOf<CommentContentSegment>()
        var last = 0
        var lastEnd = 0
        matches.forEach { match ->
            if (match.start < lastEnd) return@forEach
            if (match.start > last) {
                addTextSegment(
                    out = result,
                    html = html.substring(last, match.start),
                    body = null,
                    linkStyle = linkStyle,
                    mentionStyle = mentionStyle
                )
            }
            result += CommentContentSegment.Spoiler(
                title = match.title,
                rich = parseTopicRichText(
                    htmlBody = match.inner,
                    body = null,
                    linkStyle = linkStyle,
                    mentionStyle = mentionStyle
                ),
                images = extractTopicImages(match.inner, null, null),
                videos = extractTopicVideos(match.inner, null, null)
            )
            last = match.end
            lastEnd = match.end
        }
        if (last < html.length) {
            addTextSegment(
                out = result,
                html = html.substring(last),
                body = null,
                linkStyle = linkStyle,
                mentionStyle = mentionStyle
            )
        }
        return result
    }

    if (body.isNullOrBlank()) return emptyList()
    val result = mutableListOf<CommentContentSegment>()
    var last = 0
    bbSpoilerRe.findAll(body).forEach { match ->
        addTextSegment(
            out = result,
            html = null,
            body = body.substring(last, match.range.first),
            linkStyle = linkStyle,
            mentionStyle = mentionStyle
        )
        val inner = match.groupValues.getOrNull(2).orEmpty()
        result += CommentContentSegment.Spoiler(
            title = match.groupValues[1].takeIf { it.isNotBlank() } ?: "Спойлер",
            rich = parseTopicRichText(
                htmlBody = null,
                body = inner,
                linkStyle = linkStyle,
                mentionStyle = mentionStyle
            ),
            images = extractTopicImages(null, inner, null),
            videos = extractTopicVideos(null, inner, null)
        )
        last = match.range.last + 1
    }
    addTextSegment(
        out = result,
        html = null,
        body = body.substring(last),
        linkStyle = linkStyle,
        mentionStyle = mentionStyle
    )
    return result
}

private fun commentPreviewText(comment: ShikimoriComment, linkColor: Color): String {
    val html = stripImageMarkerText(
        stripCommentVideoHtml(stripCommentRepliesHtml(comment.htmlBody))
    )
    val body = stripCommentRepliesBb(comment.body)
    return splitCommentSegments(
        html = html,
        body = body,
        linkStyle = SpanStyle(color = linkColor),
        mentionStyle = null
    )
        .filterIsInstance<CommentContentSegment.Text>()
        .map { it.rich.ownText.text.replace("\uFFFC", "").trim() }
        .filter { it.isNotBlank() }
        .joinToString("\n")
}

@Composable
private fun CommentSpoilerBlock(
    segment: CommentContentSegment.Spoiler,
    compact: Boolean,
    textStyle: TextStyle,
    textColor: Color,
    onOpenImage: (List<String>, Int) -> Unit,
    onOpenVideo: (TopicVideo) -> Unit
) {
    var revealed by remember(segment) { mutableStateOf(false) }
    val shape = RoundedCornerShape(if (compact) 10.dp else 12.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable { revealed = !revealed },
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier.padding(if (compact) 10.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(if (compact) 14.dp else 16.dp)
                )
                Text(
                    text = segment.title,
                    style = if (compact) {
                        MaterialTheme.typography.labelSmall
                    } else {
                        MaterialTheme.typography.labelMedium
                    },
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = if (revealed) "Скрыть" else "Показать",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (revealed) {
                if (segment.rich.blocks.isNotEmpty() || segment.rich.inlineMedia.isNotEmpty()) {
                    TopicBlocks(
                        rich = segment.rich,
                        expanded = true,
                        textStyle = textStyle,
                        gap = if (compact) 6.dp else 8.dp,
                        textColor = textColor,
                        inlineMediaSize = if (compact) 16.sp else 18.sp
                    )
                }
                CommentMedia(
                    images = segment.images,
                    videos = segment.videos,
                    compact = compact,
                    onOpenImage = onOpenImage,
                    onOpenVideo = onOpenVideo
                )
            } else {
                Text(
                    text = "Нажмите, чтобы показать содержимое",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun CommentsFooter(state: AnimeCommentsState) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        when {
            state.isLoadingMore -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Загрузка…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            state.error != null -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Не удалось загрузить ещё",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = { state.retry() }) {
                    Text("Повторить")
                }
            }

            state.hasMore -> TextButton(onClick = { state.loadMore() }) {
                Icon(
                    imageVector = Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Показать ещё комментарии",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            !state.hasMore -> Text(
                text = "Показаны все комментарии",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CommentsMessage(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Forum,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                modifier = Modifier.size(44.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
private fun CommentAvatar(user: ShikimoriWhoami?, size: Dp) {
    Surface(
        modifier = Modifier
            .size(size)
            .clip(CircleShape),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest
    ) {
        val avatar = user?.displayAvatarUrl
        if (avatar != null) {
            KinoshkaAsyncImage(
                model = avatar,
                contentDescription = user?.nickname,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = (user?.nickname ?: "S").take(1).uppercase(Locale.getDefault()),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

private fun buildCommentThreads(comments: List<ShikimoriComment>): List<CommentThreadNode> {
    if (comments.isEmpty()) return emptyList()
    // Одна и та же запись может прийти и со страницей, и из догрузки родителей:
    // дубли ID ломали LazyColumn (Key "…" was already used).
    val unique = comments.distinctBy { it.id }
    val byId = unique.associateBy { it.id }
    val parentIds = unique.associate { comment ->
        comment.id to comment.parentCommentId()?.takeIf { it != comment.id && it in byId }
    }
    val childrenByParent = LinkedHashMap<Int, MutableList<ShikimoriComment>>()
    val roots = mutableListOf<ShikimoriComment>()
    unique.forEach { comment ->
        val parent = parentIds[comment.id]
        if (parent != null) {
            childrenByParent.getOrPut(parent) { mutableListOf() }.add(comment)
        } else {
            roots.add(comment)
        }
    }

    val built = HashMap<Int, CommentThreadNode>()
    fun build(comment: ShikimoriComment, depth: Int, stack: MutableSet<Int>): CommentThreadNode {
        built[comment.id]?.let { return it }
        stack.add(comment.id)
        val children = childrenByParent[comment.id].orEmpty()
            .filter { it.id !in stack }
            .sortedBy { commentTimestamp(it) }
            .map { build(it, depth + 1, stack) }
        stack.remove(comment.id)
        val node = CommentThreadNode(comment = comment, depth = depth, children = children)
        built[comment.id] = node
        return node
    }

    val result = mutableListOf<CommentThreadNode>()
    roots.forEach { root -> result += build(root, depth = 0, stack = mutableSetOf()) }
    // Комментарии из цикла (битые ссылки) не должны пропасть из ленты.
    unique.filter { it.id !in built }.forEach { orphan ->
        result += build(orphan, depth = 0, stack = mutableSetOf())
    }
    return result.sortedByDescending { threadLatest(it) }
}

private fun threadLatest(node: CommentThreadNode): Long =
    maxOf(commentTimestamp(node.comment), node.children.maxOfOrNull { threadLatest(it) } ?: 0L)

private fun commentTimestamp(comment: ShikimoriComment): Long {
    val iso = comment.createdAt ?: return 0L
    return runCatching {
        val parsed = runCatching { OffsetDateTime.parse(iso) }
            .getOrElse { OffsetDateTime.parse(iso + "Z") }
        parsed.toInstant().toEpochMilli()
    }.getOrDefault(0L)
}

private fun stripCommentRepliesHtml(html: String?): String? =
    html?.replace(
        Regex(
            """<div[^>]*class=["'][^"']*\bb-replies\b[^"']*["'][^>]*>.*?</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ),
        ""
    )

private fun stripCommentRepliesBb(body: String?): String? =
    body?.replace(
        Regex("""\s*\[replies=[^\]]*]""", RegexOption.IGNORE_CASE),
        ""
    )

private fun stripCommentVideoHtml(html: String?): String? =
    html?.replace(
        Regex(
            """<div[^>]*class=["'][^"']*\bb-video\b[^"']*["'][^>]*>.*?</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ),
        ""
    )

private fun stripParentContextHtml(html: String, parentId: Int): String {
    var out = html.trimStart()
    val quote = Regex(
        """\A<div[^>]*class=["'][^"']*\bb-quote\b[^"']*["'][^>]*data-attrs=["'][^"']*(?:c)?$parentId;[^"']*["'][^>]*>.*?</div>\s*</div>\s*""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    ).find(out)
    if (quote != null) out = out.substring(quote.range.last + 1)
    val mention = Regex(
        """\A\s*<a[^>]*href=["']/comments/$parentId["'][^>]*>.*?</a>\s*,?\s*""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    ).find(out)
    if (mention != null) out = out.substring(mention.range.last + 1)
    return out.trimStart()
}

private fun stripParentContextBb(body: String, parentId: Int): String {
    var out = body.trimStart()
    val quote = Regex(
        """\A\[quote=c?$parentId(?:;[^\]]*)?].*?\[/quote]\s*""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    ).find(out)
    if (quote != null) out = out.substring(quote.range.last + 1)
    val mention = Regex(
        """\A\[comment=$parentId(?:;[^\]]*)?]\s*,?\s*""",
        RegexOption.IGNORE_CASE
    ).find(out)
    if (mention != null) out = out.substring(mention.range.last + 1)
    return out.trimStart()
}

private fun formatCommentsCount(count: Int): String =
    count.toString()
        .reversed()
        .chunked(3)
        .joinToString(" ")
        .reversed()

/** "сегодня, 18:42" / "вчера, 09:10" / "8 ноя" / "29 мая 2015". */
private fun formatCommentTime(iso: String?): String? {
    if (iso.isNullOrBlank()) return null
    return runCatching {
        val parsed = runCatching { OffsetDateTime.parse(iso) }
            .getOrElse { OffsetDateTime.parse(iso + "Z") }
        val zone = ZoneId.systemDefault()
        val local = parsed.atZoneSameInstant(zone)
        val today = ZonedDateTime.now(zone).toLocalDate()
        when {
            local.toLocalDate() == today ->
                "сегодня, " + local.format(DateTimeFormatter.ofPattern("HH:mm"))
            local.toLocalDate() == today.minusDays(1) ->
                "вчера, " + local.format(DateTimeFormatter.ofPattern("HH:mm"))
            local.year == today.year ->
                local.format(DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag("ru")))
            else ->
                local.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.forLanguageTag("ru")))
        }
    }.getOrNull()
}
