package hd.kinoshka.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.BuildConfig
import hd.kinoshka.app.data.jellyfin.JellyfinApi
import hd.kinoshka.app.data.jellyfin.JellyfinEpisode
import hd.kinoshka.app.data.jellyfin.JellyfinItem
import hd.kinoshka.app.data.jellyfin.JellyfinItemType
import hd.kinoshka.app.data.jellyfin.JellyfinOutcome
import hd.kinoshka.app.data.jellyfin.JellyfinSession
import hd.kinoshka.app.data.jellyfin.JellyfinStream
import hd.kinoshka.app.data.jellyfin.formatPosition
import hd.kinoshka.app.data.jellyfin.progressFraction
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import hd.kinoshka.app.ui.tv.tvFocusable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private const val JELLYFIN_PAGE_SIZE = 60

/**
 * MVP-экран Jellyfin: вход по логину/паролю, каталог фильмов и сериалов, сезоны/эпизоды
 * и Direct Play через штатный MPVEX-плеер.
 */
@Composable
fun JellyfinScreen(
    session: JellyfinSession?,
    deviceId: String,
    onSessionChanged: (JellyfinSession?) -> Unit,
    onBack: () -> Unit,
    onPlay: (
        JellyfinStream,
        itemId: String,
        title: String,
        episodeTitle: String,
        episodeNumber: Int
    ) -> Unit
) {
    if (session == null) {
        JellyfinLoginScreen(
            deviceId = deviceId,
            onLoggedIn = onSessionChanged,
            onBack = onBack
        )
    } else {
        JellyfinLibraryScreen(
            session = session,
            onLogout = { onSessionChanged(null) },
            onBack = onBack,
            onPlay = onPlay
        )
    }
}

// --- Вход ----------------------------------------------------------------------------------

