package hd.kinoshka.app.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptSession
import hd.kinoshka.app.data.local.AnimeRatingPoint
import hd.kinoshka.app.data.model.*
import hd.kinoshka.app.data.download.DownloadBridges
import hd.kinoshka.app.data.download.DownloadPhase
import hd.kinoshka.app.data.download.DownloadTaskState
import hd.kinoshka.app.data.download.EpisodeDownloadManager
import hd.kinoshka.app.data.download.animeItemKey
import hd.kinoshka.app.data.download.offlineKey
import hd.kinoshka.app.data.download.toAnimeMediaStream
import hd.kinoshka.app.data.download.tryRequestNotificationPermission
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.source.CustomSource
import hd.kinoshka.app.data.source.EpisodeRating
import hd.kinoshka.app.data.source.EpisodeRatingsRepository
import hd.kinoshka.app.data.source.SourceCategory
import hd.kinoshka.app.data.source.SourceCircuitBreaker
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import hd.kinoshka.app.ui.components.AdaptiveContentFrame
import hd.kinoshka.app.ui.components.AnimeRatingHistoryChart
import hd.kinoshka.app.ui.components.AppSourceIcon
import hd.kinoshka.app.ui.components.EpisodeStatusBadge
import hd.kinoshka.app.ui.components.KinoLoadingIndicator
import hd.kinoshka.app.ui.components.ratingAtOrNear
import hd.kinoshka.app.ui.tv.rememberTvLayout
import app.marlboroadvance.mpvex.domain.playbackstate.repository.PlaybackStateRepository
import app.marlboroadvance.mpvex.database.entities.PlaybackStateEntity
import org.koin.compose.koinInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale


private enum class FilterMode {
    VOICE,
    SUBTITLES
}

/** Сортировка озвучек/источников в аниме-пикере. */
private enum class PickerSortMode(val label: String) {
    DEFAULT("По умолчанию"),
    QUALITY("По качеству"),
    EPISODES("Больше серий")
}

