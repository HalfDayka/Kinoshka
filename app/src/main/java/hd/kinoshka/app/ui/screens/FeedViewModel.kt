package hd.kinoshka.app.ui.screens

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import hd.kinoshka.app.data.feed.FeedCacheStore
import hd.kinoshka.app.data.feed.FeedChip
import hd.kinoshka.app.data.feed.FeedClipState
import hd.kinoshka.app.data.feed.FeedDiagnostics
import hd.kinoshka.app.data.feed.FeedFeatureCache
import hd.kinoshka.app.data.feed.FeedItem
import hd.kinoshka.app.data.feed.FeedItemExtras
import hd.kinoshka.app.data.feed.FeedInlineStream
import hd.kinoshka.app.data.feed.TasteFeatures
import hd.kinoshka.app.data.feed.TasteVectorStore
import hd.kinoshka.app.data.feed.franchiseKeyOf
import hd.kinoshka.app.data.feed.hasAnimeGenre
import hd.kinoshka.app.data.feed.hasCartoonGenre
import hd.kinoshka.app.data.feed.hasHentaiGenre
import hd.kinoshka.app.data.feed.normalizeGenre
import hd.kinoshka.app.data.feed.FeedRepository
import hd.kinoshka.app.data.feed.InterestProfileStore
import hd.kinoshka.app.data.feed.RutubeClipSource
import hd.kinoshka.app.data.local.UserStateStore
import hd.kinoshka.app.data.repo.AnimeRepository
import hd.kinoshka.app.data.repo.FilmsRepository
import hd.kinoshka.app.data.source.AllohaApi
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.HentaiStreamResolver
import hd.kinoshka.app.data.source.toAnimeSourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class LibraryStudyState(
    val running: Boolean = false,
    val total: Int = 0,
    val processed: Int = 0,
    val learnedTitles: Int = 0,
    val failed: Boolean = false,
    val done: Boolean = false,
    val lastFinishedAt: Long = 0L
) {
    val progress: Float
        get() = if (total <= 0) 0f else (processed.toFloat() / total).coerceIn(0f, 1f)
}

