package hd.kinoshka.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.local.UserFilmProfile
import hd.kinoshka.app.ui.screens.SourceBrandIcon
import hd.kinoshka.app.data.local.UserFilmStatus
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.KodikMovieCandidate
import hd.kinoshka.app.data.model.MovieCatalogResult
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MovieEpisodeRef
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.model.MoviePickerResult
import hd.kinoshka.app.data.model.MovieSeriesPlaybackContext
import hd.kinoshka.app.data.model.MovieStreamResult
import hd.kinoshka.app.data.model.PendingMoviePreview
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import hd.kinoshka.app.data.model.SeasonItem
import hd.kinoshka.app.data.model.buildPendingMoviePreview
import hd.kinoshka.app.data.model.canonicalSeriesEpisodes
import hd.kinoshka.app.data.model.pendingMoviePreviewTranslationId
import hd.kinoshka.app.data.model.qualityBadgeLabel
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import hd.kinoshka.app.data.model.qualityRank
import hd.kinoshka.app.data.playback.MovieNativeLauncher
import hd.kinoshka.app.data.playback.SeriesProgressBridge
import hd.kinoshka.app.data.local.FilmixAuthRuntime
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.source.AllohaApi
import hd.kinoshka.app.data.source.FilmixApi
import hd.kinoshka.app.data.source.HostCooldown
import hd.kinoshka.app.data.source.CustomSource
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.WebmasterStreamSources
import hd.kinoshka.app.data.source.HdrezkaApi
import hd.kinoshka.app.data.source.MovieStreamResolver
import hd.kinoshka.app.data.source.PlaybackSources
import hd.kinoshka.app.data.source.RutubeApi
import hd.kinoshka.app.data.source.SourceCircuitBreaker
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceExecutionPolicy
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceRegistry
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import hd.kinoshka.app.ui.platform.rememberKinoPlatformActions
import hd.kinoshka.app.ui.tv.rememberTvLayout
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Страница выбора для фильмов и сериалов — тот же флоу, что у аниме:
 * сезон → серия → озвучка → источник. У фильмов без структуры серий шагов два:
 * озвучка → источник. Плитки повторяют стиль аниме-пикера (Surface-строки,
 * круглая иконка, бейджи озвучек/качества, пометки просмотренного и скачанного).
 *
 * Рисуется как полноэкранный оверлей внутри DetailsScreen (без Dialog — так же, как
 * страница 18+ источников): back-навигацию отдаёт родитель. Загрузка попрогрессивная:
 * Kodik-каталог и прямые разборы (Turbo/VideoCDN/Collaps/Voidboost/Alloha)
 * резолвятся параллельно. Выключенные в настройках источники не запрашиваются,
 * скрытые — не показываются.
 */

/**
 * Цель скачивания из кино-пикера: самодостаточный набор для построения очереди
 * на платформе (Android собирает EpisodeDownloadRequest'ы, резолв ленивый).
 */
data class MovieDownloadTarget(
    val kinopoiskId: Int,
    val displayTitle: String,
    val posterUrl: String?,
    val request: MoviePlaybackRequest,
    val kind: MovieContentKind,
    /** true = вся озвучка (кнопка на строке даба / фильм), false = одна серия. */
    val wholeDub: Boolean,
    val season: Int,
    val number: Int,
    val dubTitle: String,
    val sourceId: String,
    /** Сырой id даба внутри источника (Kodik translationId / ddbb dubId). */
    val translationId: String,
    val isKodik: Boolean,
    val isDirect: Boolean,
    /** Сериалы: кандидаты семейства (Kodik-каталог или прямые per-dub кандидаты). */
    val candidates: List<KodikMovieCandidate> = emptyList(),
    /** Сериалы: серии даба для очереди. */
    val episodes: List<MovieEpisodeRef> = emptyList(),
    /** Фильм Kodik: player-url для HLS-извлечения. */
    val movieUrls: List<String> = emptyList(),
    /** Фильм прямой: готовый CDN-url + заголовки. */
    val directUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val directHeaders: Map<String, String> = emptyMap()
)

/** Состояние загрузки одного источника кино-пикера. */
private sealed interface MovieSourceLoadState {
    data object Loading : MovieSourceLoadState
    data class Ready(val options: List<MoviePickerOption>) : MovieSourceLoadState
    data object Empty : MovieSourceLoadState
    data class Failed(val message: String) : MovieSourceLoadState
}

/** Одна серия/фильм одного даба одного источника. */
private data class MoviePickerEpisode(
    val season: Int,
    val number: Int,
    val title: String?,
    /** Прямой CDN url либо Kodik player-url (требует HLS-извлечения при запуске). */
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val ladder: Map<String, String> = emptyMap(),
    val isKodik: Boolean = false,
    val audioTrackIndex: Int? = null
)

/** Один даб одного источника: набор серий (сериал) или одна строка фильма. */
private data class MoviePickerOption(
    val sourceId: String,
    /** Сырой id даба внутри источника (Kodik translationId / ddbb dubId). */
    val translationId: String,
    val dubTitle: String,
    val episodes: List<MoviePickerEpisode>,
    /** Фильмы (Kodik): все кандидатые player-url даба для перебора при резолве. */
    val movieUrls: List<String> = emptyList()
)

/** Один даб поверх всех источников (строка шага озвучек). */
private data class MovieDubGroup(
    val key: String,
    val title: String,
    val episodeCount: Int,
    /** Человекочитаемые пары «источник + лучшее качество» для строки озвучки. */
    val sourceLabels: List<String>,
    val qualityBadge: String?,
    /** Raw height of the best ladder key (1080 for "1080p", 0 for Auto/unknown).
     *  Keep it separate from the display badge: sorting "FHD" as a number always failed. */
    val bestQualityRank: Int = 0,
    /** true, когда хоть один источник даба отдаёт настоящую лестницу (не голый Auto):
     *  такие дабы поднимаются выше Auto-only строк (мёртвый Collaps-мастер без бейджа
     *  больше не возглавляет список). */
    val hasQuality: Boolean = false,
    /** (lastUsedAt, count) — озвучка из памяти просмотра, как History-бейдж в аниме-пикере. */
    val favoriteRank: Pair<Long, Int> = 0L to 0
)

/** Источник и его лучшее качество для конкретной серии. */
private data class MovieEpisodeSource(
    val sourceId: String,
    val quality: String?
)

private const val MOVIE_SOURCE_TIMEOUT_MS = 30_000L
private const val HDREZKA_SOURCE_TIMEOUT_MS = 45_000L
private const val RUTUBE_SOURCE_TIMEOUT_MS = 25_000L
private const val FILMIX_SOURCE_TIMEOUT_MS = 25_000L
/** Попытки финального резолва: первичная + [SourceExecutionPolicy.MAX_AUTO_RETRIES] повторов. */
private val RESOLVE_MAX_ATTEMPTS = 1 + SourceExecutionPolicy.MAX_AUTO_RETRIES
private const val RESOLVE_RETRY_DELAY_MS = 700L
/** Пауза перед повтором сетевого каталога Kodik, если кандидаты ещё не приехали. */
private const val KODIK_CATALOG_RETRY_MS = 600L
private const val TAG = "MoviePicker"

private fun normalizeDubKey(title: String): String =
    title.trim().lowercase().replace(Regex("[^a-zа-яё0-9]+"), "")

private fun seasonEpisodeKey(season: Int, number: Int): Pair<Int, Int> = season to number

private enum class MovieStep { EPISODE, DUB, SOURCE }

/** Сортировка списка озвучек/источников в кино-пикере. */
private enum class MovieSortMode(val label: String) {
    DEFAULT("По умолчанию"),
    QUALITY("По качеству"),
    EPISODES("Больше серий")
}