@Composable
private fun JellyfinLoginScreen(
    deviceId: String,
    onLoggedIn: (JellyfinSession) -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var serverUrl by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var isSigningIn by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    fun submit() {
        if (isSigningIn) return
        val normalizedUrl = JellyfinApi.normalizeServerUrl(serverUrl)
        if (normalizedUrl == null) {
            errorText = "Некорректный адрес сервера. Пример: http://192.168.1.10:8096"
            return
        }
        val login = username.trim()
        if (login.isEmpty()) {
            errorText = "Введите логин"
            return
        }
        focusManager.clearFocus()
        isSigningIn = true
        errorText = null
        scope.launch {
            val outcome = jellyfinCall {
                JellyfinApi.authenticate(
                    baseUrl = normalizedUrl,
                    username = login,
                    password = password,
                    deviceId = deviceId,
                    clientVersion = BuildConfig.VERSION_NAME
                )
            }
            isSigningIn = false
            when (outcome) {
                is JellyfinOutcome.Success -> {
                    password = ""
                    errorText = null
                    onLoggedIn(outcome.value)
                }
                is JellyfinOutcome.Failure -> {
                    errorText = jellyfinErrorMessage(outcome, isAuth = true)
                }
            }
        }
    }

    PinnedHeaderPage(
        title = "Jellyfin",
        subtitle = "Домашний медиасервер",
        onBack = onBack
    ) { topPad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = topPad, start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Подключение к серверу",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = {
                            serverUrl = it
                            if (errorText != null) errorText = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isSigningIn,
                        singleLine = true,
                        label = { Text("URL сервера") },
                        placeholder = { Text("http://192.168.1.10:8096") },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next
                        )
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = {
                            username = it
                            if (errorText != null) errorText = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isSigningIn,
                        singleLine = true,
                        label = { Text("Логин") },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            if (errorText != null) errorText = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isSigningIn,
                        singleLine = true,
                        label = { Text("Пароль") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() })
                    )
                    if (errorText != null) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.errorContainer
                        ) {
                            Text(
                                text = errorText.orEmpty(),
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                    Button(
                        onClick = { submit() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        enabled = !isSigningIn
                    ) {
                        if (isSigningIn) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("Вход…")
                        } else {
                            Text("Войти")
                        }
                    }
                }
            }
            Text(
                text = "Пароль используется только для входа на ваш сервер и не сохраняется.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// --- Каталог и сериалы ---------------------------------------------------------------------

@Composable
private fun JellyfinLibraryScreen(
    session: JellyfinSession,
    onLogout: () -> Unit,
    onBack: () -> Unit,
    onPlay: (JellyfinStream, String, String, String, Int) -> Unit
) {
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var debouncedQuery by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<JellyfinItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var endReached by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loadMoreError by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var markingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var catalogGeneration by remember { mutableIntStateOf(0) }
    var selectedSeries by remember { mutableStateOf<JellyfinItem?>(null) }

    // Debounce поиска: эффект сбрасывается при каждом изменении строки.
    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed == debouncedQuery) return@LaunchedEffect
        delay(350)
        debouncedQuery = trimmed
    }

    LaunchedEffect(session, debouncedQuery, reloadTick) {
        catalogGeneration++
        isLoading = true
        isLoadingMore = false
        loadError = null
        loadMoreError = null
        actionError = null
        items = emptyList()
        endReached = false
        val outcome = jellyfinCall {
            JellyfinApi.fetchItemsPage(
                session = session,
                includeItemTypes = listOf(JellyfinItemType.MOVIE, JellyfinItemType.SERIES),
                searchTerm = debouncedQuery.ifBlank { null },
                startIndex = 0,
                limit = JELLYFIN_PAGE_SIZE
            )
        }
        when (outcome) {
            is JellyfinOutcome.Success -> {
                val page = outcome.value
                val loaded = page.items.distinctBy { it.id }
                items = loaded
                endReached = !jellyfinHasMore(
                    loadedCount = loaded.size,
                    totalCount = page.totalCount,
                    lastPageSize = page.items.size,
                    limit = JELLYFIN_PAGE_SIZE
                )
                loadError = null
            }
            is JellyfinOutcome.Failure -> {
                items = emptyList()
                loadError = jellyfinErrorMessage(outcome, isAuth = false)
            }
        }
        isLoading = false
    }

    fun loadMore() {
        if (isLoading || isLoadingMore || endReached) return
        val generation = catalogGeneration
        val requestQuery = debouncedQuery
        val startIndex = items.size
        isLoadingMore = true
        loadMoreError = null
        scope.launch {
            val outcome = jellyfinCall {
                JellyfinApi.fetchItemsPage(
                    session = session,
                    includeItemTypes = listOf(JellyfinItemType.MOVIE, JellyfinItemType.SERIES),
                    searchTerm = requestQuery.ifBlank { null },
                    startIndex = startIndex,
                    limit = JELLYFIN_PAGE_SIZE
                )
            }
            // Пока шёл запрос, поиск/повторная загрузка могли сбросить каталог.
            if (generation != catalogGeneration) return@launch
            when (outcome) {
                is JellyfinOutcome.Success -> {
                    val page = outcome.value
                    val merged = (items + page.items).distinctBy { it.id }
                    items = merged
                    endReached = page.items.isEmpty() || !jellyfinHasMore(
                        loadedCount = merged.size,
                        totalCount = page.totalCount,
                        lastPageSize = page.items.size,
                        limit = JELLYFIN_PAGE_SIZE
                    )
                    loadMoreError = null
                }
                is JellyfinOutcome.Failure -> {
                    loadMoreError = jellyfinErrorMessage(outcome, isAuth = false)
                }
            }
            isLoadingMore = false
        }
    }

    fun togglePlayed(item: JellyfinItem) {
        if (item.id in markingIds) return
        val target = !item.played
        markingIds = markingIds + item.id
        actionError = null
        scope.launch {
            val outcome = jellyfinCall {
                JellyfinApi.markPlayed(session = session, itemId = item.id, played = target)
            }
            when (outcome) {
                is JellyfinOutcome.Success -> {
                    items = items.map { current ->
                        if (current.id != item.id) {
                            current
                        } else {
                            current.copy(
                                played = target,
                                playbackPositionTicks = if (target) current.playbackPositionTicks else null
                            )
                        }
                    }
                    selectedSeries = selectedSeries?.let { current ->
                        if (current.id != item.id) {
                            current
                        } else {
                            current.copy(
                                played = target,
                                playbackPositionTicks = if (target) current.playbackPositionTicks else null
                            )
                        }
                    }
                }
                is JellyfinOutcome.Failure -> {
                    actionError = jellyfinErrorMessage(outcome, isAuth = false)
                }
            }
            markingIds = markingIds - item.id
        }
    }

    if (selectedSeries != null) {
        // Системный Back в сериале возвращает к каталогу, а не закрывает маршрут.
        BackHandler { selectedSeries = null }
    }

    PinnedHeaderPage(
        title = selectedSeries?.name?.trim()?.ifBlank { "Сериал" } ?: "Jellyfin",
        subtitle = if (selectedSeries != null) {
            "Сериал · ${jellyfinServerUserLabel(session)}"
        } else {
            jellyfinServerUserLabel(session)
        },
        onBack = {
            if (selectedSeries != null) selectedSeries = null else onBack()
        },
        headerActions = {
            TextButton(onClick = onLogout) {
                Text("Выйти")
            }
        }
    ) { topPad ->
        val series = selectedSeries
        if (series == null) {
            JellyfinCatalogContent(
                session = session,
                topPad = topPad,
                query = query,
                onQueryChange = { query = it },
                items = items,
                isLoading = isLoading,
                isLoadingMore = isLoadingMore,
                hasMore = !endReached,
                loadMoreError = loadMoreError,
                actionError = actionError,
                error = loadError,
                markingIds = markingIds,
                onRetry = { reloadTick++ },
                onLoadMore = { loadMore() },
                onDismissActionError = { actionError = null },
                onTogglePlayed = { togglePlayed(it) },
                onOpenItem = { item ->
                    when (item.type) {
                        JellyfinItemType.SERIES -> selectedSeries = item
                        JellyfinItemType.MOVIE -> {
                            onPlay(
                                JellyfinApi.stream(session, item.id),
                                item.id,
                                item.name.trim().ifBlank { "Фильм" },
                                "",
                                1
                            )
                        }
                        else -> Unit
                    }
                }
            )
        } else {
            key(series.id) {
                JellyfinSeriesContent(
                    session = session,
                    series = series,
                    topPad = topPad,
                    onBackToList = { selectedSeries = null },
                    onPlay = onPlay
                )
            }
        }
    }
}