/** Компактная кнопка сортировки в стиле «По порядку / Сначала новые» из списка серий. */
@Composable
private fun PickerSortButton(
    current: PickerSortMode,
    onSelect: (PickerSortMode) -> Unit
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
            PickerSortMode.entries.forEach { mode ->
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

/** Load lifecycle of one media source on the progressive selection page. */
internal sealed interface SourceLoadState {
    data object Loading : SourceLoadState
    data class Ready(val translations: List<FlatTranslation>) : SourceLoadState

    /** Источник ответил, но контента нет (AniStar и т.п.) — норма, а не ошибка: строку статуса не рисуем. */
    data object Empty : SourceLoadState
    data class Failed(val message: String) : SourceLoadState
}

/** Последний запуск тайтла из anime_playback_prefs: источник, озвучка, серия. */
private data class LastPlaybackPref(
    val source: AnimeSourceType,
    val translationId: String,
    val translationTitle: String?,
    val episodeNumber: Int
)

/** Hard cap for one source's prefetch: OkHttp timeouts bound each request, the cascade must stay bounded overall. */
private const val SOURCE_LOAD_TIMEOUT_MS = 25_000L

/** Bounded wait for Shikimori romaji/English details when the local metadata cache is missing. */
private const val SHIKIMORI_ALIASES_TIMEOUT_MS = 8_000L

/** Доля просмотра серии, после которой она считается просмотренной — линия прогресса не рисуется. */
private const val WATCHED_FRACTION_THRESHOLD = 0.8f

/** Минимальная доля просмотра серии, с которой она считается начатой. */
private const val STARTED_FRACTION = 0.02f

/** Допуск для поиска точки рейтинга рядом с датой серии (±2 недели). */
private const val EPISODE_RATING_TOLERANCE_MS = 14L * 24 * 60 * 60 * 1000

/** Потолок «закодированных» номеров сезонов: season * 100000 + episode. */
private const val ENCODED_EPISODE_START = 100_000

/**
 * Оценка даты выхода серии по недельному шагу от даты старта показа.
 * Для закодированных сезонов и сезонов >1 премьера сериала не даёт дату серии — null,
 * чтобы не рисовать заведомо неверный рейтинг.
 */
private fun estimatedEpisodeAirDateMillis(airedOn: String?, episode: AnimeEpisode): Long? {
    if (airedOn.isNullOrBlank()) return null
    if (episode.number >= ENCODED_EPISODE_START || (episode.season ?: 1) > 1) return null
    val start = runCatching { LocalDate.parse(airedOn.trim()) }.getOrNull() ?: return null
    val weeks = (episode.number.coerceAtLeast(1) - 1).toLong()
    return start.plusWeeks(weeks)
        .atStartOfDay(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()
}

/** Видимая рамка фокуса для скруглённых кликабельных карточек (ТВ/клавиатура). */
@Composable
private fun Modifier.pickerFocusBorder(
    interaction: MutableInteractionSource,
    shape: RoundedCornerShape
): Modifier {
    val focused by interaction.collectIsFocusedAsState()
    return border(
        width = 1.5.dp,
        color = if (focused) MaterialTheme.colorScheme.primary else Color.Transparent,
        shape = shape
    )
}

/**
 * Семейства имён озвучек: одна команда под разными подписями в каталогах источников.
 * Собрано по реальным каталогам (Kodik: 550+ уникальных имён по топ-тийтлам, сент. 2026).
 * Формат: паттерн по нормализованному имени → ключ семейства → отображаемое имя.
 */
private val DUB_FAMILIES: List<Triple<Regex, String, String>> = listOf(
    // AniLibria: «AniLibria.TV», «AnilibriaTV», «AniLiberty», «AniLiberty (Anilibria)», «AniLibria.TV Old»…
    Triple(Regex("anilibri|aniliber"), "anilibria", "AniLibria"),
    // JAM: «JAM» и «Jam Club» — одна команда.
    Triple(Regex("jamclub|^jam$"), "jamclub", "JAM CLUB"),
    // AniStar и её ряды «AniStar Многоголосый», «AniStar & DEEP», «AniStar Pro».
    Triple(Regex("anistar"), "anistar", "AniStar"),
    // AniDUB и «AniDub Online» — одна команда.
    Triple(Regex("anidub"), "anidub", "AniDUB"),
    // AniLeague и «AniLeague.TV».
    Triple(Regex("anileague"), "anileague", "AniLeague"),
)

/** Отображаемое имя семейства (каноничное) либо null — рисуем имя варианта как есть. */
private fun dubFamilyDisplay(familyKey: String): String? =
    DUB_FAMILIES.firstOrNull { it.second == familyKey }?.third

/**
 * Ключ команды озвучки для схлопывания дубликатов: нормализуем регистр/пунктуацию и сводим
 * варианты написания одного семейства к одному ключу.
 */
private fun dubTitleKey(title: String): String {
    val normalized = title.trim().lowercase().replace('ё', 'е').filter { it.isLetterOrDigit() }
    for ((pattern, familyKey, _) in DUB_FAMILIES) {
        if (pattern.containsMatchIn(normalized)) return familyKey
    }
    return normalized
}

/** Озвучка без привязки к источнику: одна строка на команду по всем источникам сразу. */
private data class DubGroup(
    val titleKey: String,
    val title: String,
    val voiceMode: Boolean,
    val episodeCount: Int,
    /** Лучший (recency, count) ранг по памяти просмотра среди вариантов имени — «любимая». */
    val favoriteRank: Pair<Long, Int> = 0L to 0,
    /** Лучшее качество по всем источникам этой озвучки (бейдж, null — подсказок нет). */
    val qualityBadge: String? = null,
    /** Сырой ранг лучшего качества (1080/720/…): сортировать по бейджу нельзя. */
    val bestQualityRank: Int = 0
)

/** True if the episode carries a real (non-synthetic) title, e.g. from AniLiberty. */
private fun isSyntheticEpisodeTitle(title: String?, episodeNumber: Int): Boolean {
    val t = title?.trim().orEmpty()
    if (t.isBlank() || t.equals("null", ignoreCase = true)) return true
    val compact = t.lowercase().replace(Regex("""\s+"""), " ").trim()
    val n = episodeNumber % 100_000
    return when {
        compact == "серия $n" || compact == "$n серия" -> true
        compact == "эпизод $n" || compact == "$n эпизод" -> true
        compact == "episode $n" || compact == "$n episode" -> true
        compact == "special $n" || compact == "спешл $n" -> true
        compact == "сезон ${episodeNumber / 100_000}, серия $n" && episodeNumber >= 100_000 -> true
        Regex("""^(сезон|season)\s*\d+\s*[,:\-]?\s*(серия|episode)\s*\d+$""").matches(compact) -> true
        Regex("""^(серия|эпизод|episode|special|спешл)\s*\d+(\s*(из|of)\s*\d+)?$""").matches(compact) -> true
        Regex("""^s\d+e\d+$""").matches(compact) -> true
        else -> false
    }
}

private fun hasRealTitle(ep: AnimeEpisode): Boolean = !isSyntheticEpisodeTitle(ep.title, ep.number)

/**
 * Best advertised quality of a dub for the picker badges: the pre-selected episode's own hint
 * when one was picked, otherwise the dub-wide maximum.
 */
private fun FlatTranslation.qualityForEpisode(selected: AnimeEpisode?): String? =
    selected?.let { sel -> episodes.firstOrNull { it.number == sel.number }?.maxQuality }
        ?: episodes.maxByOrNull { qualityRank(it.maxQuality) }?.maxQuality

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnimePlaybackSelectionScreen(
    shikimoriId: Int,
    animeTitle: String,
    // Raw Kinopoisk id of the title (when opened outside the Shikimori section). Used as the
    // library profile key when shikimoriId is 0, keeping episode progress synced for such titles.
    kinopoiskId: Int = 0,
    // Raw IMDb id for Stremio custom sources (movies/series bridge); blank = derive via Kodik.
    imdbId: String? = null,
    /** Movie entries must never inherit a TV season from a fuzzy title search. */
    isMovie: Boolean = false,
    expectedEpisodes: Int? = null,
    onDismissRequest: () -> Unit,
    onStreamSelected: (
        stream: AnimeMediaStream,
        episodeNumber: Int,
        episodeTitle: String,
        source: AnimeSourceType,
        translationTitle: String,
        episodes: List<AnimeEpisode>,
        translations: List<FlatTranslation>,
        currentTranslationId: String
    ) -> Unit
) {
    // Порядок выбора зафиксирован: сначала серии, затем озвучка и источник
    // (настройка «Порядок выбора в плеере» удалена).
    val playbackSequence = PlaybackSequenceOption.EPISODES_FIRST
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentStepIndex by remember { mutableIntStateOf(0) }
    val currentStep = remember(currentStepIndex, playbackSequence) {
        playbackSequence.steps.getOrNull(currentStepIndex) ?: SelectionStep.SOURCE
    }

    var selectedSourceType by remember { mutableStateOf<AnimeSourceType?>(null) }
    var selectedTranslation by remember { mutableStateOf<FlatTranslation?>(null) }
    // Озвучка, выбранная на шаге озвучек (без источника); конкретный источник спрашивается следующим шагом.
    var selectedDub by remember { mutableStateOf<DubGroup?>(null) }
    var selectedEpisode by remember { mutableStateOf<AnimeEpisode?>(null) }

    var isResolvingStream by remember { mutableStateOf(false) }

    // Progressive load (same pattern as the 18+ source page): the page renders immediately and
    // every source fills its own section as soon as it answers — no full-screen blocking spinner
    // waiting for the slowest of three providers.
    val sourceStatesFlow = remember(shikimoriId) {
        MutableStateFlow<Map<AnimeSourceType, SourceLoadState>>(emptyMap())
    }
    val sourceStates by sourceStatesFlow.collectAsState()

    // Свои источники раздела «Аниме»: грузятся тем же прогрессивным паттерном, но ключ —
    // custom id (N источников на один общий тип CUSTOM), поэтому отдельная карта состояний.
    val customStatesFlow = remember(shikimoriId) {
        MutableStateFlow<Map<String, SourceLoadState>>(emptyMap())
    }
    val customStates by customStatesFlow.collectAsState()

    val allTranslations = remember(sourceStates, customStates) {
        sourceStates.values.filterIsInstance<SourceLoadState.Ready>().flatMap { it.translations } +
            customStates.values.filterIsInstance<SourceLoadState.Ready>().flatMap { it.translations }
    }

    // Выключенные/скрытые источники из настроек («Настройки → Источники»):
    // выключенные не запрашиваются вовсе, скрытые грузятся фоном (фолбэк плеера
    // через кэш префетча), но не показываются в списках. Учитывается раздел
    // «Аниме»: выключение в «Фильмах»/«18+» сюда не влияет.
    val sourcePrefs by androidx.compose.runtime.produceState<Pair<Set<String>, Set<String>>?>(
        initialValue = null,
        key1 = shikimoriId
    ) {
        withContext(Dispatchers.IO) {
            val store = hd.kinoshka.app.data.local.UserStateStore(context)
            value = store.getDisabledSources(SourceCategory.ANIME) to store.getHiddenSources()
        }
    }
    val disabledPickerSources = sourcePrefs?.first.orEmpty()
    val hiddenPickerSources = sourcePrefs?.second.orEmpty()
    val pickerPrefsReady = sourcePrefs != null
    val queriedPickerSources = remember(disabledPickerSources) {
        ANIME_PICKER_SOURCES.filter { it.name !in disabledPickerSources }
    }

    // Свои источники раздела «Аниме» из настроек (выключенные для раздела — мимо).
    val animeCustoms by androidx.compose.runtime.produceState<List<CustomSource>?>(
        initialValue = null,
        key1 = shikimoriId
    ) {
        withContext(Dispatchers.IO) {
            val store = hd.kinoshka.app.data.local.UserStateStore(context)
            val disabled = store.getDisabledSources(SourceCategory.ANIME)
            value = store.getCustomSources()
                .filter { SourceCategory.ANIME in it.categories && it.id !in disabled }
        }
    }
    val queriedCustoms = animeCustoms.orEmpty()

    // Shikimori aliases (romaji/English + Russian) must be loaded before sources start:
    // AniLib/AniStar/Anixart/AniLiberty need the English alias to avoid matching the base
    // series by the localized title. If cache/network is unavailable, sources still start.
    var animeShikimoriName by remember(shikimoriId) { mutableStateOf<String?>(null) }
    var animeShikimoriRussian by remember(shikimoriId) { mutableStateOf<String?>(null) }
    var shikimoriAliasesLoaded by remember(shikimoriId) { mutableStateOf(shikimoriId <= 0) }
    val titleAliases = remember(animeShikimoriRussian, animeShikimoriName) {
        listOfNotNull(animeShikimoriRussian, animeShikimoriName)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    // Офлайн-озвучки: скачанные серии видны в пикере всегда, даже когда сеть недоступна.
    // Дубликаты по (source, translationId) прячутся за сетевой строкой — local-first резолв
    // всё равно играет локальный файл.
    val itemKey = animeItemKey(shikimoriId, kinopoiskId)
    // Ключ библиотечного профиля: Shikimori-тайтлы живут под id + ANIME_ID_OFFSET,
    // открытые из обычного поиска — под сырым Kinopoisk id.
    val profileKey = remember(shikimoriId, kinopoiskId) {
        if (shikimoriId > 0) shikimoriId + ANIME_ID_OFFSET else kinopoiskId
    }
    // Per-title ключ памяти озвучек (тот же формат, что пишет плеер): любимая озвучка тайтла
    // ранжируется по его собственной истории, а не по глобальной памяти всех тайтлов.
    val dubMediaKey = when {
        shikimoriId > 0 -> "sh:$shikimoriId"
        kinopoiskId > 0 -> "kp:$kinopoiskId"
        else -> null
    }
    val library by EpisodeDownloadManager.library.collectAsState()
    val downloadTasks by EpisodeDownloadManager.tasks.collectAsState()
    // Отложенное действие скачивания, ждущее выбора качества в диалоге.
    var qualityAsk by remember { mutableStateOf<((String?) -> Unit)?>(null) }
    val askQuality: ((String?) -> Unit) -> Unit = { action -> qualityAsk = action }
    val offlineTranslations = remember(library, allTranslations, itemKey) {
        EpisodeDownloadManager.offlineTranslations(itemKey, animeTitle).filter { off ->
            allTranslations.none { it.source == off.source && it.translationId == off.translationId }
        }
    }
    val effectiveTranslations = remember(
        allTranslations,
        offlineTranslations,
        hiddenPickerSources,
        isMovie,
        expectedEpisodes
    ) {
        val merged = allTranslations.filter { it.source.name !in hiddenPickerSources } + offlineTranslations
        // A movie is one playable item. Source searches often fall back to a TV season on a
        // colon-separated title ("Клинок, рассекающий демонов: ... Фильм"), so drop every
        // multi-episode row instead of showing an 11-episode season under the film.
        if (isMovie || expectedEpisodes == 1) {
            merged.filter { it.episodes.size == 1 }
        } else {
            merged
        }
    }

    // Скачивание из пикера: кнопка на серии качает одну; кнопка на озвучке —
    // всю озвучку, но при «Сначала серии» серия уже выбрана и качается только она.
    fun downloadedCountFor(tr: FlatTranslation): Int = tr.episodes.count { ep ->
        EpisodeDownloadManager.findLibraryEntry(offlineKey(itemKey, tr.source.name, tr.translationId, ep.number)) != null
    }
    fun activeCountFor(tr: FlatTranslation): Int = downloadTasks.values.count {
        it.itemKey == itemKey && it.translationId == tr.translationId && it.phase != DownloadPhase.FAILED
    }
    fun downloadSingleEpisode(episode: AnimeEpisode, tr: FlatTranslation, quality: String? = null) {
        context.tryRequestNotificationPermission()
        EpisodeDownloadManager.enqueue(
            EpisodeDownloadManager.EpisodeDownloadRequest(
                itemKey = itemKey,
                title = animeTitle,
                source = tr.source.name,
                translationId = tr.translationId,
                translationTitle = tr.title,
                episodeNumber = episode.number,
                episodeLabel = episode.title?.takeIf { it.isNotBlank() } ?: "Серия ${episode.number}",
                resolve = {
                    AnimeStreamResolver.resolveStream(shikimoriId, animeTitle, tr.source, tr.translationId, episode.number, kinopoiskId, imdbId)
                        ?.let { DownloadBridges.mediaSource(it, quality) }
                }
            )
        )
    }
    fun downloadTranslationAll(tr: FlatTranslation) {
        askQuality { quality ->
            context.tryRequestNotificationPermission()
            // «Сначала серии»: серия уже выбрана — качаем только её, а не всю озвучку.
            val only = selectedEpisode?.let { sel -> tr.episodes.firstOrNull { it.number == sel.number } }
            if (only != null) {
                downloadSingleEpisode(only, tr, quality)
            } else {
                EpisodeDownloadManager.enqueueAll(
                    DownloadBridges.animeRequests(shikimoriId, kinopoiskId, animeTitle, tr, preferredQuality = quality)
                )
            }
        }
    }

    fun startSource(source: AnimeSourceType) {
        if (sourceStatesFlow.value[source] is SourceLoadState.Loading) return
        sourceStatesFlow.update { it + (source to SourceLoadState.Loading) }
        scope.launch {
            val deferred = scope.async(Dispatchers.IO) {
                AnimeStreamResolver.fetchSourceMedia(shikimoriId, animeTitle, source, titleAliases)
                    .filter { it.episodes.isNotEmpty() }
            }
            // Timeout must not cancel the fetch itself: resolver's runCatching blocks swallow
            // TimeoutCancellationException. The loser keeps running and a retry hits its cache.
            val result = withTimeoutOrNull(SOURCE_LOAD_TIMEOUT_MS) { deferred.await() }
            val newState = when {
                result == null -> SourceLoadState.Failed("Превышено время ожидания")
                // Пустой ответ — источник просто не имеет этого тайтла (AniStar в основном),
                // а не сбой: строка с ошибкой и «Повторить» здесь только путают.
                result.isEmpty() -> SourceLoadState.Empty
                else -> SourceLoadState.Ready(result)
            }
            sourceStatesFlow.update { current ->
                if (current[source] is SourceLoadState.Ready) current
                else current + (source to newState)
            }
        }
    }

    fun startCustom(custom: CustomSource) {
        if (customStatesFlow.value[custom.id] is SourceLoadState.Loading) return
        customStatesFlow.update { it + (custom.id to SourceLoadState.Loading) }
        scope.launch {
            val deferred = scope.async(Dispatchers.IO) {
                AnimeStreamResolver.fetchCustomAnimeTranslations(custom, shikimoriId, animeTitle, kinopoiskId, imdbId)
                    .filter { it.episodes.isNotEmpty() }
            }
            // Timeout must not cancel the fetch itself — как у startSource выше.
            val result = withTimeoutOrNull(SOURCE_LOAD_TIMEOUT_MS) { deferred.await() }
            val newState = when {
                result == null -> SourceLoadState.Failed("Превышено время ожидания")
                result.isEmpty() -> SourceLoadState.Empty
                else -> SourceLoadState.Ready(result)
            }
            customStatesFlow.update { current ->
                if (current[custom.id] is SourceLoadState.Ready) current
                else current + (custom.id to newState)
            }
        }
    }

    fun retrySource(source: AnimeSourceType) {
        // Ручной повтор возвращает доверие источнику.
        SourceCircuitBreaker.reset(source.name)
        startSource(source)
    }

    /** Launches sources that are neither loading nor loaded — initial open and «Повторить». */
    fun startPendingSources() {
        // Настройки ещё не прочитаны — ждём, иначе выключенные источники успеют запроситься.
        val disabled = sourcePrefs?.first ?: return
        val customs = animeCustoms ?: return
        if (!shikimoriAliasesLoaded) return
        ANIME_PICKER_SOURCES.filter { it.name !in disabled }.forEach { src ->
            val state = sourceStatesFlow.value[src]
            if (state !is SourceLoadState.Loading && state !is SourceLoadState.Ready) {
                startSource(src)
            }
        }
        customs.forEach { custom ->
            val state = customStatesFlow.value[custom.id]
            if (state !is SourceLoadState.Loading && state !is SourceLoadState.Ready) {
                startCustom(custom)
            }
        }
    }

    LaunchedEffect(shikimoriId, pickerPrefsReady, animeCustoms, shikimoriAliasesLoaded) {
        if (pickerPrefsReady && animeCustoms != null && shikimoriAliasesLoaded) startPendingSources()
    }

    // Global preference memory: which sources/dubs the user launches most recently and often.
    // Читается в IO — первый доступ к SharedPreferences бьёт в диск прямо во время композиции.
    val playbackUsage by androidx.compose.runtime.produceState(
        initialValue = hd.kinoshka.app.data.local.PlaybackUsageStats(),
        key1 = shikimoriId
    ) {
        withContext(Dispatchers.IO) {
            value = hd.kinoshka.app.data.local.UserStateStore(context).getPlaybackUsage()
        }
    }

    // Последняя просмотренная озвучка/источник/серия этого тайтла — для карточки «Продолжить с…».
    // Тот же per-title ключ, что пишет resolveAndPlay.
    var lastPlayback by remember { mutableStateOf<LastPlaybackPref?>(null) }
    // Экспериментально: тап по серии сразу играет её любимой/последней озвучкой,
    // без шагов «озвучка → источник». Настройка в «Настройки → Плеер».
    var fastEpisodeLaunch by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        fastEpisodeLaunch = withContext(Dispatchers.IO) {
            hd.kinoshka.app.data.local.UserStateStore(context).isFastEpisodeLaunchEnabled()
        }
    }
    val playbackPrefsKey = if (shikimoriId > 0) shikimoriId else kinopoiskId
    LaunchedEffect(playbackPrefsKey) {
        lastPlayback = withContext(Dispatchers.IO) {
            val prefs = context.getSharedPreferences("anime_playback_prefs", Context.MODE_PRIVATE)
            val sourceName = prefs.getString("last_source_$playbackPrefsKey", null) ?: return@withContext null
            val translationId = prefs.getString("last_translation_id_$playbackPrefsKey", null) ?: return@withContext null
            val source = runCatching { AnimeSourceType.valueOf(sourceName) }.getOrNull() ?: return@withContext null
            LastPlaybackPref(
                source = source,
                translationId = translationId,
                translationTitle = prefs.getString("last_translation_title_$playbackPrefsKey", null),
                episodeNumber = prefs.getInt("last_episode_num_$playbackPrefsKey", 1)
            )
        }
    }

    // Full error state only when every source has settled and none produced usable content.
    val allSourcesSettled = shikimoriAliasesLoaded && pickerPrefsReady && animeCustoms != null &&
        queriedPickerSources.all {
            sourceStates[it] is SourceLoadState.Ready || sourceStates[it] is SourceLoadState.Empty || sourceStates[it] is SourceLoadState.Failed
        } && queriedCustoms.all {
            customStates[it.id] is SourceLoadState.Ready || customStates[it.id] is SourceLoadState.Empty || customStates[it.id] is SourceLoadState.Failed
        }
    val isLoadingSources = !shikimoriAliasesLoaded || !pickerPrefsReady || animeCustoms == null ||
        sourceStates.values.any { it is SourceLoadState.Loading } ||
        customStates.values.any { it is SourceLoadState.Loading } ||
        (pickerPrefsReady && queriedPickerSources.any { sourceStates[it] == null }) ||
        (animeCustoms != null && queriedCustoms.any { customStates[it.id] == null })
    val sourceFailures =
        sourceStates.values.filterIsInstance<SourceLoadState.Failed>() +
            customStates.values.filterIsInstance<SourceLoadState.Failed>()
    val errorMessage = if (allSourcesSettled && !isLoadingSources && effectiveTranslations.isEmpty()) {
        when {
            queriedPickerSources.isEmpty() && queriedCustoms.isEmpty() -> "Все источники выключены — включите их в настройках."
            allTranslations.isNotEmpty() -> "Источники скрыты в настройках — включите их отображение."
            // Нет ни одного ответа: это не «тайтл не найден», а сеть/блокировка.
            // На мобильной сети «LTE !» означает, что данные не работают, хотя значок
            // LTE горит; VPN/Private DNS тоже могут резать все домены источников.
            sourceFailures.isNotEmpty() &&
                sourceStates.values.none { it is SourceLoadState.Ready } &&
                customStates.values.none { it is SourceLoadState.Ready } ->
                "Источники не ответили. Проверьте интернет: на LTE значок «!» означает, что данные не работают. Если браузер работает, разрешите мобильные данные для Киношки (Xiaomi: «Экономия трафика»), отключите VPN и Private DNS."
            sourceFailures.isNotEmpty() -> "Не удалось найти видео: часть источников не ответила."
            else -> "Не удалось найти видео для этого аниме."
        }
    } else {
        null
    }

    // Pre-compute derived data once when translations load
    // Badge counts DUB GROUPS per episode (distinct dubTitleKey among voice rows), not raw
    // translations: the dubs page merges same-team rows (incl. Anixart host variants),
    // and counting translations inflated the badge (e.g. «AniDUB» × Kodik/Sibnet/Libria).
    // Voice-only, like the default tab of the dubs page the badge leads to.
    val episodeTranslationCountMap = remember(effectiveTranslations) {
        buildMap<Int, MutableSet<String>> {
            for (tr in effectiveTranslations) {
                if (tr.type == "sub" || tr.type == "subtitles") continue
                val key = dubTitleKey(tr.title)
                for (ep in tr.episodes) {
                    getOrPut(ep.number) { mutableSetOf() }.add(key)
                }
            }
        }.mapValues { (_, keys) -> keys.size }
    }

    val mergedEpisodes = remember(effectiveTranslations) {
        // Prefer a real episode title over the synthetic "Серия N" that Kodik emits. Kodik is
        // awaited/added before AniLiberty, so plain distinctBy{number} kept Kodik's synthetic
        // title and dropped AniLiberty's real name — which then got suppressed by the UI guard,
        // so the merged view showed no titles at all. Keep the entry with a real title per number.
        effectiveTranslations
            .flatMap { it.episodes }
            .groupBy { it.number }
            .map { (_, eps) -> eps.firstOrNull { hasRealTitle(it) } ?: eps.first() }
            .sortedBy { it.number }
    }

    val mergedEpisodesBySource = remember(effectiveTranslations) {
        effectiveTranslations
            .groupBy { it.source }
            .mapValues { (_, translations) ->
                translations
                    .flatMap { it.episodes }
                    .groupBy { it.number }
                    .map { (_, eps) -> eps.firstOrNull { hasRealTitle(it) } ?: eps.first() }
                    .sortedBy { it.number }
            }
    }

    // High-water-mark watched-episode count (per-anime), used to mark watched episodes in the
    // picker. Sourced from UserStateStore profiles (written by PlayerActivity on watched threshold).
    var watchedEpisodes by remember { mutableStateOf<Int?>(null) }
    // Известное общее число серий профиля: нужно редактору прогресса для верхней границы и
    // чтобы счётчик не превращался в «N/0», когда тотал неизвестен.
    var knownTotalEpisodes by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(profileKey) {
        if (profileKey <= 0) return@LaunchedEffect
        val profile = withContext(Dispatchers.IO) {
            hd.kinoshka.app.data.local.UserStateStore(context).getProfile(profileKey)
        }
        watchedEpisodes = profile?.watchedEpisodes
        knownTotalEpisodes = profile?.totalEpisodes?.takeIf { it > 0 }
    }

    // Community-рейтинг Shikimori и история его изменений — компактная карточка на шаге серий.
    // Сначала отдаём кэш/историю с диска, затем фоново уточняем текущую оценку и дату старта.
    var ratingHistory by remember(profileKey) { mutableStateOf<List<AnimeRatingPoint>>(emptyList()) }
    var currentShikimoriScore by remember { mutableStateOf<Double?>(null) }
    var animeAiredOn by remember { mutableStateOf<String?>(null) }
    var tmdbRatings by remember(shikimoriId) { mutableStateOf<Map<Int, EpisodeRating>>(emptyMap()) }
    LaunchedEffect(profileKey, shikimoriId) {
        val store = hd.kinoshka.app.data.local.UserStateStore(context)
        if (shikimoriId > 0) {
            // Fast path: disk cache already carries both titles for almost every opened anime.
            val cachedInfo = withContext(Dispatchers.IO) {
                runCatching { store.getShikimoriAnimeInfo(shikimoriId) }.getOrNull()
            }
            animeShikimoriName = cachedInfo?.name?.trim()?.takeIf { it.isNotEmpty() }
            animeShikimoriRussian = cachedInfo?.russian?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (profileKey <= 0) {
            shikimoriAliasesLoaded = true
            return@LaunchedEffect
        }
        ratingHistory = withContext(Dispatchers.IO) {
            runCatching { store.getAnimeRatingHistory(profileKey) }.getOrDefault(emptyList())
        }
        if (shikimoriId <= 0) {
            shikimoriAliasesLoaded = true
            return@LaunchedEffect
        }
        // Sources may start as soon as both aliases are cached. When the cache is incomplete,
        // wait for the bounded network refresh below (then start even if it failed).
        val hasCachedAliases = !animeShikimoriName.isNullOrBlank() && !animeShikimoriRussian.isNullOrBlank()
        if (hasCachedAliases) shikimoriAliasesLoaded = true
        val cachedScore = withContext(Dispatchers.IO) {
            runCatching { store.getShikimoriAnimeInfo(shikimoriId)?.score?.toDoubleOrNull() }.getOrNull()
        }
        currentShikimoriScore = cachedScore?.takeIf { it.isFinite() && it > 0.0 }
        val details = withContext(Dispatchers.IO) {
            runCatching {
                withTimeoutOrNull(SHIKIMORI_ALIASES_TIMEOUT_MS) {
                    hd.kinoshka.app.data.api.ApiClient.shikimoriApi(context.cacheDir).details(shikimoriId)
                }
            }.getOrNull()
        }
        if (details != null) {
            currentShikimoriScore = details.score?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?: currentShikimoriScore
            animeAiredOn = details.airedOn
            details.name?.trim()?.takeIf { it.isNotEmpty() }?.let { animeShikimoriName = it }
            details.russian?.trim()?.takeIf { it.isNotEmpty() }?.let { animeShikimoriRussian = it }
        }
        shikimoriAliasesLoaded = true
    }
    val animeYear = remember(animeAiredOn) { animeAiredOn?.trim()?.take(4)?.toIntOrNull() }

    // Реальные оценки серий TMDB (через Wyzie): грузятся фоном после появления списка серий
    // и не блокируют показ источников/серий. Ключ результата — номер серии источника.
    LaunchedEffect(
        shikimoriId,
        animeTitle,
        animeShikimoriName,
        animeShikimoriRussian,
        animeYear,
        mergedEpisodes
    ) {
        if (mergedEpisodes.isEmpty()) {
            tmdbRatings = emptyMap()
            return@LaunchedEffect
        }
        val candidates = listOfNotNull(animeShikimoriRussian, animeShikimoriName, animeTitle)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        tmdbRatings = withContext(Dispatchers.IO) {
            EpisodeRatingsRepository.fetchForAnime(candidates, animeYear, mergedEpisodes)
        }
    }

    // Доля просмотра каждой серии (0..1) из сохранённых состояний плеера — питает линию прогресса
    // на плитках серий и честную точку «Продолжить с…». Ключи плеера: ks_anime_{профиль}_e{серия},
    // прогресс не зависит от озвучки.
    val playbackStateRepository = koinInject<PlaybackStateRepository>()
    // Порог «серия просмотрена» — тот же, что у плеера (по умолчанию 95%), иначе
    // плитка показывала галочку уже на 80%, а профиль/«Прогресс» оставались прежними.
    val browserPreferences = koinInject<app.marlboroadvance.mpvex.preferences.BrowserPreferences>()
    val watchedFractionThreshold = (browserPreferences.watchedThreshold.get() / 100f).coerceIn(0.5f, 1f)
    var episodeProgress by remember { mutableStateOf<Map<Int, Float>>(emptyMap()) }
    LaunchedEffect(shikimoriId, kinopoiskId) {
        val progressKey = if (shikimoriId > 0) shikimoriId + ANIME_ID_OFFSET else kinopoiskId
        if (progressKey <= 0) return@LaunchedEffect
        episodeProgress = withContext(Dispatchers.IO) {
            loadEpisodeProgress(playbackStateRepository, progressKey)
        }
    }

    // Плеер — отдельная Activity: пока он открыт, этот экран остаётся в композиции,
    // а LaunchedEffect(profileKey) второй раз не запускается. Без перечитывания на
    // ON_RESUME прогресс оставался старым (0/6) после реально просмотренной серии,
    // а галочка на только что просмотренной серии не появлялась до пересоздания экрана.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, profileKey) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && profileKey > 0) {
                scope.launch {
                    val profile = withContext(Dispatchers.IO) {
                        hd.kinoshka.app.data.local.UserStateStore(context).getProfile(profileKey)
                    }
                    watchedEpisodes = profile?.watchedEpisodes
                    profile?.totalEpisodes?.takeIf { it > 0 }?.let { knownTotalEpisodes = it }
                    episodeProgress = withContext(Dispatchers.IO) {
                        loadEpisodeProgress(playbackStateRepository, profileKey)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Точка «Продолжить с…» — не просто последняя запущенная серия, а место, где пользователь
    // реально остановился: недосмотренная серия (прогресс ниже порога) продолжается сама,
    // после досмотренной (≥ порога или отметки профиля) предлагается следующая.
    val resumeSuggestion = remember(lastPlayback, effectiveTranslations, watchedEpisodes, episodeProgress, playbackUsage, dubMediaKey, watchedFractionThreshold) {
        val watchedHigh = maxOf(
            watchedEpisodes ?: 0,
            episodeProgress.filterValues { it >= watchedFractionThreshold }.maxOfOrNull { it.key } ?: 0
        )
        val partialEpisode = episodeProgress
            .filterValues { it >= STARTED_FRACTION && it < watchedFractionThreshold }
            .maxOfOrNull { it.key }
        val launched = lastPlayback?.episodeNumber ?: 0

        val target = when {
            partialEpisode != null && (partialEpisode >= watchedHigh || partialEpisode == launched) -> partialEpisode
            launched > watchedHigh -> launched
            watchedHigh > 0 -> watchedHigh + 1
            else -> return@remember null
        }

        // Озвучка: последняя запущенная (по id, затем по имени), затем любимые из памяти просмотра.
        val candidates = buildList {
            lastPlayback?.let { last ->
                effectiveTranslations.firstOrNull { it.source == last.source && it.translationId == last.translationId }
                    ?.let(::add)
                effectiveTranslations.firstOrNull { it.source == last.source && it.title == last.translationTitle }
                    ?.let(::add)
            }
            addAll(
                effectiveTranslations.sortedWith(
                    compareByDescending<FlatTranslation> { dubUsageRank(playbackUsage, dubMediaKey, it.title).first }
                        .thenByDescending { dubUsageRank(playbackUsage, dubMediaKey, it.title).second }
                )
            )
        }.distinct()
        val translation = candidates.firstOrNull { candidate -> candidate.episodes.any { it.number >= target } }
            ?: return@remember null
        translation to translation.episodes.first { it.number >= target }
    }

    // «Продолжить с…» живёт только на первом шаге последовательности — при «Сначала серии» это
    // список серий, при «Сначала озвучки» — страница озвучек.
    val activeResumeSuggestion = if (currentStepIndex == 0) resumeSuggestion else null

    // Helper to resolve HLS stream and launch player
    fun bestTranslationForEpisode(episodeNumber: Int): FlatTranslation? {
        val matching = effectiveTranslations.filter { tr ->
            tr.episodes.isEmpty() || tr.episodes.any { it.number == episodeNumber }
        }
        if (matching.isEmpty()) return null
        val last = lastPlayback
        if (last != null) {
            matching.firstOrNull { it.source == last.source && it.translationId == last.translationId }
                ?.let { return it }
            matching.firstOrNull { it.source == last.source && it.title == last.translationTitle }
                ?.let { return it }
        }
        return matching.sortedWith(
            compareByDescending<FlatTranslation> { dubUsageRank(playbackUsage, dubMediaKey, it.title).first }
                .thenByDescending { sourceUsageRank(playbackUsage, it.source).first }
                .thenByDescending { it.episodes.size }
        ).firstOrNull()
    }

    fun resolveAndPlay(episode: AnimeEpisode, translation: FlatTranslation, source: AnimeSourceType) {
        isResolvingStream = true
        scope.launch {
            // Скачанные серии играются локально — сетевую попытку для них не пишем.
            var resolveAttempt: PlaybackAttemptSession? = null
            var resolveStartedAtMs = 0L
            var handedOff = false
            try {
                // Local-first: скачанная серия играется из офлайн-библиотеки без сети и резолва.
                val localStream = EpisodeDownloadManager
                    .findLocal(shikimoriId, kinopoiskId, source.name, translation.translationId, episode.number)
                    ?.toAnimeMediaStream()
                val stream = if (localStream != null) {
                    localStream
                } else {
                    val attempt = PlaybackAttemptRuntime.start(source.name, engine = "MPV")
                    resolveAttempt = attempt
                    resolveStartedAtMs = System.currentTimeMillis()
                    AnimeStreamResolver.resolveStream(
                        shikimoriId,
                        animeTitle,
                        source,
                        translation.translationId,
                        episode.number,
                        kinopoiskId,
                        imdbId
                    )
                }
                val elapsedMs = if (resolveAttempt != null) {
                    (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
                } else 0L
                resolveAttempt?.let { attempt ->
                    if (!attempt.isFinished) {
                        if (stream != null) {
                            attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
                        } else {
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
                        }
                    }
                }
                isResolvingStream = false
                if (stream != null) {
                    // Save last watched position. Keyed per-title: shikimori id when known,
                    // otherwise the raw Kinopoisk id — a shared key would recommend one
                    // title's dub on a completely different show.
                    val prefsKey = if (shikimoriId > 0) shikimoriId else kinopoiskId
                    context.getSharedPreferences("anime_playback_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("last_source_$prefsKey", source.name)
                        .putString("last_translation_id_$prefsKey", translation.translationId)
                        .putString("last_translation_title_$prefsKey", translation.title)
                        .putInt("last_episode_num_$prefsKey", episode.number)
                        .apply()

                    // Feed the global preference memory: this source/dub rises to the top of
                    // future lists (sheet + player dropdown).
                    val usageStore = hd.kinoshka.app.data.local.UserStateStore(context)
                    usageStore.recordSourceUsage(source)
                    usageStore.recordDubUsage(translation.title)

                    resolveAttempt?.let { attempt ->
                        if (!attempt.isFinished) {
                            PlaybackAttemptRuntime.handoff(attempt)
                            handedOff = true
                        }
                    }
                    onStreamSelected(
                        stream,
                        episode.number,
                        // Guard against JSON-null leaking as the literal string "null".
                        episode.title?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                            ?: "Серия ${episode.number}",
                        source,
                        translation.title,
                        translation.episodes,
                        effectiveTranslations,
                        translation.translationId
                    )
                    onDismissRequest()
                } else {
                    // Transient resolve failure: the page itself is fine, so surface a toast
                    // instead of the derived all-sources-failed error state.
                    android.widget.Toast.makeText(
                        context,
                        "Не удалось получить ссылку на видео для серии ${episode.number}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!handedOff) {
                    resolveAttempt?.let { attempt ->
                        if (!attempt.isFinished) attempt.finish(PlaybackAttemptOutcome.CANCELLED)
                    }
                }
                throw e
            } catch (e: Exception) {
                if (!handedOff) {
                    resolveAttempt?.let { attempt ->
                        if (!attempt.isFinished) {
                            try {
                                val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs)
                                    .coerceAtLeast(0L)
                                val failure = PlaybackAttemptRuntime.failureFor(
                                    attempt.sourceId,
                                    SourceStage.STREAM_RESOLVE,
                                    e
                                )
                                attempt.stage(
                                    SourceStageResult.failed(SourceStage.STREAM_RESOLVE, elapsedMs, failure)
                                )
                                attempt.finish(PlaybackAttemptOutcome.FAILED)
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                if (!attempt.isFinished) {
                                    attempt.finish(PlaybackAttemptOutcome.CANCELLED)
                                }
                                throw cancel
                            }
                        }
                    }
                }
                isResolvingStream = false
                android.widget.Toast.makeText(
                    context,
                    "Ошибка при запуске плеера: ${e.localizedMessage}",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun handleBack() {
        if (currentStepIndex > 0) {
            currentStepIndex--
            // Reset selections when going back
            val prevStep = playbackSequence.steps[currentStepIndex]
            when (prevStep) {
                SelectionStep.SOURCE -> {
                    selectedSourceType = null
                    selectedTranslation = null
                    selectedDub = null
                }
                SelectionStep.TRANSLATION -> {
                    selectedTranslation = null
                }
                SelectionStep.EPISODE -> {
                    selectedEpisode = null
                }
            }
        } else {
            onDismissRequest()
        }
    }

    // Редактор прогресса удалён из списка серий: прогресс двигается только просмотром
    // (плеер) или точечной отметкой серии долгим нажатием.

    fun markEpisodesWatched(throughEpisode: Int, allowDecrease: Boolean = false) {
        if (profileKey <= 0) return
        // Диалог прогресса уже ограничил значение известным тоталом; отметка конкретной
        // серии не режется, иначе «отметить серию N» могла бы отметить меньше N.
        val safeTarget = throughEpisode.coerceAtLeast(0)
        val uiHighBefore = watchedEpisodes ?: 0
        scope.launch {
            val updated = withContext(Dispatchers.IO) {
                hd.kinoshka.app.data.local.UserStateStore(context).markAnimeEpisodesWatched(
                    kinopoiskId = profileKey,
                    throughEpisode = safeTarget,
                    totalEpisodes = knownTotalEpisodes,
                    title = animeTitle,
                    allowDecrease = allowDecrease
                )
            }
            val effective = if (allowDecrease) {
                updated?.watchedEpisodes ?: safeTarget
            } else {
                maxOf(uiHighBefore, updated?.watchedEpisodes ?: safeTarget)
            }
            watchedEpisodes = effective
            updated?.totalEpisodes?.takeIf { it > 0 }?.let { knownTotalEpisodes = it }

            // Локально закрашиваем все серии до отметки включительно; при понижении прогресса
            // снимаем только синтетические «полные» доли, не трогая реальные позиции плеера.
            val knownNumbers = (
                mergedEpisodes.map { it.number } +
                    effectiveTranslations.flatMap { tr -> tr.episodes.map { it.number } } +
                    episodeProgress.keys
                ).distinct()
            val nextProgress = episodeProgress.toMutableMap()
            if (allowDecrease) {
                nextProgress.keys
                    .filter { it > effective && nextProgress[it] == 1f }
                    .forEach { nextProgress.remove(it) }
            }
            knownNumbers.filter { it <= effective }.forEach { nextProgress[it] = 1f }
            episodeProgress = nextProgress

            val message = when {
                allowDecrease && safeTarget <= 0 -> "Прогресс сброшен"
                allowDecrease -> "Прогресс сохранён"
                else -> "Отмечено просмотренным"
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Отметить ровно одну серию. Прогресс-«водораздел» (watchedEpisodes) двигаем только
     * когда серия идёт сразу за ним: иначе отметка 5-й серии прежде 1–4 выглядела бы
     * как «просмотрено 5 серий». Сама отметка хранится per-episode в PlaybackState
     * (hasBeenWatched) — её видит и пикер, и плеер; на диске она переживает перезапуск.
     */
    fun markSingleEpisodeWatched(ep: AnimeEpisode) {
        if (profileKey <= 0) return
        val uiHighBefore = watchedEpisodes ?: 0
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val store = hd.kinoshka.app.data.local.UserStateStore(context)
                // The picker may open before its async profile read finishes. Reading the
                // persisted high-water here prevents a tap on episode 1 from visually
                // resetting a profile that already has 8–12 episodes watched.
                val persisted = store.getProfile(profileKey)
                val highBefore = maxOf(persisted?.watchedEpisodes ?: 0, uiHighBefore)

                val key = "ks_anime_${profileKey}_e${ep.number}"
                val existing = playbackStateRepository.getVideoDataByTitle(key)
                val state = (existing ?: PlaybackStateEntity(
                    mediaTitle = key,
                    lastPosition = 0,
                    playbackSpeed = 1.0,
                    sid = 0,
                    subDelay = 0,
                    subSpeed = 1.0,
                    aid = 0,
                    audioDelay = 0,
                    timeRemaining = 0
                )).copy(hasBeenWatched = true)
                playbackStateRepository.upsert(state)

                val updated = if (ep.number == highBefore + 1) {
                    store.markAnimeEpisodesWatched(
                        kinopoiskId = profileKey,
                        throughEpisode = ep.number,
                        totalEpisodes = knownTotalEpisodes,
                        title = animeTitle
                    )
                } else {
                    null
                }
                Triple(highBefore, updated, persisted)
            }

            val (highBefore, updated, persisted) = result
            val effectiveHigh = maxOf(highBefore, updated?.watchedEpisodes ?: 0)
            val total = maxOf(
                knownTotalEpisodes ?: 0,
                updated?.totalEpisodes ?: 0,
                persisted?.totalEpisodes ?: 0
            )
            if (total > 0) knownTotalEpisodes = total

            // Keep the entire high-water range painted, not just the tapped episode.
            // A stale local watchedEpisodes=null used to leave only episode 1 marked.
            val nextProgress = episodeProgress.toMutableMap()
            mergedEpisodes.map { it.number }
                .filter { it <= effectiveHigh }
                .forEach { nextProgress[it] = 1f }
            nextProgress[ep.number] = 1f
            episodeProgress = nextProgress
            if (effectiveHigh > 0) watchedEpisodes = effectiveHigh
            Toast.makeText(context, "Отмечено просмотренным", Toast.LENGTH_SHORT).show()
        }
    }

    val tvLayout = rememberTvLayout()
    // ТВ-пульт без стартового фокуса мёртв: Compose сам его не ставит, и стрелки
    // ничего не двигают. Сидим фокус на «Назад» в шапке панели — дальше вниз
    // геометрически уходим в список серий/озвучек. Сам requestFocus — внутри
    // Dialog: см. комментарий у BackHandler.
    val panelFocusRequester = remember { FocusRequester() }
    // Первая строка текущего шага: после выбора серии/озвучки фокус переезжает
    // на неё, иначе следующий шаг выглядит «мёртвым» до нажатия стрелки.
    val stepFocusRequester = remember { FocusRequester() }

    Dialog(
        onDismissRequest = onDismissRequest,
        // Рисуем окно под системными барами — без этого по краям виден фон Details-экрана.
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        // На ТВ/ПК окно — боковая панель, а не модальный диалог: системное затемнение
        // окна убираем, оставляем только собственный лёгкий scrim, чтобы детали были видны.
        val dialogView = LocalView.current
        LaunchedEffect(tvLayout) {
            if (tvLayout) {
                runCatching {
                    (dialogView.parent as? DialogWindowProvider)?.window?.setDimAmount(0f)
                }
            }
        }
        // BackHandler обязан жить ВНУТРИ Dialog: у диалога своё окно и свой
        // OnBackPressedDispatcher, и back-события (в т.ч. жест) приходят только ему —
        // хендлер снаружи не срабатывает, окно закрывалось через onDismissRequest.
        BackHandler {
            handleBack()
        }
        // Фокус просим уже ВНУТРИ окна диалога: снаружи requestFocus уходил
        // в пустоту, и пульт оставался на кнопке «Смотреть» за затемнением.
        // currentStepIndex в ключах — после выбора серии/озвучки следующий шаг
        // снова получает фокус на первой строке.
        LaunchedEffect(tvLayout, currentStepIndex, isLoadingSources) {
            if (!tvLayout) return@LaunchedEffect
            kotlinx.coroutines.delay(450)
            repeat(10) {
                val focused = runCatching { stepFocusRequester.requestFocus() }.isSuccess
                if (!focused) runCatching { panelFocusRequester.requestFocus() }
                kotlinx.coroutines.delay(150)
            }
        }
        // Общее содержимое шагов: на телефоне — полноэкранный мастер, на ТВ/ПК — панель справа.
        val pickerContent: @Composable () -> Unit = {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .focusGroup()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                // Top Custom App Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = ::handleBack,
                        modifier = Modifier.focusRequester(panelFocusRequester)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp)
                    ) {
                        Text(
                            text = animeTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitleText = when (currentStep) {
                            SelectionStep.SOURCE -> "Выбор озвучки"
                            SelectionStep.TRANSLATION ->
                                selectedDub?.let { dub -> "Выбор источника • ${dub.title}" } ?: "Выбор источника"
                            // AniLiberty's dub is labeled by the source itself — avoid "AniLiberty • AniLiberty"
                            SelectionStep.EPISODE -> {
                                val tr = selectedTranslation
                                val srcName = tr?.displaySourceName() ?: selectedSourceType?.displayName
                                when {
                                    tr == null -> "Выбор серии"
                                    tr.title == srcName || srcName == null -> tr.title
                                    else -> "${tr.title} • $srcName"
                                }
                            }
                        }
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDismissRequest) {
                        Icon(Icons.Default.Close, contentDescription = "Закрыть")
                    }
                }

                // Slim progress strip: the page is usable while sources are still resolving.
                androidx.compose.animation.AnimatedVisibility(visible = isLoadingSources) {
                    val settled = queriedPickerSources.count {
                        sourceStates[it] is SourceLoadState.Ready || sourceStates[it] is SourceLoadState.Empty || sourceStates[it] is SourceLoadState.Failed
                    } + queriedCustoms.count {
                        customStates[it.id] is SourceLoadState.Ready || customStates[it.id] is SourceLoadState.Empty || customStates[it.id] is SourceLoadState.Failed
                    }
                    val total = queriedPickerSources.size + queriedCustoms.size
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Загрузка источников… $settled/$total",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Body content
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.TopCenter
                ) {
                    when {
                        isResolvingStream -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                KinoLoadingIndicator(color = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = "Получение ссылки на видеопоток...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                        errorMessage != null -> {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(48.dp)
                                )
                                Text(
                                    text = errorMessage,
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                                Button(
                                    onClick = {
                                        currentStepIndex = 0
                                        selectedSourceType = null
                                        selectedTranslation = null
                                        selectedEpisode = null
                                        // Явный повторный поиск: снимаем предохранители источников.
                                        SourceCircuitBreaker.resetAll()
                                        startPendingSources()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                ) {
                                    Text("Повторить поиск")
                                }
                            }
                        }
                        else -> {
                            AnimatedContent(
                                targetState = currentStep,
                                transitionSpec = { fadeIn() togetherWith fadeOut() },
                                label = "watchStateAnimation"
                            ) { step ->
                                when (step) {
                                    SelectionStep.SOURCE -> {
                                        SelectTranslationStep(
                                            selectedEpisode = selectedEpisode,
                                            allTranslations = effectiveTranslations,
                                            initialFocusRequester = stepFocusRequester,
                                            sourceStates = sourceStates,
                                            onRetrySource = ::retrySource,
                                            customFailures = queriedCustoms.mapNotNull { custom ->
                                                (customStates[custom.id] as? SourceLoadState.Failed)
                                                    ?.let { CustomSourceFailure(custom.id, custom.name, it.message) }
                                            },
                                            onRetryCustom = { id ->
                                                SourceCircuitBreaker.reset(id)
                                                queriedCustoms.firstOrNull { it.id == id }?.let(::startCustom)
                                            },
                                            resumeSuggestion = activeResumeSuggestion,
                                            onResumeSelected = { tr, ep -> resolveAndPlay(ep, tr, tr.source) },
                                            onDubSelected = { dub ->
                                                selectedDub = dub
                                                // Дальше всегда спрашивается источник выбранной озвучки.
                                                currentStepIndex++
                                            },
                                            playbackUsage = playbackUsage,
                                            dubMediaKey = dubMediaKey,
                                            disabledSources = disabledPickerSources,
                                            hiddenSources = hiddenPickerSources
                                        )
                                    }
                                    SelectionStep.TRANSLATION -> {
                                        val dub = selectedDub
                                        if (dub == null) {
                                            // Обе последовательности проходят шаг озвучек до шага источников;
                                            // защитный фолбэк на случай прямого попадания на шаг.
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(24.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                TextButton(onClick = ::handleBack) { Text("К выбору озвучки") }
                                            }
                                        } else {
                                            SelectSourceStep(
                                                dub = dub,
                                                selectedEpisode = selectedEpisode,
                                                initialFocusRequester = stepFocusRequester,
                                                allTranslations = effectiveTranslations,
                                                playbackUsage = playbackUsage,
                                                onSourceSelected = { tr ->
                                                    selectedTranslation = tr
                                                    selectedSourceType = tr.source

                                                    // Пропускаем оставшиеся шаги озвучек/источников — дальше серии или запуск.
                                                    var nextIdx = currentStepIndex + 1
                                                    while (nextIdx < playbackSequence.steps.size &&
                                                        (playbackSequence.steps[nextIdx] == SelectionStep.SOURCE ||
                                                         playbackSequence.steps[nextIdx] == SelectionStep.TRANSLATION)) {
                                                        nextIdx++
                                                    }

                                                    if (nextIdx < playbackSequence.steps.size) {
                                                        currentStepIndex = nextIdx
                                                    } else {
                                                        val ep = selectedEpisode ?: tr.episodes.firstOrNull()
                                                        if (ep != null) {
                                                            resolveAndPlay(ep, tr, tr.source)
                                                        }
                                                    }
                                                },
                                                downloadedCountFor = ::downloadedCountFor,
                                                activeCountFor = ::activeCountFor,
                                                onDownloadTranslation = ::downloadTranslationAll
                                            )
                                        }
                                    }
                                    SelectionStep.EPISODE -> {
                                        val episodesSource = when {
                                            selectedTranslation != null -> selectedTranslation!!.episodes
                                            selectedSourceType != null -> mergedEpisodesBySource[selectedSourceType!!] ?: mergedEpisodes
                                            else -> mergedEpisodes
                                        }

                                        SelectEpisodeStep(
                                            episodes = episodesSource,
                                            episodeTranslationCountMap = episodeTranslationCountMap,
                                            initialFocusRequester = stepFocusRequester,
                                            showDubCount = selectedTranslation == null,
                                            watchedEpisodes = watchedEpisodes,
                                            episodeProgress = episodeProgress,
                                            watchedThresholdFraction = watchedFractionThreshold,
                                            onMarkWatched = if (profileKey > 0) {
                                                { ep: AnimeEpisode -> markSingleEpisodeWatched(ep) }
                                            } else null,
                                            onMarkThrough = if (profileKey > 0) {
                                                { ep: AnimeEpisode -> markEpisodesWatched(ep.number) }
                                            } else null,
                                            ratingHistory = ratingHistory,
                                            currentScore = currentShikimoriScore,
                                            airedOn = animeAiredOn,
                                            tmdbRatings = tmdbRatings,
                                            resumeSuggestion = activeResumeSuggestion,
                                            onResumeSelected = { tr, ep -> resolveAndPlay(ep, tr, tr.source) },
                                            onEpisodeSelected = { ep ->
                                                selectedEpisode = ep
                                                val fastTranslation = if (fastEpisodeLaunch && currentStepIndex == 0) {
                                                    bestTranslationForEpisode(ep.number)
                                                } else null
                                                if (fastTranslation != null) {
                                                    resolveAndPlay(ep, fastTranslation, fastTranslation.source)
                                                } else if (currentStepIndex < playbackSequence.steps.lastIndex) {
                                                    currentStepIndex++
                                                } else {
                                                    val tr = selectedTranslation ?: return@SelectEpisodeStep
                                                    resolveAndPlay(ep, tr, selectedSourceType ?: tr.source)
                                                }
                                            },
                                            // Кнопка «скачать» на серии видна всегда: без выбранной
                                            // озвучки берём лучшую для этой серии (память просмотров/источник).
                                            onDownloadEpisode = { ep: AnimeEpisode ->
                                                val tr = selectedTranslation
                                                    ?: bestTranslationForEpisode(ep.number)
                                                if (tr != null) {
                                                    askQuality { quality ->
                                                        downloadSingleEpisode(ep, tr, quality)
                                                    }
                                                }
                                            },
                                            isEpisodeDownloaded = { num ->
                                                val tr = selectedTranslation
                                                if (tr != null) {
                                                    EpisodeDownloadManager.findLibraryEntry(
                                                        offlineKey(itemKey, tr.source.name, tr.translationId, num)
                                                    ) != null
                                                } else {
                                                    // Общий список: серия скачана в любой озвучке.
                                                    library.any { it.itemKey == itemKey && it.episodeNumber == num }
                                                }
                                            },
                                            episodeTaskFor = { num ->
                                                selectedTranslation?.let { tr ->
                                                    downloadTasks[offlineKey(itemKey, tr.source.name, tr.translationId, num)]
                                                }
                                            },
                                            offlineNumbers = library
                                                .filter { it.itemKey == itemKey }
                                                .mapTo(mutableSetOf()) { it.episodeNumber }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (tvLayout) {
            // ТВ/ПК: окно выбора — панель справа, детали остаются видны за затемнением.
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
                val panelWidth = (maxWidth * 0.42f)
                    .coerceAtLeast(380.dp)
                    .coerceAtMost(760.dp)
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
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                // На планшете не растягиваем мастер выбора на всю ширину:
                // центрированная панель (~68% окна) вместо длинных полос по краям.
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
        qualityAsk?.let { ask ->
            DownloadQualityDialog(
                onDismiss = { qualityAsk = null },
                onConfirm = { quality ->
                    qualityAsk = null
                    ask(quality)
                }
            )
        }
    }
}

/**
 * Доли просмотра серий (0..1) из сохранённых состояний плеера. Ключи — `ks_anime_{профиль}_e{серия}`;
 * используется и при первом открытии, и при возврате из плеера, иначе галочки на плитках и
 * «Продолжить с…» показывали состояние до просмотра.
 */
private suspend fun loadEpisodeProgress(
    repository: PlaybackStateRepository,
    profileKey: Int
): Map<Int, Float> {
    if (profileKey <= 0) return emptyMap()
    return repository.getStatesByTitlePrefix("ks_anime_${profileKey}_e")
        .mapNotNull { state ->
            val number = state.mediaTitle.substringAfterLast("_e").toIntOrNull()
                ?: return@mapNotNull null
            val fraction = when {
                state.hasBeenWatched -> 1f
                state.lastPosition <= 0 -> 0f
                state.timeRemaining <= 0 -> 1f
                else -> state.lastPosition.toFloat() / (state.lastPosition + state.timeRemaining)
            }
            if (fraction > 0f) number to fraction else null
        }
        .toMap()
}

/** Recency-then-frequency rank of a source in the global usage memory. */
private fun sourceUsageRank(
    usage: hd.kinoshka.app.data.local.PlaybackUsageStats,
    source: AnimeSourceType
): Pair<Long, Int> {
    val entry = usage.sources[source.name]
    return (entry?.lastUsedAt ?: 0L) to (entry?.count ?: 0)
}

/** Recency-then-frequency rank of a dub team: per-title memory first, global memory as fallback. */
private fun dubUsageRank(
    usage: hd.kinoshka.app.data.local.PlaybackUsageStats,
    mediaKey: String?,
    title: String
): Pair<Long, Int> {
    val key = title.trim().lowercase()
    val entry = mediaKey?.let { mk -> usage.titleDubs["$mk|$key"] } ?: usage.dubs[key]
    return (entry?.lastUsedAt ?: 0L) to (entry?.count ?: 0)
}

/** Провал своего источника для retry-строки (ключ — custom id, а не enum). */
private data class CustomSourceFailure(val id: String, val name: String, val message: String)

@Composable
private fun SelectTranslationStep(
    selectedEpisode: AnimeEpisode?,
    allTranslations: List<FlatTranslation>,
    initialFocusRequester: FocusRequester? = null,
    sourceStates: Map<AnimeSourceType, SourceLoadState> = emptyMap(),
    onRetrySource: (AnimeSourceType) -> Unit = {},
    // Свои источники: провалы с ретраем (карта состояний отдельно — ключ custom id).
    customFailures: List<CustomSourceFailure> = emptyList(),
    onRetryCustom: (String) -> Unit = {},
    // «Продолжить с…»: последняя озвучка/серия этого тайтла; показывается только на первом шаге.
    resumeSuggestion: Pair<FlatTranslation, AnimeEpisode>? = null,
    onResumeSelected: ((FlatTranslation, AnimeEpisode) -> Unit)? = null,
    onDubSelected: (DubGroup) -> Unit,
    playbackUsage: hd.kinoshka.app.data.local.PlaybackUsageStats = hd.kinoshka.app.data.local.PlaybackUsageStats(),
    // Per-title ключ памяти озвучек: любимая озвучка тайтла поднимается по его собственной истории.
    dubMediaKey: String? = null,
    // Выключенные/скрытые источники не показываются в pending-строках.
    disabledSources: Set<String> = emptySet(),
    hiddenSources: Set<String> = emptySet()
) {
    var filterMode by remember { mutableStateOf(FilterMode.VOICE) }
    var sortMode by remember { mutableStateOf(PickerSortMode.DEFAULT) }

    // Свайп влево/вправо переключает вкладки Озвучка/Субтитры: горизонтальный drag копится
    // и на завершении жеста сравнивается с порогом — вертикальный скролл списка не мешает.
    val density = LocalDensity.current
    var swipeAccumulatedX by remember { mutableStateOf(0f) }

    val filteredList = remember(allTranslations, filterMode, selectedEpisode) {
        val byMode = when (filterMode) {
            FilterMode.VOICE -> allTranslations.filter { it.type != "sub" && it.type != "subtitles" }
            FilterMode.SUBTITLES -> allTranslations.filter { it.type == "sub" || it.type == "subtitles" }
        }
        // При «Сначала серии» серия уже выбрана — остаются только озвучки, где она есть.
        if (selectedEpisode != null) byMode.filter { tr -> tr.episodes.any { it.number == selectedEpisode.number } }
        else byMode
    }

    // Одна строка на команду озвучки по всем источникам: дубликаты одного имени (включая
    // варианты написания AniLibria) схлопываются, источник спрашивается отдельным шагом.
    val dubGroups = remember(filteredList, playbackUsage, dubMediaKey) {
        filteredList
            .groupBy { dubTitleKey(it.title) }
            .map { (key, variants) ->
                val qualityHints = variants.flatMap { it.episodes }.mapNotNull { it.maxQuality }
                DubGroup(
                    titleKey = key,
                    title = dubFamilyDisplay(key) ?: variants.first().title.trim(),
                    voiceMode = !(variants.first().type == "sub" || variants.first().type == "subtitles"),
                    episodeCount = variants.maxOf { it.episodes.size },
                    // Лучшее качество по всем источникам озвучки — бейдж на строке озвучки.
                    qualityBadge = qualityBadgeLabel(
                        qualityHints.maxByOrNull { qualityRank(it) }
                    ),
                    bestQualityRank = qualityHints.maxOfOrNull { qualityRank(it) } ?: 0,
                    // Любимость группы — по любому из написаний имени: какую запись
                    // пользователь реально смотрел, та и поднимает всю группу.
                    favoriteRank = variants.fold(0L to 0) { best, variant ->
                        val rank = dubUsageRank(playbackUsage, dubMediaKey, variant.title)
                        if (rank.first > best.first || (rank.first == best.first && rank.second > best.second)) rank else best
                    }
                )
            }
            .sortedWith(
                compareByDescending<DubGroup> { it.favoriteRank.first }
                    .thenByDescending { it.favoriteRank.second }
                    .thenByDescending { it.episodeCount }
                    .thenBy { it.title }
            )
    }
    val sortedDubGroups = remember(dubGroups, sortMode) {
        when (sortMode) {
            PickerSortMode.DEFAULT -> dubGroups
            PickerSortMode.QUALITY -> dubGroups.sortedWith(
                compareByDescending<DubGroup> { it.bestQualityRank }
                    .thenByDescending { it.episodeCount }
            )
            PickerSortMode.EPISODES -> dubGroups.sortedWith(
                compareByDescending<DubGroup> { it.episodeCount }
                    .thenByDescending { it.bestQualityRank }
            )
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { swipeAccumulatedX = 0f },
                    onDragCancel = { swipeAccumulatedX = 0f },
                    onDragEnd = {
                        val threshold = with(density) { 80.dp.toPx() }
                        when {
                            swipeAccumulatedX <= -threshold -> filterMode = FilterMode.SUBTITLES
                            swipeAccumulatedX >= threshold -> filterMode = FilterMode.VOICE
                        }
                    }
                ) { _, dragAmount ->
                    swipeAccumulatedX += dragAmount
                }
            },
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        // Карточка продолжения просмотра — самый верх первого шага выбора.
        if (resumeSuggestion != null && onResumeSelected != null) {
            val (resumeTranslation, resumeEpisode) = resumeSuggestion
            item(key = "resume-suggestion") {
                ResumeWatchingCard(
                    translation = resumeTranslation,
                    episodeNumber = resumeEpisode.number,
                    onClick = { onResumeSelected(resumeTranslation, resumeEpisode) }
                )
            }
        }
        item {
            // Озвучка / Субтитры: скруглённые кнопки без прямоугольного ripple внутри
            // (SecondaryTabRow рисовал квадратную заливку на всю ширину таба).
            val filterOptions = listOf(FilterMode.VOICE, FilterMode.SUBTITLES)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                filterOptions.forEach { mode ->
                    val isSelected = filterMode == mode
                    val shape = RoundedCornerShape(12.dp)
                    val interaction = remember(mode) { MutableInteractionSource() }
                    Surface(
                        shape = shape,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        contentColor = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        border = if (isSelected) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
                        } else null,
                        modifier = Modifier
                            .weight(1f)
                            .clip(shape)
                            .pickerFocusBorder(interaction, shape)
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = { filterMode = mode }
                            )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (mode == FilterMode.VOICE) Icons.Default.Mic else Icons.Default.ClosedCaption,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (mode == FilterMode.VOICE) "Озвучка" else "Субтитры",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (filterMode == FilterMode.VOICE) "Озвучки" else "Субтитры",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                PickerSortButton(current = sortMode, onSelect = { sortMode = it })
            }
        }

        // Still-loading sources live only in the slim progress strip above (п. «Загрузка
        // источников… n/m»): rows on the dubs page are for failures needing a retry tap.
        // Loading rows here duplicated the sources page and pushed dubs down while Anixart
        // (tens of roundtrips) was still resolving.
        val pendingSources = ANIME_PICKER_SOURCES
            .filter { it.name !in disabledSources && it.name !in hiddenSources }
            .mapNotNull { src ->
            when (val state = sourceStates[src]) {
                is SourceLoadState.Failed -> src to state.message
                else -> null
            }
        }

        if (sortedDubGroups.isEmpty()) {
            if (pendingSources.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 64.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Нет доступных вариантов",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(
                count = sortedDubGroups.size,
                key = { index -> "dub:${sortedDubGroups[index].titleKey}" }
            ) { index ->
                val dub = sortedDubGroups[index]
                val isSub = !dub.voiceMode
                val shape = RoundedCornerShape(16.dp)
                val interaction = remember(dub.titleKey) { MutableInteractionSource() }
                Surface(
                    shape = shape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .then(
                            if (index == 0 && initialFocusRequester != null) {
                                Modifier.focusRequester(initialFocusRequester)
                            } else Modifier
                        )
                        .clip(shape)
                        .pickerFocusBorder(interaction, shape)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = { onDubSelected(dub) }
                        )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSub) MaterialTheme.colorScheme.tertiaryContainer
                                    else MaterialTheme.colorScheme.secondaryContainer
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isSub) Icons.Default.ClosedCaption else Icons.Default.Mic,
                                contentDescription = null,
                                tint = if (isSub) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = dub.title,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (dub.episodeCount > 0) {
                                Text(
                                    text = "${dub.episodeCount} эп.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        // Наивысшее качество, доступное у источников этой озвучки.
                        if (dub.qualityBadge != null) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                            ) {
                                Text(
                                    text = dub.qualityBadge,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        // Preference badge: this dub team is in the user's usage memory.
                        if (dub.favoriteRank.first > 0L) {
                            Icon(
                                imageVector = Icons.Default.History,
                                contentDescription = "Вы часто смотрите с этой озвучкой",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }

        // Failed sources sit BELOW the ready content: loaded dubs first, retry rows last.
        // (Loading progress lives in the slim strip under the header, not in this list.)
        if (pendingSources.isNotEmpty()) {
            items(
                count = pendingSources.size,
                key = { index -> "pending:${pendingSources[index].first.name}" }
            ) { index ->
                val (source, failure) = pendingSources[index]
                SourceStatusRow(
                    source = source,
                    loading = failure == null,
                    message = failure,
                    onRetry = { onRetrySource(source) }
                )
            }
        }
        // Свои — те же retry-строки при провале (Empty — норма: тайтла нет на хосте).
        if (customFailures.isNotEmpty()) {
            items(
                count = customFailures.size,
                key = { index -> "pending-custom:${customFailures[index].id}" }
            ) { index ->
                val row = customFailures[index]
                SourceStatusRow(
                    iconSourceId = AnimeSourceType.CUSTOM.name,
                    displayName = row.name,
                    loading = false,
                    message = row.message,
                    onRetry = { onRetryCustom(row.id) }
                )
            }
        }
    }
}

/** Шаг выбора источника для озвучки, выбранной на предыдущем шаге: любимые сверху, бейдж качества серии. */
@Composable
private fun SelectSourceStep(
    dub: DubGroup,
    selectedEpisode: AnimeEpisode?,
    allTranslations: List<FlatTranslation>,
    initialFocusRequester: FocusRequester? = null,
    playbackUsage: hd.kinoshka.app.data.local.PlaybackUsageStats,
    onSourceSelected: (FlatTranslation) -> Unit,
    // Офлайн-скачивание: кнопка на источнике качает все серии озвучки (при «Сначала серии» — только выбранную).
    downloadedCountFor: (FlatTranslation) -> Int = { 0 },
    activeCountFor: (FlatTranslation) -> Int = { 0 },
    onDownloadTranslation: ((FlatTranslation) -> Unit)? = null
) {
    // Варианты выбранной озвучки по источникам выводятся из актуального списка, поэтому источник,
    // догрузившийся после выбора озвучки, появляется здесь сам.
    var sortMode by remember { mutableStateOf(PickerSortMode.DEFAULT) }
    val variants = remember(allTranslations, dub, selectedEpisode, playbackUsage) {
        allTranslations
            .filter { tr ->
                dubTitleKey(tr.title) == dub.titleKey &&
                    ((tr.type == "sub" || tr.type == "subtitles") != dub.voiceMode) &&
                    (selectedEpisode == null || tr.episodes.any { it.number == selectedEpisode.number })
            }
            .sortedWith(
                compareByDescending<FlatTranslation> { sourceUsageRank(playbackUsage, it.source).first }
                    .thenByDescending { sourceUsageRank(playbackUsage, it.source).second }
                    .thenByDescending { qualityRank(it.qualityForEpisode(selectedEpisode)) }
                    .thenByDescending { it.episodes.size }
            )
    }
    // One row per source: Kodik/AniLib can return the same team under several catalogue
    // rows (e.g. "AniLibria" and "AniLibria.TV") with different translation ids, which
    // rendered as two identical "Kodik" rows. All variants here already share dub.titleKey,
    // so pick the row that covers the most episodes (then best quality) and show the source
    // once, regardless of the selected sort mode.
    val uniqueVariants = remember(variants, selectedEpisode, playbackUsage) {
        variants.groupBy { it.source }.mapNotNull { (_, rows) ->
            rows.maxWithOrNull(
                compareBy<FlatTranslation> { it.episodes.size }
                    .thenBy { qualityRank(it.qualityForEpisode(selectedEpisode)) }
                    .thenBy { sourceUsageRank(playbackUsage, it.source).first }
                    .thenBy { sourceUsageRank(playbackUsage, it.source).second }
            )
        }
    }
    val sortedVariants = remember(uniqueVariants, sortMode) {
        when (sortMode) {
            PickerSortMode.DEFAULT -> uniqueVariants
            PickerSortMode.QUALITY -> uniqueVariants.sortedWith(
                compareByDescending<FlatTranslation> { qualityRank(it.qualityForEpisode(selectedEpisode)) }
                    .thenByDescending { it.episodes.size }
            )
            PickerSortMode.EPISODES -> uniqueVariants.sortedWith(
                compareByDescending<FlatTranslation> { it.episodes.size }
                    .thenByDescending { qualityRank(it.qualityForEpisode(selectedEpisode)) }
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item(key = "source-header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Где смотреть «${dub.title}»:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                PickerSortButton(current = sortMode, onSelect = { sortMode = it })
            }
        }
        if (sortedVariants.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 64.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Нет доступных источников",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(
                count = sortedVariants.size,
                // translationId alone is not unique (the same dub studio can appear under several
                // catalogue rows of one source), and Compose hard-crashes on duplicate keys.
                key = { index -> "${sortedVariants[index].source.name}:${sortedVariants[index].translationId}:$index" }
            ) { index ->
                val tr = sortedVariants[index]
                val shape = RoundedCornerShape(16.dp)
                val interaction = remember(tr.source, tr.translationId, index) { MutableInteractionSource() }
                Surface(
                    shape = shape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .then(
                            if (index == 0 && initialFocusRequester != null) {
                                Modifier.focusRequester(initialFocusRequester)
                            } else Modifier
                        )
                        .clip(shape)
                        .pickerFocusBorder(interaction, shape)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = { onSourceSelected(tr) }
                        )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppSourceIcon(
                            sourceId = tr.source.name,
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = tr.displaySourceName(),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (tr.episodes.isNotEmpty()) {
                                Text(
                                    text = "${tr.episodes.size} эп.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (sourceUsageRank(playbackUsage, tr.source).first > 0L) {
                            Icon(
                                imageVector = Icons.Default.History,
                                contentDescription = "Вы часто смотрите этот источник",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        // Бейдж качества: выбранной серии (когда она уже выбрана) либо лучший по озвучке.
                        val badge = qualityBadgeLabel(tr.qualityForEpisode(selectedEpisode))
                        if (badge != null) {
                            Surface(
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
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        // Кнопка скачивания — в конце строки, отдельно от бейджей.
                        if (onDownloadTranslation != null && tr.episodes.isNotEmpty()) {
                            val downloaded = downloadedCountFor(tr)
                            val active = activeCountFor(tr)
                            val allDownloaded = downloaded >= tr.episodes.size
                            when {
                                allDownloaded -> {
                                    Icon(
                                        imageVector = Icons.Rounded.DownloadDone,
                                        contentDescription = "Вся озвучка скачана",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                active > 0 -> {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "$active",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                else -> {
                                    if (downloaded > 0) {
                                        Text(
                                            text = "$downloaded/${tr.episodes.size}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                    }
                                    IconButton(
                                        onClick = { onDownloadTranslation(tr) },
                                        modifier = Modifier.size(30.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Download,
                                            contentDescription = "Скачать все серии озвучки",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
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

/** Compact per-source progress/failure row shown while the page fills in progressively. */
@Composable
private fun SourceStatusRow(
    iconSourceId: String,
    displayName: String,
    loading: Boolean,
    message: String?,
    onRetry: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.6f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppSourceIcon(
                sourceId = iconSourceId,
                modifier = Modifier.size(32.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (loading) "Поиск озвучек…" else (message ?: "Ошибка"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text("Повторить", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/** Enum-источники поверх общей строки (иконка и имя — из типа). */
@Composable
private fun SourceStatusRow(
    source: AnimeSourceType,
    loading: Boolean,
    message: String?,
    onRetry: () -> Unit
) = SourceStatusRow(
    iconSourceId = source.name,
    displayName = source.displayName,
    loading = loading,
    message = message,
    onRetry = onRetry
)

/** Карточка «Продолжить с серии N»: последняя озвучка/источник тайтла, клик сразу запускает playback. */
@Composable
private fun ResumeWatchingCard(
    translation: FlatTranslation,
    episodeNumber: Int,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val interaction = remember { MutableInteractionSource() }
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(shape)
            .pickerFocusBorder(interaction, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.History,
                    contentDescription = "История просмотра",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Продолжить с серии $episodeNumber",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Text(
                    // Same-name dub ("AniLiberty") would double the source name here
                    text = if (translation.title == translation.source.displayName) translation.source.displayName
                    else "${translation.source.displayName} · ${translation.title}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SelectEpisodeStep(
    episodes: List<AnimeEpisode>,
    episodeTranslationCountMap: Map<Int, Int> = emptyMap(),
    initialFocusRequester: FocusRequester? = null,
    // Dub-count badges make sense only on the merged episode list (before a dub is picked);
    // once a dub is chosen the tile shows its quality instead.
    showDubCount: Boolean = true,
    watchedEpisodes: Int? = null,
    // Доля просмотра серии (0..1) из сохранённых состояний плеера — линия прогресса на плитке
    // и порог «считается просмотренной».
    episodeProgress: Map<Int, Float> = emptyMap(),
    // Порог «просмотрено» из настроек плеера: одна граница для галочек и для профиля.
    watchedThresholdFraction: Float = WATCHED_FRACTION_THRESHOLD,
    // Отметка «просмотрено» (кнопка в строке и пункт долгого нажатия).
    // onMarkWatched — только эта серия; onMarkThrough — эта и все предыдущие.
    onMarkWatched: ((AnimeEpisode) -> Unit)? = null,
    onMarkThrough: ((AnimeEpisode) -> Unit)? = null,
    // История community-рейтинга и дата старта показа — компактная динамика и бейджи серий.
    ratingHistory: List<AnimeRatingPoint> = emptyList(),
    currentScore: Double? = null,
    airedOn: String? = null,
    // Реальные оценки серий TMDB (ключ — номер серии источника): приоритетнее локальной
    // оценки по истории рейтинга Shikimori.
    tmdbRatings: Map<Int, EpisodeRating> = emptyMap(),
    // «Продолжить с…»: последняя озвучка/серия; карточка показывается только на первом шаге.
    resumeSuggestion: Pair<FlatTranslation, AnimeEpisode>? = null,
    onResumeSelected: ((FlatTranslation, AnimeEpisode) -> Unit)? = null,
    onEpisodeSelected: (AnimeEpisode) -> Unit,
    // Офлайн-скачивание: кнопка на серии видна, когда озвучка выбрана (иначе неизвестно,
    // какую озвучку качать — скачивание «всё» живёт на строках озвучек).
    onDownloadEpisode: ((AnimeEpisode) -> Unit)? = null,
    isEpisodeDownloaded: (Int) -> Boolean = { false },
    episodeTaskFor: (Int) -> DownloadTaskState? = { null },
    // Номера серий, скачанных хотя бы в одной озвучке: пассивная пометка для общего
    // списка серий (шаг выбора серии до выбора озвучки).
    offlineNumbers: Set<Int> = emptySet()
) {
    var isSortAscending by remember { mutableStateOf(true) }
    // Серия, для которой открыто меню долгого нажатия (скачать / отметить просмотренной).
    var actionEpisode by remember { mutableStateOf<AnimeEpisode?>(null) }

    val sortedEpisodes = remember(episodes, isSortAscending) {
        if (isSortAscending) episodes.sortedBy { it.number } else episodes.sortedByDescending { it.number }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        // Карточка продолжения просмотра — самый верх первого шага (при «Сначала серии»).
        if (resumeSuggestion != null && onResumeSelected != null) {
            val (resumeTranslation, resumeEpisode) = resumeSuggestion
            item(key = "resume-suggestion") {
                ResumeWatchingCard(
                    translation = resumeTranslation,
                    episodeNumber = resumeEpisode.number,
                    onClick = { onResumeSelected(resumeTranslation, resumeEpisode) }
                )
            }
        }
        item {
            // Только сортировка: строка «Прогресс: N/N» убрана, чтобы список серий не
            // дублировал прогресс и не давал править его вручную.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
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

        // Плитка «Оценка по сериям» убрана: оценки показываются прямо на сериях.
        if (sortedEpisodes.isEmpty()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("Список серий пуст", style = MaterialTheme.typography.bodyMedium)
                }
            }
        } else {
            items(
                count = sortedEpisodes.size,
                // Episode numbers can repeat once lists are merged across sources/seasons, so the
                // index is folded in to guarantee uniqueness.
                key = { index -> "ep:${sortedEpisodes[index].number}:$index" }
            ) { index ->
                val ep = sortedEpisodes[index]
                val fraction = episodeProgress[ep.number]
                val watchedHigh = watchedEpisodes ?: 0
                // Закодированные сезоны (season * 100000 + episode) не должны закрашиваться
                // обычным прогрессом, а прогресс, отмеченный в сезоне, — закрашивать их.
                val isWatched = (
                    watchedHigh > 0 && ep.number <= watchedHigh &&
                        (ep.number < ENCODED_EPISODE_START || watchedHigh >= ENCODED_EPISODE_START)
                    ) || (fraction != null && fraction >= watchedThresholdFraction)
                val localRating = remember(ep.number, airedOn, ratingHistory) {
                    estimatedEpisodeAirDateMillis(airedOn, ep)?.let { at ->
                        ratingAtOrNear(ratingHistory, at, EPISODE_RATING_TOLERANCE_MS)
                    }
                }
                // TMDB — реальная оценка серии; локальная оценка по истории — только фолбэк.
                val ratingBadge = tmdbRatings[ep.number]?.score ?: localRating
                val shape = RoundedCornerShape(16.dp)
                val interaction = remember(ep.number) { MutableInteractionSource() }
                val hasRowMenu = onMarkWatched != null || onMarkThrough != null || onDownloadEpisode != null
                Surface(
                    shape = shape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .then(
                            if (index == 0 && initialFocusRequester != null) {
                                Modifier.focusRequester(initialFocusRequester)
                            } else Modifier
                        )
                        .clip(shape)
                        .pickerFocusBorder(interaction, shape)
                        .combinedClickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = { onEpisodeSelected(ep) },
                            onLongClick = if (hasRowMenu) {
                                { actionEpisode = ep }
                            } else null
                        )
                ) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Иконка состояния как в beta.2: светлый круг с галочкой
                            // для просмотренной серии, тёмный круг с Play — для нет.
                            EpisodeStatusBadge(watched = isWatched, size = 40.dp)
                            Spacer(Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "Серия ${ep.number}",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isWatched) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.onSurface
                                    )

                                    val trCount = episodeTranslationCountMap[ep.number] ?: 0
                                    if (showDubCount && trCount > 1) {
                                        Surface(
                                            modifier = Modifier.padding(start = 8.dp),
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                                        ) {
                                            Text(
                                                text = "$trCount озв.",
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    } else if (!showDubCount) {
                                        val badge = qualityBadgeLabel(ep.maxQuality)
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
                                    // Оценка серии: TMDB, иначе локальная около даты выхода.
                                    // Нет ни того, ни другого — бейджа нет.
                                    if (ratingBadge != null) {
                                        Surface(
                                            modifier = Modifier.padding(start = 8.dp),
                                            shape = RoundedCornerShape(7.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Star,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(12.dp)
                                                )
                                                Spacer(modifier = Modifier.width(3.dp))
                                                Text(
                                                    text = String.format(Locale.US, "%.1f", ratingBadge),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                }
                                if (hasRealTitle(ep)) {
                                    Text(
                                        text = ep.title!!,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                } else {
                                    // Keep the row height identical whether or not the source
                                    // provides a real episode title; hiding a duplicate
                                    // "Серия 1" must not shrink the button.
                                    Spacer(modifier = Modifier.height(18.dp))
                                }
                            }
                            // Кнопка скачивания серии (когда озвучка выбрана) либо пометка «скачано»
                            // в общем списке серий.
                            if (onDownloadEpisode != null) {
                                val task = episodeTaskFor(ep.number)
                                when {
                                    isEpisodeDownloaded(ep.number) -> {
                                        Icon(
                                            imageVector = Icons.Rounded.DownloadDone,
                                            contentDescription = "Скачано",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    task != null && task.phase == DownloadPhase.FAILED -> {
                                        IconButton(
                                            onClick = { EpisodeDownloadManager.retry(task.key) },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Refresh,
                                                contentDescription = "Повторить скачивание",
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(17.dp)
                                            )
                                        }
                                    }
                                    task != null -> {
                                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                                        Spacer(modifier = Modifier.width(4.dp))
                                        IconButton(
                                            onClick = { EpisodeDownloadManager.cancel(task.key) },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Close,
                                                contentDescription = "Отменить скачивание",
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                    else -> {
                                        IconButton(
                                            onClick = { onDownloadEpisode(ep) },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Download,
                                                contentDescription = "Скачать серию",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(17.dp)
                                            )
                                        }
                                    }
                                }
                            } else if (ep.number in offlineNumbers) {
                                // Общий список серий (озвучка не выбрана): серия скачана хотя бы
                                // в одной озвучке — помечаем, local-first сыграет её офлайн.
                                Icon(
                                    imageVector = Icons.Rounded.DownloadDone,
                                    contentDescription = "Скачано (доступно офлайн)",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                        }
                        // Линия прогресса: сколько серии просмотрено и где остановился.
                        if (fraction != null && fraction >= STARTED_FRACTION && fraction < watchedThresholdFraction) {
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

    actionEpisode?.let { ep ->
        EpisodeActionsDialog(
            episode = ep,
            canDownload = onDownloadEpisode != null,
            onDownload = onDownloadEpisode?.let { download ->
                { download(ep); actionEpisode = null }
            },
            onMarkWatched = onMarkWatched?.let { mark ->
                { mark(ep); actionEpisode = null }
            },
            onMarkThrough = onMarkThrough?.let { mark ->
                { mark(ep); actionEpisode = null }
            },
            onDismiss = { actionEpisode = null }
        )
    }
}

/** Меню долгого нажатия на серии: скачивание и отметки просмотра. */
@Composable
private fun EpisodeActionsDialog(
    episode: AnimeEpisode,
    canDownload: Boolean,
    onDownload: (() -> Unit)?,
    onMarkWatched: (() -> Unit)?,
    onMarkThrough: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(vertical = 14.dp)) {
                Column(modifier = Modifier.padding(horizontal = 20.dp)) {
                    Text(
                        text = "Серия ${episode.number}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (hasRealTitle(episode)) {
                        Text(
                            text = episode.title.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                EpisodeActionRow(
                    icon = Icons.Rounded.Download,
                    title = "Скачать серию",
                    enabled = canDownload,
                    hint = if (canDownload) null else "Сначала выберите озвучку",
                    onClick = onDownload
                )
                EpisodeActionRow(
                    icon = Icons.Default.Check,
                    title = "Отметить просмотренной",
                    enabled = onMarkWatched != null,
                    onClick = onMarkWatched
                )
                EpisodeActionRow(
                    icon = Icons.Default.DoneAll,
                    title = "Отметить эту и все предыдущие",
                    enabled = onMarkThrough != null,
                    onClick = onMarkThrough
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text("Отмена") }
                }
            }
        }
    }
}

@Composable
private fun EpisodeActionRow(
    icon: ImageVector,
    title: String,
    enabled: Boolean = true,
    hint: String? = null,
    onClick: (() -> Unit)?
) {
    val shape = RoundedCornerShape(12.dp)
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 1.dp)
            .clip(shape)
            .pickerFocusBorder(interaction, shape)
            .clickable(
                enabled = enabled && onClick != null,
                interactionSource = interaction,
                indication = null,
                onClick = { onClick?.invoke() }
            )
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (hint != null) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
