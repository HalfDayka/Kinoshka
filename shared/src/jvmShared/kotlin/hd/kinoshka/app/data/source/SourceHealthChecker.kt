package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.model.MovieStreamResult
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Проверка работоспособности источников для экрана «Настройки → Источники»
 * и пикера (при пустой выдаче).
 *
 * Для 8 пилотных источников ([PILOT_IDS]) выполняется стадийная проверка:
 * - обычная (`deep = false`): L0 ENDPOINT + L1 (поиск → тайтл → озвучки → серии)
 *   через те же публичные функции резолверов, что использует воспроизведение;
 * - глубокая (`deep = true`): дополнительно L2 — резолв потока и проверка
 *   HLS-манифеста (`#EXTM3U` + варианты/сегменты) либо MP4 (диапазонный запрос).
 *
 * Для остальных источников сохранены прежние legacy-пробы: их результат
 * оборачивается в новую модель (ok → HEALTHY, fail → UNAVAILABLE, этап ENDPOINT).
 * Проверка всегда ограничена [withTimeoutOrNull], отмена корутины пробрасывается,
 * а сообщения не содержат URL/токенов и названий проверочных тайтлов 18+.
 */
object SourceHealthChecker {
    private const val TAG = "SourceHealthChecker"

    /**
     * Свои источники для проб: приложение ставит лямбду на живой стор при старте
     * (мостом как DdbbHarvestBridge) — чекер prefs не трогает.
     */
    var customSourceProvider: () -> List<CustomSource> = { emptyList() }

    /** Известный тайтл для проб: Матрица (kp=301) есть почти в каждом кино-каталоге. */
    const val PROBE_KINOPOISK_ID = 301

    /** Сериальная проба Stremio: Во все тяжкие — meta должна отдать сетку серий. */
    private const val PROBE_SERIES_IMDB = "tt0903747"

    /** Аниме-проба Shikimori id=1 (Cowboy Bebop): плейлист может быть пустым (лицензия),
     *  важен сам факт ответа API. */
    private const val PROBE_SHIKIMORI_ID = 1

    private const val PROBE_ANIME_TITLE = "Naruto"
    private const val PROBE_MOVIE_TITLE = "Матрица"
    private const val PROBE_MOVIE_YEAR = 1999
    private const val PROBE_HENTFLIX_QUERY = "Bible Black"

    private const val ANIXART_APP_USER_AGENT =
        "AnixartApp/9.0 BETA 7-25082901 (Android 9; SDK 28; x86_64; ROG ASUS AI2201_B; ru)"

    // Turbo/Collaps-пробы тянут embed-страницу вслед за списком плееров — 12 с впритык.
    const val DEFAULT_TIMEOUT_MS = 20_000L

    /** Пилоты, для которых включена стадийная проверка L0–L1/L2. */
    private val PILOT_IDS: Set<String> = setOf(
        PlaybackSources.ANIXART,
        PlaybackSources.KODIK,
        PlaybackSources.RUTUBE,
        PlaybackSources.ALLOHA,
        PlaybackSources.COLLAPS,
        PlaybackSources.ANILIBERTY,
        PlaybackSources.ANISTAR,
        PlaybackSources.HENTAI_HENTFLIX
    )

    /** Последний успешный ответ по id — чтобы переживать неудачные проверки. */
    private val lastSuccessAt = ConcurrentHashMap<String, Long>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    suspend fun check(
        id: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        deep: Boolean = false
    ): SourceHealth = withContext(Dispatchers.IO) {
        val canonical = PlaybackSources.canonical(id)
        val start = System.currentTimeMillis()
        val health = if (canonical in PILOT_IDS) {
            checkPilot(canonical, timeoutMs, deep, start)
        } else {
            checkLegacy(canonical, timeoutMs, start)
        }
        // Успешная проверка (HEALTHY/DEGRADED) — ручное подтверждение живости:
        // возвращаем источник в ротацию, не дожидаясь cooldown предохранителя.
        if (health.ok) {
            SourceCircuitBreaker.reset(canonical)
        }
        health
    }

    suspend fun checkAll(
        ids: List<String>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        deep: Boolean = false
    ): Map<String, SourceHealth> = withContext(Dispatchers.IO) {
        kotlinx.coroutines.coroutineScope {
            ids.distinct().map { id ->
                async { check(id, timeoutMs, deep) }
            }.awaitAll().associateBy { it.id }
                .also { result ->
                    if (result.isNotEmpty() && result.values.none { it.ok }) {
                        KLog.w(TAG, "all ${result.size} source health checks failed — network/VPN/DNS?")
                    }
                }
        }
    }

    // ============================ Стадийная проверка пилотов ============================

    private class ProbeOutcome(val messageOverride: String? = null)

    private class StageTracker(val sourceId: String) {
        val stages = ArrayList<SourceStageResult>()
        var currentStage: SourceStage = SourceStage.ENDPOINT
            private set
        var currentStartedAt: Long = System.currentTimeMillis()
            private set

        fun start(stage: SourceStage): Long {
            currentStage = stage
            currentStartedAt = System.currentTimeMillis()
            return currentStartedAt
        }

        private fun duration(startedAt: Long): Long =
            (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)

        fun passed(stage: SourceStage, startedAt: Long = currentStartedAt) {
            stages += SourceStageResult.passed(stage, duration(startedAt))
        }

        fun skipped(stage: SourceStage) {
            stages += SourceStageResult.skipped(stage)
        }

        fun failed(stage: SourceStage, startedAt: Long, failure: SourceFailure) {
            stages += SourceStageResult.failed(stage, duration(startedAt), failure)
        }

        fun failed(
            stage: SourceStage,
            startedAt: Long,
            code: SourceErrorCode,
            httpStatus: Int? = null,
            retryAfterMs: Long? = null
        ) {
            failed(stage, startedAt, SourceFailure(sourceId, stage, code, httpStatus, retryAfterMs))
        }

        fun inconclusive(stage: SourceStage, startedAt: Long, failure: SourceFailure? = null) {
            stages += SourceStageResult.inconclusive(stage, duration(startedAt), failure)
        }

        /** Снимок этапов для таймаута: текущий этап помечается ошибкой сети. */
        fun timeoutStages(): List<SourceStageResult> {
            val list = stages.toMutableList()
            val failure = SourceFailure(sourceId, currentStage, SourceErrorCode.CONNECTION_TIMEOUT)
            list += SourceStageResult.failed(currentStage, duration(currentStartedAt), failure)
            return list
        }
    }