@Composable
private fun JellyfinCatalogContent(
    session: JellyfinSession,
    topPad: Dp,
    query: String,
    onQueryChange: (String) -> Unit,
    items: List<JellyfinItem>,
    isLoading: Boolean,
    isLoadingMore: Boolean,
    hasMore: Boolean,
    loadMoreError: String?,
    actionError: String?,
    error: String?,
    markingIds: Set<String>,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onDismissActionError: () -> Unit,
    onTogglePlayed: (JellyfinItem) -> Unit,
    onOpenItem: (JellyfinItem) -> Unit
) {
    val focusManager = LocalFocusManager.current
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = topPad, start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "search") {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Поиск") },
                placeholder = { Text("Фильм или сериал") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Filled.Close, contentDescription = "Очистить поиск")
                        }
                    }
                } else null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() })
            )
        }
        if (actionError != null) {
            item(key = "catalog_action_error") {
                JellyfinActionErrorBanner(
                    message = actionError,
                    onDismiss = onDismissActionError
                )
            }
        }
        when {
            error != null -> item(key = "catalog_error") {
                JellyfinErrorCard(message = error, onRetry = onRetry)
            }
            isLoading -> item(key = "catalog_loading") {
                JellyfinLoadingRow("Загрузка каталога…")
            }
            items.isEmpty() -> item(key = "catalog_empty") {
                JellyfinEmptyState(
                    if (query.isBlank()) {
                        "На сервере пока нет фильмов и сериалов"
                    } else {
                        "Ничего не найдено по запросу «${query.trim()}»"
                    }
                )
            }
            else -> {
                items(items, key = { it.id }) { item ->
                    JellyfinCatalogRow(
                        session = session,
                        item = item,
                        marking = item.id in markingIds,
                        onClick = { onOpenItem(item) },
                        onTogglePlayed = { onTogglePlayed(item) }
                    )
                }
                when {
                    loadMoreError != null -> item(key = "catalog_load_more_error") {
                        JellyfinErrorCard(message = loadMoreError, onRetry = onLoadMore)
                    }
                    isLoadingMore -> item(key = "catalog_load_more_loading") {
                        JellyfinLoadingRow("Загрузка ещё…")
                    }
                    hasMore -> item(key = "catalog_load_more") {
                        OutlinedButton(
                            onClick = onLoadMore,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        ) {
                            Text("Загрузить ещё")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JellyfinSeriesContent(
    session: JellyfinSession,
    series: JellyfinItem,
    topPad: Dp,
    onBackToList: () -> Unit,
    onPlay: (JellyfinStream, String, String, String, Int) -> Unit
) {
    var seasons by remember { mutableStateOf<List<JellyfinSeasonOption>>(emptyList()) }
    var seasonsLoading by remember { mutableStateOf(true) }
    var seasonsError by remember { mutableStateOf<String?>(null) }
    var seasonsReloadTick by remember { mutableIntStateOf(0) }
    var selectedSeason by remember { mutableStateOf<Int?>(null) }

    var episodes by remember { mutableStateOf<List<JellyfinEpisode>>(emptyList()) }
    var episodesLoading by remember { mutableStateOf(false) }
    var episodesError by remember { mutableStateOf<String?>(null) }
    var episodesReloadTick by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var actionError by remember { mutableStateOf<String?>(null) }
    var markingIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun toggleEpisodePlayed(episode: JellyfinEpisode) {
        if (episode.id in markingIds) return
        val target = !episode.played
        markingIds = markingIds + episode.id
        actionError = null
        scope.launch {
            val outcome = jellyfinCall {
                JellyfinApi.markPlayed(session = session, itemId = episode.id, played = target)
            }
            when (outcome) {
                is JellyfinOutcome.Success -> {
                    episodes = episodes.map { current ->
                        if (current.id != episode.id) {
                            current
                        } else {
                            current.copy(
                                played = target,
                                playbackPositionTicks = if (target) current.playbackPositionTicks else null
                            )
                        }
                    }
                }
                is JellyfinOutcome.Failure -> {
                    actionError = jellyfinErrorMessage(outcome, isAuth = false)
                }
            }
            markingIds = markingIds - episode.id
        }
    }

    LaunchedEffect(session, series.id, seasonsReloadTick) {
        seasonsLoading = true
        seasonsError = null
        val outcome = jellyfinCall { JellyfinApi.fetchSeasons(session, series.id) }
        when (outcome) {
            is JellyfinOutcome.Success -> {
                val loaded = outcome.value
                    .mapNotNull { it.toSeasonOption() }
                    .distinctBy { it.number }
                    .sortedBy { it.number }
                seasons = loaded
                if (loaded.isEmpty()) {
                    selectedSeason = null
                    seasonsError = "На сервере не найдено сезонов для этого сериала"
                } else {
                    val current = selectedSeason
                    val next = current?.takeIf { number -> loaded.any { it.number == number } }
                        ?: loaded.firstOrNull { it.number > 0 }?.number
                        ?: loaded.first().number
                    selectedSeason = next
                    episodesLoading = true
                    episodesError = null
                    episodes = emptyList()
                }
            }
            is JellyfinOutcome.Failure -> {
                seasons = emptyList()
                selectedSeason = null
                seasonsError = jellyfinErrorMessage(outcome, isAuth = false)
            }
        }
        seasonsLoading = false
    }

    LaunchedEffect(session, series.id, selectedSeason, episodesReloadTick) {
        val seasonNumber = selectedSeason
        if (seasonNumber == null) {
            episodes = emptyList()
            episodesError = null
            episodesLoading = false
            return@LaunchedEffect
        }
        episodesLoading = true
        episodesError = null
        episodes = emptyList()
        val outcome = jellyfinCall {
            JellyfinApi.fetchEpisodes(session, series.id, seasonNumber = seasonNumber)
        }
        when (outcome) {
            is JellyfinOutcome.Success -> {
                episodes = outcome.value
                episodesError = null
            }
            is JellyfinOutcome.Failure -> {
                episodes = emptyList()
                episodesError = jellyfinErrorMessage(outcome, isAuth = false)
            }
        }
        episodesLoading = false
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = topPad, start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "series_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onBackToList,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("К списку")
                }
                val meta = buildList {
                    add("Сериал")
                    series.year?.takeIf { it > 0 }?.let { add(it.toString()) }
                    series.rating?.let { add(String.format(Locale.US, "★ %.1f", it)) }
                }.joinToString(" · ")
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    JellyfinProgressStatus(
                        played = series.played,
                        fraction = progressFraction(series),
                        positionText = formatPosition(series.playbackPositionTicks, series.runtimeTicks)
                    )
                }
            }
        }
        if (actionError != null) {
            item(key = "series_action_error") {
                JellyfinActionErrorBanner(
                    message = actionError.orEmpty(),
                    onDismiss = { actionError = null }
                )
            }
        }
        if (seasonsLoading) {
            item(key = "seasons_loading") { JellyfinLoadingRow("Загрузка сезонов…") }
        } else if (seasonsError != null) {
            item(key = "seasons_error") {
                JellyfinErrorCard(
                    message = seasonsError.orEmpty(),
                    onRetry = { seasonsReloadTick++ }
                )
            }
        } else {
            if (seasons.isNotEmpty()) {
                item(key = "seasons") {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        seasons.forEach { season ->
                            val selected = season.number == selectedSeason
                            val onClick = {
                                if (selectedSeason != season.number) {
                                    selectedSeason = season.number
                                    episodes = emptyList()
                                    episodesError = null
                                    actionError = null
                                    episodesLoading = true
                                }
                            }
                            if (selected) {
                                Button(
                                    onClick = onClick,
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text(season.label)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onClick,
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text(season.label)
                                }
                            }
                        }
                    }
                }
            }
            when {
                episodesError != null -> item(key = "episodes_error") {
                    JellyfinErrorCard(
                        message = episodesError.orEmpty(),
                        onRetry = {
                            episodesLoading = true
                            episodesReloadTick++
                        }
                    )
                }
                episodesLoading || selectedSeason == null -> item(key = "episodes_loading") {
                    JellyfinLoadingRow("Загрузка эпизодов…")
                }
                episodes.isEmpty() -> item(key = "episodes_empty") {
                    JellyfinEmptyState("В этом сезоне нет серий")
                }
                else -> items(episodes, key = { it.id }) { episode ->
                    JellyfinEpisodeRow(
                        session = session,
                        episode = episode,
                        marking = episode.id in markingIds,
                        onClick = {
                            onPlay(
                                JellyfinApi.stream(session, episode.id),
                                episode.id,
                                series.name.trim().ifBlank { "Сериал" },
                                episode.name,
                                episode.episodeNumber
                            )
                        },
                        onTogglePlayed = { toggleEpisodePlayed(episode) }
                    )
                }
            }
        }
    }
}