data class FeedUiState(
    val selectedChip: FeedChip = FeedChip.FILMS,
    /** Чипсы, доступные к показу: без 18+/Хентай до подтверждения возраста. */
    val adultUnlocked: Boolean = false,
    val showAdultGate: Boolean = false,
    /**
     * Sheet жанров текущего раздела (справочник его источника) + выбранный срез.
     * «Мне повезет» прыгает на случайную страницу выдачи (см. FeedViewModel.surpriseMe).
     */
    val genreOptions: List<hd.kinoshka.app.data.feed.GenreOption> = emptyList(),
    val genreKey: String? = null,
    /** Раздел, для которого сейчас показывается визард «что вам нравится» (первый вход). */
    val onboardingChip: FeedChip? = null,
    /** Лента исчерпана: показанное не повторяем, предлагаем ручной сброс. */
    val exhausted: Boolean = false,
    val items: List<FeedItem> = emptyList(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val canLoadMore: Boolean = true,
    /** Отдельное состояние изучения библиотеки — не смешивается с загрузкой карточек. */
    val libraryStudy: LibraryStudyState = LibraryStudyState(),
    val extras: Map<Int, FeedItemExtras> = emptyMap(),
    val clipStates: Map<Int, FeedClipState> = emptyMap(),
    val expandedIds: Set<Int> = emptySet(),
    /** Голос по карточке: true = лайк, false = дизлайк, null/нет ключа = не голосовал. */
    val reactions: Map<Int, Boolean> = emptyMap(),
    /** Тайтлы, добавленные в «В планах» из фида (визуальное состояние сессии). */
    val plannedIds: Set<Int> = emptySet(),
    /** Позиция пейджера — для продолжения с места при возврате на экран. */
    val currentPageIndex: Int = 0,
    /** Карточки, помеченные гардианами к удалению: убираются только когда пролистаны. */
    val pendingDropIds: Set<Int> = emptySet(),
    /** Счётчик коммитов удалений — сигнал экрану скорректировать позицию пейджера. */
    val dropCommitToken: Int = 0,
    val errorMessage: String? = null,
    /** Счётчик ручных обновлений ленты: экран показывает «Лента обновлена». */
    val refreshNonce: Int = 0,
    /** Звук включён для нативного Rutube-клипа (YouTube всегда muted). */
    val soundOn: Boolean = false,
    /** TikTok-режим: вместо обложки сразу играет сам тайтл с начала. */
    val inlineMode: Boolean = false,
    val inlineStreams: Map<Int, FeedInlineStream> = emptyMap(),
    val inlineLoading: Set<Int> = emptySet(),
    /** Полные озвучки/качества ещё резолвятся для горизонтального плеера. */
    val inlineEnriching: Set<Int> = emptySet()
)

/**
 * ViewModel фида: рекомендации строятся ПО РАЗДЕЛАМ (свой вектор вкуса у фильмов,
 * сериалов, мультиков, аниме и хентая). Последняя лента каждого раздела кэшируется
 * на диск: повторный запуск и возврат на раздел показывают её мгновенно — как в
 * коротких видео-лентах, без скелетона и сетевого шквала; свежие партии добираются
 * фоном. Показанное помнится между сессиями (без повторов), карточки несут
 * трейлерные клипы для фона.
 */
class FeedViewModel(
    context: Context,
    private val films: FilmsRepository,
    private val anime: AnimeRepository,
    private val userState: UserStateStore
) : ViewModel() {

    private val appContext = context.applicationContext
    private val interests = InterestProfileStore(context)

    /** Вектор вкуса на РАЗДЕЛ: голоса «Всё» раскладываются в вектор раздела тайтла. */
    private val tastes = FeedChip.entries.filter { it != FeedChip.ALL }
        .associateWith { TasteVectorStore(appContext, it.name) }
    private val repository = FeedRepository(
        films, anime, userState, interests,
        FeedFeatureCache(appContext),
        tasteOf = { chip -> tastes[chip] ?: tastes.getValue(FeedChip.FILMS) }
    )

    /** Снимок ленты каждого раздела на диск — мгновенный показ при повторном запуске. */
    private val cache = FeedCacheStore(appContext)

    var uiState by mutableStateOf(FeedUiState(adultUnlocked = interests.isAdultConfirmed()))
        private set

    /**
     * Единая точка read-modify-write uiState из фоновых джобов. Раньше параллельные
     * copy()-записи (8 валидационных воркеров + добор + прогрев) затирали друг друга:
     * терялись батчи и прорывались дубли kinopoiskId — краш пейджера
     * «Key ... was already used». Мьютекс сериализует фоновые записи; main-поток
     * пишет напрямую только там, где фоновая джоба ленты заведомо остановлена
     * (selectChip, тумблеры UI).
     */
    private val stateLock = Mutex()

    private suspend fun mutateState(transform: (FeedUiState) -> FeedUiState) {
        stateLock.withLock { uiState = transform(uiState) }
    }

    private var pageIndex = 0
    private var rescuePageIndex = 0
    private var pendingAdultChip: FeedChip? = null
    private var consecutiveEmptyRuns = 0
    /** Готовая к мгновенной отдаче партия СВОЕГО раздела и СВОЕГО жанра,
     *  обогретая фоном заранее. genreKey — барьер от утечек между срезами:
     *  потребитель сверяет его с текущим, чужой срез выбрасывается. */
    private data class ReadyBatch(
        val chip: FeedChip,
        val genreKey: String?,
        val items: List<FeedItem>,
        val extras: Map<Int, FeedItemExtras> = emptyMap(),
        /** Страница, до которой дошёл префетч: глобальный pageIndex двигаем только при приёме. */
        val pageIndex: Int = 0
    )

    /** Результат валидации: принятые карточки и их extras. Воркеры валидации стейт
     *  не пишут — extras прикладывает вызывающий одним обновлением вместе с items. */
    private class ValidatedBatch(
        val items: List<FeedItem>,
        val extras: Map<Int, FeedItemExtras>,
        /** Сколько сырых кандидатов реально просмотрено (остаток не выбрасываем). */
        val consumed: Int = 0
    ) {
        companion object { val EMPTY = ValidatedBatch(emptyList(), emptyMap(), 0) }
    }

    /** Префетч следующей партии; применяется только к своему разделу. */
    @Volatile private var pendingBatch: ReadyBatch? = null
    private var prefetchJob: kotlinx.coroutines.Job? = null

    /**
     * Экранные джобы (обогащение карточек, клипы, прогрев соседей): viewModel живёт на
     * уровне Activity и переживает уход с ленты, поэтому всё fire-and-forget трекаем здесь
     * и гасим в onScreenClosed — иначе сеть/декод продолжают долбить под входную
     * анимацию home (вклад в чёрный экран при спаме навигацией).
     */
    private val screenJobs: MutableSet<Job> = java.util.Collections.synchronizedSet(mutableSetOf())

    private fun launchScreen(block: suspend CoroutineScope.() -> Unit): Job =
        viewModelScope.launch(Dispatchers.IO, block = block).also { job ->
            screenJobs.add(job)
            job.invokeOnCompletion { screenJobs.remove(job) }
        }

    /** Уход с экрана ленты: остановить всё, что крутилось под неё. */
    fun onScreenClosed() {
        if (uiState.items.isNotEmpty()) persistFeedCache(uiState.selectedChip)
        loadJob?.cancel()
        prefetchJob?.cancel()
        inlinePrefetchJob?.cancel()
        inlineWarmCall?.cancel()
        // libraryJob НЕ отменяем: изучение библиотеки — фоновый процесс, который
        // должен пережить уход на страницу тайтла и вернуться с готовым прогрессом.
        // snapshot under the set's lock: cancel() completes jobs whose
        // invokeOnCompletion removes them from the same set. Iterating it directly
        // threw ConcurrentModificationException on rotation/screen close.
        val jobs = synchronized(screenJobs) { screenJobs.toList() }
        screenJobs.clear()
        jobs.forEach { it.cancel() }
        inFlightExtras.clear()
        inFlightClips.clear()
        pendingBatch = null
        // Отменённая первая загрузка не должна оставить вечный скелетон при возврате.
        if (uiState.items.isEmpty() && uiState.loading) {
            uiState = uiState.copy(loading = false)
        }
    }

    // Дедуп кандидатов чешется из нескольких фоновых джобов (добор/префетч):
    // обычный HashSet под конкурентной записью терял записи и пробивал дедуп ленты.
    private val seenCandidateIds: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Франшизы, уже показанные в текущей ленте: один сезон — один раз. */
    private val seenFranchises: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val inFlightClips: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val inFlightExtras: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Соседи, чьи детали уже прогреты — повторный свайп не бьёт по сети. */
    private val warmedIds = mutableSetOf<Int>()

    /**
     * TikTok-режим: текущая карточка резолвится сразу, следующие — отложенно, по одной.
     * Задача перезапускается на каждом свайпе; резолв текущей карточки она не отменяет.
     */
    private var inlinePrefetchJob: Job? = null
    /**
     * The theater warms up to six next titles; without a cap every resolver starts
     * at once and the currently playing video loses bandwidth. Two slots keep the
     * current + next stream fast while the rest queue behind them.
     */
    private val inlineResolveSlots = kotlinx.coroutines.sync.Semaphore(permits = 2)
    /** Карточка, вокруг которой построен текущий прогрев (повторный показ той же — no-op). */
    private var inlinePrefetchAnchorId: Int? = null
    /** Соседи, для которых уже идёт фоновый резолв (в inlineLoading их не кладём). */
    private val inlinePrefetching: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Полностью прогретые соседи: не резолвим и не качаем их повторно. */
    private val warmedInlineIds: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val inlineEnriching: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val fullPlaybackWarmed: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Текущий блокирующий запрос прогрева — отменяем при свайпе/уходе с экрана. */
    @Volatile private var inlineWarmCall: Call? = null

    /** Лёгкий клиент только для прогрева первых байт: connect 8 с, read 12 с, весь вызов ≤ 10 с. */
    private val inlineWarmClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private var loadJob: kotlinx.coroutines.Job? = null
    private var libraryJob: kotlinx.coroutines.Job? = null
    private var libraryForceQueued = false
    private var libraryRefreshInProgress = false
    private var openedOnce = false
    private val cacheSaveLock = Mutex()

    init {
        // Сохранённые голоса должны быть видны сразу после перезапуска.
        runCatching {
            uiState = uiState.copy(reactions = interests.reactions())
        }
    }

    /**
     * Первый показ экрана: лента стартует из кэша прошлой сессии — мгновенно.
     * Изучение библиотеки идёт ОТДЕЛЬНЫМ состоянием и не задерживает первые карточки.
     */
    fun onScreenOpened() {
        if (openedOnce) {
            onScreenVisible()
            return
        }
        openedOnce = true
        // Показанное раньше — сразу в локальный дедуп.
        seenCandidateIds.addAll(interests.seenFeedIds())
        viewModelScope.launch(Dispatchers.IO) {
            FeedDiagnostics.maybeAutoWrite(appContext, interests)
        }

        val nextOnboarding = ONBOARDING_ORDER.firstOrNull { !interests.isChipOnboarded(it.name) }
        if (nextOnboarding != null) {
            // Лента подождёт ответа: выбранные жанры должны попасть в первую выдачу.
            uiState = uiState.copy(onboardingChip = nextOnboarding)
        } else if (uiState.items.isEmpty()) {
            selectChip(uiState.selectedChip)
        }
        launchLibraryStudy(forceNetwork = false)
    }

    private fun matchesLibraryTitle(item: FeedItem, excludedTitles: Set<String>): Boolean {
        fun key(raw: String?): String =
            raw.orEmpty().lowercase().replace(Regex("[^a-zа-яё0-9]+"), "")
        val title = key(item.title)
        val original = key(item.originalTitle)
        return (title.length >= 3 && title in excludedTitles) ||
            (original.length >= 3 && original in excludedTitles)
    }

    /**
     * Возврат на ленту (из карточки/плеера): убираем из текущего списка то, что уже
     * попало в библиотеку, и подхватываем сохранённые голоса. Кэш раздела инвалидируется.
     */
    fun onScreenVisible() {
        viewModelScope.launch(Dispatchers.IO) {
            seedIdsCache = null
            val excluded = repository.libraryExcludedIds()
            val excludedTitles = repository.libraryExcludedTitles()
            val reactions = runCatching { interests.reactions() }.getOrDefault(uiState.reactions)
            if (excluded.isEmpty() && excludedTitles.isEmpty() && reactions == uiState.reactions) return@launch
            var removedAny = false
            mutateState { st ->
                val currentId = st.items.getOrNull(st.currentPageIndex)?.kinopoiskId
                val filtered = st.items.filterNot { item ->
                    item.kinopoiskId in excluded || matchesLibraryTitle(item, excludedTitles)
                }
                val kept = filtered
                    .groupBy { franchiseKeyOf(it.title) ?: "id:${it.kinopoiskId}" }
                    .flatMap { (_, group) ->
                        if (group.size == 1) group else group.sortedBy { it.year ?: Int.MAX_VALUE }.take(1)
                    }
                val removed = st.items.size - kept.size
                if (removed == 0 && reactions == st.reactions) return@mutateState st
                removedAny = removed > 0
                val newIndex = when {
                    currentId == null -> 0
                    else -> kept.indexOfFirst { it.kinopoiskId == currentId }.takeIf { it >= 0 }
                        ?: st.currentPageIndex.coerceIn(0, (kept.size - 1).coerceAtLeast(0))
                }
                st.copy(
                    items = kept,
                    reactions = reactions,
                    currentPageIndex = newIndex,
                    dropCommitToken = st.dropCommitToken + if (removed > 0) 1 else 0
                )
            }
            if (removedAny) {
                FeedDiagnostics.record("возврат на ленту: убрано просмотренного ${excluded.size} id из кэша")
                cache.clear(uiState.selectedChip)
            }
        }
        if (!uiState.libraryStudy.done && libraryJob?.isActive != true) {
            val partial = uiState.libraryStudy.total > uiState.libraryStudy.processed
            launchLibraryStudy(forceNetwork = partial || uiState.libraryStudy.failed)
        }
        // Если экран покинули во время загрузки, вернувшись, не оставляем вечный
        // скелетон: пустой список при неактивной загрузке перезапускает раздел.
        if (uiState.items.isEmpty() && !uiState.loading && uiState.onboardingChip == null) {
            selectChip(uiState.selectedChip)
        }
    }

    /** Отдельная загрузка изучения библиотеки: прогресс виден, лента не блокируется. */
    private fun launchLibraryStudy(forceNetwork: Boolean, userRefresh: Boolean = false) {
        if (libraryJob?.isActive == true) return
        if (userRefresh) libraryRefreshInProgress = true
        libraryJob = viewModelScope.launch(Dispatchers.IO) {
            // Первая страница ленты имеет приоритет: изучение библиотеки стартует,
            // когда карточки уже показаны (но не ждёт бесконечно при ошибке/онбординге).
            kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                while (uiState.items.isEmpty() && uiState.loading) {
                    kotlinx.coroutines.delay(80)
                }
            }
            mutateState {
                it.copy(
                    libraryStudy = LibraryStudyState(
                        running = true,
                        total = 0,
                        processed = 0,
                        done = false,
                        failed = false
                    )
                )
            }
            val result = runCatching {
                repository.refreshInterests(force = forceNetwork) { processed, total ->
                    uiState = uiState.copy(
                        libraryStudy = uiState.libraryStudy.copy(
                            running = true,
                            total = total,
                            processed = processed
                        )
                    )
                }
            }
            val learnedOk = result.getOrDefault(false)
            val snapshot = uiState.libraryStudy
            val complete = learnedOk && (snapshot.total == 0 || snapshot.processed >= snapshot.total)
            val failed = result.isFailure || !learnedOk
            mutateState { st ->
                st.copy(
                    libraryStudy = st.libraryStudy.copy(
                        running = false,
                        done = !failed && complete,
                        failed = failed,
                        learnedTitles = if (failed) st.libraryStudy.learnedTitles else st.libraryStudy.processed,
                        lastFinishedAt = System.currentTimeMillis()
                    )
                )
            }
            seedIdsCache = null
            if (libraryForceQueued) {
                libraryForceQueued = false
                repository.invalidateFeatureCache()
                launchLibraryStudy(forceNetwork = true, userRefresh = true)
                return@launch
            }
            if (failed) {
                FeedDiagnostics.record("изучение библиотеки не удалось: ${result.exceptionOrNull()?.javaClass?.simpleName}")
            } else {
                FeedDiagnostics.record(
                    "библиотека изучена: ${uiState.libraryStudy.processed}/${uiState.libraryStudy.total}"
                )
                // Вся библиотека может не влезть в один 20-секундный проход.
                // Продолжаем фоном, не заставляя пользователя снова открывать ленту.
                if (!complete) {
                    viewModelScope.launch {
                        kotlinx.coroutines.delay(1_500L)
                        launchLibraryStudy(forceNetwork = true)
                    }
                } else if (libraryRefreshInProgress) {
                    // После ручного обновления вкусов пересобираем ленту,
                    // чтобы изменения были видны сразу, а не через сутки.
                    libraryRefreshInProgress = false
                    cache.clearAll()
                    restartFeed(uiState.selectedChip)
                }
            }
        }
    }

    /** Ручное обновление вкусов из настроек ленты. */
    fun refreshLibraryTastes() {
        if (libraryJob?.isActive == true) {
            // Не теряем нажатие: текущий проход закончится и сразу пойдёт принудительный.
            libraryForceQueued = true
            uiState = uiState.copy(
                libraryStudy = uiState.libraryStudy.copy(running = true)
            )
            return
        }
        repository.invalidateFeatureCache()
        launchLibraryStudy(forceNetwork = true, userRefresh = true)
    }

    /** Пользователь отметил жанры в визарде: сразу в профиль весов и в вектор раздела. */
    fun saveTastes(chip: FeedChip, likedGenres: List<String>) {
        interests.markChipOnboarded(chip.name)
        viewModelScope.launch(Dispatchers.IO) {
            likedGenres.forEach { genre -> interests.applyFeedback(listOf(genre), liked = true) }
            tastes[chip]?.addOnboardingGenres(likedGenres)
            seedIdsCache = null
        }
        advanceOnboarding()
    }

    /** Пропустил визард — больше не показываем для этого раздела. */
    fun skipTastes(chip: FeedChip) {
        interests.markChipOnboarded(chip.name)
        advanceOnboarding()
    }

    private fun advanceOnboarding() {
        val next = ONBOARDING_ORDER.firstOrNull { !interests.isChipOnboarded(it.name) }
        if (next != null) {
            uiState = uiState.copy(onboardingChip = next)
        } else {
            uiState = uiState.copy(onboardingChip = null)
            if (uiState.items.isEmpty()) selectChip(uiState.selectedChip)
        }
    }

    fun selectChip(chip: FeedChip) {
        if (chip.isAdultChip && !uiState.adultUnlocked) {
            pendingAdultChip = chip
            uiState = uiState.copy(showAdultGate = true)
            return
        }
        if (chip == uiState.selectedChip && uiState.items.isNotEmpty()) return
        // Уходим с текущего раздела — фиксируем его позицию, чтобы возврат
        // не начинался с первой карточки.
        if (uiState.items.isNotEmpty()) persistFeedCache(uiState.selectedChip)
        // Жанр запоминается за разделом: подсветка и справочник — свои у каждого чипса.
        // Синхронно — только мгновенная обратная связь (таб, скелетон); сам перезапуск
        // уходит в restartFeed (там дожимается старая джоба).
        uiState = uiState.copy(
            selectedChip = chip,
            genreKey = repository.feedGenreKey(chip),
            genreOptions = emptyList(),
            loading = true,
            errorMessage = null
        )
        if (chip != FeedChip.ALL) loadGenreOptionsIfNeeded(chip)
        restartFeed(chip)
    }

    /**
     * Перезапуск выдачи раздела с нуля: смена чипса/жанра, «Мне повезет».
     * Старая загрузка и префетч ДОЖИМАЮТСЯ (cancelAndJoin) до сброса стейта:
     * голый cancel() асинхронен, и хвост отменённой джобы (publishChunk, запись
     * pendingBatch) приземлялся поверх уже очищенного стейта — жанры текли друг
     * в друга. Сериализация через resetMutex: быстрые тапы выстраиваются в очередь.
     */
    private val resetMutex = Mutex()

    private fun restartFeed(chip: FeedChip, startPage: Int = 1) {
        viewModelScope.launch(Dispatchers.IO) {
            resetMutex.withLock {
                loadJob?.cancelAndJoin()
                prefetchJob?.cancelAndJoin()
                pendingBatch = null
                seenFranchises.clear()
                mutateState {
                    it.copy(
                        selectedChip = chip,
                        items = emptyList(),
                        loading = true,
                        canLoadMore = true,
                        exhausted = false,
                        extras = emptyMap(),
                        clipStates = emptyMap(),
                        expandedIds = emptySet(),
                        reactions = runCatching { interests.reactions() }.getOrDefault(emptyMap()),
                        currentPageIndex = 0,
                        pendingDropIds = emptySet(),
                        errorMessage = null
                    )
                }
                pageIndex = (startPage - 1).coerceAtLeast(0)
                rescuePageIndex = 0
                loadMoreInternal()
            }
        }
    }

    fun dismissAdultGate() {
        pendingAdultChip = null
        uiState = uiState.copy(showAdultGate = false)
    }

    /** Раздел, для которого уже загружен справочник жанров (сброс при смене чипса). */
    private var genresLoadedFor: FeedChip? = null
    private val genreOptionsByChip = mutableMapOf<FeedChip, List<hd.kinoshka.app.data.feed.GenreOption>>()

    /**
     * Sheet жанров раздела: справочник его источника тянется один раз.
     * У «Всё» единого справочника нет (смесь KP и Шикимори) — sheet там не показываем.
     */
    fun loadGenreOptionsIfNeeded(chip: FeedChip) {
        if (chip == FeedChip.ALL || genresLoadedFor == chip) return
        genreOptionsByChip[chip]?.let { cached ->
            genresLoadedFor = chip
            uiState = uiState.copy(genreOptions = cached)
            return
        }
        genresLoadedFor = chip
        viewModelScope.launch(Dispatchers.IO) {
            // Диск-кэш показываем сразу, сеть догоняет в фоне.
            runCatching { cache.loadGenres(chip) }.getOrNull()?.let { cached ->
                genreOptionsByChip[chip] = cached
                mutateState { st -> if (st.selectedChip == chip) st.copy(genreOptions = cached) else st }
            }
            val options = when (chip) {
                FeedChip.ANIME -> runCatching { repository.animeGenreOptions() }.getOrDefault(emptyList())
                FeedChip.HENTAI -> runCatching { repository.hentaiTagOptions() }.getOrDefault(emptyList())
                else -> runCatching { repository.kpGenreOptions() }.getOrDefault(emptyList())
            }.sortedBy { it.title.lowercase() }
            if (options.isNotEmpty()) {
                genreOptionsByChip[chip] = options
                runCatching { cache.saveGenres(chip, options) }
                mutateState { st -> if (st.selectedChip == chip) st.copy(genreOptions = options) else st }
            } else if (genreOptionsByChip[chip].isNullOrEmpty()) {
                genresLoadedFor = null // справочник не приехал — ретрай при следующем входе
            }
        }
    }

    /**
     * Срез ленты раздела по жанру sheet (null = сброс к обычной выдаче):
     * пересбор с нуля. Выбор запоминается за разделом.
     */
    fun selectFeedGenre(key: String?) {
        val chip = uiState.selectedChip
        if (chip == FeedChip.ALL || repository.feedGenreKey(chip) == key) return
        val title = uiState.genreOptions.firstOrNull { it.key == key }?.title
        repository.setFeedGenre(chip, key, title)
        uiState = uiState.copy(genreKey = key, loading = true, errorMessage = null)
        // Дисковый снимок хранит старый срез — без сброса лента
        // поднимет его вместо новой выдачи.
        cache.clear(chip)
        restartFeed(chip)
    }

    /** «Мне повезет»: случайная страница выдачи раздела с нового места. */
    fun surpriseMe() {
        val chip = uiState.selectedChip
        // Иначе restoreFromCache поднимет начало выдачи вместо случайной страницы.
        cache.clear(chip)
        uiState = uiState.copy(loading = true, errorMessage = null)
        restartFeed(chip, startPage = (1..8).random())
    }

    fun confirmAdultGate() {
        interests.setAdultConfirmed()
        uiState = uiState.copy(adultUnlocked = true, showAdultGate = false)
        val pending = pendingAdultChip
        pendingAdultChip = null
        if (pending != null) selectChip(pending)
    }

    fun loadMore() {
        if (uiState.loading || uiState.loadingMore) return
        if (!uiState.canLoadMore && uiState.errorMessage == null) return
        if (uiState.errorMessage != null) {
            uiState = uiState.copy(canLoadMore = true, errorMessage = null)
        }
        loadMoreInternal()
    }

    /**
     * Добор до батча свежих карточек. Повторов НЕТ: показанное исключается и в сессии,
     * и между запусками. Когда лента честно исчерпана — ставим [FeedUiState.exhausted],
     * повторный просмотр возможен только по явной кнопке сброса ([resetSeenAndRestart]).
     *
     * Терминальное состояние (loading=false) гарантируется ЛЮБЫМ исходом: сбой сети
     * или неожиданный экспешн снимает загрузку, вкладка не остаётся на вечном скелетоне.
     */
    private fun loadMoreInternal() {
        val chip = uiState.selectedChip
        if (pageIndex == 0) uiState = uiState.copy(loading = true) else uiState = uiState.copy(loadingMore = true)

        loadJob = viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                // Кэш прошлой сессии применяется мгновенно: карточки уже собраны,
                // провалидированы и обогрещены, скелетона и сетевых запросов нет.
                // Свежая партия добирается фоном поверх кэша.
                if (restoreFromCache(chip)) {
                    scheduleRefill(chip)
                    return@runCatching
                }

                // Готовые партии применяются только к СВОЕМУ разделу и СВОЕМУ жанру:
                // префетч, завершившийся уже после переключения, выбрасывается — иначе
                // карточки одного среза утекали бы в другой.
                pendingBatch?.let { pre ->
                    pendingBatch = null
                    if (pre.chip == chip &&
                        pre.genreKey == repository.feedGenreKey(chip) &&
                        applyReadyBatch(pre, "партия «${chip.title}» из префетча: +")
                    ) return@runCatching
                }

                val collected = mutableListOf<FeedItem>()
                val collectedExtras = mutableMapOf<Int, FeedItemExtras>()
                var attempts = 0
                var published = false
                val rawCandidates = mutableListOf<FeedItem>()
                while (collected.size < MIN_BATCH && attempts < MAX_PAGES_PER_LOAD) {
                    val nextPage = pageIndex + 1
                    val loaded = runCatching { repository.page(chip, nextPage, rememberSeedIds()) }
                        .onFailure { Log.w(TAG, "page($nextPage) failed: ${it.javaClass.simpleName}") }
                        .getOrNull()
                    attempts++
                    pageIndex = nextPage
                    if (loaded == null) continue

                    loaded.filter { item ->
                        item.kinopoiskId !in seenCandidateIds &&
                            franchiseAllowed(item) &&
                            rawCandidates.none { it.kinopoiskId == item.kinopoiskId } &&
                            uiState.items.none { it.kinopoiskId == item.kinopoiskId }
                    }.forEach { rawCandidates += it }

                    // Первый экран не ждёт всю партию: набрался кусок — валидируем и
                    // публикуем сразу, остальное доезжает под полосой прогресса.
                    if (rawCandidates.size >= VALIDATION_BATCH ||
                        (!published && rawCandidates.size >= MIN_BATCH)
                    ) {
                        // Валидация ДО показа: рейтинг ≥ порога, живой постер, жанры по разделу.
                        val validated = validateBatch(chip, rawCandidates)
                        if (validated.consumed > 0) {
                            rawCandidates.subList(0, validated.consumed.coerceAtMost(rawCandidates.size)).clear()
                        }
                        seenCandidateIds.addAll(validated.items.map { it.kinopoiskId })
                        rememberFranchises(validated.items)
                        collected += validated.items
                        collectedExtras += validated.extras
                        if (validated.items.isNotEmpty() && coroutineContext.isActive) {
                            published = true
                            publishChunk(collected, collectedExtras)
                            // Первые карточки уже видны — сохраняем их для мгновенного
                            // следующего входа, не дожидаясь конца всей партии.
                            persistFeedCache(chip)
                        }
                    }
                }

                // Спасательный круг: ротация источников упёрлась в виденное — добираем
                // чистым популярным со своим счётчиком, чтобы не крутить одни и те же слоты.
                if (collected.size < MIN_BATCH) {
                    var rescueAttempts = 0
                    while (collected.size < MIN_BATCH && rescueAttempts < RESCUE_PAGES_MAX) {
                        rescueAttempts++
                        rescuePageIndex++
                        val loaded = runCatching { repository.rescuePopular(rescuePageIndex, chip) }.getOrNull()
                        if (loaded.isNullOrEmpty()) break // популярное кончилось/недоступно
                        val freshRaw = loaded.filter { item ->
                            item.kinopoiskId !in seenCandidateIds &&
                                collected.none { c -> c.kinopoiskId == item.kinopoiskId } &&
                                uiState.items.none { it.kinopoiskId == item.kinopoiskId }
                        }
                        if (freshRaw.isEmpty()) continue
                        val freshValidated = validateBatch(chip, freshRaw.take(VALIDATION_BATCH))
                        freshValidated.items.forEach { seenCandidateIds.add(it.kinopoiskId) }
                        rememberFranchises(freshValidated.items)
                        collected += freshValidated.items
                        collectedExtras += freshValidated.extras
                    }
                    if (rescueAttempts > 0) {
                        FeedDiagnostics.record("спас-добор «${chip.title}»: +${collected.size} всего после $rescueAttempts стр. популярного")
                    }
                }

                // Отменённая загрузка (переключение чипса) — не трогаем состояние.
                if (!coroutineContext.isActive) return@runCatching

                if (collected.isNotEmpty()) {
                    interests.markSeenInFeed(collected.map { it.kinopoiskId })
                    consecutiveEmptyRuns = 0
                    FeedDiagnostics.record("партия «${chip.title}»: +${collected.size} карточек за $attempts стр.")
                    mutateState { st ->
                        st.copy(
                            // Дедуп на границе стейта: сквозной барьер — никакая гонка
                            // дедупа кандидатов не должна ронять пейджер дублем ключа.
                            items = (st.items + collected).distinctBy { it.kinopoiskId },
                            extras = st.extras + collectedExtras,
                            loading = false,
                            loadingMore = false,
                            canLoadMore = true,
                            exhausted = false,
                            errorMessage = null
                        )
                    }
                    persistFeedCache(chip)
                    // Сразу греем следующую: к моменту добора она уже готова.
                    scheduleRefill(chip)
                    return@runCatching
                }

                consecutiveEmptyRuns++
                // Исчерпание фиксируем после двух пустых забегов подряд: без повторов.
                val exhaustedNow = consecutiveEmptyRuns >= 2 || uiState.items.isEmpty()
                mutateState { st ->
                    st.copy(
                        loading = false,
                        loadingMore = false,
                        canLoadMore = !exhaustedNow,
                        exhausted = exhaustedNow && st.items.isNotEmpty(),
                        errorMessage = if (st.items.isEmpty()) "Не удалось загрузить рекомендации. Проверьте сеть." else null
                    )
                }
            }.onFailure { e ->
                // Отмена (переключение вкладки) — легальный исход, пробрасываем дальше.
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e(TAG, "load($chip) failed", e)
                mutateState { st ->
                    st.copy(
                        loading = false,
                        loadingMore = false,
                        canLoadMore = st.items.isNotEmpty(),
                        errorMessage = if (st.items.isEmpty()) "Не удалось загрузить рекомендации. Проверьте сеть." else null
                    )
                }
            }
        }
    }

    /**
     * Готовая партия (префетч добора) прикладывается мгновенно:
     * дедуп против уже показанного, пометка «виденное», сразу греем следующую.
     */
    private suspend fun applyReadyBatch(batch: ReadyBatch, logPrefix: String): Boolean {
        var freshIds: List<Int> = emptyList()
        mutateState { st ->
            val freshNow = batch.items.filter { live ->
                seenCandidateIds.add(live.kinopoiskId) && st.items.none { it.kinopoiskId == live.kinopoiskId }
            }
            freshIds = freshNow.map { it.kinopoiskId }
            if (freshNow.isEmpty()) st else st.copy(
                // Дедуп на границе стейта — см. комментарий в loadMoreInternal.
                items = (st.items + freshNow).distinctBy { it.kinopoiskId },
                extras = st.extras + batch.extras,
                loading = false,
                loadingMore = false,
                canLoadMore = true,
                exhausted = false,
                errorMessage = null
            )
        }
        if (freshIds.isEmpty()) return false
        rememberFranchises(batch.items.filter { it.kinopoiskId in freshIds })
        // Только принятая партия сдвигает глобальную ротацию. Если префетч выброшен
        // при смене раздела, страница не «потеряется» вместе с ним.
        if (batch.pageIndex > pageIndex) pageIndex = batch.pageIndex
        interests.markSeenInFeed(freshIds)
        consecutiveEmptyRuns = 0
        FeedDiagnostics.record("$logPrefix${freshIds.size}")
        persistFeedCache(batch.chip)
        // Сразу греем следующую: к моменту добора она уже готова.
        scheduleRefill(batch.chip)
        return true
    }

    /**
     * Мгновенный показ ленты из кэша прошлой сессии: карточки уже провалидированы
     * и обогащены при сборке. Восстановленные карточки повторно «seen» не пишутся
     * (они уже в InterestProfileStore, откуда собран локальный дедуп), pageIndex
     * продолжает ротацию с сохранённого места. Только для пустой ленты — текущую
     * ленту и её pageIndex восстановление не трогает.
     */
    private suspend fun restoreFromCache(chip: FeedChip): Boolean {
        if (uiState.items.isNotEmpty()) return false
        val snapshot = runCatching { cache.load(chip) }.getOrNull() ?: return false
        if (snapshot.items.isEmpty()) return false
        // Кэш мог пережить просмотр тайтла: не показываем то, что уже в библиотеке.
        val excluded = runCatching { repository.libraryExcludedIds() }.getOrDefault(emptySet())
        val excludedTitles = runCatching { repository.libraryExcludedTitles() }.getOrDefault(emptySet())
        val freshFiltered = snapshot.items.filterNot { item ->
            item.kinopoiskId in excluded || matchesLibraryTitle(item, excludedTitles)
        }
        val fresh = freshFiltered
            .groupBy { franchiseKeyOf(it.title) ?: "id:${it.kinopoiskId}" }
            .flatMap { (_, group) ->
                if (group.size == 1) group else group.sortedBy { it.year ?: Int.MAX_VALUE }.take(1)
            }
        if (fresh.size < 4) {
            cache.clear(chip)
            return false
        }
        pageIndex = snapshot.pageIndex
        val freshIds = fresh.map { it.kinopoiskId }.toSet()
        rememberFranchises(fresh)
        val reactions = runCatching { interests.reactions() }.getOrDefault(uiState.reactions)
        val restoredIndex = (snapshot.lastItemId ?: runCatching { cache.loadPosition(chip) }.getOrNull())
            ?.let { id -> fresh.indexOfFirst { it.kinopoiskId == id } }
            ?.takeIf { it >= 0 }
            ?: 0
        mutateState { st ->
            if (st.items.isNotEmpty()) st else st.copy(
                items = fresh,
                extras = snapshot.extras.filterKeys { it in freshIds },
                reactions = reactions,
                currentPageIndex = restoredIndex,
                loading = false,
                loadingMore = false,
                canLoadMore = true,
                exhausted = false,
                errorMessage = null
            )
        }
        FeedDiagnostics.record(
            "лента «${chip.title}» поднята из кэша: ${fresh.size} карточек" +
                if (fresh.size != snapshot.items.size) " (убрано ${snapshot.items.size - fresh.size})" else ""
        )
        return true
    }

    /**
     * Снимок текущей ленты раздела — на диск: следующий запуск и возврат на раздел
     * начнутся с него. Гарды-удалённые карточки в снимок не попадают.
     */
    private fun persistFeedCache(chip: FeedChip) {
        val items = uiState.items
            .filter { it.kinopoiskId !in uiState.pendingDropIds }
            .takeLast(CACHE_MAX_ITEMS)
        val ids = items.map { it.kinopoiskId }.toSet()
        val extras = uiState.extras.filterKeys { it in ids }
        val savedPageIndex = pageIndex
        val lastItemId = uiState.items.getOrNull(uiState.currentPageIndex)
            ?.takeIf { it.kinopoiskId !in uiState.pendingDropIds }
            ?.kinopoiskId
        viewModelScope.launch(Dispatchers.IO) {
            cacheSaveLock.withLock {
                runCatching { cache.save(chip, items, extras, savedPageIndex, lastItemId) }
            }
        }
    }

    /**
     * Промежуточная публикация проверенного куска: карточки видны сразу, добор
     * продолжается под полосой прогресса. loadingMore=true блокирует повторный
     * loadMore, пока загрузка не завершится финальным обновлением.
     */
    private suspend fun publishChunk(
        collected: List<FeedItem>,
        collectedExtras: Map<Int, FeedItemExtras>
    ) {
        mutateState { st ->
            st.copy(
                items = (st.items + collected).distinctBy { it.kinopoiskId },
                extras = st.extras + collectedExtras,
                loading = false,
                loadingMore = true,
                canLoadMore = true,
                exhausted = false,
                errorMessage = null
            )
        }
    }

    /** Явный сброс по кнопке на конце ленты: чистим «виденное» и начинаем заново. */
    fun resetSeenAndRestart() {
        interests.clearSeenFeed()
        seenCandidateIds.clear()
        consecutiveEmptyRuns = 0
        pageIndex = 0
        rescuePageIndex = 0
        prefetchJob?.cancel()
        pendingBatch = null
        // «Начать заново» отменяет и кэш всех разделов — ленты пересобираются с нуля.
        cache.clearAll()
        // selectChip() здесь не подходит: он делает ранний return, если раздел тот же
        // и в списке уже есть карточки, — кнопка «Показать всё заново» не работала.
        uiState = uiState.copy(
            loading = true,
            errorMessage = null,
            refreshNonce = uiState.refreshNonce + 1
        )
        restartFeed(uiState.selectedChip)
    }

    /** Экран показал «Лента обновлена» — сбрасываем одноразовый флаг. */
    fun clearRefreshNotice() {
        if (uiState.refreshNonce != 0) {
            uiState = uiState.copy(refreshNonce = 0)
        }
    }

    /** Повтор после ошибки: список пуст, поэтому снимаем флаг canLoadMore. */
    fun retryLoad() {
        if (uiState.loading || uiState.loadingMore) return
        uiState = uiState.copy(canLoadMore = true, errorMessage = null, loading = true)
        loadMoreInternal()
    }

    /**
     * Фоновый префетч следующей партии: страницы + валидация + прогрев картинок
     * заранее, чтобы добор не заставлял ждать у конца ленты. Партия помечается
     * разделом — при переключении вкладки она просто выбрасывается потребителем.
     */
    private fun scheduleRefill(chip: FeedChip) {
        if (prefetchJob?.isActive == true || pendingBatch != null) return
        if (!uiState.canLoadMore) return
        prefetchJob = viewModelScope.launch(Dispatchers.IO) {
            val raw = mutableListOf<FeedItem>()
            var attempts = 0
            var nextPage = pageIndex
            while (raw.size < VALIDATION_BATCH && attempts < 4) {
                nextPage++
                val loaded = runCatching { repository.page(chip, nextPage, rememberSeedIds()) }.getOrNull()
                attempts++
                if (loaded == null) continue
                loaded.filter { item ->
                    item.kinopoiskId !in seenCandidateIds &&
                        franchiseAllowed(item) &&
                        raw.none { it.kinopoiskId == item.kinopoiskId } &&
                        uiState.items.none { it.kinopoiskId == item.kinopoiskId }
                }.forEach { raw += it }
            }
            val validated = runCatching { validateBatch(chip, raw) }.getOrDefault(ValidatedBatch.EMPTY)
            if (validated.items.isNotEmpty()) {
                pendingBatch = ReadyBatch(
                    chip = chip,
                    genreKey = repository.feedGenreKey(chip),
                    items = validated.items,
                    extras = validated.extras,
                    pageIndex = nextPage
                )
                FeedDiagnostics.record("префетч «${chip.title}» готов: ${validated.items.size} карточек")
            }
        }
    }

    /** Кнопка «В планах»: тумблер — повторное нажатие снимает пометку. [onDone] даёт
     *  библиотеке (FilmsViewModel) сигнал пересобрать списки из префов. */
    fun planForLater(item: FeedItem, onDone: () -> Unit = {}) {
        val nowPlanned = item.kinopoiskId !in uiState.plannedIds
        uiState = uiState.copy(
            plannedIds = if (nowPlanned) uiState.plannedIds + item.kinopoiskId
            else uiState.plannedIds - item.kinopoiskId
        )
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                userState.setFeedQuickStatus(
                    kinopoiskId = item.kinopoiskId,
                    title = item.title,
                    posterUrl = item.posterUrl,
                    status = if (nowPlanned) hd.kinoshka.app.data.local.UserFilmStatus.PLANNED else null
                )
            }.onFailure { Log.w(TAG, "plan failed: ${it.javaClass.simpleName}") }
            withContext(Dispatchers.Main) { onDone() }
        }
        if (nowPlanned) FeedDiagnostics.record("в планах: «${item.title}»")
    }

    /**
     * Диалог вкусов: топ измерений вектора ТЕКУЩЕГО раздела; в «Всё» собственного
     * вектора нет — показываем сводку по всем разделам общего показа.
     */
    fun tasteSnapshot(): List<Pair<String, Double>> {
        val current = uiState.selectedChip
        val own = tastes[current]
        if (own != null) return own.centroidTop()
        val merged = LinkedHashMap<String, Double>()
        FeedChip.ALL_MIX.forEach { chip ->
            tastes[chip]?.centroidDims()?.forEach { (k, v) -> merged[k] = (merged[k] ?: 0.0) + v }
        }
        return merged.entries.sortedByDescending { kotlin.math.abs(it.value) }.take(14)
            .map { it.key to it.value }
    }

    /** Диалог «мои лайки»: тайтлы с жанрами и разделом, свежие сверху. */
    fun likedTitles(): List<hd.kinoshka.app.data.feed.LikedTitle> =
        interests.likedTitles()

    /** Убрать лайк со страницы «Мои лайки»: откатывает и веса, и голос вектора. */
    fun removeLikedEntry(entry: hd.kinoshka.app.data.feed.LikedTitle) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = runCatching { repository.tasteContextFor(entry.id) }.getOrNull()
            val genres = entry.genres.ifEmpty { ctx?.genres.orEmpty() }
                .map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()
            val countries = ctx?.countries.orEmpty()
            val decade = ctx?.year?.let(interests::decadeOf)
            interests.applyVoteDelta(genres, countries, decade, -InterestProfileStore.LIKE_DELTA)
            val chip = entry.sectionOrNull() ?: FeedChip.FILMS
            val features = TasteFeatures(
                dims = buildSet {
                    genres.forEach { add("g:$it") }
                    countries.forEach { add("c:$it") }
                    decade?.let { add("d:$it") }
                    add(if (chip == FeedChip.ANIME || chip == FeedChip.HENTAI) "t:ANIME" else "t:SERIES")
                },
                franchiseKey = franchiseKeyOf(entry.title),
                ratingPrior = entry.rating?.let { ((it - 6.5) / 5.0).coerceIn(-0.4, 0.4) } ?: 0.0
            )
            tastes[chip]?.undoVote(entry.id, features, wasLiked = true)
            interests.removeReaction(entry.id)
            interests.removeLikedTitle(entry.id)
            seedIdsCache = null
            FeedDiagnostics.record("лайк снят со страницы: «${entry.title}»")
        }
    }

    private var seedIdsCache: List<Int>? = null

    /** Сиды для «похожих»: сначала лайкнутые (свежий вкус), затем недавняя история. */
    private fun rememberSeedIds(): List<Int> {
        seedIdsCache?.let { return it }
        val liked = interests.likedSeedIds()
        val history = runCatching {
            userState.getHistory()
                .sortedByDescending { it.viewedAt }
                .map { it.kinopoiskId }
        }.getOrDefault(emptyList())
        val ids = LinkedHashSet(liked).apply { addAll(history) }.toList().take(SEED_MAX)
        seedIdsCache = ids
        return ids
    }

    // ============================ карточка ============================

    fun toggleExpanded(itemId: Int) {
        val current = uiState.expandedIds
        uiState = uiState.copy(
            expandedIds = if (itemId in current) current - itemId else current + itemId
        )
    }

    private fun franchiseKey(item: FeedItem): String? = franchiseKeyOf(item.title)

    private fun franchiseAllowed(item: FeedItem): Boolean =
        franchiseKey(item)?.let { it !in seenFranchises } ?: true

    private fun rememberFranchise(item: FeedItem) {
        franchiseKey(item)?.let { seenFranchises.add(it) }
    }

    private fun rememberFranchises(items: List<FeedItem>) {
        items.forEach(::rememberFranchise)
    }

    /** Карточка стала текущей: позиция в стейт + коммит отложенных удалений + обогащение. */
    fun onItemShown(items: List<FeedItem>, index: Int) {
        val item = items.getOrNull(index) ?: return
        val changed = uiState.currentPageIndex != index
        if (changed) {
            uiState = uiState.copy(currentPageIndex = index)
            // Периодически фиксируем позицию, чтобы даже убийство процесса не
            // возвращало ленту к первой карточке.
            if (index > 0 && index % 5 == 0) persistFeedCache(uiState.selectedChip)
        }
        commitPendingDrops(items, index)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                interests.markSeenInFeed(setOf(item.kinopoiskId))
                cache.savePosition(uiState.selectedChip, item.kinopoiskId)
            }
        }
        ensureExtras(item)
        ensureClip(item)
        // Сначала текущий поток, только потом — отложенный прогрев следующих карточек.
        ensureInlineStream(item)
        scheduleInlinePrefetch(items, index)
        prefetchNeighbors(items, index)
    }

    /**
     * Отложенные гарды убираем только ПОЗАДИ текущей карточки — список под пальцем
     * не двигается. Индекс корректируется на число удалённых до него, экран по токену
     * переставляет пейджер на скорректированную позицию.
     */
    private fun commitPendingDrops(items: List<FeedItem>, currentIndex: Int) {
        val pending = uiState.pendingDropIds
        if (pending.isEmpty()) return
        var removedBefore = 0
        val removedIds = mutableSetOf<Int>()
        items.forEachIndexed { i, item ->
            if (i < currentIndex && item.kinopoiskId in pending) {
                removedBefore++
                removedIds += item.kinopoiskId
            }
        }
        if (removedBefore == 0) return
        // items берём из СВЕЖЕГО стейта под мьютексом: переданный в onItemShown список
        // мог устареть — прямая перезапись стёрла бы батч, прилепившийся с добора.
        launchScreen {
            mutateState { st ->
                st.copy(
                    items = st.items.filterIndexed { i, it -> !(i < currentIndex && it.kinopoiskId in pending) },
                    pendingDropIds = st.pendingDropIds - removedIds,
                    currentPageIndex = (currentIndex - removedBefore).coerceAtLeast(0),
                    dropCommitToken = st.dropCommitToken + 1
                )
            }
        }
    }

    /**
     * Прогрев вокруг текущей карточки: постеры соседей ±2 — сразу в кэши Coil;
     * клипы ближайших ±1 резолвим заранее. Детали у карточек уже есть (валидация
     * кладёт extras в стейт) — повторно их не запрашиваем; качаем только
     * полноразмерный постер, кадры доберутся лениво при показе карточки.
     */
    private fun prefetchNeighbors(items: List<FeedItem>, index: Int) {
        val near = listOfNotNull(items.getOrNull(index - 1), items.getOrNull(index + 1))
        // Прогреваем только ближайшие постеры: ±2 давали лишние декоды и лишние
        // потоки Coil на быстром свайпе, особенно на старте.
        near.forEach { neighbor ->
            preloadImages(listOf(neighbor.posterUrl), neighbor.kinopoiskId)
        }
        near.forEach { neighbor ->
            if (!warmedIds.add(neighbor.kinopoiskId)) return@forEach
            val cached = uiState.extras[neighbor.kinopoiskId]
            if (cached != null) {
                preloadImages(listOf(cached.fullPosterUrl))
            } else {
                launchScreen {
                    runCatching {
                        val extras = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                            loadExtras(neighbor, withStills = false)
                        } ?: return@runCatching
                        mutateState { st ->
                            if (neighbor.kinopoiskId !in st.extras) {
                                st.copy(extras = st.extras + (neighbor.kinopoiskId to extras))
                            } else st
                        }
                        preloadImages(listOf(extras.fullPosterUrl))
                    }
                }
            }
        }
    }

    /** Прогрев картинок в кэшах Coil (память+диск); [itemId] — ловим битые ссылки. */
    private fun preloadImages(urls: List<String?>, itemId: Int? = null) {
        val dm = appContext.resources.displayMetrics
        // Пол-экрана достаточно для превью карточек: полный размер жрёт декод/RAM,
        // а дисковый оригинал Coil и так хранит один на URL.
        val w = (dm.widthPixels / 2).coerceIn(360, 720)
        val h = (dm.heightPixels / 2).coerceIn(480, 960)
        urls.filterNotNull().forEach { url ->
            runCatching {
                val builder = ImageRequest.Builder(appContext)
                    .data(url)
                    .size(w, h)
                    .memoryCachePolicy(CachePolicy.ENABLED)
                    .diskCachePolicy(CachePolicy.ENABLED)
                if (itemId != null) {
                    builder.listener(onError = { _, _ -> onPosterLoadFailed(itemId) })
                }
                appContext.imageLoader.enqueue(builder.build())
            }
        }
    }

    /** Постер так и не загрузился — тихо помечаем карточку, пользователь её не увидит. */
    private fun onPosterLoadFailed(itemId: Int) {
        val item = uiState.items.firstOrNull { it.kinopoiskId == itemId } ?: return
        if (itemId in uiState.pendingDropIds) return
        launchScreen { dropQuietly(item, "битый постер") }
    }

    fun toggleSound() {
        uiState = uiState.copy(soundOn = !uiState.soundOn)
    }

    /** TikTok-режим: обложка уступает место реальному видео тайтла с начала. */
    fun toggleInlineMode() {
        val enabled = !uiState.inlineMode
        if (!enabled) {
            // Выключили режим — гасим прогрев и не держим чужие потоки в памяти.
            inlinePrefetchJob?.cancel()
            inlinePrefetchJob = null
            inlinePrefetchAnchorId = null
            inlineWarmCall?.cancel()
            inlineWarmCall = null
            inlinePrefetching.clear()
            warmedInlineIds.clear()
        }
        uiState = uiState.copy(
            inlineMode = enabled,
            soundOn = enabled,
            inlineStreams = if (enabled) uiState.inlineStreams else emptyMap(),
            inlineLoading = if (enabled) uiState.inlineLoading else emptySet()
        )
        if (enabled) {
            val items = uiState.items
            val index = uiState.currentPageIndex
            items.getOrNull(index)?.let(::ensureInlineStream)
            scheduleInlinePrefetch(items, index)
        }
    }

    /**
     * Догружает полный список серий/озвучек для горизонтального плеера. Стартовый
     * поток уже играет; когда источники ответят, чипы «Серии»/«Озвучки» появятся
     * без перезапуска текущего видео.
     */
    fun prepareFullFeedPlayback(item: FeedItem) {
        val id = item.kinopoiskId
        val current = uiState.inlineStreams[id] ?: return
        if (!inlineEnriching.add(id)) return
        if (!fullPlaybackWarmed.add(id)) {
            inlineEnriching.remove(id)
            return
        }
        uiState = uiState.copy(inlineEnriching = uiState.inlineEnriching + id)
        launchScreen {
            try {
                when {
                    item.isAdultContent -> enrichHentaiFull(item, current)
                    item.isAnime -> enrichAnimeFull(item, current)
                    else -> enrichMovieFull(item, current)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("FeedViewModel", "full playback enrichment failed for ${item.title}", t)
            } finally {
                inlineEnriching.remove(id)
                mutateState { st -> st.copy(inlineEnriching = st.inlineEnriching - id) }
            }
        }
    }

    /** All HentaiProvider dubs for the theater's «Озвучки и источники» sheet. */
    private suspend fun enrichHentaiFull(item: FeedItem, old: FeedInlineStream) {
        val id = item.kinopoiskId
        val results = withContext(Dispatchers.IO) {
            kotlinx.coroutines.coroutineScope {
                hd.kinoshka.app.data.source.HentaiProvider.entries.map { provider ->
                    async {
                        runCatching {
                            withTimeoutOrNull(12_000L) {
                                HentaiStreamResolver.resolveFor(
                                    provider,
                                    item.originalTitle ?: item.title,
                                    item.title
                                )
                            }
                        }.getOrNull()?.let { provider to it }
                    }
                }.awaitAll().filterNotNull()
            }
        }
        if (results.isEmpty()) return
        val translations = results.map { (provider, stream) ->
            val episodes = if (stream.episodes.isNotEmpty()) {
                stream.episodes.mapIndexed { index, episode ->
                    hd.kinoshka.app.data.model.AnimeEpisode(
                        number = index + 1,
                        title = episode.label,
                        link = episode.url,
                        maxQuality = episode.maxQuality
                    )
                }
            } else {
                listOf(
                    hd.kinoshka.app.data.model.AnimeEpisode(
                        number = 1,
                        title = stream.title.ifBlank { "Фильм" },
                        link = stream.url,
                        maxQuality = stream.quality
                    )
                )
            }
            val translationId = "hentai:${provider.name}"
            hd.kinoshka.app.data.model.FlatTranslation(
                source = provider.toAnimeSourceType(),
                translationId = translationId,
                title = provider.displayName,
                type = "voice",
                episodes = episodes,
                sourceLabel = provider.displayName
            ) to stream.headers
        }
        val tracks = orderFavoriteTranslations(item, translations.map { it.first }, old.url)
        val trackIds = tracks.map { it.translationId }.toSet()
        attachPlaybackCatalog(
            item = item,
            old = old,
            translations = tracks,
            qualityMap = results.filter { (provider, _) ->
                "hentai:${provider.name}" in trackIds
            }.associate { (provider, stream) ->
                "hentai:${provider.name}" to stream.qualities
            },
            headerMap = translations.filter { it.first.translationId in trackIds }
                .associate { it.first.translationId to it.second },
            defaultQualities = old.qualities
        )
    }

    /**
     * Movies/series: VideoHub already knows every dub and its own quality ladder;
     * DDBB is the fallback when the quick source is unavailable.
     */
    private suspend fun enrichMovieFull(item: FeedItem, old: FeedInlineStream) {
        val id = item.kinopoiskId
        val parse = withContext(Dispatchers.IO) {
            withTimeoutOrNull(18_000L) {
                runCatching {
                    hd.kinoshka.app.data.source.VideoHubApi.fetch(id, isSeries = item.isSeriesLike)
                }.getOrNull()
            }
        }
        if (parse != null && parse.voiceRows.isNotEmpty()) {
            val tracksByDub = parse.tracks.groupBy { it.dubTitle }
            val translations = parse.voiceRows.mapIndexed { index, (name, url) ->
                val episodes = tracksByDub[name]
                    ?.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
                    ?.map { track ->
                        hd.kinoshka.app.data.model.AnimeEpisode(
                            number = track.episodeNumber,
                            title = track.title ?: "S${track.seasonNumber}E${track.episodeNumber}",
                            link = track.playerUrl
                        )
                    }
                    ?.takeIf { it.isNotEmpty() }
                    ?: listOf(hd.kinoshka.app.data.model.AnimeEpisode(number = 1, title = name, link = url))
                hd.kinoshka.app.data.model.FlatTranslation(
                    source = hd.kinoshka.app.data.model.AnimeSourceType.VIDEOHUB,
                    translationId = "videohub:$index",
                    title = name,
                    type = "voice",
                    episodes = episodes,
                    sourceLabel = "VideoHub"
                )
            }
            val plays = orderFavoriteTranslations(item, translations, old.url)
            attachPlaybackCatalog(
                item = item,
                old = old,
                translations = plays,
                qualityMap = plays.associate { tr ->
                    val firstUrl = tr.episodes.firstOrNull()?.link
                    tr.translationId to (firstUrl?.let { parse.ladders[it] } ?: emptyMap())
                },
                headerMap = plays.associate { tr ->
                    val firstUrl = tr.episodes.firstOrNull()?.link
                    tr.translationId to (firstUrl?.let { parse.headersByUrl[it] } ?: parse.headers)
                },
                defaultQualities = parse.qualities
            )
            return
        }

        val merged = withContext(Dispatchers.IO) {
            withTimeoutOrNull(18_000L) {
                runCatching { DdbbStreamResolver.resolveMovieStream(id) }.getOrNull()
            }
        } ?: return
        val voiceRows = merged.translations.ifEmpty { listOf(merged.sourceName to merged.url) }
        val tracksByDub = merged.episodeTracks.groupBy { it.dubTitle }
        val translations = voiceRows.mapIndexed { index, (name, url) ->
            val episodes = tracksByDub[name]
                ?.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
                ?.map { track ->
                    hd.kinoshka.app.data.model.AnimeEpisode(
                        number = track.episodeNumber,
                        title = track.title ?: "S${track.seasonNumber}E${track.episodeNumber}",
                        link = track.playerUrl
                    )
                }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf(hd.kinoshka.app.data.model.AnimeEpisode(number = 1, title = name, link = url))
            hd.kinoshka.app.data.model.FlatTranslation(
                source = hd.kinoshka.app.data.model.AnimeSourceType.DDBB,
                translationId = "ddbb:$index",
                title = name,
                type = "voice",
                episodes = episodes,
                sourceLabel = merged.translationSources[name] ?: merged.sourceName
            )
        }
        val plays = orderFavoriteTranslations(item, translations, old.url)
        attachPlaybackCatalog(
            item = item,
            old = old,
            translations = plays,
            qualityMap = plays.associate { tr ->
                val firstUrl = tr.episodes.firstOrNull()?.link
                val ladder = firstUrl?.let {
                    runCatching { DdbbStreamResolver.directQualities(id, it) }.getOrNull()
                }
                tr.translationId to (ladder ?: if (tr.episodes.any { it.link == merged.url }) {
                    merged.qualities
                } else emptyMap())
            },
            headerMap = plays.associate { it.translationId to merged.headers },
            defaultQualities = merged.qualities
        )
    }

    /** Anime: quality ladders differ per dub, so resolve each visible translation once. */
    private suspend fun enrichAnimeFull(item: FeedItem, old: FeedInlineStream) {
        val shikimoriId = item.kinopoiskId - hd.kinoshka.app.data.model.ANIME_ID_OFFSET
        if (shikimoriId <= 0 || old.translations.isEmpty()) return
        val targets = orderFavoriteTranslations(item, old.translations, old.url).take(6)
        val resolved = withContext(Dispatchers.IO) {
            kotlinx.coroutines.coroutineScope {
                targets.map { translation ->
                    async {
                        val episode = translation.episodes.firstOrNull {
                            it.number > 0 && !it.link.isNullOrBlank()
                        } ?: return@async null
                        val stream = runCatching {
                            withTimeoutOrNull(12_000L) {
                                AnimeStreamResolver.resolveStream(
                                    shikimoriId = shikimoriId,
                                    animeTitle = item.title,
                                    sourceType = translation.source,
                                    translationId = translation.translationId,
                                    episodeNumber = episode.number
                                )
                            }
                        }.getOrNull() ?: return@async null
                        translation.translationId to stream.qualities
                    }
                }.awaitAll().filterNotNull().toMap()
            }
        }
        if (resolved.isEmpty()) return
        mutateState { st ->
            val current = st.inlineStreams[item.kinopoiskId] ?: return@mutateState st
            val ladder = resolved[current.translationId]
            st.copy(
                inlineStreams = st.inlineStreams + (
                    item.kinopoiskId to current.copy(
                        qualities = current.qualities.ifEmpty { ladder.orEmpty() },
                        translationQualities = current.translationQualities + resolved
                    )
                    )
            )
        }
    }

    /**
     * Feed theater should show the user's OWN dubs, like the quick episode launch,
     * instead of every provider that happened to answer. Per-title favorite wins,
     * then globally used dubs (most recent / most used); with no history we keep a
     * short list instead of loading a dozen random rows. The currently playing dub
     * is always kept, otherwise its row would vanish from the sheet.
     */
    private fun orderFavoriteTranslations(
        item: FeedItem,
        translations: List<hd.kinoshka.app.data.model.FlatTranslation>,
        currentUrl: String? = null
    ): List<hd.kinoshka.app.data.model.FlatTranslation> {
        if (translations.size <= 1) return translations
        val usage = runCatching { userState.getPlaybackUsage() }.getOrDefault(
            hd.kinoshka.app.data.local.PlaybackUsageStats()
        )
        return hd.kinoshka.app.data.feed.FeedDubOrder.order(
            item = item,
            translations = translations,
            currentUrl = currentUrl,
            usage = usage
        )
    }

    /** Merge a freshly resolved voiceover/quality catalog without touching the playing URL. */
    private suspend fun attachPlaybackCatalog(
        item: FeedItem,
        old: FeedInlineStream,
        translations: List<hd.kinoshka.app.data.model.FlatTranslation>,
        qualityMap: Map<String, Map<String, String>>,
        headerMap: Map<String, Map<String, String>>,
        defaultQualities: Map<String, String>
    ) {
        if (translations.isEmpty()) return
        mutateState { st ->
            val current = st.inlineStreams[item.kinopoiskId] ?: return@mutateState st
            if (current.translations.size > 1) return@mutateState st
            val currentTrack = translations.firstOrNull { tr ->
                tr.episodes.any { it.link == current.url }
            } ?: translations.firstOrNull { tr ->
                tr.episodes.any { it.link == old.url }
            } ?: translations.firstOrNull()
            val ladder = currentTrack?.let { qualityMap[it.translationId] }.orEmpty()
            st.copy(
                inlineStreams = st.inlineStreams + (
                    item.kinopoiskId to current.copy(
                        qualities = current.qualities.ifEmpty {
                            ladder.ifEmpty { defaultQualities }
                        },
                        episodes = currentTrack?.episodes ?: current.episodes,
                        translations = translations,
                        translationHeaders = headerMap,
                        translationQualities = qualityMap,
                        translationId = currentTrack?.translationId ?: current.translationId
                    )
                    )
            )
        }
    }

    /** Лениво резолвит поток для текущей карточки; результат живёт в сессии. */
    fun ensureInlineStream(item: FeedItem) {
        if (!uiState.inlineMode) return
        if (item.kinopoiskId in uiState.inlineStreams || item.kinopoiskId in uiState.inlineLoading) return
        uiState = uiState.copy(inlineLoading = uiState.inlineLoading + item.kinopoiskId)
        launchScreen {
            try {
                val stream = inlineResolveSlots.withPermit {
                    withTimeoutOrNull(25_000L) { resolveInlineStream(item) }
                }
                mutateState { st ->
                    st.copy(
                        inlineLoading = st.inlineLoading - item.kinopoiskId,
                        inlineStreams = if (stream != null) {
                            st.inlineStreams + (item.kinopoiskId to stream)
                        } else st.inlineStreams
                    )
                }
            } catch (_: CancellationException) {
                mutateState { st -> st.copy(inlineLoading = st.inlineLoading - item.kinopoiskId) }
            } catch (_: Throwable) {
                mutateState { st -> st.copy(inlineLoading = st.inlineLoading - item.kinopoiskId) }
            }
        }
    }

    /**
     * Resolve one concrete episode/voiceover for the horizontal theater.
     *
     * Anime provider episode "links" are catalogue pages, not media URLs: playing
     * them directly (as the first theater version did) is why dub/episode switching
     * failed. Here we go through the same resolvers as the full player, while movie
     * dub rows are already direct URLs and only need their per-dub headers/ladder.
     */
    suspend fun resolveFeedEpisode(
        item: FeedItem,
        translation: hd.kinoshka.app.data.model.FlatTranslation?,
        episode: hd.kinoshka.app.data.model.AnimeEpisode
    ): FeedInlineStream? = withContext(Dispatchers.IO) {
        val fallback = uiState.inlineStreams[item.kinopoiskId]
        // Same dub memory as the full player: the theater's sheet is built from
        // these favorites, so every successful switch must feed the stats.
        translation?.let { tr ->
            runCatching {
                val mediaKey = if (item.isAnime) {
                    "sh:${item.kinopoiskId - hd.kinoshka.app.data.model.ANIME_ID_OFFSET}"
                } else {
                    "kp:${item.kinopoiskId}"
                }
                userState.recordDubUsage(tr.title)
                userState.recordTitleDubUsage(mediaKey, tr.title.trim().lowercase())
            }
        }
        if (item.isAdultContent) {
            val provider = hd.kinoshka.app.data.source.HentaiProvider.entries.firstOrNull {
                "hentai:${it.name}" == translation?.translationId
            } ?: return@withContext null
            val stream = runCatching {
                withTimeoutOrNull(20_000L) {
                    HentaiStreamResolver.resolveFor(
                        provider,
                        item.originalTitle ?: item.title,
                        item.title
                    )
                }
            }.getOrNull() ?: return@withContext null
            val target = stream.episodes.getOrNull(episode.number - 1)
                ?: stream.episodes.firstOrNull { it.label == episode.title }
            return@withContext FeedInlineStream(
                url = target?.url ?: stream.url,
                headers = stream.headers,
                title = item.title,
                qualities = stream.qualities,
                episodeNumber = episode.number,
                episodeTitle = target?.label ?: episode.title ?: "Серия ${episode.number}"
            )
        }
        if (item.isAnime) {
            val shikimoriId = item.kinopoiskId - hd.kinoshka.app.data.model.ANIME_ID_OFFSET
            if (shikimoriId <= 0 || translation == null) return@withContext null
            val stream = runCatching {
                withTimeoutOrNull(25_000L) {
                    AnimeStreamResolver.resolveStream(
                        shikimoriId = shikimoriId,
                        animeTitle = item.title,
                        sourceType = translation.source,
                        translationId = translation.translationId,
                        episodeNumber = episode.number
                    )
                }
            }.getOrNull() ?: return@withContext null
            return@withContext FeedInlineStream(
                url = stream.url,
                headers = stream.headers,
                title = item.title,
                qualities = stream.qualities,
                episodeNumber = episode.number,
                episodeTitle = episode.title ?: "Серия ${episode.number}"
            )
        }
        val url = episode.link?.takeIf { it.isNotBlank() } ?: return@withContext null
        val translationId = translation?.translationId
        FeedInlineStream(
            url = url,
            headers = translationId?.let { fallback?.translationHeaders?.get(it) }
                ?: fallback?.headers ?: emptyMap(),
            title = item.title,
            qualities = translationId?.let { fallback?.translationQualities?.get(it) }
                ?: fallback?.qualities ?: emptyMap(),
            episodeNumber = episode.number,
            episodeTitle = episode.title ?: "Серия ${episode.number}"
        )
    }

    /**
     * Умный префетч TikTok-режима: текущая карточка уже резолвится через
     * [ensureInlineStream], а две следующие — только после паузы и строго по одной.
     * Так свайп стартует с готового потока, но прогрев не отбирает сеть у текущего
     * кадра. На каждом свайпе предыдущая задача отменяется (текущий резолв — нет).
     */
    private fun scheduleInlinePrefetch(items: List<FeedItem>, index: Int) {
        if (!uiState.inlineMode) return
        val anchorId = items.getOrNull(index)?.kinopoiskId ?: return
        // Тот же показ (например, приехал новый батч) — не рвём уже идущий прогрев.
        if (inlinePrefetchJob?.isActive == true && inlinePrefetchAnchorId == anchorId) return
        inlinePrefetchJob?.cancel()
        inlineWarmCall?.cancel()
        inlinePrefetchAnchorId = anchorId
        inlinePrefetchJob = launchScreen {
            // Даём текущей карточке время на резолв и первый кадр.
            delay(INLINE_PREFETCH_DELAY_MS)
            for (offset in 1..INLINE_PREFETCH_AHEAD) {
                if (!isActive || !uiState.inlineMode) return@launchScreen
                val st = uiState
                // Пользователь уже на другой карточке — этот прогрев больше не нужен.
                if (st.items.getOrNull(st.currentPageIndex)?.kinopoiskId != anchorId) {
                    return@launchScreen
                }
                val neighbor = st.items.getOrNull(st.currentPageIndex + offset)
                    ?: return@launchScreen
                val id = neighbor.kinopoiskId
                // 18+ тоже прогреваем: Hentflix отвечает быстро, а без этого
                // следующая 18+ карточка всегда стартовала с нуля.
                // Уже готово или прямо сейчас грузится текущей карточкой.
                if (id in st.inlineStreams || id in st.inlineLoading) continue
                if (id in warmedInlineIds || !inlinePrefetching.add(id)) continue
                try {
                    val stream = try {
                        inlineResolveSlots.withPermit {
                            withTimeoutOrNull(INLINE_RESOLVE_TIMEOUT_MS) {
                                resolveInlineStream(neighbor)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    // Резолверы умеют глотать отмену внутри runCatching — проверяем явно.
                    if (!isActive) return@launchScreen
                    if (stream == null) {
                        // Повторно не долбим: когда карточка станет текущей,
                        // ensureInlineStream даст потоку ещё один шанс.
                        warmedInlineIds.add(id)
                        continue
                    }
                    mutateState { current ->
                        if (current.inlineMode) {
                            current.copy(
                                inlineStreams = current.inlineStreams + (id to stream),
                                inlineLoading = current.inlineLoading - id
                            )
                        } else current
                    }
                    if (!isActive || !uiState.inlineMode) return@launchScreen
                    if (uiState.items.getOrNull(uiState.currentPageIndex)?.kinopoiskId != anchorId) {
                        return@launchScreen
                    }
                    warmInlineStream(stream)
                    warmedInlineIds.add(id)
                } finally {
                    inlinePrefetching.remove(id)
                }
            }
        }
    }

    /**
     * Тёплый старт следующей карточки: Range-GET первых ~1 МБ прогревает DNS/TLS/CDN
     * и первый сегмент, чтобы ExoPlayer не показывал чёрный кадр на свайпе.
     * Прогрев — только оптимизация: любые ошибки и таймауты молча игнорируем.
     */
    private suspend fun warmInlineStream(stream: FeedInlineStream) {
        val url = stream.url
        if (url.isBlank()) return
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return
        if (lower.contains("token_movie=")) return
        if (runCatching { AllohaApi.isAllohaIframe(url) }.getOrDefault(false)) return
        if (lower.contains(".m3u8") || lower.contains("/hls/")) {
            warmHls(url, stream.headers)
        } else {
            inlineWarmBytes(url, stream.headers, INLINE_WARM_MAX_BYTES)
        }
    }

    /**
     * HLS-прогрев: тянем мастер-плейлист, затем выбранный вариант, init-сегмент
     * (#EXT-X-MAP) и первый медиасегмент. Так CDN/DNS уже разогреты, и соседняя
     * карточка стартует с готового первого кадра.
     */
    private suspend fun warmHls(url: String, headers: Map<String, String>) {
        val master = inlineWarmText(url, headers) ?: return
        var playlistUrl = url
        var playlist = master
        val isMaster = master.contains("#EXT-X-STREAM-INF")
        if (isMaster) {
            val variant = master.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return
            val variantUrl = resolveInlineUrl(url, variant) ?: return
            val variantPlaylist = inlineWarmText(variantUrl, headers) ?: return
            playlistUrl = variantUrl
            playlist = variantPlaylist
        }
        Regex("""#EXT-X-MAP:URI="([^"]+)"""")
            .find(playlist)
            ?.groupValues
            ?.getOrNull(1)
            ?.let { resolveInlineUrl(playlistUrl, it) }
            ?.let { inlineWarmBytes(it, headers, INLINE_WARM_MAX_BYTES) }
        playlist.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?.let { resolveInlineUrl(playlistUrl, it) }
            ?.let { inlineWarmBytes(it, headers, INLINE_WARM_MAX_BYTES) }
    }

    private fun inlineWarmRequest(
        url: String,
        headers: Map<String, String>,
        range: String?
    ): Request? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
        range?.let { builder.header("Range", it) }
        // Заголовки источника нужны CDN (Referer/Origin/Cookie), но Range и
        // Accept-Encoding задаём сами — иначе сервер отдаст не тот диапазон.
        headers.forEach { (name, value) ->
            if (!name.equals("Range", true) &&
                !name.equals("Accept-Encoding", true) &&
                !name.equals("User-Agent", true)
            ) {
                runCatching { builder.header(name, value) }
            }
        }
        val userAgent = headers.entries
            .firstOrNull { it.key.equals("User-Agent", true) }
            ?.value
            ?.takeIf { it.isNotBlank() }
            ?: INLINE_WARM_USER_AGENT
        builder.header("User-Agent", userAgent)
        builder.get().build()
    }.getOrNull()

    private suspend fun inlineWarmText(url: String, headers: Map<String, String>): String? {
        val request = inlineWarmRequest(url, headers, range = null) ?: return null
        val call = inlineWarmClient.newCall(request)
        inlineWarmCall = call
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body.byteStream().use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    val max = INLINE_WARM_PLAYLIST_BYTES.toInt()
                    while (total < max) {
                        val want = minOf(buffer.size, max - total)
                        val read = input.read(buffer, 0, want)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        total += read
                    }
                    out.toByteArray().toString(Charsets.UTF_8)
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (inlineWarmCall === call) inlineWarmCall = null
        }
    }

    private suspend fun inlineWarmBytes(url: String, headers: Map<String, String>, maxBytes: Long) {
        val request = inlineWarmRequest(url, headers, range = "bytes=0-${maxBytes - 1}") ?: return
        val call = inlineWarmClient.newCall(request)
        inlineWarmCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) return@use
                response.body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (total < maxBytes && currentCoroutineContext().isActive) {
                        val want = minOf(buffer.size.toLong(), maxBytes - total).toInt()
                        val read = input.read(buffer, 0, want)
                        if (read <= 0) break
                        total += read
                    }
                }
            }
        } catch (_: Throwable) {
            // См. KDoc: сбой прогрева не влияет на показ карточки.
        } finally {
            if (inlineWarmCall === call) inlineWarmCall = null
        }
    }

    private fun resolveInlineUrl(base: String, relative: String): String? = runCatching {
        val trimmed = relative.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            java.net.URI(base).resolve(trimmed).toString()
        }
    }.getOrNull()

    private suspend fun resolveInlineStream(item: FeedItem): FeedInlineStream? = withContext(Dispatchers.IO) {
        if (item.isAdultContent) {
            val stream = runCatching {
                withTimeoutOrNull(25_000L) {
                    HentaiStreamResolver.resolveInline(item.originalTitle, item.title)
                }
            }.onFailure {
                Log.w("FeedViewModel", "inline hentai resolve failed for ${item.title}", it)
            }.getOrNull()
            if (stream == null) {
                Log.i("FeedViewModel", "inline hentai: no stream for ${item.originalTitle} / ${item.title}")
                return@withContext null
            }
            val episode = stream.episodes.firstOrNull()
            val url = episode?.url ?: stream.url
            val episodes = stream.episodes.mapIndexed { index, sourceEpisode ->
                hd.kinoshka.app.data.model.AnimeEpisode(
                    number = index + 1,
                    title = sourceEpisode.label,
                    link = sourceEpisode.url,
                    maxQuality = sourceEpisode.maxQuality
                )
            }
            val hentaiTranslationId = "hentai:feed"
            val translations = if (episodes.isNotEmpty()) {
                listOf(
                    hd.kinoshka.app.data.model.FlatTranslation(
                        source = hd.kinoshka.app.data.model.AnimeSourceType.CUSTOM,
                        translationId = hentaiTranslationId,
                        title = "Источник",
                        type = "voice",
                        episodes = episodes,
                        sourceLabel = "Лента"
                    )
                )
            } else emptyList()
            Log.i("FeedViewModel", "inline hentai: ${item.title} -> ${url.take(160)}")
            return@withContext FeedInlineStream(
                url = url,
                headers = stream.headers,
                title = item.title,
                qualities = stream.qualities,
                episodes = episodes,
                translations = translations,
                sourceType = hd.kinoshka.app.data.model.AnimeSourceType.CUSTOM,
                episodeNumber = 1,
                episodeTitle = episode?.label ?: "Фильм",
                translationId = hentaiTranslationId.takeIf { episodes.isNotEmpty() }
            )
        }
        if (item.isAnime) {
            val shikimoriId = item.kinopoiskId - hd.kinoshka.app.data.model.ANIME_ID_OFFSET
            if (shikimoriId <= 0) return@withContext null
            val translations = runCatching {
                AnimeStreamResolver.prefetchAllMedia(shikimoriId, item.title)
            }.getOrDefault(emptyList())
            val translation = translations.firstOrNull { tr ->
                tr.episodes.any { it.number > 0 && !it.link.isNullOrBlank() }
            } ?: return@withContext null
            val episode = translation.episodes
                .filter { it.number > 0 && !it.link.isNullOrBlank() }
                .minByOrNull { it.number } ?: return@withContext null
            val stream = runCatching {
                AnimeStreamResolver.resolveStream(
                    shikimoriId = shikimoriId,
                    animeTitle = item.title,
                    sourceType = translation.source,
                    translationId = translation.translationId,
                    episodeNumber = episode.number
                )
            }.getOrNull() ?: return@withContext null
            val favoriteTranslations = orderFavoriteTranslations(item, translations, stream.url)
                .let { list ->
                    if (list.any { it.translationId == translation.translationId }) {
                        list
                    } else {
                        listOf(translation) + list
                    }
                }
            FeedInlineStream(
                url = stream.url,
                headers = stream.headers,
                title = item.title,
                qualities = stream.qualities,
                episodes = favoriteTranslations.flatMap { it.episodes }.distinctBy { it.number },
                translations = favoriteTranslations,
                sourceType = translation.source,
                episodeNumber = episode.number,
                episodeTitle = episode.title ?: "Серия ${episode.number}",
                translationId = translation.translationId
            )
        } else {
            resolveMovieInline(item)
        }
    }

    /**
     * Прямой поток фильма/сериала для ленты. [DdbbStreamResolver.resolveMovieStream]
     * возвращает уже проверенный прямой URL; `episodeTracks` — это сырые player-страницы
     * провайдеров (Alloha iframe, Kodik web), которые ExoPlayer не проигрывает. Старый код
     * предпочитал именно их, поэтому «Смотреть в ленте» оставался чёрным.
     */
    private suspend fun resolveMovieInline(item: FeedItem): FeedInlineStream? {
        // Fast paths first: VideoHub answers in one API call, Alloha needs a WebView but
        // still beats the ddbb aggregator (whose players API often burns its full timeout).
        val videoHub = runCatching {
            hd.kinoshka.app.data.source.VideoHubApi.fetch(item.kinopoiskId)
        }.getOrNull()
        val videoHubUrl = videoHub?.url?.takeIf { it.isNotBlank() }
        if (videoHubUrl != null) {
            val resolved = if (hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(videoHubUrl)) {
                runCatching {
                    hd.kinoshka.app.data.source.VideoHubApi.resolveLazy(videoHubUrl)
                }.getOrNull()
            } else null
            val url = resolved?.url
                ?: videoHubUrl.takeIf { !hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(it) }
            if (url != null) {
                return FeedInlineStream(
                    url = url,
                    headers = resolved?.headers ?: videoHub.headers,
                    title = item.title,
                    qualities = mapOf("Auto" to url),
                    sourceType = hd.kinoshka.app.data.model.AnimeSourceType.VIDEOHUB
                )
            }
        }

        // Alloha намеренно пропускается merge-резолвером: ему нужен WebView. Для тайтлов,
        // где Alloha — единственный источник, запускаем защищённый iframe здесь.
        val alloha = runCatching {
            hd.kinoshka.app.data.source.AllohaApi.fetch(item.kinopoiskId)
        }.getOrNull()
        val allohaUrl = alloha?.url?.takeIf {
            hd.kinoshka.app.data.source.AllohaApi.isAllohaIframe(it)
        }
        if (allohaUrl != null) {
            runCatching { DdbbStreamResolver.resolveAllohaIframe(allohaUrl) }.getOrNull()?.let { stream ->
                return FeedInlineStream(
                    url = stream.url,
                    headers = stream.headers,
                    title = item.title,
                    qualities = mapOf("Auto" to stream.url),
                    sourceType = hd.kinoshka.app.data.model.AnimeSourceType.ALLOHA
                )
            }
        }

        // Slow merged catalog last. Its verified winner is a direct URL; `episodeTracks`
        // are raw provider pages and must not be played by ExoPlayer.
        val merged = withTimeoutOrNull(12_000L) {
            runCatching { DdbbStreamResolver.resolveMovieStream(item.kinopoiskId) }.getOrNull()
        }
        merged?.url?.takeIf { it.startsWith("http") }?.let { url ->
            if (!hd.kinoshka.app.data.source.AllohaApi.isAllohaIframe(url) &&
                !hd.kinoshka.app.data.source.VideoHubApi.isLazyLink(url)
            ) {
                return FeedInlineStream(
                    url = url,
                    headers = merged.headers,
                    title = item.title,
                    qualities = mapOf("Auto" to url),
                    sourceType = hd.kinoshka.app.data.model.AnimeSourceType.DDBB
                )
            }
        }
        return null
    }

    /**
     * Обогащение карточки при показе: валидационные extras уже лежат в стейте без
     * кадров — добираем ТОЛЬКО кадры; без extras — полная загрузка с гардами.
     */
    fun ensureExtras(item: FeedItem) {
        val existing = uiState.extras[item.kinopoiskId]
        if (existing != null && !existing.stillsPending) return
        if (item.kinopoiskId in inFlightExtras) return
        inFlightExtras.add(item.kinopoiskId)
        val chip = uiState.selectedChip
        launchScreen {
            try {
                val extras = kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                    if (existing != null) {
                        existing.copy(stills = loadStills(item), stillsPending = false)
                    } else {
                        loadExtras(item, withStills = true)
                    }
                }
                if (extras == null) return@launchScreen

                if (existing == null) {
                    // Гард раздела: жанры из details дополняют поисковые и проверяются честно.
                    if (violatesSectionTaste(chip, item, extras.genres)) {
                        dropQuietly(item, "гард раздела $chip")
                        return@launchScreen
                    }
                    // Хентай, найденный каталогом, — только дополнительный сигнал:
                    // основной вердикт уже вынесен по жанрам Shikimori.
                    if ((chip == FeedChip.ANIME || chip == FeedChip.ALL) &&
                        extras.genres.hasHentaiGenre()
                    ) {
                        dropQuietly(item, "гард хентая в $chip")
                        return@launchScreen
                    }
                }

                mutateState { st ->
                    val updatedItems = if (extras.genres.isNotEmpty()) {
                        st.items.map { existingItem ->
                            if (existingItem.kinopoiskId == item.kinopoiskId) {
                                existingItem.copy(
                                    genres = extras.genres,
                                    isAnime = existingItem.isAnime || extras.genres.hasAnimeGenre(),
                                    isAdultContent = existingItem.isAdultContent || extras.genres.hasHentaiGenre()
                                )
                            } else existingItem
                        }
                    } else st.items
                    st.copy(
                        items = updatedItems,
                        extras = st.extras + (item.kinopoiskId to extras)
                    )
                }
                // Кадры/полный постер этой карточки — в кэш Coil, карусель не будет мигать.
                preloadImages(listOf(extras.fullPosterUrl) + extras.stills)
            } finally {
                inFlightExtras.remove(item.kinopoiskId)
            }
        }
    }

    /**
     * Гард раздела по фактическим данным тайтла. Никаких «раздел сказал, значит хентай»:
     * жанры, тип и adult-флаг уже пришли вместе с кандидатом.
     */
    private fun violatesSectionTaste(chip: FeedChip, item: FeedItem, genres: List<String> = item.genres): Boolean {
        val g = genres.map { normalizeGenre(it) }.filter { it.isNotBlank() }
        val isAnime = item.isAnime || g.hasAnimeGenre()
        val isCartoon = g.hasCartoonGenre()
        val isAdult = g.hasHentaiGenre() || item.isAdultContent
        return when (chip) {
            FeedChip.FILMS -> isAnime || isCartoon || isAdult || item.isSeriesLike
            FeedChip.SERIES -> isAnime || isCartoon || isAdult || item.contentType?.uppercase() == "MOVIE"
            FeedChip.CARTOONS -> !isCartoon || isAnime || isAdult
            FeedChip.ANIME -> !isAnime || isAdult || isCartoon
            FeedChip.HENTAI -> !isAdult
            FeedChip.ALL -> isAdult
        }
    }

    /**
     * Валидация кандидатов ДО показа теперь полностью локальная: жанры/тип/страна
     * приходят из поисковой выдачи. Никаких details и постер-проб на каждого —
     * именно они делали первый кадр медленным. Details подтягиваются лениво,
     * когда карточка реально показана (ensureExtras).
     */
    private suspend fun validateBatch(chip: FeedChip, raw: List<FeedItem>): ValidatedBatch =
        withContext(Dispatchers.IO) {
            val needsAnimeGenres = chip == FeedChip.ANIME || chip == FeedChip.ALL
            val limit = if (needsAnimeGenres) ANIME_CLASSIFY_BATCH else VALIDATION_BATCH
            val slice = raw.take(limit)
            val prepared = if (needsAnimeGenres) {
                runCatching { repository.classifyAnimeCandidates(slice) }.getOrDefault(slice)
            } else slice
            val accepted = prepared.filter { passesValidation(chip, it) }
            ValidatedBatch(accepted, emptyMap(), slice.size)
        }

    /** Быстрый локальный гард: рейтинг, постер, раздел и 18+. */
    private fun passesValidation(chip: FeedChip, item: FeedItem): Boolean {
        if (item.kinopoiskId <= 0) return false
        if (item.posterUrl.isNullOrBlank()) return false
        if (!item.isAnime && (item.rating == null || item.rating < MIN_KP_RATING)) return false
        // Для аниме жанры обязательны: без них нельзя отличить хентай от обычного тайтла.
        if (chip == FeedChip.ANIME && item.genres.isEmpty()) return false
        if (chip == FeedChip.HENTAI && !item.isAdultContent && !item.genres.hasHentaiGenre()) return false
        if (violatesSectionTaste(chip, item)) return false
        // В обычных разделах взрослый тайтл не должен появляться даже с пустыми жанрами.
        if (chip != FeedChip.HENTAI && item.isAdultContent) return false
        return true
    }

    /** Тихо пометить карточку (гард/битый постер): уйдёт из ленты, когда её пролистают. */
    private suspend fun dropQuietly(item: FeedItem, why: String) {
        if (item.kinopoiskId in uiState.pendingDropIds) return
        interests.markSeenInFeed(setOf(item.kinopoiskId))
        seenCandidateIds.add(item.kinopoiskId)
        // НЕ вырезаем из середины списка: пейджер под пальцем сдвигать нельзя.
        mutateState { st -> st.copy(pendingDropIds = st.pendingDropIds + item.kinopoiskId) }
        FeedDiagnostics.record("$why: «${item.title}» отложена к удалению")
    }

    /**
     * Жанры/описание/постер тайтла. Кадры (STILL/скриншоты) — только при
     * [withStills]: валидация десятков кандидатов не качает по 5 картинок на каждого.
     */
    private suspend fun loadExtras(item: FeedItem, withStills: Boolean = true): FeedItemExtras? {
        val shikimoriId = item.kinopoiskId - hd.kinoshka.app.data.model.ANIME_ID_OFFSET
        // Теги хентая берём только из уже подготовленной карточки. Каталог hanime
        // (4+ МБ JSON) не грузим на каждую карточку ленты: это и было причиной
        // тяжёлого старта/краша при листании 18+.
        val hentaiTags = item.tags
        val extras = if (item.isAnime && shikimoriId > 0) {
            val details = runCatching { anime.details(shikimoriId) }.getOrNull()
            // Для 18+ не тянем пачку полноэкранных кадров: при быстром листании
            // это лишний декод/память и главный кандидат на падение.
            val screenshots = if (withStills && !item.isAdultContent) {
                runCatching { anime.screenshots(shikimoriId) }.getOrDefault(emptyList())
            } else emptyList()
            FeedItemExtras(
                genres = details?.genres?.mapNotNull { it.russian?.trim() }?.filter { it.isNotBlank() } ?: emptyList(),
                description = details?.description?.let(::stripMarkup),
                // Полные оригиналы кадров, не превью.
                stills = screenshots.map { it.getFullOriginalUrl() }.take(5),
                fullPosterUrl = details?.image?.getFullOriginalUrl(shikimoriId),
                hentaiTags = hentaiTags,
                stillsPending = !withStills
            )
        } else {
            val details = runCatching { films.details(item.kinopoiskId) }.getOrNull()
            val images = if (withStills && !item.isAdultContent) {
                runCatching { films.images(item.kinopoiskId) }.getOrDefault(emptyList())
            } else emptyList()
            FeedItemExtras(
                genres = details?.genres?.mapNotNull { it.genre?.trim() }?.filter { it.isNotBlank() } ?: emptyList(),
                description = details?.shortDescription ?: details?.description?.let(::stripMarkup),
                stills = images.mapNotNull { it.imageUrl ?: it.previewUrl }.take(5),
                fullPosterUrl = details?.posterUrl ?: details?.coverUrl,
                hentaiTags = hentaiTags,
                stillsPending = !withStills
            )
        }
        // Совсем пусто (сбой сети/лимит API) — валидация и обогащение честно проваливаются.
        val empty = extras.genres.isEmpty() && extras.stills.isEmpty() &&
            extras.description == null && extras.fullPosterUrl == null && extras.hentaiTags.isEmpty()
        return if (empty) null else extras
    }

    /** Только кадры тайтла (для ленивого добора к валидационным extras без деталей). */
    private suspend fun loadStills(item: FeedItem): List<String> {
        val shikimoriId = item.kinopoiskId - hd.kinoshka.app.data.model.ANIME_ID_OFFSET
        return if (item.isAnime && shikimoriId > 0) {
            runCatching { anime.screenshots(shikimoriId) }.getOrDefault(emptyList())
                .map { it.getFullOriginalUrl() }.take(5)
        } else {
            runCatching { films.images(item.kinopoiskId) }.getOrDefault(emptyList())
                .mapNotNull { it.imageUrl ?: it.previewUrl }.take(5)
        }
    }

    /** Видео-слой текущей карточки: Rutube → YouTube-трейлер → только постер. Для 18+ сразу постер. */
    fun ensureClip(item: FeedItem) {
        val id = item.kinopoiskId
        if (id in uiState.clipStates || id in inFlightClips) return
        if (item.isAdultContent) {
            viewModelScope.launch {
                mutateState { st -> st.copy(clipStates = st.clipStates + (id to FeedClipState.PosterOnly)) }
            }
            return
        }
        inFlightClips.add(id)
        viewModelScope.launch {
            mutateState { st -> st.copy(clipStates = st.clipStates + (id to FeedClipState.Loading)) }
        }
        launchScreen {
            try {
                // Не запускаем тяжёлый поиск клипа, если пользователь уже пролистал карточку.
                kotlinx.coroutines.delay(700)
                if (uiState.items.getOrNull(uiState.currentPageIndex)?.kinopoiskId != id) return@launchScreen
                val state = resolveClip(item)
                mutateState { st -> st.copy(clipStates = st.clipStates + (id to state)) }
                // Карточка без видео живёт кадрами — добираем их сразу после
                // того, как стало ясно, что клипа не будет.
                if (state is FeedClipState.PosterOnly) ensureExtras(item)
            } finally {
                inFlightClips.remove(id)
            }
        }
    }

    private suspend fun resolveClip(item: FeedItem): FeedClipState = withContext(Dispatchers.IO) {
        // 1) Rutube: нативный HLS без WebView; перебираем оба названия.
        // CancellationException обязательно пробрасываем: иначе отмена (уход с экрана)
        // превращается в фейковый PosterOnly + лишние запросы и записи в стейт,
        // а в логе — «rutube failed: JobCancellationException».
        val rutube = runCatching {
            RutubeClipSource.findClip(title = item.title, originalTitle = item.originalTitle)
        }.getOrElse {
            if (it is CancellationException) throw it
            Log.w(TAG, "rutube failed: ${it.javaClass.simpleName}")
            null
        }
        if (rutube != null) return@withContext FeedClipState.RutubeReady(rutube.hlsUrl, rutube.thumbnailUrl)

        // 2) Официальный трейлер из KP /videos — только для настоящих KP-id: у синтетических
        //    аниме-id (>=ANIME_ID_OFFSET) эндпоинт отвечает 400, это чистый спам запросов.
        if (!hd.kinoshka.app.data.feed.isAnimeId(item.kinopoiskId)) {
            val videos = runCatching { films.videos(item.kinopoiskId) }.getOrElse {
                if (it is CancellationException) throw it
                emptyList()
            }
            val ytKey = videos
                .mapNotNull { it.url }
                .firstOrNull { it.contains("youtu", ignoreCase = true) }
                ?.let { url -> youTubeKey(url) ?: extractLooseYouTubeKey(url) }
            if (ytKey != null) return@withContext FeedClipState.YouTubeReady(ytKey)
        }

        // 3) Фолбэк — анимированный постер.
        FeedClipState.PosterOnly
    }

    /** Ленивый фолбэк: последний путь сегмента, похожий на YouTube-ключ (11 символов). */
    private fun extractLooseYouTubeKey(url: String): String? =
        url.substringAfterLast('/').substringBefore('?')
            .takeIf { Regex("^[A-Za-z0-9_-]{11}$").matches(it) }

    /**
     * Лайк/дизлайк с тумблером: повторный тот же голос ОТМЕНЯЕТ его (реверс вклада).
     * Смена голоса реверсирует прежний и применяет новый. Карточка остаётся в ленте.
     * Голос пишется в вектор РАЗДЕЛА тайтла — и в «Всё» реакции раскладываются по
     * своим разделам; теги хентая идут отдельными измерениями 18+-вкуса.
     */
    fun react(item: FeedItem, liked: Boolean) {
        val previous = uiState.reactions[item.kinopoiskId]
        val turningOff = previous == liked
        val chip = repository.sectionOf(item)
        val taste = tastes[chip] ?: tastes.getValue(FeedChip.FILMS)
        val cachedGenres = uiState.extras[item.kinopoiskId]?.genres.orEmpty()
        uiState = uiState.copy(
            reactions = if (turningOff) uiState.reactions - item.kinopoiskId
            else uiState.reactions + (item.kinopoiskId to liked)
        )
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = runCatching { repository.tasteContextFor(item.kinopoiskId) }
                .onFailure { Log.w(TAG, "react context failed: ${it.javaClass.simpleName}") }
                .getOrNull()
            val genres = (item.genres.ifEmpty { cachedGenres }).ifEmpty { ctx?.genres.orEmpty() }
                .map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()
            val countries = ctx?.countries.orEmpty()
            val decade = ctx?.year?.let(interests::decadeOf)
            val tags = if (chip == FeedChip.HENTAI) item.tags else emptyList()

            // Реверс прежнего голоса в весах профиля. Вектор вкуса ниже заменяет
            // голос целиком, поэтому повторный лайк/дизлайк не удваивает SAR-память.
            if (previous != null) {
                interests.applyVoteDelta(
                    genres, countries, decade,
                    if (previous) -InterestProfileStore.LIKE_DELTA else -InterestProfileStore.DISLIKE_DELTA
                )
            }
            if (!turningOff) {
                interests.applyVoteDelta(
                    genres, countries, decade,
                    if (liked) InterestProfileStore.LIKE_DELTA else InterestProfileStore.DISLIKE_DELTA
                )
            }

            // Вектор вкуса (SAR + центроид): голос по КОНКРЕТНОМУ тайтлу, не по жанрам в среднем.
            val features = TasteFeatures(
                dims = buildSet {
                    genres.forEach { add("g:$it") }
                    tags.forEach { add("h:${it.trim().lowercase()}") }
                    countries.forEach { add("c:$it") }
                    decade?.let { add("d:$it") }
                    add(if (item.isAnime) "t:ANIME" else if (item.contentType == "MOVIE") "t:MOVIE" else "t:SERIES")
                },
                franchiseKey = franchiseKeyOf(item.title),
                ratingPrior = item.rating?.let { ((it - 6.5) / 5.0).coerceIn(-0.4, 0.4) } ?: 0.0
            )
            if (turningOff) {
                taste.undoVote(item.kinopoiskId, features, previous)
                interests.removeReaction(item.kinopoiskId)
            } else {
                taste.applyVote(item.kinopoiskId, features, liked)
                interests.setReaction(item.kinopoiskId, liked)
            }

            // Лайк = тайтл источник «Похожих» + запись для страницы «мои лайки».
            if (!turningOff && liked) {
                interests.addLikedTitle(
                    hd.kinoshka.app.data.feed.LikedTitle(
                        id = item.kinopoiskId,
                        title = item.title,
                        genres = genres.take(4),
                        year = item.year,
                        rating = item.rating,
                        posterUrl = item.posterUrl,
                        section = chip.name
                    )
                )
            } else {
                interests.removeLikedTitle(item.kinopoiskId)
            }
            seedIdsCache = null

            FeedDiagnostics.record(
                when {
                    turningOff -> "голос снят «${item.title}»"
                    else -> "голос ${if (liked) "+" else "−"} «${item.title}» [$chip]" +
                        (genres.take(3) + tags.take(2)).joinToString(prefix = " [", postfix = "]")
                }
            )
            FeedDiagnostics.maybeAutoWrite(appContext, interests)
        }
    }

    /** Скрыть тайтл: «не интересно» или «уже смотрел». */
    fun hideItem(item: FeedItem, reason: String) {
        interests.hideTitle(item.kinopoiskId)
        seenCandidateIds.add(item.kinopoiskId)
        uiState = uiState.copy(
            items = uiState.items.filterNot { it.kinopoiskId == item.kinopoiskId },
            pendingDropIds = uiState.pendingDropIds - item.kinopoiskId,
            currentPageIndex = uiState.currentPageIndex.coerceAtLeast(0)
        )
        viewModelScope.launch(Dispatchers.IO) {
            if (reason == "не интересно") {
                // «Не интересно» — мягкий отрицательный голос, а не просто скрытие.
                val chip = repository.sectionOf(item)
                val ctx = runCatching { repository.tasteContextFor(item.kinopoiskId) }.getOrNull()
                val genres = item.genres.ifEmpty { ctx?.genres.orEmpty() }
                val countries = ctx?.countries.orEmpty()
                val decade = ctx?.year?.let(interests::decadeOf)
                interests.applyVoteDelta(genres, countries, decade, InterestProfileStore.DISLIKE_DELTA * 0.5)
                val taste = tastes[chip] ?: tastes.getValue(FeedChip.FILMS)
                taste.applyVote(
                    itemId = item.kinopoiskId,
                    features = TasteFeatures(
                        dims = buildSet {
                            genres.forEach { add("g:${normalizeGenre(it)}") }
                            item.tags.forEach { add("h:${it.trim().lowercase()}") }
                            countries.forEach { add("c:$it") }
                            decade?.let { add("d:$it") }
                            add(if (item.isAnime) "t:ANIME" else if (item.contentType == "MOVIE") "t:MOVIE" else "t:SERIES")
                        },
                        franchiseKey = franchiseKeyOf(item.title),
                        ratingPrior = item.rating?.let { ((it - 6.5) / 5.0).coerceIn(-0.4, 0.4) } ?: 0.0
                    ),
                    liked = false
                )
            }
            cache.clear(uiState.selectedChip)
            FeedDiagnostics.record("скрыто ($reason): «${item.title}»")
        }
    }

    /** Отчёт о вкусах и решениях движка текстом + запись файла; открывает системный шаринг. */
    fun shareDiagnostics() {
        viewModelScope.launch(Dispatchers.IO) {
            val text = runCatching { FeedDiagnostics.buildReport(appContext, interests) }
                .getOrElse { "Не удалось собрать диагностику: ${it.message}" }
            val shareResult = runCatching {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    putExtra(Intent.EXTRA_SUBJECT, "Диагностика рекомендаций Киношки")
                }
                val chooser = Intent.createChooser(send, "Диагностика рекомендаций").apply {
                    // Chooser — отдельный intent: флаг нужен именно на нём, иначе
                    // запуск из application context молча падал.
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) {
                    appContext.startActivity(chooser)
                }
            }
            shareResult.onFailure { e ->
                Log.w(TAG, "share diagnostics failed: ${e.javaClass.simpleName}")
                viewModelScope.launch(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        appContext,
                        "Не удалось открыть «Поделиться». Попробуйте ещё раз.",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    fun clearError() {
        uiState = uiState.copy(errorMessage = null)
    }

    private fun stripMarkup(raw: String): String = raw
        .replace(Regex("<br\\s*/?>"), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace(Regex("\\[[^]]+]"), "")
        .replace(Regex("&nbsp;|&amp;|&lt;|&gt;|&quot;|#39;"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    companion object {
        private const val TAG = "FeedViewModel"
        private const val SEED_MAX = 8
        private const val MIN_BATCH = 6
        private const val MAX_PAGES_PER_LOAD = 10
        private const val RESCUE_PAGES_MAX = 4

        /** Жёсткий порог рейтинга Кинопоиска: пустышки и мусор в ленту не проходят. */
        private const val MIN_KP_RATING = 6.5

        /** Сколько кандидатов принимается за один локальный цикл добора. */
        private const val VALIDATION_BATCH = 24

        /** Аниме-кандидаты требуют details для жанров — пачка меньше, чтобы не ждать. */
        private const val ANIME_CLASSIFY_BATCH = 8

        /** Сколько карточек ленты раздела держится в дисковом кэше для мгновенного показа. */
        private const val CACHE_MAX_ITEMS = 60

        /** TikTok-режим: пауза перед прогревом соседей — приоритет у текущего кадра. */
        private const val INLINE_PREFETCH_DELAY_MS = 350L
        /** Сколько карточек вперёд прогреваем (строго последовательно). */
        private const val INLINE_PREFETCH_AHEAD = 2
        /** Потолок резолва потока соседа. */
        private const val INLINE_RESOLVE_TIMEOUT_MS = 20_000L
        /** Первый мегабайт потока: этого хватает на старт сегмента/CDN. */
        private const val INLINE_WARM_MAX_BYTES = 1L * 1024L * 1024L
        /** Мастер/медиа-плейлист HLS обычно < 64 КБ; лимит защищает от бесконечного тела. */
        private const val INLINE_WARM_PLAYLIST_BYTES = 256L * 1024L
        private const val INLINE_WARM_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36"

        /** Порядок первичного опроса вкусов по разделам. */
        private val ONBOARDING_ORDER = listOf(FeedChip.FILMS, FeedChip.SERIES, FeedChip.ANIME)

        /** Достаёт ключ YouTube-ролика из любых форматов ссылок KP API. */
        fun youTubeKey(url: String): String? {
            val patterns = listOf(
                Regex("[?&]v=([A-Za-z0-9_-]{6,})"),
                Regex("youtu\\.be/([A-Za-z0-9_-]{6,})"),
                Regex("embed/([A-Za-z0-9_-]{6,})")
            )
            for (pattern in patterns) {
                pattern.find(url)?.groupValues?.get(1)?.let { return it }
            }
            return null
        }
    }
}

class FeedViewModelFactory(
    private val context: Context,
    private val films: FilmsRepository,
    private val anime: AnimeRepository,
    private val userState: UserStateStore
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        FeedViewModel(context, films, anime, userState) as T
}