/** Компактная кнопка сортировки в стиле «По порядку / Сначала новые» из списка серий. */
@Composable
private fun MovieSortButton(
    current: MovieSortMode,
    onSelect: (MovieSortMode) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { expanded = true },
            contentPadding = PaddingValues(horizontal = 8.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Sort,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(current.label, style = MaterialTheme.typography.labelLarge)
            Icon(
                imageVector = Icons.Default.ArrowDropDown,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            MovieSortMode.entries.forEach { mode ->
                DropdownMenuItem(
                    text = { Text(mode.label) },
                    onClick = {
                        onSelect(mode)
                        expanded = false
                    },
                    leadingIcon = {
                        if (mode == current) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                )
            }
        }
    }
}

private fun steps(index: Int, showEpisodes: Boolean): MovieStep {
    val order = if (showEpisodes) listOf(MovieStep.EPISODE, MovieStep.DUB, MovieStep.SOURCE)
    else listOf(MovieStep.DUB, MovieStep.SOURCE)
    return order.getOrNull(index) ?: order.last()
}

/** True, когда заголовок серии настоящий, а не синтезированный «Серия N». */
private fun hasRealTitle(title: String?, season: Int, number: Int): Boolean {
    val t = title?.trim() ?: return false
    if (t.isEmpty() || t.equals("null", ignoreCase = true)) return false
    if (t == "Серия $number") return false
    if (t.startsWith("Сезон ") && t.endsWith("Серия $number")) return false
    return true
}

@Composable
fun MoviePlaybackSelectionScreen(
    request: MoviePlaybackRequest,
    displayTitle: String,
    isSeries: Boolean,
    profile: UserFilmProfile?,
    seasons: List<SeasonItem> = emptyList(),
    posterUrl: String? = null,
    userStateStore: hd.kinoshka.app.data.local.UserStateStoreBase? = null,
    /** (сезон, серия), скачанные хотя бы в одной озвучке: пассивная пометка на плитках. */
    downloadedEpisodeKeys: Set<Pair<Int, Int>> = emptySet(),
    /** translationId (сырой id даба в источнике) → число скачанных серий. */
    downloadedByTranslation: Map<String, Int> = emptyMap(),
    /** null — кнопки скачивания скрыты (desktop). */
    onDownloadTarget: ((MovieDownloadTarget) -> Unit)? = null,
    onDismissRequest: () -> Unit,
    // Иконка источника: платформа подставляет реальные картинки, по умолчанию —
    // рисованный бейдж. Учитывается раздел «Фильмы».
    sourceIcon: @Composable (sourceId: String, size: Dp) -> Unit =
        { id, size -> SourceBrandIcon(sourceId = id, size = size) },
    /**
     * PENDING_MOVIE host: hand the player a resolver for the exact source/dub/episode the user
     * tapped instead of extracting the stream inline. The picker closes immediately and the
     * player's own loading overlay covers the resolve; null keeps the inline resolve (desktop
     * and cast need the finished stream before they can start). The second argument is the
     * UI-only preview of the tapped row so the player renders the right pills before resolve.
     */
    onDeferredPlay: (((suspend () -> MoviePickerResult?), PendingMoviePreview?) -> Unit)? = null,
    onMovieSelected: (MoviePickerResult) -> Unit
) {
    val scope = rememberCoroutineScope()
    val platformActions = rememberKinoPlatformActions()
    // Настройки источников читаются при каждом открытии страницы — возврат из
    // «Настройки → Источники» сразу виден без перезахода в детали.
    // Учитывается раздел «Фильмы»: выключение в «Аниме»/«18+» сюда не влияет.
    val sourcePrefs by produceState<Pair<Set<String>, Set<String>>?>(
        initialValue = null,
        key1 = request
    ) {
        value = if (userStateStore == null) {
            emptySet<String>() to emptySet<String>()
        } else {
            withContext(Dispatchers.IO) {
                userStateStore.getDisabledSources(hd.kinoshka.app.data.source.SourceCategory.FILMS) to userStateStore.getHiddenSources()
            }
        }
    }
    val prefsReady = sourcePrefs != null
    val disabled = remember(sourcePrefs) { sourcePrefs?.first.orEmpty().map { it.uppercase() }.toSet() }
    val hidden = remember(sourcePrefs) { sourcePrefs?.second.orEmpty().map { it.uppercase() }.toSet() }
    // Свои источники грузятся тем же открытием страницы (дешёвое чтение prefs):
    // выключение для них работает через тот же [disabled]-сет.
    val customSources by produceState<List<CustomSource>>(
        initialValue = emptyList(),
        key1 = request
    ) {
        value = if (userStateStore == null) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) { userStateStore.getCustomSources() }
        }
    }
    val playbackUsage by produceState(hd.kinoshka.app.data.local.PlaybackUsageStats(), request) {
        value = if (userStateStore == null) {
            hd.kinoshka.app.data.local.PlaybackUsageStats()
        } else {
            withContext(Dispatchers.IO) { userStateStore.getPlaybackUsage() }
        }
    }
    var currentStepIndex by remember { mutableIntStateOf(0) }
    var selectedSeason by remember { mutableIntStateOf(0) }
    var selectedEpisodeKey by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var selectedDub by remember { mutableStateOf<MovieDubGroup?>(null) }
    var isResolvingStream by remember { mutableStateOf(false) }
    var resolveError by remember { mutableStateOf<String?>(null) }
    var resolveJob by remember { mutableStateOf<Job?>(null) }
    // Выставляется в onDispose: поздний результат резолва не должен ни открыть плеер,
    // ни показать тост после закрытия пикера.
    var pickerDisposed by remember { mutableStateOf(false) }

    val sourceStatesFlow = remember(request) {
        MutableStateFlow<Map<String, MovieSourceLoadState>>(emptyMap())
    }
    var sourceStates by remember { mutableStateOf<Map<String, MovieSourceLoadState>>(emptyMap()) }
    LaunchedEffect(sourceStatesFlow) {
        sourceStatesFlow.collect { sourceStates = it }
    }

    // Сырые данные для финального резолва/контекста.
    var kodikCandidates by remember { mutableStateOf<List<KodikMovieCandidate>>(emptyList()) }
    var directParses by remember { mutableStateOf<List<DdbbStreamResolver.SourceParse>>(emptyList()) }
    var bulkStarted by remember { mutableStateOf(false) }
    // С каким набором своих отработал последний bulk: свои грузятся асинхронно и часто
    // приезжают ПОСЛЕ первого старта — без перезапуска они висят в Loading вечно
    // (счётчик «8/9» стоит, пока не ткнёшь «Повторить»).
    var bulkCustomsKey by remember(request) { mutableStateOf<String?>(null) }

    val filmCustoms = remember(customSources) {
        customSources.filter {
            it.categories.isEmpty() || hd.kinoshka.app.data.source.SourceCategory.FILMS in it.categories
        }
    }
    val visibleSources = remember(disabled, filmCustoms) {
        (PlaybackSources.MOVIE_IDS + filmCustoms.map { it.id }).filter { it !in disabled }
    }
    // Эти источники грузятся собственными стартерами и не должны помечаться Empty/Failed
    // по завершении bulk-запроса или его таймауту.
    val individuallyLoadedSources = remember {
        setOf(
            PlaybackSources.KODIK,
            PlaybackSources.HDREZKA,
            PlaybackSources.RUTUBE,
            PlaybackSources.FILMIX
        )
    }

    fun applyDirectParses(parses: List<DdbbStreamResolver.SourceParse>) {
        // Merge by provider instead of replacing: bulk, HDRezka and Rutube finish
        // independently, and a late single-provider result must not drop the others from the
        // resolver snapshot.
        val replaced = parses.map { it.sourceName }.toSet()
        directParses = directParses.filterNot { it.sourceName in replaced } + parses
        val bySource = parses.groupBy { parse ->
            PlaybackSources.ddbbSourceNameToId(parse.sourceName) ?: parse.sourceName.uppercase()
        }
        sourceStatesFlow.update { current ->
            var next = current
            for ((sourceId, list) in bySource) {
                // Неизвестные ddbb-типы показываем как есть (сырым именем): реестр
                // пополняется отдельно, терять рабочие провайдеры нельзя.
                if (sourceId in disabled) continue
                if (next[sourceId] is MovieSourceLoadState.Ready) continue
                val options = list.flatMap { optionsFromParse(it, isSeries) }
                next = next + (sourceId to if (options.isEmpty()) MovieSourceLoadState.Empty else MovieSourceLoadState.Ready(options))
            }
            for (sourceId in visibleSources) {
                if (sourceId in individuallyLoadedSources) continue
                // bulk дождался ВСЕХ разборов: источника без парса в выдаче нет —
                // висящий Loading обязан стать Empty, иначе счётчик «n/8» стоит вечно.
                val state = next[sourceId]
                if (state is MovieSourceLoadState.Loading || state == null) {
                    next = next + (sourceId to MovieSourceLoadState.Empty)
                }
            }
            next
        }
    }

    fun applyDirectParsePartial(parse: DdbbStreamResolver.SourceParse) {
        val sourceId = PlaybackSources.ddbbSourceNameToId(parse.sourceName) ?: parse.sourceName.uppercase()
        if (sourceId in disabled) return
        val options = optionsFromParse(parse, isSeries)
        // The visible rows and the resolver snapshot must advance together: allSettled can
        // flip when the LAST partial source arrives, before startBulk() stores the full list.
        // A tap in that window used to resolve with an empty stale snapshot and fail.
        directParses = directParses.filterNot { it.sourceName == parse.sourceName } + parse
        sourceStatesFlow.update { current ->
            if (current[sourceId] is MovieSourceLoadState.Ready) current
            else current + (
                sourceId to if (options.isEmpty()) MovieSourceLoadState.Empty
                else MovieSourceLoadState.Ready(options)
            )
        }
    }

    fun startBulk() {
        if (bulkStarted) return
        bulkStarted = true
        scope.launch {
            val parses = withTimeoutOrNull(MOVIE_SOURCE_TIMEOUT_MS + 5_000L) {
                scope.async(Dispatchers.IO) {
                    DdbbStreamResolver.fetchSourceParses(
                        request.kinopoiskId ?: 0,
                        disabledIds = disabled,
                        imdbId = request.imdbId,
                        customSources = filmCustoms,
                        isSeries = isSeries,
                        onParse = { parse -> applyDirectParsePartial(parse) }
                    )
                }.await()
            }
            if (parses == null) {
                // Таймаут bulk-запроса: висящие Loading помечаем провалом, повтор — по кнопке.
                sourceStatesFlow.update { current ->
                    var next = current
                    for (sourceId in visibleSources) {
                        if (sourceId !in individuallyLoadedSources &&
                            next[sourceId] is MovieSourceLoadState.Loading
                        ) {
                            next = next + (sourceId to MovieSourceLoadState.Failed("Превышено время ожидания"))
                        }
                    }
                    next
                }
                bulkStarted = false
                return@launch
            }
            if (parses.isNotEmpty()) {
                val merged = DdbbStreamResolver.mergeSourceParses(parses)
                if ((merged.tracks.isNotEmpty() || merged.voiceRows.isNotEmpty()) && (request.kinopoiskId ?: 0) > 0) {
                    DdbbStreamResolver.registerTurboCatalog(
                        request.kinopoiskId ?: 0,
                        merged.headers,
                        DdbbStreamResolver.TurboSerialParse(merged.tracks, merged.ladders),
                        merged.voiceRows,
                        merged.headersByUrl
                    )
                }
            }
            applyDirectParses(parses)
        }
    }

    /** HDRezka идёт отдельным запросом: ему нужны названия из [request], а не только kp. */
    fun startHdrezka() {
        if (PlaybackSources.HDREZKA !in visibleSources) return
        if (sourceStatesFlow.value[PlaybackSources.HDREZKA] is MovieSourceLoadState.Loading) return
        sourceStatesFlow.update { it + (PlaybackSources.HDREZKA to MovieSourceLoadState.Loading) }
        scope.launch {
            // Свой лимит: поиск + Anubis + тайтл + до 60 ajax за сериями дольше bulk.
            val parse = withTimeoutOrNull(HDREZKA_SOURCE_TIMEOUT_MS) {
                scope.async(Dispatchers.IO) { HdrezkaApi.resolve(request) }.await()
            }
            if (parse != null) {
                applyDirectParses(listOf(parse))
            } else {
                sourceStatesFlow.update { current ->
                    if (current[PlaybackSources.HDREZKA] is MovieSourceLoadState.Ready) current
                    else current + (PlaybackSources.HDREZKA to MovieSourceLoadState.Empty)
                }
            }
        }
    }

    /** Rutube needs the title/year from [request]; the public search API has no KP lookup. */
    fun startRutube() {
        if (PlaybackSources.RUTUBE !in visibleSources) return
        if (sourceStatesFlow.value[PlaybackSources.RUTUBE] is MovieSourceLoadState.Loading) return
        sourceStatesFlow.update { it + (PlaybackSources.RUTUBE to MovieSourceLoadState.Loading) }
        scope.launch {
            val parse = withTimeoutOrNull(RUTUBE_SOURCE_TIMEOUT_MS) {
                scope.async(Dispatchers.IO) { RutubeApi.resolve(request) }.await()
            }
            if (parse != null) {
                applyDirectParses(listOf(parse))
            } else {
                sourceStatesFlow.update { current ->
                    if (current[PlaybackSources.RUTUBE] is MovieSourceLoadState.Ready) current
                    else current + (PlaybackSources.RUTUBE to MovieSourceLoadState.Empty)
                }
            }
        }
    }

    /**
     * Filmix требует привязанный аккаунт: без токена источник сразу Empty, без сети.
     * С токеном — отдельный поиск/резолв по названию, как у Rutube/HDRezka.
     */
    fun startFilmix() {
        if (PlaybackSources.FILMIX !in visibleSources) return
        if (sourceStatesFlow.value[PlaybackSources.FILMIX] is MovieSourceLoadState.Loading) return
        val auth = FilmixAuthRuntime.state()
        val token = auth.token?.trim().orEmpty()
        if (!auth.isLoggedIn || token.isEmpty()) {
            sourceStatesFlow.update { current ->
                if (current[PlaybackSources.FILMIX] is MovieSourceLoadState.Ready) current
                else current + (PlaybackSources.FILMIX to MovieSourceLoadState.Empty)
            }
            return
        }
        sourceStatesFlow.update { it + (PlaybackSources.FILMIX to MovieSourceLoadState.Loading) }
        scope.launch {
            val parse = withTimeoutOrNull(FILMIX_SOURCE_TIMEOUT_MS) {
                scope.async(Dispatchers.IO) { FilmixApi.resolve(request, token) }.await()
            }
            if (parse != null) {
                applyDirectParses(listOf(parse))
            } else {
                sourceStatesFlow.update { current ->
                    if (current[PlaybackSources.FILMIX] is MovieSourceLoadState.Ready) current
                    else current + (PlaybackSources.FILMIX to MovieSourceLoadState.Empty)
                }
            }
        }
    }

    fun startKodik() {
        if (PlaybackSources.KODIK !in visibleSources) return
        if (sourceStatesFlow.value[PlaybackSources.KODIK] is MovieSourceLoadState.Loading) return
        sourceStatesFlow.update { it + (PlaybackSources.KODIK to MovieSourceLoadState.Loading) }
        scope.launch {
            // Таймаут не отменяет сам фетч: каталог кэшируется, повтор бьёт в кэш.
            val deferred = scope.async(Dispatchers.IO) { loadKodikOptions(request) }
            val loaded = withTimeoutOrNull(MOVIE_SOURCE_TIMEOUT_MS) { deferred.await() }
            if (loaded != null) kodikCandidates = loaded.second
            val newState = when {
                loaded == null -> MovieSourceLoadState.Failed("Превышено время ожидания")
                loaded.first.isEmpty() -> MovieSourceLoadState.Empty
                else -> MovieSourceLoadState.Ready(loaded.first)
            }
            sourceStatesFlow.update { current ->
                if (current[PlaybackSources.KODIK] is MovieSourceLoadState.Ready) current
                else current + (PlaybackSources.KODIK to newState)
            }
        }
    }

    /** Запуск ещё не загруженных источников — первое открытие и «Повторить». */
    fun startPendingSources() {
        visibleSources.forEach { id ->
            val state = sourceStatesFlow.value[id]
            if (state is MovieSourceLoadState.Loading || state is MovieSourceLoadState.Ready) return@forEach
            if (id == PlaybackSources.KODIK) startKodik()
            else if (id == PlaybackSources.HDREZKA) startHdrezka()
            else if (id == PlaybackSources.RUTUBE) startRutube()
            else if (id == PlaybackSources.FILMIX) startFilmix()
            else {
                sourceStatesFlow.update { it + (id to MovieSourceLoadState.Loading) }
                startBulk()
            }
        }
    }

    fun retrySource(sourceId: String) {
        // Ручной повтор обязан реально сходить в сеть: иначе после смены Wi-Fi/VPN
        // хост ещё 90 секунд числился «мёртвым» и источник не возвращался.
        HostCooldown.reset()
        // Явный повтор возвращает доверие источнику и снимает открытый предохранитель.
        SourceCircuitBreaker.reset(sourceId)
        if (sourceId == PlaybackSources.KODIK) {
            // startKodik игнорирует Loading — сбрасываем состояние перед повтором.
            sourceStatesFlow.update { it - sourceId }
            startKodik()
        } else if (sourceId == PlaybackSources.HDREZKA) {
            sourceStatesFlow.update { it - sourceId }
            startHdrezka()
        } else if (sourceId == PlaybackSources.RUTUBE) {
            sourceStatesFlow.update { it - sourceId }
            startRutube()
        } else if (sourceId == PlaybackSources.FILMIX) {
            sourceStatesFlow.update { it - sourceId }
            startFilmix()
        } else if (sourceId == PlaybackSources.ALLOHA) {
            // The catalog caches protected iframes for 10 min; an explicit retry must
            // re-harvest a fresh signed URL instead of replaying the dead one.
            AllohaApi.evict(request.kinopoiskId ?: 0)
            DdbbStreamResolver.evictAllohaHarvestCache()
            bulkStarted = false
            sourceStatesFlow.update { it - sourceId }
            startBulk()
        } else {
            bulkStarted = false
            sourceStatesFlow.update { it + (sourceId to MovieSourceLoadState.Loading) }
            startBulk()
        }
    }

    LaunchedEffect(request, prefsReady, filmCustoms) {
        if (!prefsReady) return@LaunchedEffect
        // Новый фильм/новый заход — свежая попытка всех хостов. 3-минутный cooldown
        // переживал включение VPN и источники выглядели «пропавшими».
        HostCooldown.reset()
        // Помечаем Loading сразу, чтобы страница не мигала пустотой. Kodik и HDRezka
        // грузятся собственными стартерами (они сами ставят Loading + guard от повтора):
        // предмаркировка здесь глушила их guard, и загрузка не стартовала вообще.
        sourceStatesFlow.update { current ->
            var next = current
            for (id in visibleSources) {
                if (id in individuallyLoadedSources) {
                    continue
                }
                if (next[id] == null) next = next + (id to MovieSourceLoadState.Loading)
            }
            next
        }
        startKodik()
        startHdrezka()
        startRutube()
        startFilmix()
        val customIds = filmCustoms.map { it.id }
        if (!bulkStarted || bulkCustomsKey != customIds.joinToString()) {
            bulkStarted = false
            bulkCustomsKey = customIds.joinToString()
            startBulk()
        }
    }

    val allOptions = remember(sourceStates, hidden) {
        sourceStates.entries
            .filter { (id, _) -> id.uppercase() !in hidden }
            .flatMap { (id, state) ->
                (state as? MovieSourceLoadState.Ready)?.options.orEmpty().map { it.copy(sourceId = id.uppercase()) }
            }
    }
    val dubMediaKey = request.kinopoiskId?.takeIf { it > 0 }?.let { "kp:$it" }
    fun movieDubRank(title: String): Pair<Long, Int> {
        val key = MovieNativeLauncher.splitDubTrack(title).first.trim().lowercase()
        val entry = dubMediaKey?.let { playbackUsage.titleDubs["$it|$key"] } ?: playbackUsage.dubs[key]
        return (entry?.lastUsedAt ?: 0L) to (entry?.count ?: 0)
    }
    val dubGroups = remember(allOptions, playbackUsage, dubMediaKey) {
        allOptions.groupBy { normalizeDubKey(it.dubTitle) }.map { (key, variants) ->
            val bestTitle = variants.maxByOrNull { it.episodes.size }?.dubTitle?.trim().orEmpty()
            val qualityKeys = variants.flatMap { it.episodes }.flatMap { it.ladder.keys }
            val bestQuality = qualityKeys.maxByOrNull { qualityRank(it) }
            val bestQualityRank = qualityKeys.maxOfOrNull { qualityRank(it) } ?: 0
            val sourceLabels = variants.groupBy { it.sourceId }
                .entries
                .sortedBy { sourceRankForPicker(it.key) }
                .map { (sourceId, opts) ->
                    val quality = opts.flatMap { it.episodes }.flatMap { it.ladder.keys }
                        .maxByOrNull { qualityRank(it) }
                    listOfNotNull(
                        PlaybackSources.displayName(sourceId),
                        qualityBadgeLabel(quality)
                    ).joinToString(" ")
                }
            MovieDubGroup(
                key = key,
                title = bestTitle.ifBlank { "Озвучка" },
                episodeCount = variants.maxOf { it.episodes.size },
                sourceLabels = sourceLabels,
                qualityBadge = qualityBadgeLabel(bestQuality),
                bestQualityRank = bestQualityRank,
                hasQuality = variants.any { opt ->
                    opt.episodes.any { ep -> ep.ladder.keys.any { q -> !q.equals("Auto", ignoreCase = true) } }
                },
                favoriteRank = variants.fold(0L to 0) { best, variant ->
                    val rank = movieDubRank(variant.dubTitle)
                    if (rank.first > best.first || (rank.first == best.first && rank.second > best.second)) rank else best
                }
            )
        }.sortedWith(
            compareByDescending<MovieDubGroup> { it.favoriteRank.first }
                .thenByDescending { it.favoriteRank.second }
                .thenByDescending { it.episodeCount }
                .thenByDescending { it.hasQuality }
                .thenBy { it.title.lowercase() }
        )
    }

    // Last voiceover used for this title: the Continue card starts with it instead of asking
    // the user to repeat the dub choice.
    val resumeDubGroup: MovieDubGroup? = remember(dubGroups, playbackUsage, request.kinopoiskId) {
        val kp = request.kinopoiskId ?: return@remember null
        val favorite = playbackUsage.favoriteTitleDubKey("kp:$kp") ?: return@remember null
        dubGroups.firstOrNull { group ->
            hd.kinoshka.app.data.playback.MovieNativeLauncher
                .splitDubTrack(group.title).first.trim().lowercase() == favorite
        }
    }

    val mergedSeasons = remember(allOptions) {
        allOptions.flatMap { it.episodes }.map { it.season }.distinct().sorted()
    }
    val mergedEpisodes = remember(allOptions, selectedSeason) {
        allOptions.flatMap { it.episodes }
            .filter { if (selectedSeason > 0) it.season == selectedSeason else true }
            .groupBy { seasonEpisodeKey(it.season, it.number) }
            .map { (_, list) -> list.firstOrNull { hasRealTitle(it.title, it.season, it.number) } ?: list.first() }
            .sortedWith(compareBy({ it.season }, { it.number }))
    }
    // Серия → сколько дабов её несут (бейдж «N озв.») и лучшее качество (бейдж FHD/HD).
    val episodeDubCounts = remember(allOptions, selectedSeason) {
        allOptions.flatMap { opt ->
            opt.episodes
                .filter { if (selectedSeason > 0) it.season == selectedSeason else true }
                .map { seasonEpisodeKey(it.season, it.number) to normalizeDubKey(opt.dubTitle) }
        }.groupBy({ it.first }, { it.second })
            .mapValues { (_, dubs) -> dubs.distinct().size }
    }
    val episodeBestQuality = remember(allOptions, selectedSeason) {
        allOptions.flatMap { it.episodes }
            .filter { if (selectedSeason > 0) it.season == selectedSeason else true }
            .groupBy { seasonEpisodeKey(it.season, it.number) }
            .mapValues { (_, list) ->
                list.flatMap { it.ladder.keys }.maxByOrNull { q -> q.removeSuffix("p").toIntOrNull() ?: -1 }
            }
    }
    // Серия → какие источники её отдают и с каким качеством: в плитке серии это честнее,
    // чем просто «N озвучек».
    val episodeSources = remember(allOptions, selectedSeason) {
        val byKey = LinkedHashMap<Pair<Int, Int>, LinkedHashMap<String, MovieEpisodeSource>>()
        allOptions.forEach { opt ->
            opt.episodes
                .filter { if (selectedSeason > 0) it.season == selectedSeason else true }
                .forEach { ep ->
                    val key = seasonEpisodeKey(ep.season, ep.number)
                    val quality = qualityBadgeLabel(
                        ep.ladder.keys.maxByOrNull { q -> q.removeSuffix("p").toIntOrNull() ?: -1 }
                    )
                    byKey.getOrPut(key) { LinkedHashMap() }
                        .putIfAbsent(opt.sourceId, MovieEpisodeSource(opt.sourceId, quality))
                }
        }
        byKey.mapValues { (_, sources) ->
            sources.values.sortedBy { sourceRankForPicker(it.sourceId) }
        }
    }
    val hasSeriesStructure = remember(allOptions) {
        allOptions.flatMap { it.episodes }.map { seasonEpisodeKey(it.season, it.number) }.distinct().size > 1
    }
    val showEpisodes = isSeries && hasSeriesStructure
    val totalSteps = if (showEpisodes) 3 else 2

    val progressKp = request.kinopoiskId ?: 0
    var episodeProgress by remember(progressKp) {
        mutableStateOf<Map<Pair<Int, Int>, Float>>(emptyMap())
    }
    LaunchedEffect(progressKp) {
        if (progressKp > 0) {
            episodeProgress = SeriesProgressBridge.provider?.invoke(progressKp).orEmpty()
        }
    }

    LaunchedEffect(mergedSeasons, profile, episodeProgress) {
        if (mergedSeasons.isEmpty()) return@LaunchedEffect
        val progressSeason = episodeProgress
            .filterValues { it >= 0.05f && it < 0.8f }
            .maxByOrNull { it.key.first * 1000 + it.key.second }
            ?.key?.first
        val wanted = progressSeason
            ?: profile?.takeIf { it.status != UserFilmStatus.COMPLETED }
                ?.watchedSeasons?.takeIf { it > 0 }
        selectedSeason = when {
            selectedSeason in mergedSeasons -> selectedSeason
            wanted != null && wanted in mergedSeasons -> wanted
            1 in mergedSeasons -> 1
            else -> mergedSeasons.first()
        }
    }

    val resumeEpisode: Pair<Int, Int>? = remember(allOptions, profile, showEpisodes, episodeProgress) {
        if (!showEpisodes) return@remember null
        val keys = allOptions.flatMap { it.episodes }.map { seasonEpisodeKey(it.season, it.number) }.toSet()
        if (keys.isEmpty()) return@remember null
        // A partially watched episode is the most precise "continue" target.
        val partial = episodeProgress
            .filterKeys { it in keys }
            .filterValues { it >= 0.05f && it < 0.8f }
            .maxByOrNull { it.key.first * 1000 + it.key.second }
            ?.key
        if (partial != null) return@remember partial
        val completed = profile?.status == UserFilmStatus.COMPLETED
        val wS = if (!completed) profile?.watchedSeasons?.takeIf { it > 0 } else null
        val wE = if (!completed) profile?.watchedEpisodes?.takeIf { it > 0 } else null
        if (wS != null && wE != null) {
            val sameSeason = keys.filter { it.first == wS }.sortedBy { it.second }
            sameSeason.firstOrNull { it.second >= wE } ?: sameSeason.firstOrNull()
            ?: keys.sortedWith(compareBy({ it.first }, { it.second })).firstOrNull()
        } else null
    }

    val visibleDubs = remember(dubGroups, allOptions, selectedEpisodeKey) {
        if (selectedEpisodeKey == null) dubGroups
        else dubGroups.filter { dub ->
            allOptions.any { opt ->
                normalizeDubKey(opt.dubTitle) == dub.key &&
                    opt.episodes.any { seasonEpisodeKey(it.season, it.number) == selectedEpisodeKey }
            }
        }
    }

    // A single voiceover needs no choice page: pick it and jump straight to the source step.
    // For series this runs after the episode is chosen, so the episode step is never skipped.
    val autoStep = steps(currentStepIndex, showEpisodes)
    LaunchedEffect(prefsReady, autoStep, visibleDubs.size, allOptions.size, selectedEpisodeKey) {
        if (!prefsReady) return@LaunchedEffect
        if (autoStep == MovieStep.DUB && visibleDubs.size == 1 && allOptions.isNotEmpty()) {
            selectedDub = visibleDubs.first()
            currentStepIndex += 1
        }
    }

    fun optionsForDub(dub: MovieDubGroup): List<MoviePickerOption> {
        val episodeFilter = selectedEpisodeKey
        return allOptions.filter { normalizeDubKey(it.dubTitle) == dub.key }
            .filter { opt ->
                episodeFilter == null || opt.episodes.any { seasonEpisodeKey(it.season, it.number) == episodeFilter }
            }
            // Один и тот же даб одного источника может прийти из двух разборов
            // (ddbb-эмбед Collaps + стендалон Collaps): схлопываем в одну строку,
            // иначе LazyColumn падает на дубле ключа.
            .groupBy { it.sourceId to it.translationId }
            .map { (_, opts) ->
                opts.reduce { acc, o ->
                    acc.copy(
                        episodes = (acc.episodes + o.episodes)
                            .distinctBy { seasonEpisodeKey(it.season, it.number) },
                        movieUrls = (acc.movieUrls + o.movieUrls).distinct()
                    )
                }
            }
    }

    /** Лучшая опция даба для скачивания целиком: больше серий, затем приоритет источника. */
    fun bestOptionForDub(dub: MovieDubGroup): MoviePickerOption? =
        optionsForDub(dub).maxWithOrNull(
            compareBy<MoviePickerOption> { it.episodes.size }.thenBy { -sourceRankForPicker(it.sourceId) }
        )

    fun downloadTargetFor(
        option: MoviePickerOption,
        season: Int,
        number: Int,
        wholeDub: Boolean
    ): MovieDownloadTarget {
        val kpId = request.kinopoiskId ?: 0
        return if (option.sourceId == PlaybackSources.KODIK) {
            if (showEpisodes) {
                MovieDownloadTarget(
                    kinopoiskId = kpId, displayTitle = displayTitle, posterUrl = posterUrl,
                    request = request, kind = MovieContentKind.SERIES, wholeDub = wholeDub,
                    season = season, number = number,
                    dubTitle = option.dubTitle, sourceId = option.sourceId, translationId = option.translationId,
                    isKodik = true, isDirect = false,
                    candidates = kodikCandidates,
                    episodes = option.episodes.map { MovieEpisodeRef(it.season, it.number, it.title, it.url) }
                )
            } else {
                MovieDownloadTarget(
                    kinopoiskId = kpId, displayTitle = displayTitle, posterUrl = posterUrl,
                    request = request, kind = MovieContentKind.MOVIE, wholeDub = true,
                    season = 1, number = 1,
                    dubTitle = option.dubTitle, sourceId = option.sourceId, translationId = option.translationId,
                    isKodik = true, isDirect = false,
                    movieUrls = option.movieUrls
                )
            }
        } else {
            if (showEpisodes) {
                val merged = DdbbStreamResolver.mergeSourceParses(
                    directParses.sortedBy { DdbbStreamResolver.sourceRank(it.sourceName) }
                )
                MovieDownloadTarget(
                    kinopoiskId = kpId, displayTitle = displayTitle, posterUrl = posterUrl,
                    request = request, kind = MovieContentKind.SERIES, wholeDub = wholeDub,
                    season = season, number = number,
                    dubTitle = option.dubTitle, sourceId = option.sourceId, translationId = option.translationId,
                    isKodik = false, isDirect = true,
                    candidates = directSeriesCandidates(directParses, displayTitle, request),
                    episodes = option.episodes.map { MovieEpisodeRef(it.season, it.number, it.title, it.url) },
                    directHeaders = merged.headers
                )
            } else {
                val url = option.movieUrls.firstOrNull() ?: option.episodes.firstOrNull()?.url.orEmpty()
                val ep = option.episodes.firstOrNull { it.url == url }
                MovieDownloadTarget(
                    kinopoiskId = kpId, displayTitle = displayTitle, posterUrl = posterUrl,
                    request = request, kind = MovieContentKind.MOVIE, wholeDub = true,
                    season = 1, number = 1,
                    dubTitle = option.dubTitle, sourceId = option.sourceId, translationId = option.translationId,
                    isKodik = false, isDirect = true,
                    directUrl = url,
                    headers = ep?.headers ?: DdbbStreamResolver.directHeaders(kpId, url)
                )
            }
        }
    }

    val allSettled = prefsReady && visibleSources.all {
        val s = sourceStates[it]
        s is MovieSourceLoadState.Ready || s is MovieSourceLoadState.Empty || s is MovieSourceLoadState.Failed
    }

    // Быстрый тап «Смотреть → серия → озвучка → источник» случается до того, как
    // догрузились каталог Kodik и разборы ddbb. Каждая попытка резолва обязана читать
    // актуальное состояние, а не снимок момента тапа.
    val latestRequest = rememberUpdatedState(request)
    val latestAllSettled = rememberUpdatedState(allSettled)
    val latestKodikCandidates = rememberUpdatedState(kodikCandidates)
    val latestDirectParses = rememberUpdatedState(directParses)
    val latestAllOptions = rememberUpdatedState(allOptions)

    // Уход с пикера (назад/крестик/успешный выбор) отменяет резолв: поздний результат
    // не должен ни открыть плеер, ни показать тост уже после закрытия экрана.
    DisposableEffect(Unit) {
        onDispose {
            pickerDisposed = true
            resolveJob?.cancel()
        }
    }

    /**
     * Extraction for one tapped row, including transient retry and same-episode fallback.
     * Extracted from [resolveAndPlay] so a PENDING host can run it inside the player after
     * the picker has already closed. All inputs are plain snapshots: the picker leaves the
     * composition before the resolver answers, so nothing here may read Compose state.
     */
    suspend fun resolvePickWithRetries(
        request: MoviePlaybackRequest,
        kodikCandidates: List<KodikMovieCandidate>,
        directParses: List<DdbbStreamResolver.SourceParse>,
        allOptions: List<MoviePickerOption>,
        settled: Boolean,
        option: MoviePickerOption,
        season: Int,
        number: Int,
    ): MoviePickerResult? {
        var result: MoviePickerResult? = null
        var attempt = 0
        while (result == null && attempt < RESOLVE_MAX_ATTEMPTS) {
            attempt++
            result = withContext(Dispatchers.IO) {
                resolveMoviePick(
                    request = request,
                    displayTitle = displayTitle,
                    isSeries = showEpisodes,
                    option = option,
                    season = season,
                    number = number,
                    kodikCandidates = kodikCandidates,
                    directParses = directParses,
                    allOptions = allOptions,
                    profile = profile,
                    // A retry after a failed load must not replay the cached
                    // signed userplay URL: that token is already dead.
                    forceAllohaRefresh = attempt > 1
                )
            }
            if (result != null) break
            // Недогруженные источники успеют доехать между попытками; на
            // устаканенных данных даём один шанс транзиентной ошибке провайдера.
            val retry = attempt < RESOLVE_MAX_ATTEMPTS && (!settled || attempt < 2)
            if (!retry) break
            KLog.w(
                TAG,
                "Pick resolve attempt $attempt returned null (settled=$settled, " +
                    "kodik=${kodikCandidates.size}, direct=${directParses.size}), " +
                    "retrying in ${RESOLVE_RETRY_DELAY_MS}ms"
            )
            delay(RESOLVE_RETRY_DELAY_MS)
        }
        // The chosen row can be a single dead provider (expired Alloha token,
        // lazy VideoHub link removed upstream). Try the other playable rows of
        // the same episode before declaring that no stream exists. Open circuit
        // breakers are excluded from automatic fallback; at most
        // [SourceExecutionPolicy.MAX_AUTO_FALLBACK_ATTEMPTS] alternatives are tried.
        if (result == null) {
            val fallbackOptions = allOptions
                .asSequence()
                .filter { candidate -> candidate !== option }
                .filter { candidate ->
                    if (showEpisodes) {
                        candidate.episodes.any { it.season == season && it.number == number } ||
                            candidate.episodes.isEmpty()
                    } else {
                        candidate.movieUrls.isNotEmpty() || candidate.episodes.isNotEmpty()
                    }
                }
                .sortedWith(
                    compareBy(
                        { it.sourceId == option.sourceId },
                        { sourceRankForPicker(it.sourceId) }
                    )
                )
                .filter { candidate ->
                    if (SourceExecutionPolicy.canAutoFallback(candidate.sourceId)) {
                        true
                    } else {
                        val reason = if (SourceRegistry.descriptor(candidate.sourceId) == null) {
                            "unknown source"
                        } else {
                            "circuit breaker open"
                        }
                        KLog.i(TAG, "Pick fallback: skip ${candidate.sourceId} ($reason)")
                        false
                    }
                }
                .take(SourceExecutionPolicy.MAX_AUTO_FALLBACK_ATTEMPTS)
                .toList()
            for (fallback in fallbackOptions) {
                KLog.w(
                    TAG,
                    "Pick fallback: ${option.sourceId}/${option.dubTitle} failed, " +
                        "trying ${fallback.sourceId}/${fallback.dubTitle}"
                )
                result = withContext(Dispatchers.IO) {
                    resolveMoviePick(
                        request = request,
                        displayTitle = displayTitle,
                        isSeries = showEpisodes,
                        option = fallback,
                        season = season,
                        number = number,
                        kodikCandidates = kodikCandidates,
                        directParses = directParses,
                        allOptions = allOptions,
                        profile = profile,
                        forceAllohaRefresh = true
                    )
                }
                if (result != null) break
            }
        }
        return result
    }

    fun resolveAndPlay(option: MoviePickerOption, season: Int, number: Int) {
        // Двойной тап по строке источника: первый резолв уже идёт и сам откроет плеер.
        if (isResolvingStream) return
        // Ручной выбор — явное доверие источнику: снимаем открытый предохранитель.
        SourceCircuitBreaker.reset(option.sourceId)
        resolveError = null
        isResolvingStream = true
        resolveJob?.cancel()
        resolveJob = scope.launch {
            // Одна попытка на пользовательское действие: внутренние retry/fallback
            // внутри resolvePickWithRetries не создают новых отчётов.
            val attempt = PlaybackAttemptRuntime.start(option.sourceId, engine = "MPV")
            val resolveStartMs = System.currentTimeMillis()
            var handedOff = false
            try {
                val resolved = resolvePickWithRetries(
                    request = latestRequest.value,
                    kodikCandidates = latestKodikCandidates.value,
                    directParses = latestDirectParses.value,
                    allOptions = latestAllOptions.value,
                    settled = latestAllSettled.value,
                    option = option,
                    season = season,
                    number = number,
                )
                val elapsedMs = (System.currentTimeMillis() - resolveStartMs).coerceAtLeast(0L)
                if (pickerDisposed) {
                    if (!attempt.isFinished) attempt.finish(PlaybackAttemptOutcome.CANCELLED)
                    return@launch
                }
                if (resolved != null) {
                    attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
                    if (!resolved.sourceId.equals(attempt.sourceId, ignoreCase = true)) {
                        // Внутренний fallback выбрал другую строку/источник.
                        runCatching { attempt.markFallback(attempt.sourceId) }
                    }
                    PlaybackAttemptRuntime.handoff(attempt)
                    handedOff = true
                    onMovieSelected(resolved)
                    onDismissRequest()
                } else {
                    // Ошибку показываем только после последней попытки.
                    attempt.stage(
                        SourceStageResult.failed(
                            SourceStage.STREAM_RESOLVE,
                            elapsedMs,
                            SourceFailure(
                                attempt.sourceId,
                                SourceStage.STREAM_RESOLVE,
                                SourceErrorCode.STREAM_UNAVAILABLE
                            )
                        )
                    )
                    attempt.finish(PlaybackAttemptOutcome.FAILED)
                    resolveError = "Не удалось получить видеопоток"
                    platformActions.showToast("Не удалось получить видеопоток")
                }
            } catch (e: CancellationException) {
                if (!handedOff && !attempt.isFinished) attempt.finish(PlaybackAttemptOutcome.CANCELLED)
                throw e
            } catch (e: Exception) {
                if (!handedOff && !attempt.isFinished) {
                    try {
                        val elapsedMs = (System.currentTimeMillis() - resolveStartMs).coerceAtLeast(0L)
                        val failure = PlaybackAttemptRuntime.failureFor(
                            attempt.sourceId,
                            SourceStage.STREAM_RESOLVE,
                            e
                        )
                        attempt.stage(
                            SourceStageResult.failed(SourceStage.STREAM_RESOLVE, elapsedMs, failure)
                        )
                        attempt.finish(PlaybackAttemptOutcome.FAILED)
                    } catch (cancel: CancellationException) {
                        if (!attempt.isFinished) attempt.finish(PlaybackAttemptOutcome.CANCELLED)
                        throw cancel
                    }
                }
                if (!pickerDisposed) {
                    resolveError = "Ошибка при запуске плеера: ${e.message}"
                    KLog.w(TAG, "resolveAndPlay failed", e)
                    platformActions.showToast("Ошибка при запуске плеера")
                }
            } finally {
                isResolvingStream = false
                resolveJob = null
            }
        }
    }

    fun launchOrResolve(option: MoviePickerOption, season: Int, number: Int, ignoreDeferred: Boolean = false) {
        // Двойной тап по строке источника: первый резолв уже идёт.
        if (isResolvingStream) return
        val deferredHost = if (ignoreDeferred) null else onDeferredPlay
        if (deferredHost != null) {
            // Ручной выбор — явное доверие источнику: снимаем открытый предохранитель.
            SourceCircuitBreaker.reset(option.sourceId)
            // Snapshot before dismissal: the picker's source states stop updating once the
            // player replaces this screen, and the resolver must see the data the user tapped.
            val requestSnapshot = latestRequest.value
            val candidatesSnapshot = latestKodikCandidates.value
            val parsesSnapshot = latestDirectParses.value
            val optionsSnapshot = latestAllOptions.value
            val settledSnapshot = latestAllSettled.value
            val preview = pendingPreviewForOption(option, season, number, showEpisodes)
            deferredHost(
                {
                    resolvePickWithRetries(
                        request = requestSnapshot,
                        kodikCandidates = candidatesSnapshot,
                        directParses = parsesSnapshot,
                        allOptions = optionsSnapshot,
                        settled = settledSnapshot,
                        option = option,
                        season = season,
                        number = number,
                    )
                },
                preview
            )
            resolveError = null
            onDismissRequest()
            return
        }
        resolveAndPlay(option, season, number)
    }

    /**
     * Debug bridge hook: when a scripted launch requested a source, wait for the real catalog
     * to settle and then run the same [launchOrResolve] a tapped row uses. Inert unless the
     * debug bridge explicitly queued a request.
     */
    LaunchedEffect(allSettled, allOptions, request.kinopoiskId) {
        val auto = hd.kinoshka.app.data.diagnostics.MoviePickerDebug.pending ?: return@LaunchedEffect
        if (auto.kinopoiskId != request.kinopoiskId) return@LaunchedEffect
        if (!allSettled) return@LaunchedEffect
        val option = allOptions
            .filter { it.sourceId.equals(auto.sourceId, ignoreCase = true) }
            .firstOrNull { opt ->
                auto.dubTitle == null || opt.dubTitle.contains(auto.dubTitle, ignoreCase = true)
            }
        if (option == null) {
            hd.kinoshka.app.data.diagnostics.MoviePickerDebug.clear()
            hd.kinoshka.app.data.diagnostics.MoviePickerDebug.report(
                "no ${auto.sourceId} option (loaded=${allOptions.map { it.sourceId }.distinct()})"
            )
            return@LaunchedEffect
        }
        val season = option.episodes.firstOrNull { it.number == auto.episode }?.season
            ?: option.episodes.firstOrNull()?.season
            ?: 1
        val number = option.episodes.firstOrNull { it.season == season && it.number == auto.episode }?.number
            ?: option.episodes.firstOrNull { it.season == season }?.number
            ?: 1
        hd.kinoshka.app.data.diagnostics.MoviePickerDebug.clear()
        hd.kinoshka.app.data.diagnostics.MoviePickerDebug.report(
            "picked ${option.sourceId} '${option.dubTitle}' S${season}E$number" +
                if (auto.forceDirect) " (direct launch)" else ""
        )
        launchOrResolve(option, season, number, ignoreDeferred = auto.forceDirect)
    }

    fun handleBack() {
        if (currentStepIndex > 0) {
            val previousIndex = currentStepIndex - 1
            val previousStep = steps(previousIndex, showEpisodes)
            if (previousStep == MovieStep.DUB && visibleDubs.size == 1) {
                // The single-dub page was skipped automatically: go to the step before it.
                selectedDub = visibleDubs.firstOrNull()
                val beforeDub = previousIndex - 1
                if (beforeDub < 0) {
                    onDismissRequest()
                } else {
                    currentStepIndex = beforeDub
                    when (steps(beforeDub, showEpisodes)) {
                        MovieStep.EPISODE -> selectedEpisodeKey = null
                        MovieStep.DUB -> selectedDub = null
                        MovieStep.SOURCE -> Unit
                    }
                }
            } else {
                currentStepIndex = previousIndex
                when (previousStep) {
                    MovieStep.EPISODE -> selectedEpisodeKey = null
                    MovieStep.DUB -> selectedDub = null
                    MovieStep.SOURCE -> Unit
                }
            }
        } else {
            onDismissRequest()
        }
    }

    val isLoadingSources = !allSettled
    // Once at least one source has rows, the picker is usable: keep the remaining lookups
    // running in the background but stop showing a global "loading N/M" bar.
    val hasReadySources = sourceStates.values.any { it is MovieSourceLoadState.Ready }
    val errorMessage = if (allSettled && allOptions.isEmpty()) {
        when {
            visibleSources.isEmpty() -> "Все источники выключены — включите их в настройках."
            hidden.isNotEmpty() -> "Источники скрыты в настройках — включите их отображение."
            else -> "Не удалось найти видео для этого тайтла."
        }
    } else null

    // Android TV: пульт без стартового фокуса мёртв — Compose сам фокус не ставит,
    // и стрелки ничего не двигают (пикер открывался в «лимбо»). Сидим фокус на первый
    // контент шага при смене шага и при появлении данных; на телефоне (портрет)
    // поведение не меняем.
    val tvLayout = rememberTvLayout()
    val contentFocusRequester = remember { FocusRequester() }
    // Шаг зависит и от индекса, и от наличия серийной структуры: у сериала шаг 0
    // превращается из DUB в EPISODE по мере догрузки источников.
    val currentStep = steps(currentStepIndex, showEpisodes)
    val stepContentReady = when (currentStep) {
        MovieStep.EPISODE -> resumeEpisode != null || mergedEpisodes.isNotEmpty()
        MovieStep.DUB -> visibleDubs.isNotEmpty()
        MovieStep.SOURCE -> selectedDub != null && allOptions.isNotEmpty()
    }
    // selectedSeason в ключах: выбор сезона по умолчанию (0 → N) пересобирает список
    // серий — сидинг должен повториться уже по устаканенному списку. allSettled —
    // финальный добор: фокус встаёт намертво, когда догрузился последний источник.
    LaunchedEffect(
        currentStepIndex, showEpisodes, selectedSeason, stepContentReady, allSettled, errorMessage
    ) {
        if (!tvLayout) return@LaunchedEffect
        if (!stepContentReady && errorMessage == null) return@LaunchedEffect
        // Мгновенный requestFocus по входящему AnimatedContent-контенту молча
        // теряется: даём переходу и LazyColumn доложиться. requestFocus() возвращает
        // Unit и не сообщает об успехе — поэтому долбим несколько раз без раннего
        // break: первая попытка почти всегда уходит в пустоту (контент ещё в fade).
        if (!allSettled && errorMessage == null) kotlinx.coroutines.delay(700)
        else kotlinx.coroutines.delay(300)
        // done-флага нет специально: ключи эффекта и так дёргают сидинг только
        // в легитимные моменты (смена шага/сезона/готовности/ошибки), а фокус
        // пользователя (выбор серии/озвучки) ключей не меняет — не дёргаем.
        // Повторы без break: requestFocus() не бросает исключение, когда цель ещё
        // не доложена — молча ничего не делает.
        repeat(6) {
            runCatching { contentFocusRequester.requestFocus() }
            kotlinx.coroutines.delay(250)
        }
    }

    // Общее содержимое шага: на телефоне — полноэкранный мастер, на ТВ/ПК —
    // боковая панель справа, как у аниме. Так детали остаются видны за затемнением,
    // а пульт работает с тем же деревом фокуса.
    val pickerContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = ::handleBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                }
                Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = when (steps(currentStepIndex, showEpisodes)) {
                            MovieStep.EPISODE -> "Выбор сезона и серии"
                            MovieStep.DUB -> if (showEpisodes) {
                                selectedEpisodeKey?.let { (s, e) -> "Выбор озвучки • С${s} Е${e}" } ?: "Выбор озвучки"
                            } else "Выбор озвучки"
                            MovieStep.SOURCE -> "Выбор источника • ${selectedDub?.title.orEmpty()}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDismissRequest) {
                    Icon(Icons.Default.Close, contentDescription = "Закрыть")
                }
            }

            AnimatedVisibility(visible = isLoadingSources && !hasReadySources) {
                val settled = visibleSources.count {
                    val s = sourceStates[it]
                    s is MovieSourceLoadState.Ready || s is MovieSourceLoadState.Empty || s is MovieSourceLoadState.Failed
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Загрузка источников… $settled/${visibleSources.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (resolveError != null) {
                Text(
                    text = resolveError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
                    textAlign = TextAlign.Center
                )
            }

            Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                when {
                    isResolvingStream -> {
                        Column(modifier = Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                            KinoLoadingIndicator(color = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.height(16.dp))
                            Text("Получение ссылки на видеопоток...", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        }
                    }
                    errorMessage != null -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Icon(imageVector = Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(48.dp))
                            Text(text = errorMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                            Button(
                                modifier = Modifier.focusRequester(contentFocusRequester),
                                onClick = {
                                    currentStepIndex = 0
                                    selectedEpisodeKey = null
                                    selectedDub = null
                                    sourceStatesFlow.update { emptyMap() }
                                    directParses = emptyList()
                                    kodikCandidates = emptyList()
                                    bulkStarted = false
                                    // Явный повторный поиск: снимаем cooldown хостов
                                    // и предохранители источников.
                                    HostCooldown.reset()
                                    SourceCircuitBreaker.resetAll()
                                    startPendingSources()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            ) { Text("Повторить поиск") }
                        }
                    }
                    else -> {
                        AnimatedContent(
                            targetState = steps(currentStepIndex, showEpisodes),
                            transitionSpec = { fadeIn() togetherWith fadeOut() },
                            label = "movieWatchAnimation"
                        ) { step ->
                            when (step) {
                                MovieStep.EPISODE -> MovieEpisodeStep(
                                    seasons = mergedSeasons,
                                    initialFocusRequester = contentFocusRequester,
                                    selectedSeason = selectedSeason,
                                    onSeasonSelected = { selectedSeason = it },
                                    episodes = mergedEpisodes,
                                    dubCounts = episodeDubCounts,
                                    bestQualities = episodeBestQuality,
                                    sourcesByEpisode = episodeSources,
                                    kinopoiskSeasons = seasons,
                                    profile = profile,
                                    episodeProgress = episodeProgress,
                                    downloadedKeys = downloadedEpisodeKeys,
                                    resumeEpisode = resumeEpisode,
                                    onResumeSelected = { key ->
                                        selectedSeason = key.first
                                        selectedEpisodeKey = key
                                        val resumeDub = resumeDubGroup
                                        val resumeOption = resumeDub?.let { dub ->
                                            // selectedEpisodeKey is already set above; keep the
                                            // dub's own option order (best source first).
                                            optionsForDub(dub).firstOrNull()
                                        }
                                        if (resumeDub != null && resumeOption != null) {
                                            selectedDub = resumeDub
                                            launchOrResolve(resumeOption, key.first, key.second)
                                        } else {
                                            if (resumeDub != null) selectedDub = resumeDub
                                            currentStepIndex++
                                        }
                                    },
                                    sourceStates = sourceStates,
                                    visibleSources = visibleSources,
                                    onRetrySource = ::retrySource,
                                    onEpisodeSelected = { key ->
                                        selectedEpisodeKey = key
                                        currentStepIndex++
                                    }
                                )
                                MovieStep.DUB -> MovieDubStep(
                                    dubs = visibleDubs,
                                    initialFocusRequester = contentFocusRequester,
                                    selectedEpisodeKey = selectedEpisodeKey,
                                    downloadedCountFor = { dub ->
                                        optionsForDub(dub).sumOf { downloadedByTranslation[it.translationId] ?: 0 }
                                    },
                                    onDownloadDub = onDownloadTarget?.let { download ->
                                        { dub: MovieDubGroup ->
                                            bestOptionForDub(dub)?.let { opt ->
                                                download(
                                                    downloadTargetFor(
                                                        opt,
                                                        selectedEpisodeKey?.first ?: 1,
                                                        selectedEpisodeKey?.second ?: 1,
                                                        wholeDub = true
                                                    )
                                                )
                                            }
                                        }
                                    },
                                    onDubSelected = { dub ->
                                        selectedDub = dub
                                        // Источник всего один — страницу выбора не показываем,
                                        // а сразу запускаем из единственного источника.
                                        val single = optionsForDub(dub).singleOrNull()
                                        if (single != null) {
                                            if (showEpisodes) {
                                                val key = selectedEpisodeKey
                                                if (key != null) launchOrResolve(single, key.first, key.second)
                                                else currentStepIndex++
                                            } else {
                                                launchOrResolve(single, 1, 1)
                                            }
                                        } else {
                                            currentStepIndex++
                                        }
                                    }
                                )
                                MovieStep.SOURCE -> {
                                    val dub = selectedDub
                                    if (dub == null) {
                                        Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                            TextButton(onClick = ::handleBack) { Text("К выбору озвучки") }
                                        }
                                    } else {
                                        MovieSourceStep(
                                            options = optionsForDub(dub),
                                            initialFocusRequester = contentFocusRequester,
                                            selectedEpisodeKey = selectedEpisodeKey,
                                            sourceIcon = sourceIcon,
                                            onDownloadSingle = onDownloadTarget?.let { download ->
                                                { opt: MoviePickerOption ->
                                                    if (showEpisodes) {
                                                        val key = selectedEpisodeKey
                                                        if (key != null) download(downloadTargetFor(opt, key.first, key.second, wholeDub = false))
                                                    } else {
                                                        download(downloadTargetFor(opt, 1, 1, wholeDub = true))
                                                    }
                                                }
                                            },
                                            onSourceSelected = { option ->
                                                if (showEpisodes) {
                                                    val key = selectedEpisodeKey
                                                    if (key != null) launchOrResolve(option, key.first, key.second)
                                                } else {
                                                    launchOrResolve(option, 1, 1)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Шаг ${currentStepIndex + 1} из $totalSteps",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }
    }
    if (tvLayout) {
        // ТВ/ПК: панель справа поверх деталей — тот же паттерн, что у аниме.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.26f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismissRequest
                )
                .focusProperties { canFocus = false }
        ) {
            val panelWidth = (maxWidth * 0.46f)
                .coerceAtLeast(420.dp)
                .coerceAtMost(880.dp)
                .coerceAtMost(maxWidth)
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(panelWidth)
                    .fillMaxHeight()
                    .padding(vertical = 14.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .focusProperties { canFocus = false },
                shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 8.dp
            ) {
                pickerContent()
            }
        }
    } else {
        Surface(
            modifier = Modifier.fillMaxSize().focusGroup(),
            color = MaterialTheme.colorScheme.background
        ) {
            // На широких экранах (ПК/TV) не растягиваем телефонный мастер на всю
            // ширину: центрированная панель ~62% окна читается как мастер выбора.
            AdaptiveContentFrame(
                modifier = Modifier.fillMaxSize(),
                widthFraction = 0.68f,
                maxContentWidth = 1320.dp,
                wideFrom = 600.dp,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                pickerContent()
            }
        }
    }
}

// ---------- Загрузка ----------

/** Kodik-каталог → опции пикера + сырые кандидаты для финального резолва. Вызывать в IO. */
private suspend fun loadKodikOptions(request: MoviePlaybackRequest): Pair<List<MoviePickerOption>, List<KodikMovieCandidate>> {
    val catalog = MovieStreamResolver.loadCatalog(request)
    if (catalog !is MovieCatalogResult.Available) return emptyList<MoviePickerOption>() to emptyList()
    val candidates = catalog.candidates
    val isSeries = request.kind == MovieContentKind.SERIES
    val options = candidates.groupBy { it.translationId ?: it.translationTitle ?: "default" }
        .mapNotNull { (trId, rows) ->
            val title = rows.firstNotNullOfOrNull { it.translationTitle } ?: "Озвучка $trId"
            if (isSeries) {
                val episodes = rows.flatMap { it.episodes }.distinctBy { it.seasonNumber to it.episodeNumber }
                    .map {
                        MoviePickerEpisode(
                            season = it.seasonNumber, number = it.episodeNumber,
                            title = it.title, url = it.playerUrl, isKodik = true
                        )
                    }
                    .ifEmpty {
                        rows.mapNotNull { it.topLevelPlayerUrl }.firstOrNull()?.let { url ->
                            listOf(MoviePickerEpisode(1, 1, "Серия 1", url, isKodik = true))
                        }.orEmpty()
                    }
                if (episodes.isEmpty()) return@mapNotNull null
                MoviePickerOption(PlaybackSources.KODIK, trId, title, episodes.sortedWith(compareBy({ it.season }, { it.number })))
            } else {
                val urls = (rows.mapNotNull { it.topLevelPlayerUrl } + rows.flatMap { it.episodes }.map { it.playerUrl }).distinct()
                if (urls.isEmpty()) return@mapNotNull null
                MoviePickerOption(
                    sourceId = PlaybackSources.KODIK, translationId = trId, dubTitle = title,
                    episodes = listOf(MoviePickerEpisode(1, 1, title, urls.first(), isKodik = true)),
                    movieUrls = urls
                )
            }
        }.filter { it.episodes.isNotEmpty() }
    return options to candidates
}

private fun optionsFromParse(
    parse: DdbbStreamResolver.SourceParse,
    isSeries: Boolean
): List<MoviePickerOption> {
    val sourceId = PlaybackSources.ddbbSourceNameToId(parse.sourceName) ?: parse.sourceName.uppercase()
    fun headersFor(url: String): Map<String, String> = parse.headersByUrl[url] ?: parse.headers
    fun ladderFor(url: String): Map<String, String> =
        parse.ladders[url] ?: if (parse.url == url) parse.qualities else mapOf("Auto" to url)
    if (isSeries && parse.tracks.isNotEmpty()) {
        return parse.tracks.groupBy { it.dubId }.map { (dubId, rows) ->
            val sorted = rows.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
            MoviePickerOption(
                sourceId = sourceId,
                translationId = dubId,
                dubTitle = sorted.first().dubTitle,
                episodes = sorted.map {
                    MoviePickerEpisode(
                        season = it.seasonNumber, number = it.episodeNumber,
                        title = it.title, url = it.playerUrl,
                        headers = headersFor(it.playerUrl), ladder = ladderFor(it.playerUrl),
                        audioTrackIndex = it.audioTrackIndex
                    )
                }
            )
        }
    }
    if (parse.voiceRows.isNotEmpty()) {
        return parse.voiceRows.map { (title, url) ->
            MoviePickerOption(
                sourceId = sourceId,
                translationId = title,
                dubTitle = title,
                episodes = listOf(
                    MoviePickerEpisode(1, 1, title, url, headersFor(url), ladderFor(url))
                ),
                movieUrls = listOf(url)
            )
        }
    }
    if (parse.tracks.isNotEmpty()) {
        // Сериальная структура при запросе фильма: первый трек даба как строка фильма.
        return parse.tracks.groupBy { it.dubId }.mapNotNull { (dubId, rows) ->
            val first = rows.minWithOrNull(compareBy({ it.seasonNumber }, { it.episodeNumber })) ?: return@mapNotNull null
            MoviePickerOption(
                sourceId = sourceId,
                translationId = dubId,
                dubTitle = first.dubTitle,
                episodes = listOf(
                    MoviePickerEpisode(1, 1, first.dubTitle, first.playerUrl, headersFor(first.playerUrl), ladderFor(first.playerUrl))
                ),
                movieUrls = listOf(first.playerUrl)
            )
        }
    }
    return emptyList()
}

// ---------- Финальный резолв ----------

private suspend fun resolveMoviePick(
    request: MoviePlaybackRequest,
    displayTitle: String,
    isSeries: Boolean,
    option: MoviePickerOption,
    season: Int,
    number: Int,
    kodikCandidates: List<KodikMovieCandidate>,
    directParses: List<DdbbStreamResolver.SourceParse>,
    allOptions: List<MoviePickerOption>,
    profile: UserFilmProfile?,
    forceAllohaRefresh: Boolean = false
): MoviePickerResult? {
    val kpId = request.kinopoiskId ?: 0
    val kodikResolveCandidates = kodikCandidates.ifEmpty { null }

    // Пустой список кандидатов означает, что resolveEpisode сам пойдёт в сетевой каталог
    // Kodik и может обогнать загрузку каталога пикером. Одна короткая пауза и второй
    // заход обычно попадают в прогретый кэш вместо гонки двух параллельных поисков.
    suspend fun resolveKodikEpisode(ref: MovieEpisodeRef, translationId: String?): MovieStreamResult {
        val first = MovieStreamResolver.resolveEpisode(request, ref, kodikResolveCandidates, translationId)
        if (first is MovieStreamResult.Success || kodikResolveCandidates != null) return first
        val reason = (first as? MovieStreamResult.Unavailable)?.reason
        KLog.w(
            TAG,
            "Kodik resolve without loaded candidates failed (${reason?.name ?: "unknown"}), retrying in ${KODIK_CATALOG_RETRY_MS}ms"
        )
        delay(KODIK_CATALOG_RETRY_MS)
        return MovieStreamResolver.resolveEpisode(request, ref, null, translationId)
    }

    return if (option.sourceId == PlaybackSources.KODIK) {
        if (isSeries) {
            val ref = MovieEpisodeRef(season, number, null, "")
            val resolved = resolveKodikEpisode(ref, option.translationId)
            val success = resolved as? MovieStreamResult.Success ?: run {
                // Мёртвая ссылка даба не роняет запуск: пробуем без привязки к дабу.
                MovieStreamResolver.resolveEpisode(request, ref, kodikResolveCandidates) as? MovieStreamResult.Success
            } ?: return null
            // Выбранный даб — первым: union-список переуказывает серии на его ссылки,
            // иначе плеер стартовал бы с url алфавитно-первого даба («включилась другая озвучка»).
            val ordered = kodikCandidates.sortedBy { it.translationId != option.translationId }
            val raw = canonicalSeriesEpisodes(ordered).ifEmpty {
                listOf(MovieEpisodeRef(1, 1, "Серия 1", ordered.firstOrNull()?.topLevelPlayerUrl.orEmpty()))
            }
            val pickedEpUrls = ordered.filter { it.translationId == option.translationId }
                .flatMap { it.episodes }
                .associate { (it.seasonNumber to it.episodeNumber) to it.playerUrl }
            val episodes = raw.map { ref ->
                ref.copy(playerUrl = pickedEpUrls[ref.seasonNumber to ref.episodeNumber] ?: ref.playerUrl)
            }
            val current = episodes.firstOrNull { it.seasonNumber == season && it.episodeNumber == number }
                ?: episodes.firstOrNull() ?: return null
            val context = MovieSeriesPlaybackContext(
                request = request,
                candidates = ordered,
                episodes = episodes,
                currentEpisode = current,
                kinopoiskId = kpId,
                displayTitle = displayTitle
            )
            if (kpId > 0) hd.kinoshka.app.data.model.MovieSeriesContextStore.put(context)
            MoviePickerResult(
                stream = success.stream,
                episode = current,
                dubTitle = option.dubTitle,
                sourceId = PlaybackSources.KODIK,
                translations = emptyList(),
                preparedStreams = emptyMap(),
                currentTranslationId = option.translationId,
                seriesContext = context
            )
        } else {
            val stream = MovieStreamResolver.resolveMovieUrls(option.movieUrls) ?: return null
            val (translations, prepared) = buildQomLists(allOptions, picked = option to stream)
            if (kpId > 0) hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.put(kpId, prepared)
            MoviePickerResult(
                stream = stream,
                episode = null,
                dubTitle = option.dubTitle,
                sourceId = PlaybackSources.KODIK,
                translations = translations,
                preparedStreams = prepared,
                currentTranslationId = option.translationId,
                seriesContext = null
            )
        }
    } else {
        val rawTargetUrl = if (isSeries) {
            option.episodes.firstOrNull { it.season == season && it.number == number }?.url
                ?: option.episodes.firstOrNull()?.url
        } else {
            option.movieUrls.firstOrNull() ?: option.episodes.firstOrNull()?.url
        } ?: return null
        // The picker may sit open for minutes; Alloha's protected iframe token expires.
        // Re-fetch the catalog right before the WebView boot and use the fresh iframe of
        // the selected dub/episode. The old URL is only a fallback if the API is down.
        val freshAllohaUrl = if (option.sourceId == PlaybackSources.ALLOHA) {
            freshAllohaIframe(option, kpId, isSeries, season, number)
        } else null
        val targetUrl = freshAllohaUrl ?: rawTargetUrl
        val pickedEp = option.episodes.firstOrNull { it.url == targetUrl }
        val videoHubStream = if (hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(targetUrl)) {
            hd.kinoshka.app.data.source.VideoHubApi.resolveLazy(targetUrl)
        } else null
        if (hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(targetUrl) && videoHubStream == null) {
            KLog.w("MoviePicker", "VideoHub resolve failed for $targetUrl")
            return null
        }
        val allohaStream = if (option.sourceId == PlaybackSources.ALLOHA) {
            DdbbStreamResolver.resolveAllohaIframe(
                targetUrl,
                forceRefresh = forceAllohaRefresh || freshAllohaUrl != null
            )
        } else null
        if (option.sourceId == PlaybackSources.ALLOHA && allohaStream == null) {
            KLog.w("MoviePicker", "Alloha harvest failed for $targetUrl")
            return null
        }
        val rawLadder = pickedEp?.ladder?.ifEmpty { null }
            ?: directParses.flatMap { it.ladders.entries }.firstOrNull { it.key == targetUrl }?.value
            ?: mapOf("Auto" to targetUrl)
        val headers = videoHubStream?.headers?.ifEmpty { null }
            ?: allohaStream?.headers?.ifEmpty { null }
            ?: pickedEp?.headers?.ifEmpty { null }
            ?: directParses.firstNotNullOfOrNull { it.headersByUrl[targetUrl] }
            ?: directParses.firstOrNull { it.url == targetUrl }?.headers
            ?: DdbbStreamResolver.directHeaders(kpId, targetUrl).ifEmpty { null }
            ?: DdbbStreamResolver.directHeaders(kpId)
        val ladder = videoHubStream?.qualities
            ?: allohaStream?.qualities
            ?: if (option.sourceId == PlaybackSources.COLLAPS) {
                WebmasterStreamSources.collapsQualityLadder(
                    targetUrl,
                    pickedEp?.audioTrackIndex ?: 0,
                    headers
                ) ?: rawLadder
            } else {
                rawLadder
            }
        val bestKey = QUALITY_PREFERENCE_DESC.firstOrNull { ladder.containsKey(it) } ?: ladder.keys.firstOrNull() ?: "Auto"
        val playbackHeaders =
            if (option.sourceId == PlaybackSources.COLLAPS) {
                WebmasterStreamSources.ensureCollapsUserAgent(headers)
            } else headers
        val stream = videoHubStream?.copy(quality = bestKey)
            ?: allohaStream?.copy(quality = bestKey)
            ?: AnimeMediaStream(
                // Keep the provider's original URL as the fallback/cast/health target; Auto in the
                // player resolves the best concrete rung (an EDL for Collaps) from `qualities`.
                url = targetUrl,
                qualities = ladder,
                headers = playbackHeaders,
                quality = bestKey,
                audioTrackIndex = pickedEp?.audioTrackIndex
            )
        if (isSeries) {
            // null — разборы ещё не доехали (холодный старт): внешний retry повторит
            // с уже заполненными directParses/allOptions.
            val context = buildDirectSeriesContext(
                request, displayTitle, directParses, season, number, profile,
                pickedDubId = option.translationId,
                pickedAudioTrackIndex = pickedEp?.audioTrackIndex
            ) ?: return null
            if (kpId > 0) hd.kinoshka.app.data.model.MovieSeriesContextStore.put(context)
            MoviePickerResult(
                stream = stream,
                episode = context.currentEpisode,
                dubTitle = option.dubTitle,
                sourceId = option.sourceId,
                translations = emptyList(),
                preparedStreams = emptyMap(),
                currentTranslationId = option.translationId,
                seriesContext = context
            )
        } else {
            val (translations, prepared) = buildQomLists(allOptions, picked = option to stream)
            if (kpId > 0) hd.kinoshka.app.data.model.MovieVoiceoverStreamStore.put(kpId, prepared)
            MoviePickerResult(
                stream = stream,
                episode = null,
                dubTitle = option.dubTitle,
                sourceId = option.sourceId,
                translations = translations,
                preparedStreams = prepared,
                currentTranslationId = qomTranslationId(option),
                seriesContext = null
            )
        }
    }
}

/**
 * Fresh protected iframe of the selected Alloha dub/episode. The catalog itself is
 * stable, but the `token_movie` inside each iframe is short-lived; using a picker row
 * that was parsed a few minutes ago produced an immediate 403 in the player.
 */
private suspend fun freshAllohaIframe(
    option: MoviePickerOption,
    kinopoiskId: Int,
    isSeries: Boolean,
    season: Int,
    number: Int,
): String? {
    if (kinopoiskId <= 0) return null
    val parse = runCatching {
        hd.kinoshka.app.data.source.AllohaApi.evict(kinopoiskId)
        hd.kinoshka.app.data.source.AllohaApi.fetch(kinopoiskId)
    }.getOrNull() ?: return null
    val url = if (isSeries) {
        val tracks = parse.tracks.filter { it.seasonNumber == season && it.episodeNumber == number }
        (tracks.firstOrNull { it.dubTitle == option.dubTitle || it.dubId == option.translationId }
            ?: tracks.firstOrNull())?.playerUrl
    } else {
        parse.voiceRows.firstOrNull { it.first == option.dubTitle }?.second
            ?: parse.voiceRows.firstOrNull()?.second
    }
    return url?.takeIf { hd.kinoshka.app.data.source.AllohaApi.isAllohaIframe(it) }
}

/** Строки дропдауна озвучек плеера для фильма + подготовленные потоки (выбранный даб). */
private fun buildQomLists(
    allOptions: List<MoviePickerOption>,
    picked: Pair<MoviePickerOption, AnimeMediaStream>?
): Pair<List<FlatTranslation>, Map<String, AnimeMediaStream>> {
    val rows = allOptions.filter { it.movieUrls.isNotEmpty() || it.episodes.isNotEmpty() }
        .sortedWith(compareBy({ sourceRankForPicker(it.sourceId) }, { it.dubTitle.lowercase() }))
        .mapNotNull { opt ->
            val link = opt.movieUrls.firstOrNull() ?: opt.episodes.firstOrNull()?.url.orEmpty()
            // Пустая ссылка — строка, тап по которой молча ничего не делает («озвучка
            // не работает»): такие разборы в дропдаун не отдаём вообще.
            if (link.isBlank()) return@mapNotNull null
            val (display, kind) = MovieNativeLauncher.splitDubTrack(opt.dubTitle)
            FlatTranslation(
                source = PlaybackSources.animeSourceTypeFor(opt.sourceId),
                translationId = qomTranslationId(opt),
                title = display,
                type = kind,
                episodes = listOf(AnimeEpisode(number = 1, title = display, link = link))
            )
        }
        .distinctBy { it.source to it.translationId }
    val prepared = picked?.let { (opt, stream) -> mapOf(qomTranslationId(opt) to stream) }.orEmpty()
    val firstId = picked?.let { qomTranslationId(it.first) }
    val ordered = firstId?.let { id -> rows.sortedBy { it.translationId != id } } ?: rows
    return ordered to prepared
}

/**
 * Id строки QOM-дропдауна: Kodik — сырой translationId каталога, прямые — со скоупом
 * источника («TURBO|Дубляж»). Без скоупа один и тот же даб Turbo и Collaps схлопывался
 * в одну строку с чужой ссылкой (подготовленный поток затирал соседний по ключу),
 * а общий DDBB-тип прятал провайдера.
 */
private fun qomTranslationId(opt: MoviePickerOption): String =
    pendingMoviePreviewTranslationId(opt.sourceId, opt.translationId, opt.dubTitle, isSeries = false)

/**
 * UI-only preview of a tapped picker row for the PENDING_MOVIE player. Mirrors the data
 * resolveMoviePick would serve (ladders only when known before resolve) so the player pills
 * stop flickering; Kodik ladders appear only after HLS extraction, so they stay empty.
 */
private fun pendingPreviewForOption(
    option: MoviePickerOption,
    season: Int,
    number: Int,
    isSeries: Boolean
): PendingMoviePreview {
    val qualities: Map<String, String> = when {
        option.sourceId == PlaybackSources.KODIK -> emptyMap()
        isSeries -> {
            val selected = option.episodes.firstOrNull { it.season == season && it.number == number }
                ?: option.episodes.firstOrNull()
            selected?.ladder?.takeIf { it.isNotEmpty() }
                ?: selected?.url?.takeIf { it.isNotBlank() }?.let { mapOf("Auto" to it) }.orEmpty()
        }
        else -> {
            val targetUrl = option.movieUrls.firstOrNull() ?: option.episodes.firstOrNull()?.url
            val pe = option.episodes.firstOrNull { it.url == targetUrl } ?: option.episodes.firstOrNull()
            pe?.ladder?.takeIf { it.isNotEmpty() }
                ?: targetUrl?.let { mapOf("Auto" to it) }.orEmpty()
        }
    }
    if (isSeries) {
        val selected = option.episodes.firstOrNull { it.season == season && it.number == number }
            ?: option.episodes.firstOrNull()
        return buildPendingMoviePreview(
            sourceId = option.sourceId,
            rawTranslationId = option.translationId,
            rawDubTitle = option.dubTitle,
            isSeries = true,
            season = selected?.season ?: season,
            episode = selected?.number ?: number,
            episodeTitle = selected?.title,
            episodes = option.episodes.map {
                AnimeEpisode(
                    number = it.season * 100_000 + it.number,
                    title = it.title,
                    link = it.url,
                    season = it.season
                )
            },
            seasons = option.episodes.map { it.season }.distinct().sorted(),
            qualities = qualities
        )
    }
    return buildPendingMoviePreview(
        sourceId = option.sourceId,
        rawTranslationId = option.translationId,
        rawDubTitle = option.dubTitle,
        isSeries = false,
        qualities = qualities
    )
}

private fun sourceRankForPicker(sourceId: String): Int = when (sourceId) {
    PlaybackSources.TURBO -> 0
    PlaybackSources.HDREZKA -> 1
    PlaybackSources.VIDEOCDN -> 2
    PlaybackSources.COLLAPS -> 3
    PlaybackSources.VOIDBOOST -> 4
    PlaybackSources.KODIK -> 5
    else -> 6
}

/** Per-dub кандидаты прямой семьи для контекста плеера и очереди скачивания. */
private fun directSeriesCandidates(
    parses: List<DdbbStreamResolver.SourceParse>,
    displayTitle: String,
    request: MoviePlaybackRequest
): List<KodikMovieCandidate> {
    if (parses.isEmpty()) return emptyList()
    val kpId = request.kinopoiskId ?: 0
    val merged = DdbbStreamResolver.mergeSourceParses(parses.sortedBy { DdbbStreamResolver.sourceRank(it.sourceName) })
    if (merged.tracks.isEmpty()) return emptyList()
    return merged.tracks.groupBy { it.dubId }.map { (_, rows) ->
        val sorted = rows.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        KodikMovieCandidate(
            sourceIndex = 0,
            kinopoiskId = kpId.takeIf { it > 0 },
            imdbId = request.imdbId,
            title = displayTitle,
            originalTitle = null,
            year = request.year,
            kind = MovieContentKind.SERIES,
            translationId = sorted.first().dubId,
            translationTitle = sorted.first().dubTitle,
            topLevelPlayerUrl = null,
            episodes = sorted.map {
                MovieEpisodeRef(it.seasonNumber, it.episodeNumber, it.title ?: "Серия ${it.episodeNumber}", it.playerUrl)
            }
        )
    }.sortedBy { it.translationTitle?.lowercase().orEmpty() }
}

private fun buildDirectSeriesContext(
    request: MoviePlaybackRequest,
    displayTitle: String,
    parses: List<DdbbStreamResolver.SourceParse>,
    season: Int,
    number: Int,
    profile: UserFilmProfile?,
    pickedDubId: String? = null,
    pickedAudioTrackIndex: Int? = null
): MovieSeriesPlaybackContext? {
    val candidates = directSeriesCandidates(parses, displayTitle, request)
    if (candidates.isEmpty()) return null
    val kpId = request.kinopoiskId ?: 0
    // Выбранный даб — первым: union-список переуказывает серии на ЕГО ссылки.
    // Без этого плеер стартовал с url алфавитно-первого даба («включилась другая озвучка»).
    val ordered = if (pickedDubId != null) {
        candidates.sortedBy { it.translationId != pickedDubId }
    } else candidates
    val rawUnion = canonicalSeriesEpisodes(ordered)
    if (rawUnion.isEmpty()) return null
    val pickedUrls = ordered.firstOrNull { it.translationId == pickedDubId }
        ?.episodes?.associate { (it.seasonNumber to it.episodeNumber) to it.playerUrl }
        .orEmpty()
    val union = rawUnion.map { ref ->
        ref.copy(playerUrl = pickedUrls[ref.seasonNumber to ref.episodeNumber] ?: ref.playerUrl)
    }
    val picked = union.firstOrNull { it.seasonNumber == season && it.episodeNumber == number }
        ?: hd.kinoshka.app.data.model.selectInitialSeriesEpisode(union, profile)
        ?: union.first()
    val merged = DdbbStreamResolver.mergeSourceParses(parses.sortedBy { DdbbStreamResolver.sourceRank(it.sourceName) })
    DdbbStreamResolver.registerTurboCatalog(
        kpId,
        merged.headers,
        DdbbStreamResolver.TurboSerialParse(merged.tracks, merged.ladders),
        merged.voiceRows,
        merged.headersByUrl
    )
    return MovieSeriesPlaybackContext(
        request = request,
        candidates = ordered,
        episodes = union,
        currentEpisode = picked,
        kinopoiskId = kpId,
        displayTitle = displayTitle,
        isDirectSource = true,
        directHeaders = merged.headers,
        audioTrackIndex = pickedAudioTrackIndex
    )
}

// ---------- Шаги (плитки в стиле аниме-пикера) ----------

@Composable
private fun MovieEpisodeStep(
    seasons: List<Int>,
    selectedSeason: Int,
    onSeasonSelected: (Int) -> Unit,
    episodes: List<MoviePickerEpisode>,
    dubCounts: Map<Pair<Int, Int>, Int>,
    bestQualities: Map<Pair<Int, Int>, String?>,
    sourcesByEpisode: Map<Pair<Int, Int>, List<MovieEpisodeSource>> = emptyMap(),
    kinopoiskSeasons: List<SeasonItem>,
    profile: UserFilmProfile?,
    episodeProgress: Map<Pair<Int, Int>, Float> = emptyMap(),
    downloadedKeys: Set<Pair<Int, Int>>,
    resumeEpisode: Pair<Int, Int>?,
    onResumeSelected: (Pair<Int, Int>) -> Unit,
    sourceStates: Map<String, MovieSourceLoadState>,
    visibleSources: List<String>,
    onRetrySource: (String) -> Unit,
    onEpisodeSelected: (Pair<Int, Int>) -> Unit,
    /** ТВ-пульт: стартовый фокус шага (карточка «Продолжить» либо первая серия). */
    initialFocusRequester: FocusRequester? = null
) {
    var isSortAscending by remember { mutableStateOf(true) }
    val sortedEpisodes = remember(episodes, isSortAscending) {
        val sorted = episodes.sortedWith(compareBy({ it.season }, { it.number }))
        if (isSortAscending) sorted else sorted.asReversed()
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        if (seasons.size > 1) {
            item {
                Text(
                    "Сезон:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp)
                ) {
                    items(seasons.size) { index ->
                        val season = seasons[index]
                        FilterChip(
                            selected = season == selectedSeason,
                            onClick = { onSeasonSelected(season) },
                            label = { Text("Сезон $season") }
                        )
                    }
                }
            }
        }
        if (resumeEpisode != null) {
            item(key = "resume-suggestion") {
                val interaction = remember { MutableInteractionSource() }
                Surface(
                    onClick = { onResumeSelected(resumeEpisode) },
                    interactionSource = interaction,
                    border = focusRowBorder(interaction),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .then(
                            if (initialFocusRequester != null) Modifier.focusRequester(initialFocusRequester)
                            else Modifier
                        )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Продолжить", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            Text(
                                "Сезон ${resumeEpisode.first}, серия ${resumeEpisode.second}",
                                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Всего серий: ${episodes.size}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium
                )
                TextButton(
                    onClick = { isSortAscending = !isSortAscending },
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Icon(
                        imageVector = if (isSortAscending) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isSortAscending) "По порядку" else "Сначала новые",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
        if (sortedEpisodes.isEmpty()) {
            item {
                val failed = visibleSources.filter { sourceStates[it] is MovieSourceLoadState.Failed }
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (failed.isEmpty()) "Серии пока загружаются…" else "Часть источников недоступна",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    failed.forEach { id ->
                        TextButton(onClick = { onRetrySource(id) }) {
                            Text("Повторить: ${PlaybackSources.displayName(id)}")
                        }
                    }
                }
            }
        } else {
            items(
                count = sortedEpisodes.size,
                key = { index -> "ep:${sortedEpisodes[index].season}:${sortedEpisodes[index].number}:$index" }
            ) { index ->
                val ep = sortedEpisodes[index]
                val key = seasonEpisodeKey(ep.season, ep.number)
                val fraction = episodeProgress[key]
                val watched = when {
                    // A saved per-episode fraction is the truth: 50% must never render a check
                    // just because an old high-water mark already pointed at this episode.
                    fraction != null -> fraction >= 0.8f
                    else -> isEpisodeWatched(profile, ep.season, ep.number)
                }
                val kpTitle = kinopoiskSeasons.firstOrNull { it.number == ep.season }
                    ?.episodes?.firstOrNull { it.episodeNumber == ep.number }
                    ?.let { it.nameRu?.takeIf { n -> n.isNotBlank() } ?: it.nameEn }
                val title = kpTitle?.takeIf { it.isNotBlank() }
                    ?: ep.title?.takeIf { hasRealTitle(it, ep.season, ep.number) }
                val interaction = remember { MutableInteractionSource() }
                Surface(
                    onClick = { onEpisodeSelected(key) },
                    interactionSource = interaction,
                    border = focusRowBorder(interaction),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .then(
                            if (resumeEpisode == null && index == 0 && initialFocusRequester != null)
                                Modifier.focusRequester(initialFocusRequester)
                            else Modifier
                        )
                ) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Иконка состояния как в beta.2: светлая галочка — просмотрено,
                        // тёмный Play — ещё нет.
                        EpisodeStatusBadge(watched = watched, size = 40.dp)
                        Spacer(Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (seasons.size > 1) "С${ep.season} • Серия ${ep.number}" else "Серия ${ep.number}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (watched) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                                )
                                val dubCount = dubCounts[key] ?: 0
                                if (dubCount > 1) {
                                    Surface(
                                        modifier = Modifier.padding(start = 8.dp),
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                                    ) {
                                        Text(
                                            text = "$dubCount озв.",
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                val badge = qualityBadgeLabel(bestQualities[key])
                                if (badge != null) {
                                    Surface(
                                        modifier = Modifier.padding(start = 8.dp),
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                                    ) {
                                        Text(
                                            text = badge,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                            if (!title.isNullOrBlank()) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            val sourceLabel = sourcesByEpisode[key].orEmpty()
                                .joinToString(" · ") { source ->
                                    listOfNotNull(
                                        PlaybackSources.displayName(source.sourceId),
                                        source.quality
                                    ).joinToString(" ")
                                }
                            if (sourceLabel.isNotBlank()) {
                                Text(
                                    text = sourceLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (key in downloadedKeys) {
                            Icon(
                                imageVector = Icons.Rounded.DownloadDone,
                                contentDescription = "Скачано",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    // Partial watch progress, same language as the anime episode picker.
                    if (fraction != null && fraction >= 0.05f && fraction < 0.8f) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(horizontal = 16.dp)
                                .fillMaxWidth(fraction)
                                .height(3.dp)
                                .clip(RoundedCornerShape(topEnd = 2.dp, bottomEnd = 2.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f))
                        )
                    }
                    }
                }
            }
        }
    }
}

private fun isEpisodeWatched(profile: UserFilmProfile?, season: Int, number: Int): Boolean {
    if (profile == null || profile.status == UserFilmStatus.COMPLETED) return false
    val wS = profile.watchedSeasons ?: return false
    val wE = profile.watchedEpisodes ?: return false
    return season < wS || (season == wS && number <= wE)
}

/** Маленький бейдж «N озв.» / качества в строку плитки. */
@Composable
private fun TileBadge(text: String) {
    Surface(
        modifier = Modifier.padding(start = 8.dp),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            fontWeight = FontWeight.Bold
        )
    }
}

/** Focus ring for picker rows: keyboard/D-pad focus must be visible without a ripple. */
@Composable
private fun focusRowBorder(interaction: MutableInteractionSource): BorderStroke? {
    val focused by interaction.collectIsFocusedAsState()
    return if (focused) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null
}

@Composable
private fun MovieDubStep(
    dubs: List<MovieDubGroup>,
    selectedEpisodeKey: Pair<Int, Int>?,
    downloadedCountFor: (MovieDubGroup) -> Int,
    onDownloadDub: ((MovieDubGroup) -> Unit)?,
    onDubSelected: (MovieDubGroup) -> Unit,
    /** ТВ-пульт: стартовый фокус шага (первая озвучка). */
    initialFocusRequester: FocusRequester? = null
) {
    var sortMode by remember { mutableStateOf(MovieSortMode.DEFAULT) }
    val sortedDubs = remember(dubs, sortMode) {
        when (sortMode) {
            MovieSortMode.DEFAULT -> dubs
            MovieSortMode.QUALITY -> dubs.sortedWith(
                Comparator { a, b ->
                    MoviePickerSort.byQuality.compare(
                        MoviePickerSort.key(a.bestQualityRank, a.hasQuality, a.episodeCount),
                        MoviePickerSort.key(b.bestQualityRank, b.hasQuality, b.episodeCount)
                    )
                }
            )
            MovieSortMode.EPISODES -> dubs.sortedWith(
                compareByDescending<MovieDubGroup> { it.episodeCount }
                    .thenByDescending { it.bestQualityRank }
            )
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Выберите вариант озвучки:" + (selectedEpisodeKey?.let { " (С${it.first} Е${it.second})" } ?: ""),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                MovieSortButton(current = sortMode, onSelect = { sortMode = it })
            }
        }
        if (sortedDubs.isEmpty()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "Озвучки пока загружаются…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(sortedDubs.size, key = { index -> sortedDubs[index].key }) { index ->
                val dub = sortedDubs[index]
                val downloaded = downloadedCountFor(dub)
                val interaction = remember { MutableInteractionSource() }
                Surface(
                    onClick = { onDubSelected(dub) },
                    interactionSource = interaction,
                    border = focusRowBorder(interaction),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .then(
                            if (index == 0 && initialFocusRequester != null)
                                Modifier.focusRequester(initialFocusRequester)
                            else Modifier
                        )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    dub.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                dub.qualityBadge?.let { TileBadge(it) }
                                if (dub.favoriteRank.first > 0L) {
                                    Icon(
                                        imageVector = Icons.Default.History,
                                        contentDescription = "Вы часто смотрите с этой озвучкой",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(start = 8.dp).size(16.dp)
                                    )
                                }
                            }
                            Text(
                                buildString {
                                    append(if (dub.episodeCount > 1) "${dub.episodeCount} серий" else "Фильм")
                                    if (dub.sourceLabels.isNotEmpty()) {
                                        append(" • ")
                                        append(dub.sourceLabels.joinToString(" · "))
                                    }
                                    if (downloaded > 0) append(" • скачано: $downloaded")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (downloaded > 0) {
                            Icon(
                                imageVector = Icons.Rounded.DownloadDone,
                                contentDescription = "Скачано",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        if (onDownloadDub != null) {
                            IconButton(
                                onClick = { onDownloadDub(dub) },
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = "Скачать озвучку",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MovieSourceStep(
    options: List<MoviePickerOption>,
    selectedEpisodeKey: Pair<Int, Int>?,
    onDownloadSingle: ((MoviePickerOption) -> Unit)?,
    onSourceSelected: (MoviePickerOption) -> Unit,
    sourceIcon: @Composable (sourceId: String, size: Dp) -> Unit,
    /** ТВ-пульт: стартовый фокус шага (первый источник). */
    initialFocusRequester: FocusRequester? = null
) {
    var sortMode by remember { mutableStateOf(MovieSortMode.DEFAULT) }
    fun optionQuality(opt: MoviePickerOption): Int {
        val episodes = selectedEpisodeKey?.let { key ->
            opt.episodes.filter { seasonEpisodeKey(it.season, it.number) == key }
                .ifEmpty { opt.episodes }
        } ?: opt.episodes
        return episodes.flatMap { it.ladder.keys }.maxOfOrNull(::qualityRank) ?: 0
    }
    val sortedOptions = remember(options, sortMode, selectedEpisodeKey) {
        when (sortMode) {
            MovieSortMode.DEFAULT -> options
            MovieSortMode.QUALITY -> options.sortedWith(
                compareByDescending<MoviePickerOption> { optionQuality(it) }
                    .thenByDescending { it.episodes.size }
            )
            MovieSortMode.EPISODES -> options.sortedWith(
                compareByDescending<MoviePickerOption> { it.episodes.size }
                    .thenByDescending { optionQuality(it) }
            )
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Выберите источник:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                MovieSortButton(current = sortMode, onSelect = { sortMode = it })
            }
        }
        if (sortedOptions.isEmpty()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "Нет доступных источников",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(sortedOptions.size, key = { index -> sortedOptions[index].sourceId + "|" + sortedOptions[index].translationId }) { index ->
                val opt = sortedOptions[index]
                val info = PlaybackSources.info(opt.sourceId)
                val ep = selectedEpisodeKey?.let { key ->
                    opt.episodes.firstOrNull { seasonEpisodeKey(it.season, it.number) == key }
                } ?: opt.episodes.firstOrNull()
                val badge = qualityBadgeLabel(
                    ep?.ladder?.keys?.maxByOrNull { q -> q.removeSuffix("p").toIntOrNull() ?: -1 }
                )
                val interaction = remember { MutableInteractionSource() }
                Surface(
                    onClick = { onSourceSelected(opt) },
                    interactionSource = interaction,
                    border = focusRowBorder(interaction),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .then(
                            if (index == 0 && initialFocusRequester != null)
                                Modifier.focusRequester(initialFocusRequester)
                            else Modifier
                        )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier.size(42.dp).clip(CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            sourceIcon(opt.sourceId, 42.dp)
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    info?.displayName ?: opt.sourceId,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                if (info?.needsVpn == true) {
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)) {
                                        Text(
                                            "VPN",
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                if (badge != null) TileBadge(badge)
                            }
                            Text(
                                text = info?.description ?: opt.dubTitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (onDownloadSingle != null) {
                            IconButton(
                                onClick = { onDownloadSingle(opt) },
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = "Скачать",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