private data class JellyfinSeasonOption(val number: Int, val label: String)

private fun JellyfinItem.toSeasonOption(): JellyfinSeasonOption? {
    val number = indexNumber ?: seasonNumber ?: return null
    val fallback = if (number == 0) "Спецвыпуски" else "Сезон $number"
    val label = name.trim().ifBlank { fallback }
    return JellyfinSeasonOption(number = number, label = label)
}

// --- Элементы списков ----------------------------------------------------------------------

@Composable
private fun JellyfinCatalogRow(
    session: JellyfinSession,
    item: JellyfinItem,
    marking: Boolean,
    onClick: () -> Unit,
    onTogglePlayed: () -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusable(
                onClick = onClick,
                shape = shape,
                focusedScale = 1.01f,
                focusBorder = MaterialTheme.colorScheme.primary
            ),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            JellyfinPoster(
                session = session,
                itemId = item.id,
                imageTag = item.primaryImageTag,
                fallbackLabel = item.name
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = item.name.trim().ifBlank {
                        if (item.type == JellyfinItemType.SERIES) "Сериал" else "Фильм"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val meta = buildList {
                    add(jellyfinTypeLabel(item.type))
                    item.year?.takeIf { it > 0 }?.let { add(it.toString()) }
                    item.rating?.let { add(String.format(Locale.US, "★ %.1f", it)) }
                }.joinToString(" · ")
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                JellyfinProgressStatus(
                    played = item.played,
                    fraction = progressFraction(item),
                    positionText = formatPosition(item.playbackPositionTicks, item.runtimeTicks)
                )
            }
            JellyfinPlayedToggle(
                played = item.played,
                marking = marking,
                onClick = onTogglePlayed
            )
            Icon(
                imageVector = if (item.type == JellyfinItemType.SERIES) {
                    Icons.AutoMirrored.Filled.KeyboardArrowRight
                } else {
                    Icons.Filled.PlayArrow
                },
                contentDescription = if (item.type == JellyfinItemType.SERIES) "Открыть сериал" else "Смотреть",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun JellyfinEpisodeRow(
    session: JellyfinSession,
    episode: JellyfinEpisode,
    marking: Boolean,
    onClick: () -> Unit,
    onTogglePlayed: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusable(
                onClick = onClick,
                shape = shape,
                focusedScale = 1.01f,
                focusBorder = MaterialTheme.colorScheme.primary
            ),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!episode.primaryImageTag.isNullOrBlank()) {
                JellyfinPoster(
                    session = session,
                    itemId = episode.id,
                    imageTag = episode.primaryImageTag,
                    fallbackLabel = episode.name
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val code = formatEpisodeCode(episode.seasonNumber, episode.episodeNumber)
                val title = episode.name.trim().ifBlank { "Серия ${episode.episodeNumber}" }
                Text(
                    text = "$code · $title",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                formatRuntimeMinutes(episode.runtimeTicks)?.let { duration ->
                    Text(
                        text = duration,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                JellyfinProgressStatus(
                    played = episode.played,
                    fraction = progressFraction(episode),
                    positionText = formatPosition(episode.playbackPositionTicks, episode.runtimeTicks)
                )
                val overview = episode.overview?.trim().orEmpty()
                if (overview.isNotEmpty()) {
                    Text(
                        text = overview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            JellyfinPlayedToggle(
                played = episode.played,
                marking = marking,
                onClick = onTogglePlayed
            )
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = "Смотреть",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun JellyfinPoster(
    session: JellyfinSession,
    itemId: String,
    imageTag: String?,
    fallbackLabel: String,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    val posterModifier = modifier.size(width = 56.dp, height = 80.dp).clip(shape)
    val model = remember(session.baseUrl, session.accessToken, itemId, imageTag) {
        imageTag?.takeIf { it.isNotBlank() }?.let { tag ->
            JellyfinApi.imageUrl(
                session = session,
                itemId = itemId,
                tag = tag,
                maxHeight = 360
            )
        }
    }
    if (model != null) {
        KinoshkaAsyncImage(
            model = model,
            contentDescription = null,
            modifier = posterModifier,
            contentScale = ContentScale.Crop
        )
    } else {
        Box(
            modifier = posterModifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = fallbackLabel.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun JellyfinPlayedToggle(
    played: Boolean,
    marking: Boolean,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        enabled = !marking
    ) {
        if (marking) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
        } else {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = if (played) {
                    "Отметить непросмотренным"
                } else {
                    "Отметить просмотренным"
                },
                tint = if (played) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                }
            )
        }
    }
}

@Composable
private fun JellyfinProgressStatus(
    played: Boolean,
    fraction: Float?,
    positionText: String?
) {
    val label = jellyfinProgressLabel(played, fraction, positionText) ?: return
    if (played) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary
        )
        return
    }
    val value = fraction?.coerceIn(0f, 1f) ?: return
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        LinearProgressIndicator(
            progress = { value },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(99.dp)),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            drawStopIndicator = {}
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun JellyfinActionErrorBanner(message: String, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            TextButton(onClick = onDismiss) {
                Text("Скрыть")
            }
        }
    }
}

@Composable
private fun JellyfinErrorCard(message: String, onRetry: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Button(
                onClick = onRetry,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Повторить")
            }
        }
    }
}

@Composable
private fun JellyfinLoadingRow(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(24.dp),
            strokeWidth = 2.dp
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun JellyfinEmptyState(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

// --- Чистые помощники ----------------------------------------------------------------------

private suspend fun <T> jellyfinCall(block: suspend () -> JellyfinOutcome<T>): JellyfinOutcome<T> =
    try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        JellyfinOutcome.Failure(SourceErrorCode.UNKNOWN, null, e.javaClass.simpleName)
    }

internal fun jellyfinServerUserLabel(session: JellyfinSession): String {
    val server = session.serverName.trim().ifBlank { session.baseUrl.trim() }
    val user = session.userName.trim()
    return if (user.isBlank()) server else "$server · $user"
}

internal fun jellyfinTypeLabel(type: JellyfinItemType): String = when (type) {
    JellyfinItemType.MOVIE -> "Фильм"
    JellyfinItemType.SERIES -> "Сериал"
    JellyfinItemType.EPISODE -> "Серия"
    JellyfinItemType.SEASON -> "Сезон"
    JellyfinItemType.OTHER -> "Медиа"
}

internal fun formatEpisodeCode(seasonNumber: Int, episodeNumber: Int): String =
    String.format(Locale.US, "S%02dE%02d", seasonNumber, episodeNumber)

internal fun formatRuntimeMinutes(runtimeTicks: Long?): String? {
    val ticks = runtimeTicks ?: return null
    if (ticks <= 0L) return null
    val totalSeconds = ticks / 10_000_000L
    if (totalSeconds <= 0L) return null
    val minutes = (totalSeconds + 30L) / 60L
    if (minutes <= 0L) return null
    return "$minutes мин"
}

/**
 * Есть ли следующая страница каталога: при известном `totalCount` — пока
 * загружено меньше, иначе — если последняя страница была полной (`limit`).
 * Пустая страница всегда завершает пагинацию.
 */
internal fun jellyfinHasMore(
    loadedCount: Int,
    totalCount: Int?,
    lastPageSize: Int,
    limit: Int = JELLYFIN_PAGE_SIZE
): Boolean {
    if (lastPageSize <= 0) return false
    if (totalCount != null) return loadedCount < totalCount
    return lastPageSize >= limit
}

/**
 * Подпись прогресса для строки каталога/эпизода: «Просмотрено» для
 * отмеченного элемента, иначе «Прогресс N%» (+ позиция, если есть).
 * null — прогресса нет, строку не показываем.
 */
internal fun jellyfinProgressLabel(
    played: Boolean,
    fraction: Float?,
    positionText: String?
): String? {
    if (played) return "Просмотрено"
    val value = fraction ?: return null
    if (value <= 0f) return null
    val percent = (value * 100f).roundToInt().coerceIn(0, 100)
    return buildString {
        append("Прогресс ")
        append(percent)
        append('%')
        if (!positionText.isNullOrBlank()) {
            append(" · ")
            append(positionText)
        }
    }
}

/**
 * Человекочитаемый текст ошибки Jellyfin без URL, токенов и пароля.
 * [isAuth] выбирает формулировки для экрана входа (401 → «Неверный логин или пароль»).
 */
internal fun jellyfinErrorMessage(failure: JellyfinOutcome.Failure, isAuth: Boolean): String {
    val status = failure.httpStatus
    val code = failure.code
    if (isAuth) {
        return when {
            status == 401 || code == SourceErrorCode.AUTH_REQUIRED ->
                "Неверный логин или пароль"
            status == 403 || code == SourceErrorCode.ACCESS_DENIED ->
                "Доступ запрещён. Проверьте логин и права пользователя"
            status == 404 ->
                "Сервер Jellyfin не найден по этому адресу"
            status == 429 || code == SourceErrorCode.HTTP_RATE_LIMIT ->
                "Слишком много попыток входа. Попробуйте позже"
            (status != null && status in 500..599) || code == SourceErrorCode.HTTP_SERVER_ERROR ->
                "Ошибка сервера Jellyfin. Попробуйте позже"
            code == SourceErrorCode.CONNECTION_TIMEOUT || code == SourceErrorCode.READ_TIMEOUT ->
                "Сервер не отвечает. Проверьте адрес и что устройство в той же сети"
            code == SourceErrorCode.DNS_FAILURE ->
                "Не удалось найти сервер. Проверьте адрес"
            code == SourceErrorCode.NETWORK_UNAVAILABLE ->
                "Нет связи с сервером. Проверьте сеть и адрес"
            code == SourceErrorCode.PARSE_FAILED ->
                "Сервер вернул неожиданный ответ. Проверьте, что это Jellyfin"
            else ->
                "Не удалось войти. Проверьте адрес сервера и данные входа"
        }
    }
    return when {
        status == 401 || code == SourceErrorCode.AUTH_REQUIRED ->
            "Сессия истекла. Выйдите из аккаунта и войдите снова"
        status == 403 || code == SourceErrorCode.ACCESS_DENIED ->
            "Нет доступа к медиатеке"
        status == 404 ->
            "Не найдено на сервере"
        status == 429 || code == SourceErrorCode.HTTP_RATE_LIMIT ->
            "Сервер временно ограничил запросы. Попробуйте позже"
        (status != null && status in 500..599) || code == SourceErrorCode.HTTP_SERVER_ERROR ->
            "Ошибка сервера Jellyfin. Попробуйте позже"
        code == SourceErrorCode.CONNECTION_TIMEOUT || code == SourceErrorCode.READ_TIMEOUT ->
            "Сервер не отвечает. Проверьте подключение к сети"
        code == SourceErrorCode.DNS_FAILURE ->
            "Не удалось найти сервер. Проверьте адрес"
        code == SourceErrorCode.NETWORK_UNAVAILABLE ->
            "Нет связи с сервером. Проверьте сеть"
        code == SourceErrorCode.PARSE_FAILED ->
            "Не удалось разобрать ответ сервера"
        else ->
            "Не удалось загрузить данные с сервера. Попробуйте ещё раз"
    }
}
