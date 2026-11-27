package hd.kinoshka.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import hd.kinoshka.app.R
import hd.kinoshka.app.data.cloud.CloudBackupManager
import hd.kinoshka.app.data.download.DownloadPhase
import hd.kinoshka.app.data.download.EpisodeDownloadManager
import hd.kinoshka.app.data.local.AnixartAuthState
import hd.kinoshka.app.data.local.CloudSyncConfig
import hd.kinoshka.app.data.local.CloudSyncType
import hd.kinoshka.app.data.local.ShikimoriAuthState
import hd.kinoshka.app.data.local.UserFilmStatus
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import hd.kinoshka.app.ui.platform.rememberReduceMotion
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Мобильный профиль после редизайна: компактная шапка, «Продолжить просмотр»,
 * один блок статистики с переключателем Кино/Аниме, аккаунты строками и
 * сворачиваемые резервные копии. Диалоги и лаунчеры остаются в [ProfileScreen].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfileScreenContent(
    avatar: String,
    library: List<LibraryUiItem>,
    shikimoriAuthState: ShikimoriAuthState,
    anixartAuthState: AnixartAuthState,
    rutrackerLoggedIn: Boolean,
    rutrackerUser: String?,
    anixartImportProgress: AnixartImportProgress?,
    settingsEntries: List<SettingsSearchEntry>,
    showBack: Boolean,
    onBack: () -> Unit,
    showDownloads: Boolean,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSettingsEntry: ((SettingsSearchEntry) -> Unit)?,
    onOpenAbout: () -> Unit,
    onOpenTitle: (Int) -> Unit,
    onAvatarClick: () -> Unit,
    onRefresh: () -> Unit,
    isRefreshing: Boolean,
    onOpenLibraryStatus: (UserFilmStatus, Boolean) -> Unit,
    onLoginShikimori: () -> Unit,
    onLoginAnixart: () -> Unit,
    onLoginRutracker: () -> Unit,
    onLogoutShikimori: () -> Unit,
    onLogoutAnixart: () -> Unit,
    onLogoutRutracker: () -> Unit,
    cloudConfig: CloudSyncConfig,
    cloudStatus: CloudBackupManager.SyncStatus,
    onConnectYandex: () -> Unit,
    onConnectWebDav: () -> Unit,
    onDisconnectCloud: () -> Unit,
    onUploadCloud: () -> Unit,
    onRestoreCloud: () -> Unit,
    onAutoSyncChanged: (Boolean) -> Unit,
    onExportFile: () -> Unit,
    onImportFile: () -> Unit,
    appVersion: String,
    sectionBottomPadding: Dp
) {
    var query by rememberSaveable { mutableStateOf("") }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var dataExpanded by rememberSaveable { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val watchTime = remember(library) { library.calcWatchTime() }
    val streak = remember(library) { library.calcWatchStreak() }
    val rating = remember(library) { library.calcRatingSummary() }
    val animeItems = remember(library) { library.filter { it.kinopoiskId >= ANIME_ID_OFFSET } }
    val filmItems = remember(library) { library.filter { it.kinopoiskId < ANIME_ID_OFFSET } }

    // 0 — пользователь ещё не выбирал вкладку: следуем за составом библиотеки.
    // 1 — аниме, 2 — фильмы. Int вместо Boolean? — безопаснее для rememberSaveable.
    var selectedLibraryType by rememberSaveable { mutableIntStateOf(0) }
    val effectiveAnime = when (selectedLibraryType) {
        1 -> true
        2 -> false
        else -> animeItems.size >= filmItems.size
    }

    var activityDays by rememberSaveable { mutableIntStateOf(14) }
    val activity = remember(library, activityDays) { library.buildActivityDays(activityDays) }
    val continueItems = remember(library) { library.continueWatching(limit = 8) }

    val sectionKeys = remember(continueItems.isNotEmpty()) {
        buildList {
            add("hero")
            if (continueItems.isNotEmpty()) add("continue")
            add("stats")
            add("accounts")
            add("data")
            add("about")
        }
    }

    fun closeSearch() {
        query = ""
        searchExpanded = false
        focusManager.clearFocus()
    }

    fun scrollToSection(key: String) {
        closeSearch()
        scope.launch {
            // Даём списку перестроиться после выхода из поиска.
            delay(120)
            val index = sectionKeys.indexOf(key)
            if (index >= 0) listState.animateScrollToItem(index)
        }
    }

    LaunchedEffect(searchExpanded) {
        if (searchExpanded) {
            // Поле появляется в этой же композиции: даём узлу прикрепиться.
            delay(60)
            focusRequester.requestFocus()
        }
    }

    val isSearching = query.isNotBlank()
    LaunchedEffect(isSearching) {
        if (isSearching) listState.scrollToItem(0)
    }
    val settingsMatches = remember(query, settingsEntries) {
        if (query.isBlank()) {
            emptyList()
        } else {
            settingsEntries.filter {
                matchesSearchQuery(query, it.title, it.subtitle, it.keywords)
            }
        }
    }
    val libraryMatches = remember(query, library) {
        if (query.isBlank()) {
            emptyList()
        } else {
            library
                .filter {
                    matchesSearchQuery(
                        query,
                        it.title,
                        it.subtitle.orEmpty(),
                        it.releaseYear?.toString().orEmpty()
                    )
                }
                .take(6)
        }
    }
    val profileMatches = if (query.isBlank()) {
        emptyList()
    } else {
        listOf(
            ProfileSearchEntry(
                title = "Сменить фото",
                subtitle = "Аватар профиля",
                keywords = "аватар фото профиля изменить",
                icon = Icons.Filled.Edit
            ) {
                closeSearch()
                onAvatarClick()
            },
            ProfileSearchEntry(
                title = "Аккаунты",
                subtitle = "Shikimori, Anixart, Rutracker",
                keywords = "аккаунт вход выход выйти shikimori anixart rutracker синхронизация",
                icon = Icons.Filled.Person
            ) {
                scrollToSection("accounts")
            },
            ProfileSearchEntry(
                title = "Обновить библиотеку",
                subtitle = "Синхронизация Shikimori и Anixart",
                keywords = "обновить обновление синхронизация refresh",
                icon = Icons.Filled.Refresh
            ) {
                closeSearch()
                onRefresh()
            },
            ProfileSearchEntry(
                title = "Данные и копии",
                subtitle = "Облако, экспорт и импорт",
                keywords = "резервная копия облако экспорт импорт бэкап яндекс webdav",
                icon = Icons.Rounded.Cloud
            ) {
                dataExpanded = true
                scrollToSection("data")
            },
            ProfileSearchEntry(
                title = "Настройки",
                subtitle = "Тема, источники, плеер",
                keywords = "настройки тема источники плеер прокси",
                icon = Icons.Filled.Settings
            ) {
                closeSearch()
                onOpenSettings()
            },
            ProfileSearchEntry(
                title = "О приложении",
                subtitle = "Версия и ссылки",
                keywords = "о приложении версия обновление ссылки",
                icon = Icons.Filled.Info
            ) {
                closeSearch()
                onOpenAbout()
            }
        ).filter { matchesSearchQuery(query, it.title, it.subtitle, it.keywords) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        ProfileTopBar(
            query = query,
            onQueryChange = { query = it },
            searchExpanded = searchExpanded,
            onSearchExpandedChange = { expanded ->
                if (expanded) searchExpanded = true else closeSearch()
            },
            focusRequester = focusRequester,
            showBack = showBack,
            onBack = onBack,
            showDownloads = showDownloads,
            onOpenDownloads = onOpenDownloads,
            onOpenSettings = onOpenSettings
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .profileTopFadingEdge(listState)
                .imePadding(),
            contentPadding = PaddingValues(
                start = 16.dp,
                top = 4.dp,
                end = 16.dp,
                bottom = 16.dp + sectionBottomPadding
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (isSearching) {
                item(key = "search_results") {
                    ProfileSearchResults(
                        query = query,
                        settingsMatches = settingsMatches,
                        libraryMatches = libraryMatches,
                        profileMatches = profileMatches,
                        onOpenSettingsEntry = { entry ->
                            closeSearch()
                            onOpenSettingsEntry?.invoke(entry) ?: onOpenSettings()
                        },
                        onOpenSettings = {
                            closeSearch()
                            onOpenSettings()
                        },
                        onOpenTitle = { id ->
                            closeSearch()
                            onOpenTitle(id)
                        },
                    )
                }
            } else {
                item(key = "hero") {
                    CompactProfileHero(
                        avatar = avatar,
                        name = profileName(shikimoriAuthState, anixartAuthState),
                        shikimori = shikimoriAuthState,
                        anixart = anixartAuthState,
                        rutrackerLoggedIn = rutrackerLoggedIn,
                        libraryCount = library.size,
                        episodes = watchTime.episodes,
                        watchMinutes = watchTime.totalMinutes,
                        onAvatarClick = onAvatarClick,
                    )
                }
                if (continueItems.isNotEmpty()) {
                    item(key = "continue") {
                        ContinueWatchingSection(
                            items = continueItems,
                            onOpenTitle = onOpenTitle
                        )
                    }
                }
                item(key = "stats") {
                    LibraryStatsCard(
                        animeItems = animeItems,
                        filmItems = filmItems,
                        selectedAnime = effectiveAnime,
                        onSelectedAnimeChange = { selected ->
                            selectedLibraryType = if (selected) 1 else 2
                        },
                        onOpenLibraryStatus = onOpenLibraryStatus,
                        activity = activity,
                        activityDays = activityDays,
                        onActivityDaysChange = { activityDays = it },
                        streak = streak,
                        rating = rating,
                    )
                }
                item(key = "accounts") {
                    AccountsCard(
                        shikimori = shikimoriAuthState,
                        anixart = anixartAuthState,
                        rutrackerLoggedIn = rutrackerLoggedIn,
                        rutrackerUser = rutrackerUser,
                        anixartImportProgress = anixartImportProgress,
                        onLoginShikimori = onLoginShikimori,
                        onLoginAnixart = onLoginAnixart,
                        onLoginRutracker = onLoginRutracker,
                        onLogoutShikimori = onLogoutShikimori,
                        onLogoutAnixart = onLogoutAnixart,
                        onLogoutRutracker = onLogoutRutracker,
                    )
                }
                item(key = "data") {
                    DataBackupCard(
                        config = cloudConfig,
                        status = cloudStatus,
                        expanded = dataExpanded,
                        onExpandedChange = { dataExpanded = it },
                        onConnectYandex = onConnectYandex,
                        onConnectWebDav = onConnectWebDav,
                        onDisconnect = onDisconnectCloud,
                        onUpload = onUploadCloud,
                        onRestore = onRestoreCloud,
                        onAutoSyncChanged = onAutoSyncChanged,
                        onExportFile = onExportFile,
                        onImportFile = onImportFile,
                    )
                }
                item(key = "about") {
                    ProfileAboutFooter(
                        appVersion = appVersion,
                        onOpenAbout = onOpenAbout,
                    )
                }
            }
        }
    }
}

private data class AccountChipData(val label: String, val brandRes: Int)

private data class ProfileSearchEntry(
    val title: String,
    val subtitle: String,
    val keywords: String,
    val icon: ImageVector,
    val onClick: () -> Unit
)

private enum class AccountTarget { SHIKIMORI, ANIXART, RUTRACKER }

private fun profileName(
    shikimori: ShikimoriAuthState,
    anixart: AnixartAuthState
): String {
    if (shikimori.isLoggedIn) {
        return shikimori.nickname?.takeIf { it.isNotBlank() } ?: "Пользователь Shikimori"
    }
    if (anixart.isLoggedIn) {
        return anixart.nickname?.takeIf { it.isNotBlank() } ?: "Пользователь Anixart"
    }
    return "Пользователь Kinoshka"
}

private fun hasAvatarImage(avatar: String): Boolean =
    avatar.startsWith("content://") || avatar.startsWith("file:") || avatar.startsWith("http")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactProfileHero(
    avatar: String,
    name: String,
    shikimori: ShikimoriAuthState,
    anixart: AnixartAuthState,
    rutrackerLoggedIn: Boolean,
    libraryCount: Int,
    episodes: Long,
    watchMinutes: Long,
    onAvatarClick: () -> Unit,
) {
    val chips = buildList {
        if (shikimori.isLoggedIn) {
            add(AccountChipData(label = "Shikimori", brandRes = R.drawable.ic_src_shikimori))
        }
        if (anixart.isLoggedIn) {
            add(AccountChipData(label = "Anixart", brandRes = R.drawable.ic_src_anixart))
        }
        if (rutrackerLoggedIn) {
            add(AccountChipData(label = "Rutracker", brandRes = R.drawable.ic_src_rutracker))
        }
    }

    ProfileCard() {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            ProfileAvatar(avatar = avatar, onClick = onAvatarClick)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (chips.isEmpty()) {
                    Text(
                        text = "Локальный профиль",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        chips.forEach { chip ->
                            AccountChip(chip)
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HeroMetric(
                value = libraryCount.toString(),
                label = "тайтлов",
                modifier = Modifier.weight(1f)
            )
            HeroMetric(
                value = episodes.toString(),
                label = "эпизодов",
                modifier = Modifier.weight(1f)
            )
            HeroMetric(
                value = if (watchMinutes > 0) "≈ ${formatWatchTime(watchMinutes)}" else "—",
                label = "просмотра",
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun ProfileAvatar(avatar: String, onClick: () -> Unit) {
    Box(contentAlignment = Alignment.BottomEnd) {
        Surface(
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize()
            ) {
                if (hasAvatarImage(avatar)) {
                    KinoshkaAsyncImage(
                        model = avatar,
                        contentDescription = "Сменить фото профиля",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().clip(CircleShape)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = "Сменить фото профиля",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(34.dp)
                    )
                }
            }
        }
        Surface(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Filled.Edit,
                    contentDescription = "Сменить фото профиля",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }
}

@Composable
private fun AccountChip(chip: AccountChipData) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Image(
                painter = painterResource(chip.brandRes),
                contentDescription = null,
                modifier = Modifier.size(14.dp).clip(CircleShape)
            )
            Text(
                text = chip.label,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 128.dp)
            )
        }
    }
}

@Composable
private fun HeroMetric(value: String, label: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ContinueWatchingSection(
    items: List<LibraryUiItem>,
    onOpenTitle: (Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Продолжить просмотр",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${items.size}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(items, key = { it.kinopoiskId }) { item ->
                ContinueWatchingCard(item = item, onOpenTitle = onOpenTitle)
            }
        }
    }
}

@Composable
private fun ContinueWatchingCard(item: LibraryUiItem, onOpenTitle: (Int) -> Unit) {
    val watched = (item.watchedEpisodes ?: 0).coerceAtLeast(0)
    val total = (item.totalEpisodes ?: 0).coerceAtLeast(0)
    val progress = if (total > 0) (watched.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val episodeLabel = when {
        total > 0 -> "$watched / $total эп."
        watched > 0 -> "$watched эп."
        else -> "Продолжить"
    }

    Column(
        modifier = Modifier
            .width(104.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { onOpenTitle(item.kinopoiskId) }
            .semantics(mergeDescendants = true) {
                contentDescription = "${item.title}, $episodeLabel"
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(146.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
        ) {
            KinoshkaAsyncImage(
                model = item.posterUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.82f)
                            )
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = episodeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (total > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color.White.copy(alpha = 0.3f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(2.dp))
                                .background(Color.White)
                        )
                    }
                }
            }
        }
        Text(
            text = item.title,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 2.dp, top = 6.dp, end = 2.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryStatsCard(
    animeItems: List<LibraryUiItem>,
    filmItems: List<LibraryUiItem>,
    selectedAnime: Boolean,
    onSelectedAnimeChange: (Boolean) -> Unit,
    onOpenLibraryStatus: (UserFilmStatus, Boolean) -> Unit,
    activity: List<ActivityDay>,
    activityDays: Int,
    onActivityDaysChange: (Int) -> Unit,
    streak: Int,
    rating: RatingSummary,
) {
    val items = if (selectedAnime) animeItems else filmItems
    ProfileCard() {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Библиотека",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "${animeItems.size} аниме · ${filmItems.size} фильмов",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (animeItems.isNotEmpty() || filmItems.isNotEmpty()) {
                LibraryTypeToggle(
                    animeCount = animeItems.size,
                    filmCount = filmItems.size,
                    selectedAnime = selectedAnime,
                    onSelected = onSelectedAnimeChange
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        if (animeItems.isEmpty() && filmItems.isEmpty()) {
            EmptyLibraryBlock(bothEmpty = true, isAnime = true)
            return@ProfileCard
        }
        if (items.isEmpty()) {
            EmptyLibraryBlock(bothEmpty = false, isAnime = selectedAnime)
        } else {
            LibraryStatusBar(
                items = items,
                onStatusClick = { status -> onOpenLibraryStatus(status, selectedAnime) }
            )
        }
        if (rating.count > 0) {
            Spacer(modifier = Modifier.height(10.dp))
            RatingLine(rating)
        }
        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Активность",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            if (streak >= 2) {
                StreakChip(streak)
            }
            ActivityRangeToggle(
                selectedDays = activityDays,
                onSelected = onActivityDaysChange
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        ActivityBars(
            values = activity.map { it.label to it.count },
            chartHeight = 92.dp,
            labelEvery = when {
                activityDays <= 14 -> 1
                activityDays <= 21 -> 2
                else -> 3
            }
        )
    }
}

@Composable
private fun LibraryTypeToggle(
    animeCount: Int,
    filmCount: Int,
    selectedAnime: Boolean,
    onSelected: (Boolean) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            TypeToggleItem(
                label = "Аниме $animeCount",
                selected = selectedAnime,
                onClick = { onSelected(true) }
            )
            TypeToggleItem(
                label = "Фильмы $filmCount",
                selected = !selectedAnime,
                onClick = { onSelected(false) }
            )
        }
    }
}

@Composable
private fun TypeToggleItem(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(9.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        contentColor = if (selected) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun ActivityRangeToggle(selectedDays: Int, onSelected: (Int) -> Unit) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(modifier = Modifier.padding(2.dp)) {
            listOf(7, 14, 30).forEach { days ->
                val selected = days == selectedDays
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSelected(days) },
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    contentColor = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                ) {
                    Text(
                        text = "$days",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryStatusBar(
    items: List<LibraryUiItem>,
    onStatusClick: (UserFilmStatus) -> Unit
) {
    val total = items.size
    if (total == 0) return
    val segments = remember(items) { items.statusSegments() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(12.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        segments.forEach { segment ->
            Box(
                modifier = Modifier
                    .weight(segment.count.toFloat() / total)
                    .fillMaxHeight()
                    .background(Color(segment.colorArgb))
            )
        }
    }
    Spacer(modifier = Modifier.height(6.dp))
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        segments.forEach { segment ->
            val status = segment.status
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .then(
                        if (status != null) {
                            Modifier.clickable { onStatusClick(status) }
                        } else {
                            Modifier
                        }
                    )
                    .semantics {
                        contentDescription = "${segment.label}: ${segment.count}"
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Color(segment.colorArgb))
                )
                Text(
                    text = segment.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                Text(
                    text = "${segment.count}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun RatingLine(rating: RatingSummary) {
    if (rating.count <= 0) {
        Text(
            text = "Оценок пока нет",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Star,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = "Средняя оценка ${formatRating(rating.average)} · ${rating.count} " +
                pluralRu(rating.count.toLong(), "оценка", "оценки", "оценок"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun formatRating(value: Double): String =
    String.format(Locale.getDefault(), "%.1f", value)

@Composable
private fun StreakChip(streak: Int) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xFFEF8E3C).copy(alpha = 0.15f)
    ) {
        Text(
            text = formatStreak(streak),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFFEF8E3C),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun EmptyLibraryBlock(bothEmpty: Boolean, isAnime: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = if (isAnime) Icons.Filled.SmartToy else Icons.Filled.Movie,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(26.dp)
        )
        Text(
            text = if (bothEmpty) "Библиотека пуста"
            else if (isAnime) "В списке аниме пока пусто"
            else "В списке фильмов пока пусто",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = if (bothEmpty) {
                "Добавьте тайтл из каталога — статусы, оценки и активность появятся здесь."
            } else {
                "Переключитесь на другой список или добавьте тайтл из каталога."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun AccountsCard(
    shikimori: ShikimoriAuthState,
    anixart: AnixartAuthState,
    rutrackerLoggedIn: Boolean,
    rutrackerUser: String?,
    anixartImportProgress: AnixartImportProgress?,
    onLoginShikimori: () -> Unit,
    onLoginAnixart: () -> Unit,
    onLoginRutracker: () -> Unit,
    onLogoutShikimori: () -> Unit,
    onLogoutAnixart: () -> Unit,
    onLogoutRutracker: () -> Unit,
) {
    var logoutTarget by remember { mutableStateOf<AccountTarget?>(null) }

    Column {
        ProfileCard() {
            Text(
                text = "Аккаунты",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Синхронизация и доступы",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            AccountRow(
                brandRes = R.drawable.ic_src_shikimori,
                title = "Shikimori",
                subtitle = if (shikimori.isLoggedIn) {
                    shikimori.nickname?.takeIf { it.isNotBlank() } ?: "Подключено"
                } else {
                    "Списки, оценки и прогресс"
                },
                connected = shikimori.isLoggedIn,
                actionLabel = if (shikimori.isLoggedIn) "Выйти" else "Войти",
                onAction = {
                    if (shikimori.isLoggedIn) {
                        logoutTarget = AccountTarget.SHIKIMORI
                    } else {
                        onLoginShikimori()
                    }
                }
            )
            HorizontalDivider(
                modifier = Modifier.padding(start = 48.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
            )
            AccountRow(
                brandRes = R.drawable.ic_src_anixart,
                title = "Anixart",
                subtitle = if (anixart.isLoggedIn) {
                    anixart.nickname?.takeIf { it.isNotBlank() } ?: "Подключено"
                } else {
                    "Списки и статусы"
                },
                connected = anixart.isLoggedIn,
                actionLabel = if (anixart.isLoggedIn) "Выйти" else "Войти",
                onAction = {
                    if (anixart.isLoggedIn) {
                        logoutTarget = AccountTarget.ANIXART
                    } else {
                        onLoginAnixart()
                    }
                }
            )
            if (anixartImportProgress != null) {
                Spacer(modifier = Modifier.height(8.dp))
                AnixartImportProgressCard(progress = anixartImportProgress)
            }
            HorizontalDivider(
                modifier = Modifier.padding(start = 48.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
            )
            AccountRow(
                brandRes = R.drawable.ic_src_rutracker,
                title = "Rutracker",
                subtitle = if (rutrackerLoggedIn) {
                    rutrackerUser?.takeIf { it.isNotBlank() } ?: "Подключено"
                } else {
                    "Торренты и раздачи"
                },
                connected = rutrackerLoggedIn,
                actionLabel = if (rutrackerLoggedIn) "Выйти" else "Войти",
                onAction = {
                    if (rutrackerLoggedIn) {
                        logoutTarget = AccountTarget.RUTRACKER
                    } else {
                        onLoginRutracker()
                    }
                }
            )
        }

        logoutTarget?.let { target ->
            val (title, message) = when (target) {
                AccountTarget.SHIKIMORI -> "Выйти из Shikimori?" to
                    "Списки и прогресс останутся на устройстве, но синхронизация остановится."
                AccountTarget.ANIXART -> "Выйти из Anixart?" to
                    "Списки останутся на устройстве, синхронизация с Anixart остановится."
                AccountTarget.RUTRACKER -> "Выйти из Rutracker?" to
                    "Сохранённая кука сессии будет удалена."
            }
            AlertDialog(
                onDismissRequest = { logoutTarget = null },
                title = { Text(title) },
                text = { Text(message) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            logoutTarget = null
                            when (target) {
                                AccountTarget.SHIKIMORI -> onLogoutShikimori()
                                AccountTarget.ANIXART -> onLogoutAnixart()
                                AccountTarget.RUTRACKER -> onLogoutRutracker()
                            }
                        }
                    ) { Text("Выйти") }
                },
                dismissButton = {
                    TextButton(onClick = { logoutTarget = null }) { Text("Отмена") }
                }
            )
        }
    }
}

@Composable
private fun AccountRow(
    brandRes: Int,
    title: String,
    subtitle: String,
    connected: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            modifier = Modifier.size(36.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Box(contentAlignment = Alignment.Center) {
                Image(
                    painter = painterResource(brandRes),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp).clip(CircleShape)
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Surface(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onAction),
            shape = RoundedCornerShape(12.dp),
            color = if (connected) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                MaterialTheme.colorScheme.primaryContainer
            },
            contentColor = if (connected) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onPrimaryContainer
            }
        ) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun DataBackupCard(
    config: CloudSyncConfig,
    status: CloudBackupManager.SyncStatus,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onConnectYandex: () -> Unit,
    onConnectWebDav: () -> Unit,
    onDisconnect: () -> Unit,
    onUpload: () -> Unit,
    onRestore: () -> Unit,
    onAutoSyncChanged: (Boolean) -> Unit,
    onExportFile: () -> Unit,
    onImportFile: () -> Unit,
) {
    val connected = config.isConnected
    val calm = rememberReduceMotion()
    val summary = when {
        config.type == CloudSyncType.YANDEX -> "Яндекс Диск"
        config.type == CloudSyncType.WEBDAV -> "WebDAV"
        else -> "Не настроено"
    }
    val summaryLine = when {
        connected -> "$summary · подключено"
        config.type == CloudSyncType.NONE -> "Не настроено · облако и файл"
        else -> "$summary · не подключено"
    }
    ProfileCard(contentPadding = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onExpandedChange(!expanded) }
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(36.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Cloud,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Данные и копии",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(
                                if (connected) Color(0xFF4CAF50)
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                    )
                    Text(
                        text = summaryLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowUp
                else Icons.Filled.KeyboardArrowDown,
                contentDescription = if (expanded) "Свернуть" else "Развернуть",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = if (calm) EnterTransition.None
            else expandVertically(animationSpec = tween(200)) + fadeIn(tween(160)),
            exit = if (calm) ExitTransition.None
            else shrinkVertically(animationSpec = tween(180)) + fadeOut(tween(120))
        ) {
            Column(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                when {
                    config.type == CloudSyncType.YANDEX -> CloudConnectedHeader(
                        brandRes = R.drawable.ic_src_yadisk,
                        title = "Яндекс Диск",
                        subtitle = "папка Kinoshka",
                        onDisconnect = onDisconnect
                    )
                    config.type == CloudSyncType.WEBDAV -> CloudConnectedHeader(
                        brandRes = null,
                        title = "WebDAV",
                        subtitle = config.webDavUrl.orEmpty(),
                        onDisconnect = onDisconnect
                    )
                    else -> {
                        PillButton(
                            text = "Подключить Яндекс Диск",
                            primary = true,
                            brandRes = R.drawable.ic_src_yadisk,
                            onClick = onConnectYandex,
                            modifier = Modifier.fillMaxWidth()
                        )
                        PillButton(
                            text = "Подключить WebDAV",
                            primary = false,
                            icon = Icons.Rounded.Cloud,
                            onClick = onConnectWebDav,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                if (connected) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PillButton(
                            text = "Выгрузить",
                            primary = true,
                            enabled = !status.busy,
                            onClick = onUpload,
                            modifier = Modifier.weight(1f)
                        )
                        PillButton(
                            text = "Восстановить",
                            primary = false,
                            enabled = !status.busy,
                            onClick = onRestore,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Автосохранение после просмотра",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(checked = config.autoSync, onCheckedChange = onAutoSyncChanged)
                    }
                    if (status.busy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    CloudStatusLines(status)
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                Text(
                    text = "Резервная копия в файл",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PillButton(
                        text = "Экспорт",
                        primary = false,
                        icon = Icons.Filled.FileDownload,
                        onClick = onExportFile,
                        modifier = Modifier.weight(1f)
                    )
                    PillButton(
                        text = "Импорт",
                        primary = false,
                        icon = Icons.Filled.FileUpload,
                        onClick = onImportFile,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun CloudConnectedHeader(
    brandRes: Int?,
    title: String,
    subtitle: String,
    onDisconnect: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (brandRes != null) {
            Image(
                painter = painterResource(brandRes),
                contentDescription = null,
                modifier = Modifier.size(22.dp).clip(CircleShape)
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Cloud,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Surface(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onDisconnect),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        ) {
            Text(
                text = "Отключить",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun CloudStatusLines(status: CloudBackupManager.SyncStatus) {
    val lastDate = if (status.lastSyncAt > 0) {
        SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(status.lastSyncAt))
    } else {
        null
    }
    val statusLine = buildString {
        lastDate?.let { append("Последняя синхронизация: $it") }
        status.lastResult?.takeIf { it.isNotBlank() }?.let {
            if (isNotEmpty()) append(" • ")
            append(it)
        }
    }
    if (statusLine.isNotBlank()) {
        Text(
            text = statusLine,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    status.message?.takeIf { it.isNotBlank() }?.let { message ->
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = if (message.startsWith("Ошибка")) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
private fun PillButton(
    text: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    brandRes: Int? = null
) {
    Surface(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = if (primary) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (primary) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onSurface
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (brandRes != null) {
                Image(
                    painter = painterResource(brandRes),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp).clip(CircleShape)
                )
                Spacer(modifier = Modifier.width(6.dp))
            } else if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ProfileAboutFooter(
    appVersion: String,
    onOpenAbout: () -> Unit,
) {
    val shape = RoundedCornerShape(24.dp)
    ProfileCard(
        modifier = Modifier
            .clip(shape)
            .clickable(onClick = onOpenAbout)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(36.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "О приложении",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (appVersion.isNotBlank()) "Киношка $appVersion" else "Версия и ссылки",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ProfileSearchResults(
    query: String,
    settingsMatches: List<SettingsSearchEntry>,
    libraryMatches: List<LibraryUiItem>,
    profileMatches: List<ProfileSearchEntry>,
    onOpenSettingsEntry: ((SettingsSearchEntry) -> Unit)?,
    onOpenSettings: () -> Unit,
    onOpenTitle: (Int) -> Unit,
) {
    val hasAny = settingsMatches.isNotEmpty() ||
        libraryMatches.isNotEmpty() ||
        profileMatches.isNotEmpty()
    if (!hasAny) {
        ProfileCard() {
            Text(
                text = "Ничего не найдено",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "По запросу «$query» ничего нет. Попробуйте «тема», «источники», «резервная копия» или название тайтла.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (profileMatches.isNotEmpty()) {
            ProfileCard() {
                SearchGroupTitle("Профиль")
                profileMatches.forEach { entry ->
                    ProfileSearchRow(entry)
                }
            }
        }
        if (libraryMatches.isNotEmpty()) {
            ProfileCard() {
                SearchGroupTitle("Библиотека")
                libraryMatches.forEach { item ->
                    LibrarySearchRow(item = item, onOpenTitle = onOpenTitle)
                }
            }
        }
        if (settingsMatches.isNotEmpty()) {
            ProfileCard() {
                SearchGroupTitle("Настройки")
                settingsMatches.forEach { entry ->
                    SettingsSearchRow(
                        entry = entry,
                        onClick = {
                            onOpenSettingsEntry?.invoke(entry) ?: onOpenSettings()
                        }
                    )
                }
                TextButton(onClick = onOpenSettings) {
                    Text("Открыть все настройки")
                }
            }
        }
    }
}

@Composable
private fun SearchGroupTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(bottom = 2.dp)
    )
}

@Composable
private fun ProfileSearchRow(entry: ProfileSearchEntry) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = entry.onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            modifier = Modifier.size(32.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = entry.icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = entry.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun SettingsSearchRow(entry: SettingsSearchEntry, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = entry.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun LibrarySearchRow(item: LibraryUiItem, onOpenTitle: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onOpenTitle(item.kinopoiskId) }
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        KinoshkaAsyncImage(
            model = item.posterUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(34.dp, 50.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = item.subtitle ?: "Тайтл библиотеки",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun ProfileTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    searchExpanded: Boolean,
    onSearchExpandedChange: (Boolean) -> Unit,
    focusRequester: FocusRequester,
    showBack: Boolean,
    onBack: () -> Unit,
    showDownloads: Boolean,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val downloadTasks by EpisodeDownloadManager.tasks.collectAsState()
    val isDownloading = downloadTasks.values.any {
        it.phase == DownloadPhase.QUEUED ||
            it.phase == DownloadPhase.RESOLVING ||
            it.phase == DownloadPhase.DOWNLOADING
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (searchExpanded) {
            ProfileSearchField(
                query = query,
                onQueryChange = onQueryChange,
                focusRequester = focusRequester,
                modifier = Modifier.weight(1f)
            )
            ProfileTopBarButton(
                description = "Закрыть поиск",
                icon = Icons.Filled.Close,
                onClick = { onSearchExpandedChange(false) }
            )
            return@Row
        }
        if (showBack) {
            ProfileTopBarButton(
                description = "Назад",
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = onBack
            )
        }
        Text(
            text = "Профиль",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        ProfileTopBarButton(
            description = "Поиск",
            icon = Icons.Filled.Search,
            onClick = { onSearchExpandedChange(true) }
        )
        if (showDownloads) {
            ProfileTopBarButton(
                description = "Загрузки",
                onClick = onOpenDownloads,
                containerColor = if (isDownloading) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                contentColor = if (isDownloading) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            ) {
                if (isDownloading) {
                    DownloadingArrowIcon(
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(21.dp)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
        ProfileTopBarButton(
            description = "Настройки",
            icon = Icons.Filled.Settings,
            onClick = onOpenSettings,
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    }
}

@Composable
private fun ProfileTopBarButton(
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    icon: ImageVector? = null,
    content: (@Composable () -> Unit)? = null
) {
    Surface(
        modifier = modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        shadowElevation = 5.dp
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (content != null) {
                content()
            } else if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(21.dp)
                )
            }
        }
    }
}

@Composable
private fun ProfileSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 4.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        text = "Настройки, тайтлы, действия",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Очистить",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(24.dp)
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content
        )
    }
}