    private suspend fun checkPilot(
        id: String,
        timeoutMs: Long,
        deep: Boolean,
        startMs: Long
    ): SourceHealth {
        val tracker = StageTracker(id)
        var stages: List<SourceStageResult>? = null
        var messageOverride: String? = null
        try {
            val outcome = withTimeoutOrNull(timeoutMs) {
                probePilot(id, deep, tracker)
            }
            if (outcome == null) {
                stages = tracker.timeoutStages()
            } else {
                stages = tracker.stages.toList()
                messageOverride = outcome.messageOverride
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            KLog.w(TAG, "health $id failed: ${e.javaClass.simpleName}")
            val failure = SourceErrorClassifier.fromThrowable(id, tracker.currentStage, e)
            tracker.failed(tracker.currentStage, tracker.currentStartedAt, failure)
            stages = tracker.stages.toList()
        }
        val now = System.currentTimeMillis()
        val latency = (now - startMs).coerceAtLeast(0L)
        val prevSuccess = lastSuccessAt[id]
        val health = SourceHealthEvaluator.fromStages(
            id = id,
            stages = stages.orEmpty(),
            latencyMs = latency,
            deep = deep,
            nowMs = now,
            lastSuccessAtMs = prevSuccess,
            messageOverride = messageOverride
        )
        if (health.ok) lastSuccessAt[id] = now
        return health
    }

    private suspend fun checkLegacy(id: String, timeoutMs: Long, startMs: Long): SourceHealth {
        val result: Pair<Boolean, String>? = try {
            withTimeoutOrNull(timeoutMs) {
                try {
                    probe(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    KLog.w(TAG, "health $id failed: ${e.javaClass.simpleName}")
                    false to "Ошибка: ${e.javaClass.simpleName}"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            KLog.w(TAG, "health $id failed: ${e.javaClass.simpleName}")
            false to "Ошибка: ${e.javaClass.simpleName}"
        }
        val now = System.currentTimeMillis()
        val latency = (now - startMs).coerceAtLeast(0L)
        if (result == null) {
            return finalizeLegacy(
                id = id,
                ok = false,
                latencyMs = latency,
                message = "Превышено время ожидания (${timeoutMs / 1000} c)",
                nowMs = now,
                errorCode = SourceErrorCode.CONNECTION_TIMEOUT
            )
        }
        return finalizeLegacy(id, result.first, latency, result.second, now)
    }

    private fun finalizeLegacy(
        id: String,
        ok: Boolean,
        latencyMs: Long,
        message: String,
        nowMs: Long,
        errorCode: SourceErrorCode = SourceErrorCode.UNKNOWN
    ): SourceHealth {
        val prevSuccess = lastSuccessAt[id]
        val health = SourceHealthEvaluator.legacy(
            id = id,
            ok = ok,
            latencyMs = latencyMs,
            message = message,
            nowMs = nowMs,
            lastSuccessAtMs = prevSuccess,
            errorCode = errorCode
        )
        if (ok) lastSuccessAt[id] = nowMs
        return health
    }

    private suspend fun probePilot(
        id: String,
        deep: Boolean,
        tracker: StageTracker
    ): ProbeOutcome = when (id) {
        PlaybackSources.ANIXART -> probeAnixartPilot(deep, tracker)
        PlaybackSources.KODIK -> probeKodikPilot(deep, tracker)
        PlaybackSources.RUTUBE -> probeRutubePilot(deep, tracker)
        PlaybackSources.ALLOHA -> probeAllohaPilot(deep, tracker)
        PlaybackSources.COLLAPS -> probeCollapsPilot(deep, tracker)
        PlaybackSources.ANILIBERTY -> probeAniLibertyPilot(deep, tracker)
        PlaybackSources.ANISTAR -> probeAniStarPilot(deep, tracker)
        PlaybackSources.HENTAI_HENTFLIX -> probeHentflixPilot(deep, tracker)
        else -> ProbeOutcome()
    }

    private fun probeMovieRequest() = MoviePlaybackRequest(
        kinopoiskId = PROBE_KINOPOISK_ID,
        imdbId = null,
        titles = listOf(PROBE_MOVIE_TITLE),
        year = PROBE_MOVIE_YEAR,
        kind = MovieContentKind.MOVIE
    )

    private fun skipDeep(tracker: StageTracker) {
        tracker.skipped(SourceStage.STREAM_RESOLVE)
        tracker.skipped(SourceStage.MANIFEST)
        tracker.skipped(SourceStage.MEDIA_DATA)
    }

    private suspend fun <T> runResolveStage(
        tracker: StageTracker,
        stage: SourceStage,
        block: suspend () -> T?
    ): T? {
        val started = tracker.start(stage)
        return try {
            val value = block()
            if (value != null) tracker.passed(stage, started)
            else tracker.failed(stage, started, SourceErrorCode.STREAM_UNAVAILABLE)
            value
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(stage, started, SourceErrorClassifier.fromThrowable(tracker.sourceId, stage, e))
            null
        }
    }

    // ---- L0/L1/L2: Anixart ----

    private suspend fun probeAnixartPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val host = hd.kinoshka.app.data.api.ApiClient.ANIXART_HOSTS.firstOrNull()
            ?: "baproxy-demo.ds1nc.ru"
        if (!probeEndpoint(tracker, "https://$host/", acceptClientErrors = true)) {
            return ProbeOutcome()
        }

        // L1: тот же путь пикера — поиск релиза, озвучки и серии одним вызовом.
        val searchStart = tracker.start(SourceStage.SEARCH)
        val rows = try {
            AnixartVideoResolver.fetchFlatTranslations(
                PROBE_SHIKIMORI_ID,
                "Наруто",
                listOf("Naruto")
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.SEARCH,
                searchStart,
                SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.SEARCH, e)
            )
            return ProbeOutcome()
        }
        if (rows.isEmpty()) {
            // Пустая выдача может быть валидной пустотой поиска или сбоем — уточняем через ping.
            val pingOk = try {
                AnixartVideoResolver.ping()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                tracker.failed(
                    SourceStage.SEARCH,
                    searchStart,
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.SEARCH, e)
                )
                return ProbeOutcome()
            }
            if (!pingOk) {
                val diag = httpFetch(
                    sourceId = tracker.sourceId,
                    stage = SourceStage.SEARCH,
                    url = "https://$host/search/releases/0",
                    headers = mapOf(
                        "Api-Version" to "v2",
                        "Accept" to "application/json",
                        "User-Agent" to ANIXART_APP_USER_AGENT
                    ),
                    method = "POST",
                    body = """{"query":"наруто","searchBy":0}""",
                    maxBytes = 64 * 1024L
                )
                when (diag) {
                    is HttpProbeResult.NetworkError -> tracker.failed(SourceStage.SEARCH, searchStart, diag.failure)
                    is HttpProbeResult.HttpError -> tracker.failed(
                        SourceStage.SEARCH,
                        searchStart,
                        SourceErrorClassifier.fromHttp(
                            tracker.sourceId,
                            SourceStage.SEARCH,
                            diag.code,
                            diag.retryAfter
                        )
                    )
                    is HttpProbeResult.Ok -> tracker.failed(
                        SourceStage.SEARCH,
                        searchStart,
                        SourceErrorCode.RESPONSE_FORMAT_CHANGED
                    )
                }
                return ProbeOutcome()
            }
            tracker.passed(SourceStage.SEARCH, searchStart)
            tracker.inconclusive(
                SourceStage.TITLE_MATCH,
                searchStart,
                SourceFailure(tracker.sourceId, SourceStage.TITLE_MATCH, SourceErrorCode.TITLE_NOT_FOUND)
            )
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.SEARCH, searchStart)
        tracker.passed(SourceStage.TITLE_MATCH, searchStart)
        tracker.passed(SourceStage.TRANSLATIONS, searchStart)
        val withEpisodes = rows.firstOrNull { it.episodes.isNotEmpty() }
        if (withEpisodes == null) {
            tracker.inconclusive(
                SourceStage.EPISODES,
                searchStart,
                SourceFailure(tracker.sourceId, SourceStage.EPISODES, SourceErrorCode.EPISODE_NOT_FOUND)
            )
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.EPISODES, searchStart)

        if (deep) {
            val episodeNumber = withEpisodes.episodes.first().number
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                AnixartVideoResolver.resolveStream(withEpisodes.translationId, episodeNumber)
            }
            if (stream != null) {
                recordStreamCheck(tracker, stream.url, stream.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: AniLiberty ----

    private suspend fun probeAniLibertyPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val bases = listOf(
            "https://anilibria.top",
            "https://api.anilibria.pro",
            "https://api.anilibria.tv"
        )
        val startedAt = tracker.start(SourceStage.ENDPOINT)
        var anyHttpOk = false
        var validShape = false
        var lastHttpError: HttpProbeResult.HttpError? = null
        var lastNetworkFailure: SourceFailure? = null
        for (base in bases) {
            when (
                val r = httpFetch(
                    sourceId = tracker.sourceId,
                    stage = SourceStage.SEARCH,
                    url = "$base/api/v1/app/search/releases?query=naruto",
                    referer = "https://anilibria.top/",
                    maxBytes = 512 * 1024L
                )
            ) {
                is HttpProbeResult.Ok -> {
                    anyHttpOk = true
                    val trimmed = r.body.trim()
                    if (r.body.contains("\"data\"") || r.body.contains("\"items\"") ||
                        r.body.contains("\"results\"") || trimmed.startsWith("[")
                    ) {
                        validShape = true
                        break
                    }
                }
                is HttpProbeResult.HttpError -> lastHttpError = r
                is HttpProbeResult.NetworkError -> lastNetworkFailure = r.failure
            }
        }
        if (!validShape) {
            when {
                anyHttpOk -> {
                    tracker.passed(SourceStage.ENDPOINT, startedAt)
                    tracker.failed(SourceStage.SEARCH, startedAt, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
                }
                lastHttpError != null -> {
                    val error = lastHttpError
                    tracker.failed(
                        SourceStage.ENDPOINT,
                        startedAt,
                        SourceErrorClassifier.fromHttp(
                            tracker.sourceId,
                            SourceStage.ENDPOINT,
                            error.code,
                            error.retryAfter
                        )
                    )
                }
                else -> {
                    val failure = lastNetworkFailure
                        ?: SourceFailure(tracker.sourceId, SourceStage.ENDPOINT, SourceErrorCode.NETWORK_UNAVAILABLE)
                    tracker.failed(SourceStage.ENDPOINT, startedAt, failure)
                }
            }
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, startedAt)
        tracker.passed(SourceStage.SEARCH, startedAt)

        val titleStart = tracker.start(SourceStage.TITLE_MATCH)
        val rows = try {
            AnimeStreamResolver.fetchSourceMedia(
                PROBE_SHIKIMORI_ID,
                PROBE_ANIME_TITLE,
                AnimeSourceType.ANILIBERTY
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.TITLE_MATCH,
                titleStart,
                SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.TITLE_MATCH, e)
            )
            return ProbeOutcome()
        }
        if (rows.isEmpty()) {
            tracker.inconclusive(
                SourceStage.TITLE_MATCH,
                titleStart,
                SourceFailure(tracker.sourceId, SourceStage.TITLE_MATCH, SourceErrorCode.TITLE_NOT_FOUND)
            )
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.TITLE_MATCH, titleStart)
        tracker.passed(SourceStage.TRANSLATIONS, titleStart)
        val row = rows.firstOrNull { it.episodes.isNotEmpty() }
        if (row == null) {
            tracker.inconclusive(
                SourceStage.EPISODES,
                titleStart,
                SourceFailure(tracker.sourceId, SourceStage.EPISODES, SourceErrorCode.EPISODE_NOT_FOUND)
            )
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.EPISODES, titleStart)
        if (deep) {
            val episodeNumber = row.episodes.first().number
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                AnimeStreamResolver.resolveStream(
                    PROBE_SHIKIMORI_ID,
                    PROBE_ANIME_TITLE,
                    AnimeSourceType.ANILIBERTY,
                    row.translationId,
                    episodeNumber
                )
            }
            if (stream != null) {
                recordStreamCheck(tracker, stream.url, stream.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: AniStar ----

    private suspend fun probeAniStarPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val searchStart = tracker.start(SourceStage.SEARCH)
        val catalog = try {
            AniStarResolver.findCatalog(listOf("наруто", "naruto", "ван пис", "one piece"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.SEARCH,
                searchStart,
                SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.SEARCH, e)
            )
            return ProbeOutcome()
        }
        if (catalog == null || catalog.episodes.isEmpty()) {
            val pingStart = tracker.start(SourceStage.ENDPOINT)
            val pingOk = try {
                AniStarResolver.ping()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                tracker.failed(
                    SourceStage.ENDPOINT,
                    pingStart,
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.ENDPOINT, e)
                )
                return ProbeOutcome()
            }
            if (!pingOk) {
                when (val r = httpFetch(tracker.sourceId, SourceStage.ENDPOINT, "https://v1.astar.pw/")) {
                    is HttpProbeResult.NetworkError -> tracker.failed(SourceStage.ENDPOINT, pingStart, r.failure)
                    is HttpProbeResult.HttpError -> tracker.failed(
                        SourceStage.ENDPOINT,
                        pingStart,
                        SourceErrorClassifier.fromHttp(
                            tracker.sourceId,
                            SourceStage.ENDPOINT,
                            r.code,
                            r.retryAfter
                        )
                    )
                    is HttpProbeResult.Ok -> tracker.failed(
                        SourceStage.ENDPOINT,
                        pingStart,
                        SourceErrorCode.UNKNOWN
                    )
                }
                return ProbeOutcome()
            }
            tracker.passed(SourceStage.ENDPOINT, pingStart)
            tracker.inconclusive(SourceStage.SEARCH, searchStart)
            tracker.inconclusive(
                SourceStage.TITLE_MATCH,
                searchStart,
                SourceFailure(tracker.sourceId, SourceStage.TITLE_MATCH, SourceErrorCode.TITLE_NOT_FOUND)
            )
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, searchStart)
        tracker.passed(SourceStage.SEARCH, searchStart)
        tracker.passed(SourceStage.TITLE_MATCH, searchStart)
        tracker.passed(SourceStage.TRANSLATIONS, searchStart)
        tracker.passed(SourceStage.EPISODES, searchStart)
        if (deep) {
            val episode = catalog.episodes.firstOrNull { it.number == 1 } ?: catalog.episodes.first()
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                AnimeStreamResolver.resolveStream(
                    PROBE_SHIKIMORI_ID,
                    PROBE_ANIME_TITLE,
                    AnimeSourceType.ANISTAR,
                    "anistar|${catalog.articlePath}",
                    episode.number
                )
            }
            if (stream != null) {
                recordStreamCheck(tracker, stream.url, stream.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: Kodik ----

    private suspend fun probeKodikPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        // Сначала лёгкий резервный каталог cdnlibs (как в legacy-пробе): заблокированный
        // kodik-api.com не должен съедать весь таймаут проверки.
        val cdnStart = tracker.start(SourceStage.SEARCH)
        val cdnOk = try {
            AnimeStreamResolver.probeCdnlibsCatalog()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            false
        }
        if (cdnOk) {
            tracker.passed(SourceStage.ENDPOINT, cdnStart)
            tracker.passed(SourceStage.SEARCH, cdnStart)
            tracker.skipped(SourceStage.TITLE_MATCH)
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (!deep) {
                return ProbeOutcome(messageOverride = "OK: каталог отвечает")
            }
            val rows = try {
                AnimeStreamResolver.fetchSourceMedia(
                    PROBE_SHIKIMORI_ID,
                    PROBE_ANIME_TITLE,
                    AnimeSourceType.KODIK
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val failedAt = tracker.start(SourceStage.STREAM_RESOLVE)
                tracker.failed(
                    SourceStage.STREAM_RESOLVE,
                    failedAt,
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.STREAM_RESOLVE, e)
                )
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
                return ProbeOutcome()
            }
            val row = rows.firstOrNull { it.episodes.isNotEmpty() }
            if (row == null) {
                val stageStart = tracker.start(SourceStage.STREAM_RESOLVE)
                tracker.inconclusive(
                    SourceStage.STREAM_RESOLVE,
                    stageStart,
                    SourceFailure(
                        tracker.sourceId,
                        SourceStage.STREAM_RESOLVE,
                        SourceErrorCode.STREAM_UNAVAILABLE
                    )
                )
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
                return ProbeOutcome()
            }
            val episodeNumber = row.episodes.first().number
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                AnimeStreamResolver.resolveStream(
                    PROBE_SHIKIMORI_ID,
                    PROBE_ANIME_TITLE,
                    AnimeSourceType.KODIK,
                    row.translationId,
                    episodeNumber
                )
            }
            if (stream != null) {
                recordStreamCheck(tracker, stream.url, stream.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
            return ProbeOutcome()
        }

        // Резервный каталог недоступен — проверяем Kodik API (тот же вызов, что у MovieStreamResolver).
        val apiStart = tracker.start(SourceStage.SEARCH)
        val result = try {
            AnimeStreamResolver.kodikSearchMovieByKinopoiskId(PROBE_KINOPOISK_ID)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.ENDPOINT,
                apiStart,
                SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.ENDPOINT, e)
            )
            return ProbeOutcome()
        }
        when (result.failure) {
            AnimeStreamResolver.KodikSearchFailure.NETWORK -> {
                tracker.failed(SourceStage.ENDPOINT, apiStart, SourceErrorCode.NETWORK_UNAVAILABLE)
                return ProbeOutcome()
            }
            AnimeStreamResolver.KodikSearchFailure.PROVIDER -> {
                tracker.passed(SourceStage.ENDPOINT, apiStart)
                tracker.failed(SourceStage.SEARCH, apiStart, SourceErrorCode.HTTP_SERVER_ERROR)
                return ProbeOutcome()
            }
            AnimeStreamResolver.KodikSearchFailure.NONE -> Unit
        }
        tracker.passed(SourceStage.ENDPOINT, apiStart)
        if (result.items.isEmpty()) {
            tracker.inconclusive(SourceStage.SEARCH, apiStart)
            tracker.skipped(SourceStage.TITLE_MATCH)
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.SEARCH, apiStart)
        tracker.passed(SourceStage.TITLE_MATCH, apiStart)
        val hasTranslation = result.items.any { item ->
            item.optJSONObject("translation") != null ||
                item.optString("link").isNotBlank() ||
                item.optString("player_url").isNotBlank()
        }
        if (hasTranslation) {
            tracker.passed(SourceStage.TRANSLATIONS, apiStart)
        } else {
            tracker.failed(SourceStage.TRANSLATIONS, apiStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            return ProbeOutcome()
        }
        tracker.skipped(SourceStage.EPISODES)
        if (deep) {
            val resolved = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                when (val movie = MovieStreamResolver.resolveMovie(probeMovieRequest())) {
                    is MovieStreamResult.Success -> movie.stream
                    is MovieStreamResult.Unavailable -> null
                }
            }
            if (resolved != null) {
                recordStreamCheck(tracker, resolved.url, resolved.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: Rutube ----

    private suspend fun probeRutubePilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        if (!probeEndpoint(tracker, "https://rutube.ru/", acceptClientErrors = true)) {
            return ProbeOutcome()
        }
        val searchStart = tracker.start(SourceStage.SEARCH)
        val hits = try {
            RutubeApi.search("матрица")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.SEARCH,
                searchStart,
                SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.SEARCH, e)
            )
            return ProbeOutcome()
        }
        if (hits.isEmpty()) {
            tracker.inconclusive(SourceStage.SEARCH, searchStart)
            tracker.skipped(SourceStage.TITLE_MATCH)
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.SEARCH, searchStart)
        val titleStart = tracker.start(SourceStage.TITLE_MATCH)
        val hit = RutubeApi.pickBestHit(hits, listOf("Матрица"), PROBE_MOVIE_YEAR)
        if (hit == null) {
            tracker.inconclusive(
                SourceStage.TITLE_MATCH,
                titleStart,
                SourceFailure(tracker.sourceId, SourceStage.TITLE_MATCH, SourceErrorCode.TITLE_NOT_FOUND)
            )
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.TITLE_MATCH, titleStart)
        tracker.skipped(SourceStage.TRANSLATIONS)
        tracker.skipped(SourceStage.EPISODES)
        if (deep) {
            val parse = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                RutubeApi.resolve(probeMovieRequest())
            }
            if (parse != null) {
                recordStreamCheck(tracker, parse.url, parse.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: Alloha ----

    private suspend fun probeAllohaPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val endpointStart = tracker.start(SourceStage.ENDPOINT)
        val parse = try {
            AllohaApi.fetch(PROBE_KINOPOISK_ID)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.ENDPOINT,
                endpointStart,
                SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.ENDPOINT, e)
            )
            return ProbeOutcome()
        }
        if (parse == null) {
            // Каталог не вернул данных: проверяем сам хост, чтобы отличить сеть/HTTP от пустого ответа.
            when (val r = httpFetch(tracker.sourceId, SourceStage.ENDPOINT, "https://api.alloha.tv/")) {
                is HttpProbeResult.NetworkError -> tracker.failed(SourceStage.ENDPOINT, endpointStart, r.failure)
                is HttpProbeResult.HttpError -> tracker.failed(
                    SourceStage.ENDPOINT,
                    endpointStart,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.ENDPOINT,
                        r.code,
                        r.retryAfter
                    )
                )
                is HttpProbeResult.Ok -> {
                    tracker.passed(SourceStage.ENDPOINT, endpointStart)
                    tracker.inconclusive(SourceStage.SEARCH, endpointStart)
                    tracker.skipped(SourceStage.TITLE_MATCH)
                    tracker.skipped(SourceStage.TRANSLATIONS)
                    tracker.skipped(SourceStage.EPISODES)
                    if (deep) skipDeep(tracker)
                }
            }
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, endpointStart)
        tracker.passed(SourceStage.SEARCH, endpointStart)
        tracker.passed(SourceStage.TITLE_MATCH, endpointStart)
        val hasDubs = parse.voiceRows.isNotEmpty() || parse.tracks.isNotEmpty()
        if (hasDubs) {
            tracker.passed(SourceStage.TRANSLATIONS, endpointStart)
        } else {
            tracker.inconclusive(
                SourceStage.TRANSLATIONS,
                endpointStart,
                SourceFailure(
                    tracker.sourceId,
                    SourceStage.TRANSLATIONS,
                    SourceErrorCode.TRANSLATION_NOT_FOUND
                )
            )
        }
        if (parse.tracks.isNotEmpty()) tracker.passed(SourceStage.EPISODES, endpointStart)
        else tracker.skipped(SourceStage.EPISODES)
        if (deep) {
            // Поток Alloha извлекается только WebView-харвестером (нужен Android и запуск
            // WebView) — в health-проверке честно пропускаем этап, без тяжёлых побочных эффектов.
            skipDeep(tracker)
            return ProbeOutcome(
                messageOverride = "OK: каталог и озвучки; поток не проверялся (нужен WebView)"
            )
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: Collaps ----

    private suspend fun probeCollapsPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val standaloneStart = tracker.start(SourceStage.ENDPOINT)
        val standalone = try {
            WebmasterStreamSources.resolveCollaps(PROBE_KINOPOISK_ID)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
        if (standalone != null) {
            tracker.passed(SourceStage.ENDPOINT, standaloneStart)
            tracker.passed(SourceStage.SEARCH, standaloneStart)
            tracker.passed(SourceStage.TITLE_MATCH, standaloneStart)
            val hasTranslations = standalone.voiceRows.isNotEmpty() || standalone.tracks.isNotEmpty()
            if (hasTranslations) {
                tracker.passed(SourceStage.TRANSLATIONS, standaloneStart)
            } else {
                tracker.inconclusive(
                    SourceStage.TRANSLATIONS,
                    standaloneStart,
                    SourceFailure(
                        tracker.sourceId,
                        SourceStage.TRANSLATIONS,
                        SourceErrorCode.TRANSLATION_NOT_FOUND
                    )
                )
            }
            if (standalone.tracks.isNotEmpty()) tracker.passed(SourceStage.EPISODES, standaloneStart)
            else tracker.skipped(SourceStage.EPISODES)
            if (deep) deepCollaps(tracker, standalone.url, standalone.headers)
            return ProbeOutcome()
        }

        // Стендалон не дал makePlayer-конфига — пробуем ddbb-embed, как legacy-проба.
        val ddbbStart = tracker.start(SourceStage.SEARCH)
        val players = try {
            DdbbStreamResolver.fetchPlayersSnapshot(PROBE_KINOPOISK_ID)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            emptyList()
        }
        val iframe = players.firstOrNull { it.first.equals("collaps", ignoreCase = true) }?.second
        val ddbbParse = if (!iframe.isNullOrEmpty() && iframe.startsWith("http")) {
            when (
                val r = httpFetch(
                    sourceId = tracker.sourceId,
                    stage = SourceStage.SEARCH,
                    url = iframe,
                    referer = "https://ddbb.lol/",
                    maxBytes = 512 * 1024L
                )
            ) {
                is HttpProbeResult.Ok ->
                    runCatching { WebmasterStreamSources.parseCollapsMakePlayer(r.body) }.getOrNull()
                else -> null
            }
        } else null
        if (ddbbParse != null) {
            tracker.passed(SourceStage.ENDPOINT, ddbbStart)
            tracker.passed(SourceStage.SEARCH, ddbbStart)
            tracker.passed(SourceStage.TITLE_MATCH, ddbbStart)
            val hasTranslations = ddbbParse.movieAudio.isNotEmpty() ||
                ddbbParse.movieHls != null || ddbbParse.movieMp4 != null ||
                ddbbParse.seasons.isNotEmpty()
            if (hasTranslations) {
                tracker.passed(SourceStage.TRANSLATIONS, ddbbStart)
            } else {
                tracker.inconclusive(
                    SourceStage.TRANSLATIONS,
                    ddbbStart,
                    SourceFailure(
                        tracker.sourceId,
                        SourceStage.TRANSLATIONS,
                        SourceErrorCode.TRANSLATION_NOT_FOUND
                    )
                )
            }
            if (ddbbParse.seasons.any { it.episodes.isNotEmpty() }) {
                tracker.passed(SourceStage.EPISODES, ddbbStart)
            } else {
                tracker.skipped(SourceStage.EPISODES)
            }
            if (deep) {
                val url = ddbbParse.movieHls ?: ddbbParse.movieMp4
                    ?: ddbbParse.seasons.firstOrNull()?.episodes?.firstOrNull()?.hls
                val headers = mapOf(
                    "Referer" to (iframe?.let { originOf(it) } ?: "https://ddbb.lol/"),
                    "User-Agent" to USER_AGENT
                )
                if (url != null) {
                    deepCollaps(tracker, url, headers)
                } else {
                    val stageStart = tracker.start(SourceStage.STREAM_RESOLVE)
                    tracker.inconclusive(
                        SourceStage.STREAM_RESOLVE,
                        stageStart,
                        SourceFailure(
                            tracker.sourceId,
                            SourceStage.STREAM_RESOLVE,
                            SourceErrorCode.STREAM_UNAVAILABLE
                        )
                    )
                    tracker.skipped(SourceStage.MANIFEST)
                    tracker.skipped(SourceStage.MEDIA_DATA)
                }
            }
            return ProbeOutcome(
                messageOverride = if (deep) null else "OK: ddbb-embed разбирается"
            )
        }

        // Оба пути не сработали — уточняем причину на embed-странице стендалона.
        val embedUrl = "https://api.ortified.ws/embed/kp/$PROBE_KINOPOISK_ID"
        val embedStart = tracker.start(SourceStage.ENDPOINT)
        when (
            val r = httpFetch(
                sourceId = tracker.sourceId,
                stage = SourceStage.ENDPOINT,
                url = embedUrl,
                referer = "https://api.ortified.ws/",
                maxBytes = 512 * 1024L
            )
        ) {
            is HttpProbeResult.NetworkError -> tracker.failed(SourceStage.ENDPOINT, embedStart, r.failure)
            is HttpProbeResult.HttpError -> tracker.failed(
                SourceStage.ENDPOINT,
                embedStart,
                SourceErrorClassifier.fromHttp(
                    tracker.sourceId,
                    SourceStage.ENDPOINT,
                    r.code,
                    r.retryAfter
                )
            )
            is HttpProbeResult.Ok -> {
                tracker.passed(SourceStage.ENDPOINT, embedStart)
                if (r.body.isBlank()) {
                    tracker.inconclusive(SourceStage.SEARCH, embedStart)
                } else {
                    tracker.failed(SourceStage.SEARCH, embedStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
                }
            }
        }
        return ProbeOutcome()
    }

    private fun deepCollaps(tracker: StageTracker, url: String, headers: Map<String, String>) {
        val started = tracker.start(SourceStage.STREAM_RESOLVE)
        if (url.isBlank()) {
            tracker.failed(SourceStage.STREAM_RESOLVE, started, SourceErrorCode.STREAM_UNAVAILABLE)
            tracker.skipped(SourceStage.MANIFEST)
            tracker.skipped(SourceStage.MEDIA_DATA)
            return
        }
        tracker.passed(SourceStage.STREAM_RESOLVE, started)
        recordStreamCheck(tracker, url, headers)
    }

    // ---- L0/L1/L2: Hentflix (18+) ----

    private suspend fun probeHentflixPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val base = "https://v2.hentflix.org"
        val query = java.net.URLEncoder.encode(PROBE_HENTFLIX_QUERY, "UTF-8")
        val endpointStart = tracker.start(SourceStage.ENDPOINT)
        val response = httpFetch(
            sourceId = tracker.sourceId,
            stage = SourceStage.SEARCH,
            url = "$base/search/quick?q=$query",
            referer = "$base/",
            maxBytes = 512 * 1024L
        )
        if (response is HttpProbeResult.NetworkError) {
            tracker.failed(SourceStage.ENDPOINT, endpointStart, response.failure)
            return ProbeOutcome()
        }
        if (response is HttpProbeResult.HttpError) {
            tracker.failed(
                SourceStage.ENDPOINT,
                endpointStart,
                SourceErrorClassifier.fromHttp(
                    tracker.sourceId,
                    SourceStage.ENDPOINT,
                    response.code,
                    response.retryAfter
                )
            )
            return ProbeOutcome()
        }
        val ok = response as HttpProbeResult.Ok
        tracker.passed(SourceStage.ENDPOINT, endpointStart)
        val searchStart = tracker.start(SourceStage.SEARCH)
        val root = runCatching { JSONObject(ok.body) }.getOrNull()
        if (root == null) {
            tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            return ProbeOutcome()
        }
        val episodes = root.optJSONObject("results")?.optJSONArray("episodes")
        if (episodes == null) {
            tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.SEARCH, searchStart)
        if (episodes.length() == 0) {
            tracker.inconclusive(
                SourceStage.TITLE_MATCH,
                searchStart,
                SourceFailure(tracker.sourceId, SourceStage.TITLE_MATCH, SourceErrorCode.TITLE_NOT_FOUND)
            )
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.TITLE_MATCH, searchStart)
        tracker.skipped(SourceStage.TRANSLATIONS)
        tracker.passed(SourceStage.EPISODES, searchStart)
        if (deep) {
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                HentaiStreamResolver.resolveFor(
                    HentaiProvider.HENTFLIX,
                    PROBE_HENTFLIX_QUERY,
                    null
                )
            }
            if (stream != null) {
                recordStreamCheck(tracker, stream.url, stream.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ============================ HTTP/манифест-хелперы ============================

    private sealed interface HttpProbeResult {
        data class Ok(
            val code: Int,
            val body: String,
            val contentType: String?
        ) : HttpProbeResult

        data class HttpError(
            val code: Int,
            val retryAfter: String?
        ) : HttpProbeResult

        data class NetworkError(
            val failure: SourceFailure
        ) : HttpProbeResult
    }

    /**
     * Лёгкий HTTP-запрос для стадийных проб: читает не больше [maxBytes] тела,
     * не логирует URL (в нём могут быть токены), классифицирует сеть/HTTP без
     * проглатывания отмены корутины.
     */
    private fun httpFetch(
        sourceId: String,
        stage: SourceStage,
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        body: String? = null,
        maxBytes: Long = 256 * 1024L
    ): HttpProbeResult {
        return try {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header(
                    "Accept",
                    "application/json,text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
            if (referer != null) {
                builder.header("Referer", referer)
                originOf(referer)?.let { builder.header("Origin", it) }
            }
            headers.forEach { (key, value) -> builder.header(key, value) }
            if (method == "POST") {
                builder.post((body ?: "").toRequestBody(JSON_MEDIA_TYPE))
            } else {
                builder.get()
            }
            httpClient.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    HttpProbeResult.HttpError(response.code, response.header("Retry-After"))
                } else {
                    HttpProbeResult.Ok(
                        code = response.code,
                        body = response.peekBody(maxBytes).string(),
                        contentType = response.header("Content-Type")
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            HttpProbeResult.NetworkError(SourceErrorClassifier.fromThrowable(sourceId, stage, e))
        }
    }

    private fun probeEndpoint(
        tracker: StageTracker,
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        acceptClientErrors: Boolean = true
    ): Boolean {
        val started = tracker.start(SourceStage.ENDPOINT)
        return when (val r = httpFetch(tracker.sourceId, SourceStage.ENDPOINT, url, referer, headers)) {
            is HttpProbeResult.Ok -> {
                tracker.passed(SourceStage.ENDPOINT, started)
                true
            }
            is HttpProbeResult.NetworkError -> {
                tracker.failed(SourceStage.ENDPOINT, started, r.failure)
                false
            }
            is HttpProbeResult.HttpError -> {
                val failure = when {
                    r.code == 401 || r.code == 403 || r.code == 429 || r.code in 500..599 ->
                        SourceErrorClassifier.fromHttp(
                            tracker.sourceId,
                            SourceStage.ENDPOINT,
                            r.code,
                            r.retryAfter
                        )
                    acceptClientErrors -> null
                    else -> SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.ENDPOINT,
                        r.code,
                        r.retryAfter
                    )
                }
                if (failure == null) {
                    tracker.passed(SourceStage.ENDPOINT, started)
                    true
                } else {
                    tracker.failed(SourceStage.ENDPOINT, started, failure)
                    false
                }
            }
        }
    }

    /**
     * L2-проверка полученного потока: HLS-манифест (по расширению URL) должен
     * начинаться с `#EXTM3U` и содержать варианты или сегменты; для остальных
     * ссылок (MP4 и т.п.) делаем range-запрос и проверяем разумный ответ/тип.
     */
    private fun recordStreamCheck(tracker: StageTracker, url: String, headers: Map<String, String>) {
        if (url.isBlank()) {
            val started = tracker.start(SourceStage.MANIFEST)
            tracker.failed(SourceStage.MANIFEST, started, SourceErrorCode.INVALID_MANIFEST)
            tracker.skipped(SourceStage.MEDIA_DATA)
            return
        }
        val looksManifest = url.contains(".m3u8", ignoreCase = true) ||
            url.contains("/manifest", ignoreCase = true)
        if (looksManifest) {
            val started = tracker.start(SourceStage.MANIFEST)
            when (
                val r = httpFetch(
                    sourceId = tracker.sourceId,
                    stage = SourceStage.MANIFEST,
                    url = url,
                    headers = headers,
                    maxBytes = 512 * 1024L
                )
            ) {
                is HttpProbeResult.Ok -> {
                    if (isValidHlsPlaylist(r.body)) {
                        tracker.passed(SourceStage.MANIFEST, started)
                    } else {
                        tracker.failed(SourceStage.MANIFEST, started, SourceErrorCode.INVALID_MANIFEST)
                    }
                }
                is HttpProbeResult.HttpError -> tracker.failed(
                    SourceStage.MANIFEST,
                    started,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.MANIFEST,
                        r.code,
                        r.retryAfter
                    )
                )
                is HttpProbeResult.NetworkError -> tracker.failed(SourceStage.MANIFEST, started, r.failure)
            }
            tracker.skipped(SourceStage.MEDIA_DATA)
        } else {
            tracker.skipped(SourceStage.MANIFEST)
            val started = tracker.start(SourceStage.MEDIA_DATA)
            when (
                val r = httpFetch(
                    sourceId = tracker.sourceId,
                    stage = SourceStage.MEDIA_DATA,
                    url = url,
                    headers = headers + ("Range" to "bytes=0-2047"),
                    maxBytes = 4096L
                )
            ) {
                is HttpProbeResult.Ok -> {
                    val bodyStart = r.body.trimStart()
                    if (bodyStart.startsWith("#EXTM3U")) {
                        if (isValidHlsPlaylist(r.body)) {
                            tracker.passed(SourceStage.MEDIA_DATA, started)
                        } else {
                            tracker.failed(
                                SourceStage.MEDIA_DATA,
                                started,
                                SourceErrorCode.INVALID_MANIFEST
                            )
                        }
                    } else {
                        val type = r.contentType.orEmpty().lowercase()
                        val looksHtml = type.contains("text/html") || bodyStart.startsWith("<")
                        val looksMedia = type.startsWith("video/") ||
                            type.contains("octet-stream") ||
                            type.contains("mp4") ||
                            type.contains("mpegurl") ||
                            r.body.isNotEmpty()
                        if (!looksHtml && looksMedia) {
                            tracker.passed(SourceStage.MEDIA_DATA, started)
                        } else {
                            tracker.failed(
                                SourceStage.MEDIA_DATA,
                                started,
                                SourceErrorCode.UNSUPPORTED_FORMAT
                            )
                        }
                    }
                }
                is HttpProbeResult.HttpError -> tracker.failed(
                    SourceStage.MEDIA_DATA,
                    started,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.MEDIA_DATA,
                        r.code,
                        r.retryAfter
                    )
                )
                is HttpProbeResult.NetworkError -> tracker.failed(SourceStage.MEDIA_DATA, started, r.failure)
            }
        }
    }

    private fun isValidHlsPlaylist(body: String): Boolean {
        val text = body.trim()
        if (!text.startsWith("#EXTM3U")) return false
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return false
        val hasStreamInf = lines.any { it.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) }
        val hasMediaUri = lines.any {
            it.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                it.contains("URI=", ignoreCase = true)
        }
        val hasSegment = lines.any { it.startsWith("#EXTINF", ignoreCase = true) }
        val hasUriLine = lines.any { !it.startsWith("#") }
        return (hasStreamInf && hasUriLine) || hasMediaUri || hasSegment
    }

    // ============================ Legacy-пробы ============================

    /** true + пояснение при живом источнике, false + причина иначе. */
    private suspend fun probe(id: String): Pair<Boolean, String> = when (id) {
        PlaybackSources.KODIK -> {
            // The no-VPN path is cdnlibs; probing the black-holed kodik-api.com first made
            // the health check itself take 20-25s. Try the fallback catalog first.
            if (AnimeStreamResolver.probeCdnlibsCatalog()) {
                true to "OK: аниме через AnimeLib; фильмы Kodik — VPN"
            } else {
                val result = AnimeStreamResolver.kodikSearchMovieByKinopoiskId(PROBE_KINOPOISK_ID)
                when (result.failure) {
                    AnimeStreamResolver.KodikSearchFailure.NONE ->
                        if (result.items.isNotEmpty()) true to "OK: найдено ${result.items.size}"
                        else true to "API отвечает, результатов нет"
                    AnimeStreamResolver.KodikSearchFailure.NETWORK ->
                        false to "Kodik API и резервный каталог недоступны"
                    AnimeStreamResolver.KodikSearchFailure.PROVIDER ->
                        false to "Kodik API и резервный каталог недоступны"
                }
            }
        }
        PlaybackSources.SHIKIMORI -> {
            val rows = ShikimoriVideoApi.loadPlaylist(PROBE_SHIKIMORI_ID)
            true to if (rows.isEmpty()) "API отвечает (плейлист пуст)" else "OK: дорожек ${rows.size}"
        }
        PlaybackSources.ANILIBERTY -> {
            // Тот же путь, что у резолвера: поиск по всем трём базам. Живым считается
            // любой ответ в форме поиска релизов — пустая выдача тоже ответ, а не авария.
            probeAniLiberty()
        }
        PlaybackSources.ANILIB -> {
            if (AnimeStreamResolver.probeCdnlibsCatalog()) {
                true to "OK: API отвечает"
            } else {
                false to "Каталог AnimeLib (cdnlibs) не отвечает"
            }
        }
        PlaybackSources.ANISTAR -> {
            // Сначала каталог (несколько популярных тайтлов), затем живость сайта:
            // отсутствие конкретной статьи не означает мёртвый источник.
            val catalog = AniStarResolver.findCatalog(listOf("наруто", "naruto", "ван пис", "one piece"))
            if (catalog != null && catalog.episodes.isNotEmpty()) true to "OK: серий ${catalog.episodes.size}"
            else if (AniStarResolver.ping()) true to "Сайт отвечает, проба не найдена"
            else false to "Сайт не отвечает"
        }
        PlaybackSources.ANIXART -> {
            // Проба — живость API каталога, а не наличие тайтла: пустая выдача тоже ответ.
            if (AnixartVideoResolver.ping()) true to "OK: API отвечает"
            else false to "API не отвечает — включите VPN/прокси"
        }
        PlaybackSources.SMARTHARD -> {
            val records = SmarthardApi.loadRecords(PROBE_SHIKIMORI_ID)
            true to if (records.isEmpty()) "API отвечает (записей нет)" else "OK: записей ${records.size}"
        }
        PlaybackSources.TURBO -> {
            // Зелёный — только когда embed реально разбирается в потоки, а не просто
            // присутствует в списке: раньше наличие типа красило источник в зелёный,
            // хотя нативный резолв ничего из него не извлекал.
            val players = DdbbStreamResolver.fetchPlayersSnapshot(PROBE_KINOPOISK_ID)
            if (players.isEmpty()) return false to "Список плееров пуст"
            val iframe = players.firstOrNull { it.first.equals("turbo", ignoreCase = true) }?.second
            if (iframe.isNullOrEmpty() || !iframe.startsWith("http")) return false to "ddbb отвечает, turbo нет"
            val html = ddbbEmbedHtml(iframe) ?: return false to "Embed не загрузился"
            val blob = DdbbStreamResolver.turboBlob(html) ?: return false to "Плеер без конфига"
            val qualities = DdbbStreamResolver.extractTurboQualities(blob)
            if (qualities.isNotEmpty()) true to "OK: конфиг разбирается (${qualities.size} качеств)"
            else false to "Конфиг не разобрался"
        }
        PlaybackSources.VIDEOHUB -> {
            val parse = VideoHubApi.fetch(PROBE_KINOPOISK_ID)
            if (parse != null) {
                true to "OK: ${parse.voiceRows.size} озвучек, качеств ${parse.qualities.size}"
            } else {
                false to "Каталог VideoHub не ответил"
            }
        }
        PlaybackSources.ALLOHA -> {
            // Alloha is resolved through its own API now (independent of ddbb): green means the
            // catalog answered for the probe title, not merely that an iframe exists.
            val parse = AllohaApi.fetch(PROBE_KINOPOISK_ID)
            if (parse != null) {
                true to "OK: ${parse.voiceRows.size} озвучек, ${parse.tracks.size} серий"
            } else {
                false to "Каталог Alloha не ответил"
            }
        }
        PlaybackSources.VEOVEO -> false to "Источник отключён: нет нативного плеера"
        PlaybackSources.COLLAPS -> {
            // ddbb-embed и стендалон — два независимых пути с одним именем: жив любой — зелёный.
            val players = DdbbStreamResolver.fetchPlayersSnapshot(PROBE_KINOPOISK_ID)
            val iframe = players.firstOrNull { it.first.equals("collaps", ignoreCase = true) }?.second
            val ddbbOk = !iframe.isNullOrEmpty() && iframe.startsWith("http") &&
                ddbbEmbedHtml(iframe)?.let {
                    runCatching { WebmasterStreamSources.parseCollapsMakePlayer(it) }.getOrNull()
                } != null
            val (directOk, directMsg) = probeCollapsDirect()
            when {
                ddbbOk && directOk -> true to "OK: ddbb-embed + стендалон ($directMsg)"
                ddbbOk -> true to "OK: ddbb-embed разбирается"
                directOk -> true to "OK (стендалон): $directMsg"
                players.isEmpty() -> false to "ddbb пуст и стендалон молчит"
                else -> false to "ddbb и стендалон не ответили"
            }
        }
        PlaybackSources.VIDEOCDN -> {
            val parse = WebmasterStreamSources.resolveVideoCdn(PROBE_KINOPOISK_ID)
            if (parse != null) true to "OK: ${parse.voiceRows.size} озвучек, ${parse.tracks.size} серий"
            else false to "Ничего не найдено для kp=$PROBE_KINOPOISK_ID"
        }
        PlaybackSources.HDREZKA -> {
            // Поиск без kp: проба — «Матрица», tajtl обязан найтись с годом 1999.
            val hits = HdrezkaApi.searchTitles("матрица")
            if (hits.isNotEmpty()) true to "OK: поиск отвечает (${hits.size})"
            else false to "Поиск ничего не нашёл"
        }
        PlaybackSources.RUTUBE -> {
            if (RutubeApi.probe()) true to "OK: поиск и плеер отвечают"
            else false to "Поиск Rutube не отвечает"
        }
        PlaybackSources.VOIDBOOST -> {
            val parse = WebmasterStreamSources.resolveVoidboost(PROBE_KINOPOISK_ID)
            if (parse != null) true to "OK: ${parse.voiceRows.size} озвучек, ${parse.tracks.size} серий"
            else false to "Ничего не найдено для kp=$PROBE_KINOPOISK_ID"
        }
        PlaybackSources.HENTAI_ALLHENTAI -> probeHttpHost("https://allhentai.fun/")
        PlaybackSources.HENTAI_HENTAIDREAM -> probeHentaiDream()
        PlaybackSources.HENTAI_HENTAIZ -> probeHentaiz()
        PlaybackSources.HENTAI_HANIME1 -> probeHttpHost("https://hanime1.me/")
        PlaybackSources.HENTAI_OPPAI -> probeHttpHost("https://oppai.stream/")
        PlaybackSources.HENTAI_HENTFLIX -> probeHentflix()
        PlaybackSources.HENTAI_BESTHENTAI -> {
            // The catalog API answers from RU, but every directM3u8Url lives on hanime.tv.
            // A green card without checking that host sent users into a guaranteed 403.
            val catalog = probeHttpHost("https://besthentaitube.com/")
            if (!catalog.first) catalog
            else if (probeHttpHost("https://hanime.tv/").first) {
                true to "OK: каталог и HLS-хост отвечают"
            } else {
                false to "Каталог жив, но hanime.tv/HLS требуют VPN"
            }
        }
        else -> probeCustom(id)
    }

    /**
     * Проба своего источника: шаблон с kp=301 → fetch → extractFromEmbed. Извлеклось —
     * зелёный «прямой поток», embed живой без потока — зелёный «только веб-режим»
     * (как Alloha/Veoveo), иначе красный с причиной. Шаблонам только под {imdb}
     * честно отвечаем, что проба невозможна. Публична: диалог добавления проверяет
     * ещё не сохранённый черновик.
     */
    suspend fun checkCustomSource(
        source: CustomSource,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): SourceHealth = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val result: Pair<Boolean, String>? = try {
            withTimeoutOrNull(timeoutMs) {
                try {
                    probeCustomSource(source)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    KLog.w(TAG, "health custom ${source.id} failed: ${e.javaClass.simpleName}")
                    false to "Ошибка: ${e.javaClass.simpleName}"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            KLog.w(TAG, "health custom ${source.id} failed: ${e.javaClass.simpleName}")
            false to "Ошибка: ${e.javaClass.simpleName}"
        }
        val now = System.currentTimeMillis()
        val latency = (now - start).coerceAtLeast(0L)
        if (result == null) {
            return@withContext finalizeLegacy(
                id = source.id,
                ok = false,
                latencyMs = latency,
                message = "Превышено время ожидания (${timeoutMs / 1000} c)",
                nowMs = now,
                errorCode = SourceErrorCode.CONNECTION_TIMEOUT
            )
        }
        finalizeLegacy(source.id, result.first, latency, result.second, now)
    }

    private suspend fun probeCustomSource(source: CustomSource): Pair<Boolean, String> {
        if (source.kind == CustomSourceKind.STREMIO) return probeStremioSource(source)
        if (source.kind == CustomSourceKind.PLUGIN) return probePluginSource(source)
        val url = source.buildUrl(PROBE_KINOPOISK_ID, null)
            ?: return false to "Шаблон без {kp}: проба невозможна"
        val html = httpGet(url, source.effectiveReferer(url)) ?: return false to "Embed не загрузился"
        val extracted = DdbbStreamResolver.extractFromEmbed(html, url)
        return when {
            extracted != null && extracted.second.isNotEmpty() ->
                true to "OK: прямой поток извлекается"
            else -> true to "Embed отвечает (только веб-режим)"
        }
    }

    /**
     * Проба JS-плагина: manifest кода из стора + resolveMovie «Матрицы».
     * Черновик из диалога идёт через [JsPluginResolver.probeWithCode] напрямую.
     */
    private suspend fun probePluginSource(source: CustomSource): Pair<Boolean, String> =
        JsPluginResolver.probeSaved(source)

    /**
     * Проба Stremio-аддона: манифест → stream-ресурс для фильмов → пробный запрос
     * потоков «Матрицы» (tt0133093). Манифест без movie-stream — честный фейл:
     * каталоговые аддоны (Cinemeta) потоков не отдают.
     */
    private fun probeStremioSource(source: CustomSource): Pair<Boolean, String> {
        val base = source.stremioBase() ?: return false to "Некорректный адрес аддона"
        val manifestRaw = httpGet(StremioAddonResolver.manifestUrl(base), "$base/")
            ?: return false to "Манифест не загрузился"
        val manifest = StremioAddonResolver.parseManifest(manifestRaw)
            ?: return false to "Манифест не распознан"
        if (!manifest.hasMovieStream) {
            return false to "«${manifest.name}»: нет stream-ресурса для фильмов"
        }
        val streamsRaw = httpGet(
            StremioAddonResolver.movieStreamUrl(base, CustomSource.PROBE_IMDB), "$base/"
        ) ?: return false to "Манифест ок, запрос потоков не отвечает"
        val (streams, _) = StremioAddonResolver.parseStreams(streamsRaw)
        val moviePart = if (streams.isNotEmpty()) {
            "потоков: ${streams.size} (Матрица)"
        } else {
            "потоков для Матрицы нет"
        }
        if (!manifest.hasSeriesStream || !manifest.hasSeriesMeta) {
            return (streams.isNotEmpty()) to "OK: «${manifest.name}», $moviePart"
        }
        val seriesPart = probeStremioSeries(base)
        return (streams.isNotEmpty()) to "OK: «${manifest.name}», $moviePart; $seriesPart"
    }

    /** Сериальная часть пробы: meta сетки + потоки первой серии. */
    private fun probeStremioSeries(base: String): String {
        val metaRaw = httpGet(StremioAddonResolver.seriesMetaUrl(base, PROBE_SERIES_IMDB), "$base/")
            ?: return "сериалы: meta не отвечает"
        val videos = StremioAddonResolver.parseMetaVideos(metaRaw)
        if (videos.isEmpty()) return "сериалы: список серий пуст"
        val first = videos.first()
        val streamsRaw = httpGet(
            StremioAddonResolver.seriesStreamUrl(base, PROBE_SERIES_IMDB, first.season, first.episode),
            "$base/"
        ) ?: return "сериалы: ${videos.size} сер., потоки не отвечают"
        val (streams, _) = StremioAddonResolver.parseStreams(streamsRaw)
        return if (streams.isNotEmpty()) {
            "сериалы: ${videos.size} сер., потоки есть"
        } else {
            "сериалы: ${videos.size} сер., потоков нет"
        }
    }

    private suspend fun probeCustom(id: String): Pair<Boolean, String> {
        if (!CustomSource.isCustomId(id)) return false to "Неизвестный источник"
        val custom = customSourceProvider().firstOrNull { it.id == id }
            ?: return false to "Источник удалён"
        return probeCustomSource(custom)
    }

    /**
     * Hentaiz still answers search, but its old allData player was removed. Probe a known
     * title: HTTP 200 alone used to paint the source green while every resolve failed.
     */
    private fun probeHentaiz(): Pair<Boolean, String> {
        val base = "https://ru.hentaiiz.org"
        val body = httpGet("$base/1711-chernaya-bibliya.html", "$base/")
            ?: return false to "Хост не отвечает"
        return if (body.contains("allData") || body.contains("const allData")) {
            true to "OK: плеер найден"
        } else {
            false to "Сайт отвечает, но новый плеер не поддерживается"
        }
    }

    /** HentaiDream: search must return real article links, not just a 200 home page. */
    private fun probeHentaiDream(): Pair<Boolean, String> {
        val base = "https://hentaidream.fun"
        val query = runCatching { java.net.URLEncoder.encode("Библия", "UTF-8") }
            .getOrDefault("Bible")
        val body = httpGet("$base/index.php?do=search&subaction=search&story=$query", "$base/")
            ?: return false to "Хост не отвечает"
        val articles = Regex("""href="[^"]+/\d{2,6}-[^"]+\.html"""")
            .findAll(body).count()
        return if (articles > 0) true to "OK: поиск отдаёт $articles статей"
        else false to "Поиск не вернул статей"
    }

    /** Hentflix's root is 404 by design; its quick-search JSON is the real health signal. */
    private fun probeHentflix(): Pair<Boolean, String> {
        val base = "https://v2.hentflix.org"
        val body = httpGet("$base/search/quick?q=Bible%20Black", "$base/")
            ?: return false to "Поиск не отвечает"
        val root = runCatching { org.json.JSONObject(body) }.getOrNull()
            ?: return false to "Поиск вернул не JSON"
        val episodes = root.optJSONObject("results")?.optJSONArray("episodes")
        return if (episodes != null && episodes.length() > 0) {
            true to "OK: поиск отдаёт ${episodes.length()} серий"
        } else {
            false to "Поиск не вернул серий"
        }
    }

    /**
     * Поиск релизов по всем базам AniLiberty (тот же каскад, что у резолвера):
     * одна мёртвая база больше не красит весь источник в красный.
     */
    private suspend fun probeAniLiberty(): Pair<Boolean, String> {
        val bases = listOf(
            "https://anilibria.top",
            "https://api.anilibria.pro",
            "https://api.anilibria.tv"
        )
        var answered = 0
        for (base in bases) {
            val body = httpGet(
                "$base/api/v1/app/search/releases?query=naruto",
                "https://anilibria.top/"
            ) ?: continue
            answered++
            val trimmed = body.trim()
            // Формы, которые понимает парсер резолвера: объект с data/items/results
            // либо топ-уровневый массив; пустая выдача — тоже ответ.
            if (body.contains("\"data\"") || body.contains("\"items\"") ||
                body.contains("\"results\"") || trimmed.startsWith("[")
            ) {
                return true to "OK: API отвечает ($base)"
            }
            KLog.w(TAG, "health ANILIBERTY $base unexpected: ${body.take(200).replace(Regex("\\s+"), " ")}")
        }
        return if (answered > 0) false to "Неожиданный ответ API"
        else false to "Нет ответа API"
    }

    /** Стендалон-Collaps: (жив, "N озвучек, M серий"). Сообщение компонует вызывающий. */
    private suspend fun probeCollapsDirect(): Pair<Boolean, String> {
        val parse = WebmasterStreamSources.resolveCollaps(PROBE_KINOPOISK_ID)
        return if (parse != null) true to "${parse.voiceRows.size} озвучек, ${parse.tracks.size} серий"
        else false to ""
    }

    /** Embed-страница ddbb-плеера (Turbo/Collaps/Alloha/Veoveo): тем же путём, что резолвер. */
    private fun ddbbEmbedHtml(url: String): String? = runCatching {
        val req = Request.Builder().url(url)
            .addHeader("User-Agent", USER_AGENT)
            .addHeader("Referer", "https://ddbb.lol/")
            .build()
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "ddbb embed ${url.take(60)} -> HTTP ${response.code}")
                return null
            }
            response.body.string().takeIf { it.isNotEmpty() }
        }
    }.onFailure {
        KLog.w(TAG, "ddbb embed fetch failed: ${it.javaClass.simpleName}")
    }.getOrNull()

    private fun probeHttpHost(url: String): Pair<Boolean, String> {
        val code = httpCode(url) ?: return false to "Хост не отвечает"
        return if (code < 400) true to "OK: HTTP $code"
        else false to "HTTP $code"
    }

    private fun httpGet(url: String, referer: String?): String? = runCatching {
        val req = Request.Builder().url(url)
            .addHeader("User-Agent", USER_AGENT)
            .addHeader("Accept", "application/json,text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .apply {
                referer?.let {
                    addHeader("Referer", it)
                    // Ряд WAF (DDoS-Guard и др.) требует Origin — резолвер шлёт его всегда.
                    originOf(it)?.let { origin -> addHeader("Origin", origin) }
                }
            }
            .build()
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "GET $url -> HTTP ${response.code}")
                return null
            }
            response.body.string().takeIf { it.isNotEmpty() }
        }
    }.onFailure {
        KLog.w(TAG, "GET $url failed: ${it.javaClass.simpleName}")
    }.getOrNull()

    private fun originOf(referer: String): String? = runCatching {
        val uri = java.net.URI(referer)
        "${uri.scheme}://${uri.host}"
    }.getOrNull()

    private fun httpCode(url: String): Int? = runCatching {
        val req = Request.Builder().url(url)
            .addHeader("User-Agent", USER_AGENT)
            .build()
        httpClient.newCall(req).execute().use { it.code }
    }.getOrNull()
}
