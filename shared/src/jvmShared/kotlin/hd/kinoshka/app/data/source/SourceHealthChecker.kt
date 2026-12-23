package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.MovieCatalogResult
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackFailure
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.model.MovieStreamResult
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
 * Для всех активных встроенных источников ([STAGED_IDS] — весь [PlaybackSources.ALL])
 * выполняется стадийная проверка L0–L2:
 * - обычная (`deep = false`): L0 ENDPOINT + L1 (поиск → тайтл → озвучки → серии)
 *   через те же публичные функции резолверов, что использует воспроизведение;
 * - глубокая (`deep = true`): дополнительно L2 — резолв потока и проверка
 *   HLS-манифеста (`#EXTM3U` + варианты/сегменты) либо MP4 (диапазонный запрос).
 *   Где проверка потока невозможна без тяжёлых побочных эффектов (WebView, сессии),
 *   этапы L2 честно помечаются как SKIPPED.
 *
 * Legacy-проба (`probe`/`checkLegacy`) осталась только для пользовательских и
 * неизвестных id; её результат оборачивается в модель (ok → HEALTHY,
 * fail → UNAVAILABLE, этап ENDPOINT). Legacy VEOVEO вне [PlaybackSources.ALL]
 * и отключённые удалённой конфигурацией источники ([RemoteConfigStore.isSourceDisabled])
 * сразу возвращают статус [SourceHealthStatus.DISABLED] без сети, без обновления
 * lastSuccess и без сброса предохранителя.
 * Таймаут по умолчанию берётся из `healthTimeoutMs` активной конфигурации
 * ([effectiveTimeoutMs]); явно переданный `timeoutMs` не переопределяется.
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

    /**
     * Тестовый шов health-пробы Filmix: по умолчанию реальный [DefaultFilmixProbeApi].
     * Подменяется только в offline-тестах классификации, чтобы не ходить в сеть.
     */
    @Volatile
    var filmixProbeApi: FilmixProbeApi = DefaultFilmixProbeApi

    private const val FILMIX_AUTH_REQUIRED_MESSAGE = "Требуется привязать аккаунт Filmix"
    private const val FILMIX_AUTH_INVALID_MESSAGE =
        "Привязка Filmix недействительна — привяжите аккаунт заново"

    /** Известный тайтл для проб: Матрица (kp=301) есть почти в каждом кино-каталоге. */
    const val PROBE_KINOPOISK_ID = 301

    /** Сериальная проба Stremio: Во все тяжкие — meta должна отдать сетку серий. */
    private const val PROBE_SERIES_IMDB = "tt0903747"

    /** Аниме-проба Shikimori id=1 (Cowboy Bebop): плейлист может быть пустым (лицензия),
     *  важен сам факт ответа API; для остальных источников согласованная пара
     *  «Ковбой Бибоп» + ромадзи-алиас стабильно находится точным матчем. */
    const val PROBE_SHIKIMORI_ID = 1

    const val PROBE_ANIME_TITLE = "Ковбой Бибоп"
    val PROBE_ANIME_TITLE_ALIASES: List<String> = listOf("Cowboy Bebop")
    private const val PROBE_MOVIE_TITLE = "Матрица"
    private const val PROBE_MOVIE_YEAR = 1999
    private const val PROBE_HENTFLIX_QUERY = "Bible Black"

    /** Нейтральные запросы для 18+-проб: в сообщениях health они не отражаются. */
    private const val PROBE_HENTAI_QUERY_RU = "Библия"
    private const val PROBE_HANIME1_QUERY = "バイブルブラック"

    private const val ANIXART_APP_USER_AGENT =
        "AnixartApp/9.0 BETA 7-25082901 (Android 9; SDK 28; x86_64; ROG ASUS AI2201_B; ru)"

    // Turbo/Collaps-пробы тянут embed-страницу вслед за списком плееров — 12 с впритык.
    const val DEFAULT_TIMEOUT_MS = 20_000L

    /** Все активные встроенные источники: стадийная проверка L0–L1/L2. */
    private val STAGED_IDS: Set<String> = PlaybackSources.ALL.map { it.id }.toSet()

    /** Публичный снимок стадийно проверяемых id (для тестов покрытия и диагностики). */
    fun stagedSourceIds(): Set<String> = STAGED_IDS

    /**
     * Эффективный таймаут health-проверки по умолчанию: `healthTimeoutMs` из
     * применённой подписанной конфигурации (5 000..60 000 мс) или [DEFAULT_TIMEOUT_MS].
     */
    fun effectiveTimeoutMs(): Long =
        RemoteConfigStore.healthTimeoutMs()
            ?.coerceIn(
                RemoteConfigVerifier.MIN_HEALTH_TIMEOUT_MS,
                RemoteConfigVerifier.MAX_HEALTH_TIMEOUT_MS
            )
            ?: DEFAULT_TIMEOUT_MS

    /** true, если id (в любом регистре) проверяется стадийной пробой L0–L2. */
    fun usesStagedProbe(id: String): Boolean = PlaybackSources.canonical(id) in STAGED_IDS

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
        timeoutMs: Long = effectiveTimeoutMs(),
        deep: Boolean = false
    ): SourceHealth = withContext(Dispatchers.IO) {
        val canonical = PlaybackSources.canonical(id)
        if (RemoteConfigStore.isSourceDisabled(canonical)) {
            return@withContext SourceHealth.disabled(
                id = canonical,
                latencyMs = 0L,
                message = "Источник отключён конфигурацией",
                nowMs = System.currentTimeMillis(),
                deep = deep
            )
        }
        val start = System.currentTimeMillis()
        val health = when {
            canonical == PlaybackSources.VEOVEO -> {
                val now = System.currentTimeMillis()
                SourceHealth.disabled(
                    id = canonical,
                    latencyMs = now - start,
                    nowMs = now,
                    lastSuccessAtMs = lastSuccessAt[canonical],
                    deep = deep
                )
            }
            canonical in STAGED_IDS -> checkStaged(canonical, timeoutMs, deep, start)
            else -> checkLegacy(canonical, timeoutMs, start)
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
        timeoutMs: Long = effectiveTimeoutMs(),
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

    // ============================ Стадийная проверка built-in ============================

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

    private suspend fun checkStaged(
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
                probeStaged(id, deep, tracker)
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
        val evaluatedStages = normalizeStagesForSource(id, stages.orEmpty())
        var health = SourceHealthEvaluator.fromStages(
            id = id,
            stages = evaluatedStages,
            latencyMs = latency,
            deep = deep,
            nowMs = now,
            lastSuccessAtMs = prevSuccess,
            messageOverride = messageOverride
        )
        if (id == PlaybackSources.VIDEOCDN &&
            health.status == SourceHealthStatus.UNAVAILABLE &&
            messageOverride == null
        ) {
            health = health.copy(
                message = SourceHealthEvaluator.sanitizeMessage(VIDEOCDN_UNAVAILABLE_MESSAGE)
            )
        }
        if (health.ok) lastSuccessAt[id] = now
        return health
    }

    /**
     * Для закрытого VideoCDN любой сбой пробы нормализуется в нейтральный код:
     * 401 закрытых зеркал — не приглашение авторизоваться, а недоступность;
     * структурные/«не найдено» коды не должны давать INCOMPATIBLE/UNKNOWN.
     */
    private fun normalizeStagesForSource(
        id: String,
        stages: List<SourceStageResult>
    ): List<SourceStageResult> {
        if (id != PlaybackSources.VIDEOCDN) return stages
        return stages.map { result ->
            val failure = result.failure ?: return@map result
            val code = videoCdnClosedFailureCode(failure.code)
            if (code == failure.code) result else result.copy(failure = failure.copy(code = code))
        }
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

    private suspend fun probeStaged(
        id: String,
        deep: Boolean,
        tracker: StageTracker
    ): ProbeOutcome = when (id) {
        PlaybackSources.ANIXART -> probeAnixartPilot(deep, tracker)
        PlaybackSources.KODIK -> probeKodikPilot(deep, tracker)
        PlaybackSources.RUTUBE -> probeRutubePilot(deep, tracker)
        PlaybackSources.FILMIX -> probeFilmixPilot(deep, tracker)
        PlaybackSources.ALLOHA -> probeAllohaPilot(deep, tracker)
        PlaybackSources.COLLAPS -> probeCollapsPilot(deep, tracker)
        PlaybackSources.ANILIBERTY -> probeAniLibertyPilot(deep, tracker)
        PlaybackSources.ANISTAR -> probeAniStarPilot(deep, tracker)
        PlaybackSources.HENTAI_HENTFLIX -> probeHentflixPilot(deep, tracker)
        PlaybackSources.SHIKIMORI -> probeShikimoriPilot(deep, tracker)
        PlaybackSources.ANILIB -> probeAniLibPilot(deep, tracker)
        PlaybackSources.SMARTHARD -> probeSmarthardPilot(deep, tracker)
        PlaybackSources.TURBO -> probeTurboPilot(deep, tracker)
        PlaybackSources.VIDEOCDN -> probeVideoCdnPilot(deep, tracker)
        PlaybackSources.VOIDBOOST -> probeVoidboostPilot(deep, tracker)
        PlaybackSources.HDREZKA -> probeHdrezkaPilot(deep, tracker)
        PlaybackSources.VIDEOHUB -> probeVideoHubPilot(deep, tracker)
        PlaybackSources.HENTAI_ALLHENTAI -> probeAllHentaiPilot(deep, tracker)
        PlaybackSources.HENTAI_HENTAIDREAM -> probeHentaiDreamPilot(deep, tracker)
        PlaybackSources.HENTAI_HENTAIZ -> probeHentaizPilot(deep, tracker)
        PlaybackSources.HENTAI_HANIME1 -> probeHanime1Pilot(deep, tracker)
        PlaybackSources.HENTAI_OPPAI -> probeOppaiPilot(deep, tracker)
        PlaybackSources.HENTAI_BESTHENTAI -> probeBestHentaiPilot(deep, tracker)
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
                PROBE_ANIME_TITLE,
                PROBE_ANIME_TITLE_ALIASES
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
                    body = """{"query":"${PROBE_ANIME_TITLE.lowercase()}","searchBy":0}""",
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
        val bases = AnimeStreamResolver.ANILIBERTY_API
        val probeQuery = java.net.URLEncoder.encode(PROBE_ANIME_TITLE, "UTF-8")
        val startedAt = tracker.start(SourceStage.ENDPOINT)
        var anyHttpOk = false
        var validShape = false
        var lastHttpError: HttpProbeResult.HttpError? = null
        var lastNetworkFailure: SourceFailure? = null
        for (base in bases) {
            when (
                val r = httpFetch(
                    sourceId = tracker.sourceId,
                    // ENDPOINT, not SEARCH: the failure below is attached to ENDPOINT,
                    // and SourceStageResult requires failure.stage to match. SEARCH caused
                    // an IllegalArgumentException on network errors (reported as UNKNOWN).
                    stage = SourceStage.ENDPOINT,
                    url = "$base/api/v1/app/search/releases?query=$probeQuery",
                    referer = AnimeStreamResolver.ANILIBERTY_REFERER,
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
                AnimeSourceType.ANILIBERTY,
                PROBE_ANIME_TITLE_ALIASES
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

    /** Запросы к AniStar зеркалят production-построение `AnimeStreamResolver.aniStarQueries`. */
    private fun probeAniStarQueries(): List<String> =
        buildList {
            val aliases = PROBE_ANIME_TITLE_ALIASES.map { it.trim() }
                .filter { it.isNotEmpty() }
                .sortedBy { alias -> if (alias.any { it in 'A'..'Z' || it in 'a'..'z' }) 0 else 1 }
            aliases.forEach { alias ->
                add(alias)
                addAll(AnimeStreamResolver.buildAnimeSearchQueries(alias))
            }
            addAll(AnimeStreamResolver.buildAnimeSearchQueries(PROBE_ANIME_TITLE))
        }.distinct().filter { it.length >= 3 }.take(6)

    private suspend fun probeAniStarPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val searchStart = tracker.start(SourceStage.SEARCH)
        val catalog = try {
            AniStarResolver.findCatalog(
                probeAniStarQueries(),
                guardTitle = PROBE_ANIME_TITLE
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

    private data class KodikMovieProbeOutcome(
        val available: Boolean = false,
        val timedOut: Boolean = false,
        val failure: MoviePlaybackFailure? = null,
        val durationMs: Long = 0L
    )

    private suspend fun probeKodikMovieCatalog(): KodikMovieProbeOutcome {
        val started = System.currentTimeMillis()
        val result = try {
            // Собственный hard deadline MovieStreamResolver (10 с) плюс внешняя страховка
            // отменяет корутинy и OkHttp-вызов, так что проба не может висеть дольше бюджета.
            withTimeoutOrNull(MovieStreamResolver.CATALOG_BUDGET_MS) {
                MovieStreamResolver.loadCatalog(probeMovieRequest())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
        val duration = (System.currentTimeMillis() - started).coerceAtLeast(0L)
        return when (result) {
            is MovieCatalogResult.Available -> KodikMovieProbeOutcome(
                available = true,
                durationMs = duration
            )
            is MovieCatalogResult.Unavailable -> KodikMovieProbeOutcome(
                failure = result.reason,
                durationMs = duration
            )
            null -> KodikMovieProbeOutcome(
                timedOut = true,
                failure = MoviePlaybackFailure.NETWORK_ERROR,
                durationMs = duration
            )
        }
    }

    private fun isKodikMovieSoftMiss(probe: KodikMovieProbeOutcome): Boolean =
        !probe.available && !probe.timedOut &&
            (probe.failure == MoviePlaybackFailure.NO_MATCHING_RESULTS ||
                probe.failure == MoviePlaybackFailure.NO_PLAYABLE_REFERENCES)

    private fun recordKodikMovieProbe(
        tracker: StageTracker,
        probe: KodikMovieProbeOutcome,
        startedAtMs: Long
    ) {
        if (probe.available || isKodikMovieSoftMiss(probe)) {
            // Available — проверочный фильм найден; NO_MATCHING_RESULTS/NO_PLAYABLE_REFERENCES —
            // API и кино-каталог ответили, просто проверочного фильма в нём нет/нет плееров.
            // Оба случая не деградация: этап пройден, messageOverride уточняет детали.
            tracker.passed(SourceStage.EPISODES, startedAtMs)
            return
        }
        val code = when {
            probe.timedOut -> SourceErrorCode.CONNECTION_TIMEOUT
            probe.failure == MoviePlaybackFailure.NETWORK_ERROR -> SourceErrorCode.NETWORK_UNAVAILABLE
            probe.failure == MoviePlaybackFailure.PROVIDER_ERROR -> SourceErrorCode.HTTP_SERVER_ERROR
            else -> SourceErrorCode.STREAM_UNAVAILABLE
        }
        tracker.failed(SourceStage.EPISODES, startedAtMs, code)
    }

    /**
     * Понятное сообщение для deep-health KODIK, когда аниме-каталог (cdnlibs) прошёл, а
     * кино-каталог Kodik не нашёл проверочный фильм, не ответил или вернул ошибку.
     * `null` — оставить стандартное сообщение evaluator (успех или аниме-часть сломана).
     * Без URL/токенов, безопасно для UI.
     */
    fun kodikMovieHealthMessage(
        movieAvailable: Boolean,
        movieTimedOut: Boolean,
        movieFailure: MoviePlaybackFailure?,
        animeOk: Boolean
    ): String? {
        if (movieAvailable || !animeOk) return null
        val reason = when {
            movieTimedOut -> "не ответил за ${MovieStreamResolver.CATALOG_BUDGET_MS / 1000} с"
            movieFailure == MoviePlaybackFailure.NETWORK_ERROR -> "не ответил"
            movieFailure == MoviePlaybackFailure.PROVIDER_ERROR -> "вернул ошибку провайдера"
            movieFailure == MoviePlaybackFailure.NO_MATCHING_RESULTS ->
                "отвечает (проверочный фильм не найден)"
            movieFailure == MoviePlaybackFailure.NO_PLAYABLE_REFERENCES ->
                "отвечает (проверочный фильм без доступных плееров)"
            else -> "не вернул фильм"
        }
        return "OK: аниме-каталог; кино-каталог $reason"
    }

    private suspend fun probeKodikPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome = coroutineScope {
        // Сначала лёгкий резервный каталог cdnlibs (как в legacy-пробе): заблокированный
        // kodik-api.com не должен съедать весь таймаут проверки. В deep-режиме параллельно
        // проверяем кино-каталог Kodik, чтобы не раздувать общее время health.
        val cdnStart = tracker.start(SourceStage.SEARCH)
        val movieProbeStartedAt = System.currentTimeMillis()
        val movieProbeDeferred = if (deep) {
            async { probeKodikMovieCatalog() }
        } else {
            null
        }
        val cdnOk = try {
            AnimeStreamResolver.probeCdnlibsCatalog()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            false
        }
        if (!cdnOk) {
            movieProbeDeferred?.cancel()
        }
        if (cdnOk) {
            tracker.passed(SourceStage.ENDPOINT, cdnStart)
            tracker.passed(SourceStage.SEARCH, cdnStart)
            tracker.skipped(SourceStage.TITLE_MATCH)
            tracker.skipped(SourceStage.TRANSLATIONS)
            if (!deep) {
                tracker.skipped(SourceStage.EPISODES)
                return@coroutineScope ProbeOutcome(messageOverride = "OK: каталог отвечает")
            }
            // Кино-каталог и аниме-ветка проверяются параллельно: кино-проба стартовала
            // вместе с cdnlibs, а fetchSourceMedia не трогает tracker, поэтому холодный
            // movie-запрос (~5 c) прячется за аниме-загрузкой и не раздувает health.
            val rowsDeferred = async {
                try {
                    Result.success(
                        AnimeStreamResolver.fetchSourceMedia(
                            PROBE_SHIKIMORI_ID,
                            PROBE_ANIME_TITLE,
                            AnimeSourceType.KODIK,
                            PROBE_ANIME_TITLE_ALIASES
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
            // Ставим текущим этапом EPISODES: таймаут всей проверки на этом ожидании
            // должен дать DEGRADED (ранние ENDPOINT/SEARCH уже пройдены), а не UNAVAILABLE.
            tracker.start(SourceStage.EPISODES)
            val movieProbe = movieProbeDeferred?.await()
                ?: KodikMovieProbeOutcome(
                    timedOut = true,
                    failure = MoviePlaybackFailure.NETWORK_ERROR
                )
            val movieStageStart = if (movieProbe.durationMs > 0) {
                System.currentTimeMillis() - movieProbe.durationMs
            } else {
                movieProbeStartedAt
            }
            recordKodikMovieProbe(tracker, movieProbe, movieStageStart)

            fun finish(): ProbeOutcome {
                val animeOk = tracker.stages.none { result ->
                    (result.stage == SourceStage.STREAM_RESOLVE ||
                        result.stage == SourceStage.MANIFEST ||
                        result.stage == SourceStage.MEDIA_DATA) &&
                        (result.status == SourceStageStatus.FAILED ||
                            result.status == SourceStageStatus.INCONCLUSIVE)
                }
                return ProbeOutcome(
                    messageOverride = kodikMovieHealthMessage(
                        movieAvailable = movieProbe.available,
                        movieTimedOut = movieProbe.timedOut,
                        movieFailure = movieProbe.failure,
                        animeOk = animeOk
                    )
                )
            }

            val rowsResult = rowsDeferred.await()
            if (rowsResult.isFailure) {
                val e = rowsResult.exceptionOrNull()
                    ?: IllegalStateException("fetchSourceMedia failed")
                val failedAt = tracker.start(SourceStage.STREAM_RESOLVE)
                tracker.failed(
                    SourceStage.STREAM_RESOLVE,
                    failedAt,
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.STREAM_RESOLVE, e)
                )
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
                return@coroutineScope finish()
            }
            val rows = rowsResult.getOrThrow()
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
                return@coroutineScope finish()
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
            finish()
        } else {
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
                return@coroutineScope ProbeOutcome()
            }
            when (result.failure) {
                AnimeStreamResolver.KodikSearchFailure.NETWORK -> {
                    tracker.failed(SourceStage.ENDPOINT, apiStart, SourceErrorCode.NETWORK_UNAVAILABLE)
                    return@coroutineScope ProbeOutcome()
                }
                AnimeStreamResolver.KodikSearchFailure.PROVIDER -> {
                    tracker.passed(SourceStage.ENDPOINT, apiStart)
                    tracker.failed(SourceStage.SEARCH, apiStart, SourceErrorCode.HTTP_SERVER_ERROR)
                    return@coroutineScope ProbeOutcome()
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
                return@coroutineScope ProbeOutcome()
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
                return@coroutineScope ProbeOutcome()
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
            ProbeOutcome()
        }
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

    // ---- L0/L1/L2: Filmix ----

    private suspend fun probeFilmixPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val state = hd.kinoshka.app.data.local.FilmixAuthRuntime.state()
        val token = state.token?.trim().orEmpty()
        if (!state.isLoggedIn || token.isEmpty()) {
            val started = tracker.start(SourceStage.ENDPOINT)
            tracker.failed(SourceStage.ENDPOINT, started, SourceErrorCode.AUTH_REQUIRED)
            return ProbeOutcome(messageOverride = FILMIX_AUTH_REQUIRED_MESSAGE)
        }
        val deviceId = hd.kinoshka.app.data.local.FilmixAuthRuntime.deviceId()
        if (deviceId.isNullOrBlank()) {
            val started = tracker.start(SourceStage.ENDPOINT)
            tracker.failed(SourceStage.ENDPOINT, started, SourceErrorCode.AUTH_REQUIRED)
            return ProbeOutcome(messageOverride = FILMIX_AUTH_REQUIRED_MESSAGE)
        }
        val api = filmixProbeApi

        val endpointStart = tracker.start(SourceStage.ENDPOINT)
        when (val profile = api.fetchProfile(deviceId, token)) {
            is FilmixApi.FilmixFetchResult.Success -> tracker.passed(SourceStage.ENDPOINT, endpointStart)
            is FilmixApi.FilmixFetchResult.AuthInvalid -> {
                tracker.failed(
                    SourceStage.ENDPOINT,
                    endpointStart,
                    SourceFailure(
                        sourceId = tracker.sourceId,
                        stage = SourceStage.ENDPOINT,
                        code = SourceErrorCode.AUTH_REQUIRED,
                        httpStatus = profile.httpStatus
                    )
                )
                return ProbeOutcome(messageOverride = FILMIX_AUTH_INVALID_MESSAGE)
            }
            is FilmixApi.FilmixFetchResult.HttpError -> {
                tracker.failed(
                    SourceStage.ENDPOINT,
                    endpointStart,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.ENDPOINT,
                        profile.code,
                        profile.retryAfter
                    )
                )
                return ProbeOutcome()
            }
            is FilmixApi.FilmixFetchResult.NetworkError -> {
                tracker.failed(
                    SourceStage.ENDPOINT,
                    endpointStart,
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.ENDPOINT, profile.error)
                )
                return ProbeOutcome()
            }
            is FilmixApi.FilmixFetchResult.ParseError -> {
                tracker.failed(SourceStage.ENDPOINT, endpointStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
                return ProbeOutcome()
            }
        }

        val searchStart = tracker.start(SourceStage.SEARCH)
        val items = when (val search = api.search(PROBE_MOVIE_TITLE, token)) {
            is FilmixApi.FilmixFetchResult.Success -> search.value
            is FilmixApi.FilmixFetchResult.AuthInvalid -> {
                tracker.failed(
                    SourceStage.SEARCH,
                    searchStart,
                    filmixAuthFailure(SourceStage.SEARCH, search.httpStatus)
                )
                return ProbeOutcome(messageOverride = FILMIX_AUTH_INVALID_MESSAGE)
            }
            is FilmixApi.FilmixFetchResult.HttpError -> {
                tracker.failed(
                    SourceStage.SEARCH,
                    searchStart,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.SEARCH,
                        search.code,
                        search.retryAfter
                    )
                )
                return ProbeOutcome()
            }
            is FilmixApi.FilmixFetchResult.NetworkError -> {
                tracker.failed(
                    SourceStage.SEARCH,
                    searchStart,
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.SEARCH, search.error)
                )
                return ProbeOutcome()
            }
            is FilmixApi.FilmixFetchResult.ParseError -> {
                tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
                return ProbeOutcome()
            }
        }
        if (items.isEmpty()) {
            tracker.inconclusive(SourceStage.SEARCH, searchStart)
            tracker.skipped(SourceStage.TITLE_MATCH)
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.SEARCH, searchStart)

        val titleStart = tracker.start(SourceStage.TITLE_MATCH)
        val matched = FilmixApi.matchRelease(
            items = items,
            titles = listOf(PROBE_MOVIE_TITLE),
            year = PROBE_MOVIE_YEAR,
            kind = MovieContentKind.MOVIE
        )
        if (matched == null) {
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

        val postStart = tracker.start(SourceStage.TRANSLATIONS)
        val post = when (val result = api.fetchPost(matched.id, token)) {
            is FilmixApi.FilmixFetchResult.Success -> result.value
            is FilmixApi.FilmixFetchResult.AuthInvalid -> {
                tracker.failed(
                    SourceStage.TRANSLATIONS,
                    postStart,
                    filmixAuthFailure(SourceStage.TRANSLATIONS, result.httpStatus)
                )
                return ProbeOutcome(messageOverride = FILMIX_AUTH_INVALID_MESSAGE)
            }
            is FilmixApi.FilmixFetchResult.HttpError -> {
                tracker.failed(
                    SourceStage.TRANSLATIONS,
                    postStart,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.TRANSLATIONS,
                        result.code,
                        result.retryAfter
                    )
                )
                return ProbeOutcome()
            }
            is FilmixApi.FilmixFetchResult.NetworkError -> {
                tracker.failed(
                    SourceStage.TRANSLATIONS,
                    postStart,
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.TRANSLATIONS, result.error)
                )
                return ProbeOutcome()
            }
            is FilmixApi.FilmixFetchResult.ParseError -> {
                tracker.failed(SourceStage.TRANSLATIONS, postStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
                return ProbeOutcome()
            }
        }
        val hasMovie = post.movieLinks.isNotEmpty()
        val hasPlaylist = post.episodes.isNotEmpty()
        if (!hasMovie && !hasPlaylist) {
            tracker.inconclusive(
                SourceStage.TRANSLATIONS,
                postStart,
                SourceFailure(tracker.sourceId, SourceStage.TRANSLATIONS, SourceErrorCode.TRANSLATION_NOT_FOUND)
            )
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.TRANSLATIONS, postStart)
        if (hasPlaylist) tracker.passed(SourceStage.EPISODES, postStart)
        else tracker.skipped(SourceStage.EPISODES)
        if (deep) {
            val parse = FilmixApi.buildSourceParse(post, isSeries = hasPlaylist && !hasMovie)
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) { parse }
            if (stream != null) {
                recordStreamCheck(tracker, stream.url, stream.headers)
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    private fun filmixAuthFailure(stage: SourceStage, httpStatus: Int?): SourceFailure =
        SourceFailure(
            sourceId = PlaybackSources.FILMIX,
            stage = stage,
            code = SourceErrorCode.AUTH_REQUIRED,
            httpStatus = httpStatus
        )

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

    // ---- L0/L1/L2: Shikimori ----

    private suspend fun probeShikimoriPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val playlistUrl = "https://plapi.cdnvideohub.com/api/v1/player/sv/playlist" +
            "?pub=3058&id=$PROBE_SHIKIMORI_ID&aggr=mali"
        val body = fetchStageBody(
            tracker = tracker,
            stage = SourceStage.ENDPOINT,
            url = playlistUrl,
            referer = ShikimoriVideoApi.REFERER,
            headers = mapOf("Accept" to "application/json"),
            maxBytes = 512 * 1024L
        ) ?: return ProbeOutcome()

        val searchStart = tracker.start(SourceStage.SEARCH)
        if (body.isNotBlank() && runCatching { JSONObject(body) }.getOrNull() == null) {
            tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            return ProbeOutcome()
        }
        val parsed = ShikimoriVideoApi.parsePlaylist(body)
        tracker.passed(SourceStage.SEARCH, searchStart)
        if (parsed.items.isEmpty()) {
            tracker.inconclusive(
                SourceStage.TRANSLATIONS,
                searchStart,
                SourceFailure(
                    tracker.sourceId,
                    SourceStage.TRANSLATIONS,
                    SourceErrorCode.TRANSLATION_NOT_FOUND
                )
            )
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.TRANSLATIONS, searchStart)
        tracker.passed(SourceStage.EPISODES, searchStart)
        if (deep) {
            val first = parsed.items.first()
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                ShikimoriVideoApi.resolveVideo(first.vkId)
            }
            if (stream != null) {
                recordStreamCheck(tracker, stream.url, emptyMap())
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: AniLib (cdnlibs) ----

    private suspend fun probeAniLibPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val searchStart = tracker.start(SourceStage.SEARCH)
        val cdnOk = try {
            AnimeStreamResolver.probeCdnlibsCatalog()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.ENDPOINT,
                searchStart,
                SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.ENDPOINT, e)
            )
            return ProbeOutcome()
        }
        if (!cdnOk) {
            val probeQuery = java.net.URLEncoder.encode(PROBE_ANIME_TITLE, "UTF-8")
            val failure = probeAnyHostFailure(
                tracker = tracker,
                stage = SourceStage.ENDPOINT,
                urls = listOf("https://api.cdnlibs.org/api/anime?q=$probeQuery"),
                headers = mapOf("Site-Id" to "5", "Accept" to "application/json"),
                refererFor = { "https://v5.animelib.org/" }
            )
            if (failure != null) {
                tracker.failed(SourceStage.ENDPOINT, searchStart, failure)
            } else {
                tracker.passed(SourceStage.ENDPOINT, searchStart)
                tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            }
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, searchStart)
        tracker.passed(SourceStage.SEARCH, searchStart)

        val titleStart = tracker.start(SourceStage.TITLE_MATCH)
        val rows = try {
            AnimeStreamResolver.fetchSourceMedia(
                PROBE_SHIKIMORI_ID,
                PROBE_ANIME_TITLE,
                AnimeSourceType.ANILIB,
                PROBE_ANIME_TITLE_ALIASES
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
            val stream = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                AnimeStreamResolver.resolveStream(
                    PROBE_SHIKIMORI_ID,
                    PROBE_ANIME_TITLE,
                    AnimeSourceType.ANILIB,
                    row.translationId,
                    row.episodes.first().number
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

    // ---- L0/L1/L2: Smarthard ----

    private const val SMARTHARD_PROBE_MAX_CANDIDATES = 3
    private const val SMARTHARD_PROBE_STREAM_BUDGET_MS = 10_000L

    /**
     * Кандидаты для deep-пробы Smarthard: непустые URL, сначала прямые файлы, затем
     * sibnet shell, затем прочие embed; в пределах лимита — с разных хостов, чтобы один
     * мёртвый CDN (например, smotret-anime.org) не решал судьбу источника.
     */
    fun orderSmarthardProbeCandidates(
        records: List<SmarthardApi.SmarthardRecord>,
        limit: Int = SMARTHARD_PROBE_MAX_CANDIDATES
    ): List<SmarthardApi.SmarthardRecord> {
        if (limit <= 0) return emptyList()
        val ordered = records
            .filter { it.url.isNotBlank() }
            .sortedWith(
                compareBy<SmarthardApi.SmarthardRecord> { smarthardUrlRank(it.url) }
                    .thenBy { it.id }
            )
        val picked = ArrayList<SmarthardApi.SmarthardRecord>(limit)
        val seenUrls = HashSet<String>()
        val seenHosts = HashSet<String>()
        for (record in ordered) {
            if (picked.size >= limit) break
            val url = record.url.trim()
            if (!seenUrls.add(url)) continue
            val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
            if (!host.isNullOrEmpty() && !seenHosts.add(host)) continue
            picked += record
        }
        return picked
    }

    private fun smarthardUrlRank(url: String): Int = when {
        SmarthardApi.isDirectFile(url) -> 0
        SmarthardApi.isSibnetShell(url) -> 1
        else -> 2
    }

    private fun smarthardProbeFailureCode(stages: List<SourceStageResult>): SourceErrorCode {
        val code = stages.firstOrNull { it.status == SourceStageStatus.FAILED }?.failure?.code
        return when (code) {
            SourceErrorCode.CONNECTION_TIMEOUT -> SourceErrorCode.CONNECTION_TIMEOUT
            SourceErrorCode.READ_TIMEOUT -> SourceErrorCode.READ_TIMEOUT
            SourceErrorCode.NETWORK_UNAVAILABLE -> SourceErrorCode.NETWORK_UNAVAILABLE
            SourceErrorCode.DNS_FAILURE -> SourceErrorCode.NETWORK_UNAVAILABLE
            else -> SourceErrorCode.STREAM_UNAVAILABLE
        }
    }

    private suspend fun probeSmarthardPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val endpointStart = tracker.start(SourceStage.ENDPOINT)
        val records = try {
            SmarthardApi.loadRecords(PROBE_SHIKIMORI_ID)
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

        val effectiveRecords: List<SmarthardApi.SmarthardRecord>
        if (records.isEmpty()) {
            val response = httpFetch(
                sourceId = tracker.sourceId,
                stage = SourceStage.ENDPOINT,
                url = "https://smarthard.net/api/shikivideos/$PROBE_SHIKIMORI_ID?limit=1000&offset=0",
                referer = "https://smarthard.net/",
                maxBytes = 512 * 1024L
            )
            if (failHttpProbe(tracker, SourceStage.ENDPOINT, endpointStart, response)) {
                return ProbeOutcome()
            }
            val body = (response as HttpProbeResult.Ok).body
            tracker.passed(SourceStage.ENDPOINT, endpointStart)
            val searchStart = tracker.start(SourceStage.SEARCH)
            if (!body.trimStart().startsWith("[")) {
                tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
                return ProbeOutcome()
            }
            effectiveRecords = SmarthardApi.parseRecords(body)
            tracker.passed(SourceStage.SEARCH, searchStart)
            if (effectiveRecords.isEmpty()) {
                tracker.inconclusive(
                    SourceStage.TRANSLATIONS,
                    searchStart,
                    SourceFailure(
                        tracker.sourceId,
                        SourceStage.TRANSLATIONS,
                        SourceErrorCode.TRANSLATION_NOT_FOUND
                    )
                )
                tracker.skipped(SourceStage.EPISODES)
                if (deep) skipDeep(tracker)
                return ProbeOutcome()
            }
        } else {
            tracker.passed(SourceStage.ENDPOINT, endpointStart)
            tracker.passed(SourceStage.SEARCH, endpointStart)
            effectiveRecords = records
        }

        val catalogStart = tracker.start(SourceStage.TRANSLATIONS)
        val groups = SmarthardApi.groupRecords(effectiveRecords)
        if (groups.isNotEmpty()) {
            tracker.passed(SourceStage.TRANSLATIONS, catalogStart)
        } else {
            tracker.inconclusive(
                SourceStage.TRANSLATIONS,
                catalogStart,
                SourceFailure(
                    tracker.sourceId,
                    SourceStage.TRANSLATIONS,
                    SourceErrorCode.TRANSLATION_NOT_FOUND
                )
            )
        }
        if (groups.any { it.episodeRecords.isNotEmpty() }) {
            tracker.passed(SourceStage.EPISODES, catalogStart)
        } else {
            tracker.inconclusive(
                SourceStage.EPISODES,
                catalogStart,
                SourceFailure(tracker.sourceId, SourceStage.EPISODES, SourceErrorCode.EPISODE_NOT_FOUND)
            )
        }
        if (deep) {
            val candidates = orderSmarthardProbeCandidates(effectiveRecords)
            if (candidates.isEmpty()) {
                skipDeep(tracker)
            } else {
                val streamStartedAt = tracker.start(SourceStage.STREAM_RESOLVE)
                val deadlineMs = System.currentTimeMillis() + SMARTHARD_PROBE_STREAM_BUDGET_MS
                var playable = false
                var failureCode: SourceErrorCode? = null
                for (candidate in candidates) {
                    if (System.currentTimeMillis() >= deadlineMs) break
                    val link = try {
                        SmarthardApi.resolveLink(candidate.url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        null
                    }
                    if (link == null) {
                        if (failureCode == null) failureCode = SourceErrorCode.STREAM_UNAVAILABLE
                        continue
                    }
                    val candidateTracker = StageTracker(tracker.sourceId)
                    recordStreamCheck(candidateTracker, link.url, link.headers)
                    val candidatePassed = candidateTracker.stages.any {
                        it.status == SourceStageStatus.PASSED
                    } && candidateTracker.stages.none { it.status == SourceStageStatus.FAILED }
                    if (candidatePassed) {
                        tracker.passed(SourceStage.STREAM_RESOLVE, streamStartedAt)
                        tracker.stages.addAll(candidateTracker.stages)
                        playable = true
                        break
                    }
                    val code = smarthardProbeFailureCode(candidateTracker.stages)
                    if (code != SourceErrorCode.STREAM_UNAVAILABLE || failureCode == null) {
                        failureCode = code
                    }
                }
                if (!playable) {
                    tracker.failed(
                        SourceStage.STREAM_RESOLVE,
                        streamStartedAt,
                        failureCode ?: SourceErrorCode.STREAM_UNAVAILABLE
                    )
                    tracker.skipped(SourceStage.MANIFEST)
                    tracker.skipped(SourceStage.MEDIA_DATA)
                    val catalogOk = tracker.stages.any {
                        it.stage == SourceStage.EPISODES && it.status == SourceStageStatus.PASSED
                    }
                    return ProbeOutcome(
                        messageOverride = if (catalogOk) {
                            "Частично: каталог OK, поток недоступен (нужен VPN)"
                        } else {
                            null
                        }
                    )
                }
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: Turbo ----

    private suspend fun probeTurboPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val endpointStart = tracker.start(SourceStage.ENDPOINT)
        val players = try {
            DdbbStreamResolver.fetchPlayersSnapshot(PROBE_KINOPOISK_ID)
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
        if (players.isEmpty()) {
            val body = fetchStageBody(
                tracker = tracker,
                stage = SourceStage.ENDPOINT,
                url = "https://ddbb.lol/",
                referer = "https://ddbb.lol/",
                maxBytes = 256 * 1024L
            )
            if (body == null) return ProbeOutcome()
            val emptyStart = tracker.start(SourceStage.SEARCH)
            tracker.inconclusive(SourceStage.SEARCH, emptyStart)
            tracker.skipped(SourceStage.TITLE_MATCH)
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, endpointStart)
        val searchStart = tracker.start(SourceStage.SEARCH)
        tracker.passed(SourceStage.SEARCH, searchStart)
        val titleStart = tracker.start(SourceStage.TITLE_MATCH)
        val iframe = players.firstOrNull { it.first.equals("turbo", ignoreCase = true) }?.second
        if (iframe.isNullOrBlank() || !iframe.startsWith("http", ignoreCase = true)) {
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

        val streamStart = tracker.start(SourceStage.STREAM_RESOLVE)
        val embed = httpFetch(
            sourceId = tracker.sourceId,
            stage = SourceStage.STREAM_RESOLVE,
            url = iframe,
            referer = "https://ddbb.lol/",
            maxBytes = 512 * 1024L
        )
        if (failHttpProbe(tracker, SourceStage.STREAM_RESOLVE, streamStart, embed)) {
            if (deep) {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
            return ProbeOutcome()
        }
        val html = (embed as HttpProbeResult.Ok).body
        val blob = DdbbStreamResolver.turboBlob(html)
        if (blob == null) {
            tracker.failed(SourceStage.STREAM_RESOLVE, streamStart, SourceErrorCode.PARSE_FAILED)
            if (deep) {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
            return ProbeOutcome()
        }
        val qualities = DdbbStreamResolver.extractTurboQualities(blob)
        if (qualities.isEmpty()) {
            tracker.failed(SourceStage.STREAM_RESOLVE, streamStart, SourceErrorCode.INVALID_MANIFEST)
            if (deep) {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.STREAM_RESOLVE, streamStart)
        if (deep) {
            val best = DdbbStreamResolver.bestOfLadder(qualities)?.second
                ?: qualities.values.firstOrNull()
            if (best == null) {
                val manifestStart = tracker.start(SourceStage.MANIFEST)
                tracker.failed(SourceStage.MANIFEST, manifestStart, SourceErrorCode.INVALID_MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            } else {
                val headers = mapOf(
                    "Referer" to (originOf(iframe) ?: "https://ddbb.lol/"),
                    "User-Agent" to USER_AGENT
                )
                recordStreamCheck(tracker, best, headers)
            }
            return ProbeOutcome()
        }
        return ProbeOutcome(messageOverride = "OK: конфиг плеера разбирается")
    }

    // ---- L0/L1/L2: VideoCDN / Voidboost ----

    /** Публичный API VideoCDN закрыт: любой сбой пробы — UNAVAILABLE, не AUTH_REQUIRED. */
    const val VIDEOCDN_UNAVAILABLE_MESSAGE =
        "Недоступен: публичный API VideoCDN больше не работает"

    /**
     * Нормализует код сбоя пробы VideoCDN: 401 закрытого API — не приглашение
     * авторизоваться, а недоступность; структурные/«не найдено» коды не должны
     * превращать закрытый источник в INCOMPATIBLE/UNKNOWN.
     */
    fun videoCdnClosedFailureCode(code: SourceErrorCode): SourceErrorCode = when (code) {
        SourceErrorCode.AUTH_REQUIRED,
        SourceErrorCode.REGION_RESTRICTED -> SourceErrorCode.ACCESS_DENIED
        SourceErrorCode.RESPONSE_FORMAT_CHANGED,
        SourceErrorCode.PARSE_FAILED,
        SourceErrorCode.UNSUPPORTED_FORMAT,
        SourceErrorCode.INVALID_MANIFEST,
        SourceErrorCode.TITLE_NOT_FOUND,
        SourceErrorCode.TRANSLATION_NOT_FOUND,
        SourceErrorCode.EPISODE_NOT_FOUND -> SourceErrorCode.STREAM_UNAVAILABLE
        else -> code
    }

    private suspend fun probeVideoCdnPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome =
        probeSourceParse(
            tracker = tracker,
            deep = deep,
            fallbackHosts = listOf("https://cdn.svetacdn.in/", "https://cdnmovies.net/"),
            resolve = { WebmasterStreamSources.resolveVideoCdn(PROBE_KINOPOISK_ID) },
            unavailableMessage = VIDEOCDN_UNAVAILABLE_MESSAGE,
            unavailableOnEmptyParse = true,
            failureCodeTransform = ::videoCdnClosedFailureCode
        )

    private suspend fun probeVoidboostPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome =
        probeSourceParse(
            tracker = tracker,
            deep = deep,
            fallbackHosts = listOf("https://voidboost.net/", "https://voidboost.tv/"),
            resolve = { WebmasterStreamSources.resolveVoidboost(PROBE_KINOPOISK_ID) }
        )

    // ---- L0/L1/L2: VideoHub ----

    private suspend fun probeVideoHubPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val endpointStart = tracker.start(SourceStage.ENDPOINT)
        val parse = try {
            VideoHubApi.fetch(PROBE_KINOPOISK_ID)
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
            val failure = probeAnyHostFailure(
                tracker = tracker,
                stage = SourceStage.ENDPOINT,
                urls = listOf(
                    "https://plapi.cdnvideohub.com/api/v1/player/sv/playlist" +
                        "?pub=12&aggr=kp&id=$PROBE_KINOPOISK_ID"
                ),
                headers = VideoHubApi.headers(),
                refererFor = { "https://www.kinopoisk.ru/" }
            )
            if (failure != null) {
                tracker.failed(SourceStage.ENDPOINT, endpointStart, failure)
            } else {
                tracker.passed(SourceStage.ENDPOINT, endpointStart)
                tracker.inconclusive(SourceStage.SEARCH, endpointStart)
                tracker.skipped(SourceStage.TRANSLATIONS)
                tracker.skipped(SourceStage.EPISODES)
                if (deep) skipDeep(tracker)
            }
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, endpointStart)
        tracker.passed(SourceStage.SEARCH, endpointStart)
        val hasTranslations = parse.voiceRows.isNotEmpty() || parse.tracks.isNotEmpty()
        if (hasTranslations) {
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
            if (VideoHubApi.isLazyLink(parse.url)) {
                val resolved = runResolveStage(tracker, SourceStage.STREAM_RESOLVE) {
                    VideoHubApi.resolveLazy(parse.url)
                }
                if (resolved != null) {
                    recordStreamCheck(tracker, resolved.url, resolved.headers)
                } else {
                    tracker.skipped(SourceStage.MANIFEST)
                    tracker.skipped(SourceStage.MEDIA_DATA)
                }
            } else {
                deepCheckParseStream(tracker, parse)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: HDRezka ----

    /**
     * Классификация HTTP-ошибки потокового CDN HDRezka: 403/404 на медиа-запросе —
     * это гео/VPN-фильтр CDN (`stream.voidboost.one`), а не поломка парсинга.
     * Остальные коды классифицируются как раньше (401 → AUTH_REQUIRED, 429 → лимит и т.п.).
     */
    fun hdrezkaStreamErrorCode(httpStatus: Int): SourceErrorCode? =
        if (httpStatus == 403 || httpStatus == 404) SourceErrorCode.REGION_RESTRICTED else null

    private suspend fun probeHdrezkaPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val endpointStart = tracker.start(SourceStage.ENDPOINT)
        val hits = try {
            HdrezkaApi.searchTitles("матрица")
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
        if (hits.isEmpty()) {
            val failure = probeAnyHostFailure(
                tracker = tracker,
                stage = SourceStage.ENDPOINT,
                urls = HdrezkaApi.MIRRORS.map { "$it/" }
            )
            if (failure != null) {
                tracker.failed(SourceStage.ENDPOINT, endpointStart, failure)
            } else {
                tracker.passed(SourceStage.ENDPOINT, endpointStart)
                tracker.inconclusive(SourceStage.SEARCH, endpointStart)
                tracker.skipped(SourceStage.TITLE_MATCH)
                tracker.skipped(SourceStage.TRANSLATIONS)
                tracker.skipped(SourceStage.EPISODES)
                if (deep) skipDeep(tracker)
            }
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, endpointStart)
        val searchStart = tracker.start(SourceStage.SEARCH)
        tracker.passed(SourceStage.SEARCH, searchStart)
        val titleStart = tracker.start(SourceStage.TITLE_MATCH)
        val expectedTitle = KodikMovieParser.normalizeTitle(PROBE_MOVIE_TITLE)
        val matched = hits.firstOrNull { hit ->
            KodikMovieParser.normalizeTitle(hit.title) == expectedTitle &&
                (hit.year == null || kotlin.math.abs(hit.year - PROBE_MOVIE_YEAR) <= 1)
        }
        if (matched == null) {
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
                HdrezkaApi.resolve(probeMovieRequest())
            }
            if (parse != null) {
                recordStreamCheck(
                    tracker,
                    parse.url,
                    parse.headers,
                    httpErrorCode = { code -> hdrezkaStreamErrorCode(code) }
                )
            } else {
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            }
        }
        return ProbeOutcome()
    }

    // ---- L0/L1/L2: 18+ провайдеры ----

    private fun browserHeaders(): Map<String, String> = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private suspend fun probeAllHentaiPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome =
        probeDleHentai("https://allhentai.fun", PROBE_HENTAI_QUERY_RU, deep, tracker)

    private suspend fun probeHentaiDreamPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome =
        probeDleHentai("https://hentaidream.fun", PROBE_HENTAI_QUERY_RU, deep, tracker)

    private suspend fun probeDleHentai(
        base: String,
        query: String,
        deep: Boolean,
        tracker: StageTracker
    ): ProbeOutcome {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val searchUrl = "$base/index.php?do=search&subaction=search&story=$encoded"
        val body = fetchStageBody(
            tracker = tracker,
            stage = SourceStage.ENDPOINT,
            url = searchUrl,
            referer = "$base/",
            headers = mapOf("Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"),
            maxBytes = 512 * 1024L
        ) ?: return ProbeOutcome()

        val searchStart = tracker.start(SourceStage.SEARCH)
        if (body.isBlank()) {
            tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            return ProbeOutcome()
        }
        val articles = HentaiStreamResolver.parseAllHentaiSearch(body, base)
        tracker.passed(SourceStage.SEARCH, searchStart)
        if (articles.isEmpty()) {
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
        val pickedPath = HentaiStreamResolver.pickBest(
            articles.map {
                HentaiStreamResolver.CandidateView(
                    it.path,
                    "${it.label} ${HentaiStreamResolver.slugWords(it.path)}"
                )
            },
            query
        )
        val picked = articles.firstOrNull { it.path == pickedPath } ?: articles.first()
        tracker.passed(SourceStage.TITLE_MATCH, searchStart)
        tracker.skipped(SourceStage.TRANSLATIONS)
        tracker.skipped(SourceStage.EPISODES)
        if (deep) {
            deepDlePlaylist(tracker, base, picked.path)
        }
        return ProbeOutcome()
    }

    private suspend fun deepDlePlaylist(tracker: StageTracker, base: String, articlePath: String) {
        val started = tracker.start(SourceStage.STREAM_RESOLVE)
        val articleUrl = base + articlePath
        val articleBody = when (
            val r = httpFetch(
                sourceId = tracker.sourceId,
                stage = SourceStage.STREAM_RESOLVE,
                url = articleUrl,
                referer = "$base/",
                maxBytes = 512 * 1024L
            )
        ) {
            is HttpProbeResult.Ok -> r.body
            is HttpProbeResult.HttpError -> {
                tracker.failed(
                    SourceStage.STREAM_RESOLVE,
                    started,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.STREAM_RESOLVE,
                        r.code,
                        r.retryAfter
                    )
                )
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
                return
            }
            is HttpProbeResult.NetworkError -> {
                tracker.failed(SourceStage.STREAM_RESOLVE, started, r.failure)
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
                return
            }
        }
        val playlistPath = HentaiStreamResolver.parsePlaylistPath(articleBody)
        if (playlistPath == null) {
            tracker.failed(SourceStage.STREAM_RESOLVE, started, SourceErrorCode.PARSE_FAILED)
            tracker.skipped(SourceStage.MANIFEST)
            tracker.skipped(SourceStage.MEDIA_DATA)
            return
        }
        val playlistBody = when (
            val r = httpFetch(
                sourceId = tracker.sourceId,
                stage = SourceStage.STREAM_RESOLVE,
                url = base + playlistPath,
                referer = articleUrl,
                maxBytes = 512 * 1024L
            )
        ) {
            is HttpProbeResult.Ok -> r.body
            is HttpProbeResult.HttpError -> {
                tracker.failed(
                    SourceStage.STREAM_RESOLVE,
                    started,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.STREAM_RESOLVE,
                        r.code,
                        r.retryAfter
                    )
                )
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
                return
            }
            is HttpProbeResult.NetworkError -> {
                tracker.failed(SourceStage.STREAM_RESOLVE, started, r.failure)
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
                return
            }
        }
        val stream = HentaiStreamResolver.buildPlaylistStream(
            HentaiStreamResolver.parsePlaylistEpisodes(playlistBody)
        )
        if (stream == null) {
            tracker.failed(SourceStage.STREAM_RESOLVE, started, SourceErrorCode.PARSE_FAILED)
            tracker.skipped(SourceStage.MANIFEST)
            tracker.skipped(SourceStage.MEDIA_DATA)
            return
        }
        tracker.passed(SourceStage.STREAM_RESOLVE, started)
        recordStreamCheck(tracker, stream.url, stream.headers)
    }

    /** Нейтральный многотокенный запрос: первая статья выдачи может быть со сломанным шаблоном. */
    private const val PROBE_HENTAIZ_QUERY_RU = "Библия завет"
    private const val PROBE_HENTAIZ_MAX_CANDIDATES = 3

    private suspend fun probeHentaizPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val base = "https://ru.hentaiiz.org"
        val encoded = java.net.URLEncoder.encode(PROBE_HENTAIZ_QUERY_RU, "UTF-8")
        val searchBody = fetchStageBody(
            tracker = tracker,
            stage = SourceStage.ENDPOINT,
            url = "$base/index.php?do=search&subaction=search&story=$encoded",
            referer = "$base/",
            headers = mapOf("Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"),
            maxBytes = 512 * 1024L
        ) ?: return ProbeOutcome()

        val searchStart = tracker.start(SourceStage.SEARCH)
        if (searchBody.isBlank()) {
            tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            return ProbeOutcome()
        }
        val candidates = HentaiStreamResolver.hentaizArticleCandidates(searchBody, PROBE_HENTAIZ_QUERY_RU)
        tracker.passed(SourceStage.SEARCH, searchStart)
        if (candidates.isEmpty()) {
            tracker.inconclusive(
                SourceStage.TITLE_MATCH,
                searchStart,
                SourceFailure(
                    tracker.sourceId,
                    SourceStage.TITLE_MATCH,
                    SourceErrorCode.TITLE_NOT_FOUND
                )
            )
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.TITLE_MATCH, searchStart)

        val catalogStart = tracker.start(SourceStage.TRANSLATIONS)
        var matched: Pair<String, HentaiStreamResolver.HentaizTrack>? = null
        var transportFailure: SourceFailure? = null
        for (article in candidates.take(PROBE_HENTAIZ_MAX_CANDIDATES)) {
            when (
                val r = httpFetch(
                    sourceId = tracker.sourceId,
                    stage = SourceStage.TRANSLATIONS,
                    url = base + article.path,
                    referer = "$base/",
                    headers = mapOf("Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"),
                    maxBytes = 512 * 1024L
                )
            ) {
                is HttpProbeResult.Ok -> {
                    val track = HentaiStreamResolver.parseHentaizAllData(r.body)
                    if (track != null && track.episodes.isNotEmpty()) {
                        matched = article.path to track
                        break
                    }
                }
                is HttpProbeResult.HttpError -> if (transportFailure == null) {
                    transportFailure = SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.TRANSLATIONS,
                        r.code,
                        r.retryAfter
                    )
                }
                is HttpProbeResult.NetworkError -> if (transportFailure == null) {
                    transportFailure = r.failure
                }
            }
        }
        val found = matched
        if (found == null) {
            val failure = transportFailure
            if (failure != null) {
                tracker.failed(SourceStage.TRANSLATIONS, catalogStart, failure)
                tracker.skipped(SourceStage.EPISODES)
            } else {
                tracker.failed(SourceStage.EPISODES, catalogStart, SourceErrorCode.UNSUPPORTED_FORMAT)
            }
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.TRANSLATIONS, catalogStart)
        tracker.passed(SourceStage.EPISODES, catalogStart)
        if (deep) {
            val streamStart = tracker.start(SourceStage.STREAM_RESOLVE)
            val stream = HentaiStreamResolver.hentaizEntryToStream(found)
            if (stream == null) {
                tracker.failed(SourceStage.STREAM_RESOLVE, streamStart, SourceErrorCode.STREAM_UNAVAILABLE)
                tracker.skipped(SourceStage.MANIFEST)
                tracker.skipped(SourceStage.MEDIA_DATA)
            } else {
                tracker.passed(SourceStage.STREAM_RESOLVE, streamStart)
                recordStreamCheck(tracker, stream.url, stream.headers)
            }
        }
        return ProbeOutcome()
    }

    private suspend fun probeHanime1Pilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val base = "https://hanime1.me"
        val endpointOk = fetchStageBody(
            tracker = tracker,
            stage = SourceStage.ENDPOINT,
            url = "$base/",
            headers = browserHeaders(),
            maxBytes = 256 * 1024L
        ) != null
        if (!endpointOk) return ProbeOutcome()

        val searchStart = tracker.start(SourceStage.SEARCH)
        val hits = try {
            HentaiStreamResolver.probeHanime1Search(PROBE_HANIME1_QUERY)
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
        if (hits == null) {
            tracker.inconclusive(SourceStage.SEARCH, searchStart)
            tracker.skipped(SourceStage.TITLE_MATCH)
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.SEARCH, searchStart)
        if (hits.isEmpty()) {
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
        tracker.skipped(SourceStage.EPISODES)
        if (deep) {
            skipDeep(tracker)
            return ProbeOutcome(messageOverride = "OK: поиск отвечает; поток не проверялся")
        }
        return ProbeOutcome()
    }

    private suspend fun probeOppaiPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val base = "https://oppai.stream"
        val headers = browserHeaders() + mapOf(
            "Sec-Ch-Ua" to "\"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\"",
            "Sec-Ch-Ua-Mobile" to "?0",
            "Sec-Ch-Ua-Platform" to "\"Windows\"",
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin",
            "Sec-Fetch-User" to "?1",
            "Upgrade-Insecure-Requests" to "1"
        )
        val rootBody = fetchStageBody(
            tracker = tracker,
            stage = SourceStage.ENDPOINT,
            url = "$base/",
            headers = headers,
            maxBytes = 256 * 1024L
        )
        if (rootBody == null) return ProbeOutcome()

        val catalogBody = fetchStageBody(
            tracker = tracker,
            stage = SourceStage.SEARCH,
            url = "$base/actions/results.php?sc=search&am=30&of=0&sts=1&ibt=1",
            referer = "$base/",
            headers = headers,
            maxBytes = 512 * 1024L
        ) ?: return ProbeOutcome()
        val entries = HentaiStreamResolver.parseOppaiCatalog(catalogBody, base)
        val titleStart = tracker.start(SourceStage.TITLE_MATCH)
        if (entries.isEmpty()) {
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
            skipDeep(tracker)
            return ProbeOutcome(messageOverride = "OK: каталог отвечает; поток не проверялся")
        }
        return ProbeOutcome()
    }

    private suspend fun probeBestHentaiPilot(deep: Boolean, tracker: StageTracker): ProbeOutcome {
        val base = "https://besthentaitube.com"
        val endpointOk = fetchStageBody(
            tracker = tracker,
            stage = SourceStage.ENDPOINT,
            url = "$base/",
            maxBytes = 256 * 1024L
        ) != null
        if (!endpointOk) return ProbeOutcome()

        val searchStart = tracker.start(SourceStage.SEARCH)
        val query = java.net.URLEncoder.encode(PROBE_HENTFLIX_QUERY, "UTF-8")
        val searchResponse = httpFetch(
            sourceId = tracker.sourceId,
            stage = SourceStage.SEARCH,
            url = "$base/api/search?q=$query",
            referer = "$base/",
            headers = mapOf("Accept" to "application/json"),
            maxBytes = 512 * 1024L
        )
        if (failHttpProbe(tracker, SourceStage.SEARCH, searchStart, searchResponse)) {
            return ProbeOutcome()
        }
        val searchBody = (searchResponse as HttpProbeResult.Ok).body
        val root = runCatching { JSONObject(searchBody) }.getOrNull()
        if (root == null || !root.has("hits")) {
            tracker.failed(SourceStage.SEARCH, searchStart, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            return ProbeOutcome()
        }
        val hits = HentaiStreamResolver.parseBestHentaiSearch(searchBody)
        tracker.passed(SourceStage.SEARCH, searchStart)
        if (hits.isEmpty()) {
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
        val hit = HentaiStreamResolver.pickBestHentaiHit(hits, PROBE_HENTFLIX_QUERY)
            ?: hits.first()
        tracker.passed(SourceStage.TITLE_MATCH, searchStart)
        tracker.skipped(SourceStage.TRANSLATIONS)
        tracker.skipped(SourceStage.EPISODES)

        val streamStart = tracker.start(SourceStage.STREAM_RESOLVE)
        tracker.passed(SourceStage.STREAM_RESOLVE, streamStart)
        val stream = HentaiStreamResolver.buildBestHentaiStream(hit)
        if (deep) {
            recordStreamCheck(tracker, stream.url, stream.headers)
            return ProbeOutcome()
        }
        val manifestStart = tracker.start(SourceStage.MANIFEST)
        val hostCheck = httpFetch(
            sourceId = tracker.sourceId,
            stage = SourceStage.MANIFEST,
            url = "https://hanime.tv/",
            referer = "$base/",
            maxBytes = 256 * 1024L
        )
        val hostOk = when (hostCheck) {
            is HttpProbeResult.Ok -> {
                tracker.passed(SourceStage.MANIFEST, manifestStart)
                true
            }
            is HttpProbeResult.HttpError -> {
                tracker.failed(
                    SourceStage.MANIFEST,
                    manifestStart,
                    SourceErrorClassifier.fromHttp(
                        tracker.sourceId,
                        SourceStage.MANIFEST,
                        hostCheck.code,
                        hostCheck.retryAfter
                    )
                )
                false
            }
            is HttpProbeResult.NetworkError -> {
                tracker.failed(SourceStage.MANIFEST, manifestStart, hostCheck.failure)
                false
            }
        }
        return ProbeOutcome(
            messageOverride = if (hostOk) "OK: каталог и HLS-хост отвечают" else null
        )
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
     * Стадийный GET: при успехе фиксирует PASSED и возвращает тело (пустая строка —
     * валидный пустой ответ), при сети/HTTP-ошибке фиксирует FAILED и возвращает null.
     */
    private suspend fun fetchStageBody(
        tracker: StageTracker,
        stage: SourceStage,
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = 512 * 1024L
    ): String? {
        val started = tracker.start(stage)
        return when (
            val r = httpFetch(
                sourceId = tracker.sourceId,
                stage = stage,
                url = url,
                referer = referer,
                headers = headers,
                maxBytes = maxBytes
            )
        ) {
            is HttpProbeResult.Ok -> {
                tracker.passed(stage, started)
                r.body
            }
            is HttpProbeResult.HttpError -> {
                tracker.failed(
                    stage,
                    started,
                    SourceErrorClassifier.fromHttp(tracker.sourceId, stage, r.code, r.retryAfter)
                )
                null
            }
            is HttpProbeResult.NetworkError -> {
                tracker.failed(stage, started, r.failure)
                null
            }
        }
    }

    /** Записывает сетевую/HTTP-ошибку результата в этап; true — если это была ошибка. */
    private fun failHttpProbe(
        tracker: StageTracker,
        stage: SourceStage,
        startedAt: Long,
        result: HttpProbeResult
    ): Boolean = when (result) {
        is HttpProbeResult.NetworkError -> {
            tracker.failed(stage, startedAt, result.failure)
            true
        }
        is HttpProbeResult.HttpError -> {
            tracker.failed(
                stage,
                startedAt,
                SourceErrorClassifier.fromHttp(
                    tracker.sourceId,
                    stage,
                    result.code,
                    result.retryAfter
                )
            )
            true
        }
        is HttpProbeResult.Ok -> false
    }

    /**
     * Диагностика «резолвер вернул пусто»: проверяет хосты-кандидаты. Null, если хотя бы
     * один ответил (каталог жив, просто нет проверочных данных), иначе нормализованный сбой.
     */
    private suspend fun probeAnyHostFailure(
        tracker: StageTracker,
        stage: SourceStage,
        urls: List<String>,
        headers: Map<String, String> = emptyMap(),
        refererFor: (String) -> String? = { originOf(it) }
    ): SourceFailure? {
        var httpError: HttpProbeResult.HttpError? = null
        var networkFailure: SourceFailure? = null
        for (url in urls) {
            when (
                val r = httpFetch(
                    sourceId = tracker.sourceId,
                    stage = stage,
                    url = url,
                    referer = refererFor(url),
                    headers = headers
                )
            ) {
                is HttpProbeResult.Ok -> return null
                is HttpProbeResult.HttpError -> {
                    // 4xx кроме 401/403/429 — хост жив и ответил (зеркала/корни часто 404).
                    val hardFailure = r.code == 401 || r.code == 403 || r.code == 429 ||
                        r.code in 500..599
                    if (!hardFailure) return null
                    if (httpError == null) httpError = r
                }
                is HttpProbeResult.NetworkError -> if (networkFailure == null) networkFailure = r.failure
            }
        }
        val error = httpError
        if (error != null) {
            return SourceErrorClassifier.fromHttp(tracker.sourceId, stage, error.code, error.retryAfter)
        }
        return networkFailure
            ?: SourceFailure(tracker.sourceId, stage, SourceErrorCode.NETWORK_UNAVAILABLE)
    }

    /**
     * Общая L0/L1/L2-проба парсящего источник резолвера (VideoCDN/Voidboost):
     * ENDPOINT/SEARCH → TRANSLATIONS/EPISODES по [DdbbStreamResolver.SourceParse],
     * при deep — проверка потока общим валидатором; при пустом результате уточняет
     * причину по хостам, чтобы отличить сети/HTTP от валидной пустоты.
     */
    private suspend fun probeSourceParse(
        tracker: StageTracker,
        deep: Boolean,
        fallbackHosts: List<String>,
        resolve: suspend () -> DdbbStreamResolver.SourceParse?,
        unavailableMessage: String? = null,
        unavailableOnEmptyParse: Boolean = false,
        failureCodeTransform: (SourceErrorCode) -> SourceErrorCode = { it }
    ): ProbeOutcome {
        fun normalize(failure: SourceFailure): SourceFailure {
            val code = failureCodeTransform(failure.code)
            return if (code == failure.code) failure else failure.copy(code = code)
        }
        val started = tracker.start(SourceStage.ENDPOINT)
        val parse = try {
            resolve()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            tracker.failed(
                SourceStage.ENDPOINT,
                started,
                normalize(
                    SourceErrorClassifier.fromThrowable(tracker.sourceId, SourceStage.ENDPOINT, e)
                )
            )
            return ProbeOutcome(messageOverride = unavailableMessage)
        }
        if (parse == null) {
            val failure = probeAnyHostFailure(tracker, SourceStage.ENDPOINT, fallbackHosts)
            if (failure != null) {
                tracker.failed(SourceStage.ENDPOINT, started, normalize(failure))
                return ProbeOutcome(messageOverride = unavailableMessage)
            }
            if (unavailableOnEmptyParse) {
                tracker.failed(
                    SourceStage.ENDPOINT,
                    started,
                    normalize(
                        SourceFailure(
                            tracker.sourceId,
                            SourceStage.ENDPOINT,
                            SourceErrorCode.STREAM_UNAVAILABLE
                        )
                    )
                )
                return ProbeOutcome(messageOverride = unavailableMessage)
            }
            tracker.passed(SourceStage.ENDPOINT, started)
            val searchStart = tracker.start(SourceStage.SEARCH)
            tracker.inconclusive(SourceStage.SEARCH, searchStart)
            tracker.skipped(SourceStage.TRANSLATIONS)
            tracker.skipped(SourceStage.EPISODES)
            if (deep) skipDeep(tracker)
            return ProbeOutcome()
        }
        tracker.passed(SourceStage.ENDPOINT, started)
        tracker.passed(SourceStage.SEARCH, started)
        val hasTranslations = parse.voiceRows.isNotEmpty() || parse.tracks.isNotEmpty()
        if (hasTranslations) {
            tracker.passed(SourceStage.TRANSLATIONS, started)
        } else {
            tracker.inconclusive(
                SourceStage.TRANSLATIONS,
                started,
                SourceFailure(
                    tracker.sourceId,
                    SourceStage.TRANSLATIONS,
                    SourceErrorCode.TRANSLATION_NOT_FOUND
                )
            )
        }
        if (parse.tracks.isNotEmpty()) tracker.passed(SourceStage.EPISODES, started)
        else tracker.skipped(SourceStage.EPISODES)
        if (deep) deepCheckParseStream(tracker, parse)
        return ProbeOutcome()
    }

    /** L2 для [DdbbStreamResolver.SourceParse]: поток должен быть прямым http(s), затем валидатор. */
    private fun deepCheckParseStream(
        tracker: StageTracker,
        parse: DdbbStreamResolver.SourceParse
    ) {
        val url = parse.url
        val started = tracker.start(SourceStage.STREAM_RESOLVE)
        if (url.isBlank() || !url.startsWith("http", ignoreCase = true)) {
            tracker.inconclusive(
                SourceStage.STREAM_RESOLVE,
                started,
                SourceFailure(
                    tracker.sourceId,
                    SourceStage.STREAM_RESOLVE,
                    SourceErrorCode.STREAM_UNAVAILABLE
                )
            )
            tracker.skipped(SourceStage.MANIFEST)
            tracker.skipped(SourceStage.MEDIA_DATA)
            return
        }
        tracker.passed(SourceStage.STREAM_RESOLVE, started)
        val headers = parse.headersByUrl[url] ?: parse.headers
        recordStreamCheck(tracker, url, headers)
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
    private fun recordStreamCheck(
        tracker: StageTracker,
        url: String,
        headers: Map<String, String>,
        httpErrorCode: (Int) -> SourceErrorCode? = { null }
    ) {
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
                        sourceId = tracker.sourceId,
                        stage = SourceStage.MANIFEST,
                        httpStatus = r.code,
                        retryAfterHeader = r.retryAfter,
                        explicitCode = httpErrorCode(r.code)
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
                        sourceId = tracker.sourceId,
                        stage = SourceStage.MEDIA_DATA,
                        httpStatus = r.code,
                        retryAfterHeader = r.retryAfter,
                        explicitCode = httpErrorCode(r.code)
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

    /**
     * Legacy-проба только для своих/неизвестных id: все активные встроенные источники
     * проверяются стадийно в [probeStaged]. true + пояснение при живом источнике, false + причина иначе.
     */
    private suspend fun probe(id: String): Pair<Boolean, String> = probeCustom(id)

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
}
