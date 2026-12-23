package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.MovieCatalogResult
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackFailure
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.model.MovieStreamResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs

/**
 * Opt-in live multi-title audit of every movie/film source through the real public
 * resolvers AND a real media fetch (HLS manifest → first variant → first segment,
 * or MP4 range GET).
 *
 * Skipped by default so the regular unit suite stays offline. Run with:
 *   KINO_LIVE_MULTI_AUDIT=1 ./gradlew :app:testDebugUnitTest \
 *       --tests "hd.kinoshka.app.data.source.LiveMovieMultiTitleAuditTest"
 *
 * Output:
 *  - stdout table SOURCE | TITLE(kp) | CATALOG | RESOLVE | MEDIA | ms | detail + summary;
 *  - JSON report at app/build/reports/live-movie-multi-title-audit.json and a copy at
 *    C:\Temp\opencode\live-movie-multi-title-audit.json.
 *
 * Privacy: the report never stores full URLs, query strings, tokens or cookies — only
 * scheme/host, HTTP status, error class and short sanitized diagnostics.
 */
class LiveMovieMultiTitleAuditTest {

    @Before
    fun requireLiveOptIn() {
        assumeTrue(
            "Live movie multi-title audit is opt-in: set KINO_LIVE_MULTI_AUDIT=1 to run it",
            System.getenv("KINO_LIVE_MULTI_AUDIT") == "1"
        )
    }

    @Test
    fun `live multi title movie source audit`() {
        val generatedAt = Instant.now().toString()
        val startedAt = System.currentTimeMillis()

        val results = runBlocking {
            val semaphore = Semaphore(TITLE_CONCURRENCY)
            val perTitle = TITLES.map { title ->
                async(Dispatchers.IO) {
                    semaphore.withPermit { auditTitle(title) }
                }
            }.awaitAll()
            val flat = perTitle.flatMap { it.values }.toMutableList()
            flat += auditVeoveo()
            flat
        }
        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)

        val orderedResults = orderResults(results)
        val bySource = orderedResults.groupBy { it.source }
        val summaryJson = buildSummaryJson(bySource)

        // Structural assertions: every source × title row must exist.
        assertEquals(
            "every title must produce a row for every source plus legacy VEOVEO",
            TITLES.size * AUDITED_SOURCES.size + 1,
            orderedResults.size
        )
        assertTrue(
            "VEOVEO must be reported as DISABLED without network",
            orderedResults.any { it.source == PlaybackSources.VEOVEO && it.outcome == "DISABLED" }
        )

        println("=== KINO LIVE MOVIE MULTI-TITLE AUDIT ===")
        println("generatedAt=$generatedAt titles=${TITLES.size} durationMs=$durationMs")
        println("SOURCE | TITLE(kp) | CATALOG | RESOLVE | MEDIA | ms | detail")
        for (row in orderedResults) {
            println(formatRow(row))
        }
        println("--- SUMMARY BY SOURCE ---")
        for (source in SOURCE_ORDER) {
            val rows = bySource[source].orEmpty()
            if (rows.isEmpty()) continue
            println(formatSourceSummary(source, rows))
        }

        val report = JSONObject()
            .put("generatedAt", generatedAt)
            .put("durationMs", durationMs)
            .put("optInEnv", "KINO_LIVE_MULTI_AUDIT=1")
            .put(
                "timeoutsMs",
                JSONObject()
                    .put("kodikCatalog", KODIK_CATALOG_TIMEOUT_MS)
                    .put("resolve", RESOLVE_TIMEOUT_MS)
                    .put("ddbbParses", DDBB_PARSE_TIMEOUT_MS)
                    .put("media", MEDIA_TIMEOUT_MS)
                    .put("diagnostic", DIAG_TIMEOUT_MS)
            )
            .put(
                "titles",
                JSONArray().apply {
                    for (title in TITLES) {
                        put(
                            JSONObject()
                                .put("kp", title.kp)
                                .put("ru", title.ru)
                                .put("en", title.en)
                                .put("year", title.year)
                        )
                    }
                }
            )
            .put("hdrezkaTitleKps", JSONArray(HDREZKA_KPS.toList()))
            .put("results", JSONArray().apply { orderedResults.forEach { put(resultToJson(it)) } })
            .put("summary", summaryJson)

        val jsonText = report.toString(2)
        // Sanitization guard: no URLs / tokens / cookie headers may leak into the report.
        assertFalse("report must not contain full http(s) URLs", jsonText.contains("http://") || jsonText.contains("https://"))
        assertFalse("report must not contain query tokens", jsonText.contains("token=", ignoreCase = true))
        assertFalse(
            "report must not contain cookie headers",
            jsonText.contains("set-cookie", ignoreCase = true) || jsonText.contains("cookie:", ignoreCase = true)
        )

        val reportFile = reportFile()
        reportFile.parentFile?.mkdirs()
        reportFile.writeText(jsonText, Charsets.UTF_8)
        println("REPORT: ${reportFile.absolutePath}")

        val copyFile = File("C:/Temp/opencode/live-movie-multi-title-audit.json")
        copyFile.parentFile?.mkdirs()
        reportFile.copyTo(copyFile, overwrite = true)
        println("REPORT COPY: ${copyFile.absolutePath}")
        assertTrue("JSON report copy must exist", copyFile.isFile && copyFile.length() > 0L)
    }

    // ============================ Titles & configuration ============================

    private data class Title(val kp: Int, val ru: String, val en: String, val year: Int)

    private class Box<T>(val value: T)

    private sealed interface TimedOutcome<out T> {
        data class Ok<T>(val value: T) : TimedOutcome<T>
        object Timeout : TimedOutcome<Nothing>
        data class Error(val errorClass: String) : TimedOutcome<Nothing>
    }

    private data class RequestRecord(
        val stage: String,
        val scheme: String?,
        val host: String?,
        val status: Int?,
        val errorClass: String?
    )

    private data class HttpResult(
        val status: Int? = null,
        val contentType: String? = null,
        val bodyText: String = "",
        val bodyBytes: Int = 0,
        val errorClass: String? = null,
        val request: RequestRecord
    )

    private data class MediaCheckResult(
        val ok: Boolean,
        val kind: String,
        val errorClass: String? = null,
        val httpStatus: Int? = null,
        val regionRestricted: Boolean = false,
        val requests: List<RequestRecord> = emptyList(),
        val detail: String = ""
    )

    private data class AuditResult(
        val source: String,
        val title: Title?,
        val outcome: String,
        val catalog: String,
        val resolve: String,
        val media: String,
        val detail: String,
        val catalogCandidates: Int = 0,
        val voiceRows: Int = 0,
        val tracks: Int = 0,
        val qualities: Int = 0,
        val catalogMs: Long = 0L,
        val resolveMs: Long = 0L,
        val mediaMs: Long = 0L,
        val totalMs: Long = 0L,
        val requests: List<RequestRecord> = emptyList()
    )

    private data class DdbbBatchOutcome(
        val timedOut: Boolean,
        val durationMs: Long,
        val errorClass: String? = null,
        val returnedParses: List<DdbbStreamResolver.SourceParse> = emptyList()
    )

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private fun movieRequest(title: Title): MoviePlaybackRequest = MoviePlaybackRequest(
        kinopoiskId = title.kp,
        imdbId = null,
        titles = listOf(title.ru, title.en),
        year = title.year,
        kind = MovieContentKind.MOVIE
    )

    private fun now(): Long = System.currentTimeMillis()

    private fun elapsed(startedAt: Long): Long = (now() - startedAt).coerceAtLeast(0L)

    private suspend fun <T> timedSuspend(timeoutMs: Long, block: suspend () -> T): TimedOutcome<T> =
        try {
            val box = withTimeoutOrNull(timeoutMs) { Box(block()) }
            if (box == null) TimedOutcome.Timeout else TimedOutcome.Ok(box.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            TimedOutcome.Error(e.javaClass.simpleName)
        }

    // ============================ Per-title orchestration ============================

    private suspend fun auditTitle(title: Title): Map<String, AuditResult> = coroutineScope {
        // The process-wide cooldown map would otherwise hide a provider for later titles after
        // one connectivity failure; every title must be audited independently.
        HostCooldown.reset()
        val ddbbCaptured = Collections.synchronizedList(ArrayList<DdbbStreamResolver.SourceParse>())
        val ddbbStart = now()

        val ddbbDeferred = async {
            try {
                var errorClass: String? = null
                var returned: List<DdbbStreamResolver.SourceParse> = emptyList()
                val completed = try {
                    withTimeoutOrNull(DDBB_PARSE_TIMEOUT_MS) {
                        returned = DdbbStreamResolver.fetchSourceParses(
                            kinopoiskId = title.kp,
                            disabledIds = emptySet(),
                            isSeries = false,
                            onParse = { parse -> ddbbCaptured.add(parse) }
                        )
                        Unit
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    errorClass = e.javaClass.simpleName
                    null
                }
                DdbbBatchOutcome(
                    timedOut = completed == null && errorClass == null,
                    durationMs = elapsed(ddbbStart),
                    errorClass = errorClass,
                    returnedParses = returned
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DdbbBatchOutcome(timedOut = false, durationMs = elapsed(ddbbStart), errorClass = e.javaClass.simpleName)
            }
        }

        val kodikDeferred = async { safeAudit("KODIK", title) { auditKodik(title) } }
        val rutubeDeferred = async { safeAudit("RUTUBE", title) { auditRutube(title) } }
        val allohaDeferred = async { safeAudit("ALLOHA", title) { auditAlloha(title) } }
        val hdrezkaDeferred = if (title.kp in HDREZKA_KPS) {
            async { safeAudit("HDREZKA", title) { auditHdrezka(title) } }
        } else null

        val ddbb = ddbbDeferred.await()
        val callbackCaptured = synchronized(ddbbCaptured) { ddbbCaptured.toList() }
        val captured = (ddbb.returnedParses + callbackCaptured).distinct()

        val needPlayers = captured.none { it.sourceName.equals("turbo", ignoreCase = true) } ||
            captured.none { it.sourceName.equals("collaps", ignoreCase = true) }
        val playersPair: Pair<List<Pair<String, String>>, RequestRecord?> = if (needPlayers) {
            loadPlayersSnapshot(title.kp)
        } else {
            emptyList<Pair<String, String>>() to null
        }
        val players = playersPair.first
        val playersDiag = playersPair.second

        val providerDefs = listOf(
            "TURBO" to "turbo",
            "COLLAPS" to "collaps",
            "VIDEOCDN" to "videocdn",
            "VOIDBOOST" to "voidboost"
        )
        val providerDeferred = providerDefs.associate { (sourceId, providerKey) ->
            sourceId to async {
                safeAudit(sourceId, title) {
                    auditDdbbProvider(sourceId, providerKey, title, captured, ddbb, players, playersDiag)
                }
            }
        }
        val videohubDeferred = async { safeAudit("VIDEOHUB", title) { auditVideoHub(title, captured, ddbb) } }

        val out = LinkedHashMap<String, AuditResult>()
        out["KODIK"] = kodikDeferred.await()
        out["RUTUBE"] = rutubeDeferred.await()
        out["ALLOHA"] = allohaDeferred.await()
        out["VIDEOHUB"] = videohubDeferred.await()
        for ((sourceId, deferred) in providerDeferred) out[sourceId] = deferred.await()
        out["HDREZKA"] = hdrezkaDeferred?.await() ?: AuditResult(
            source = "HDREZKA",
            title = title,
            outcome = "SKIPPED",
            catalog = "-",
            resolve = "-",
            media = "-",
            detail = "HDRezka audited on subset (Матрица, Начало, Интерстеллар)",
            totalMs = 0L
        )
        out
    }

    private suspend fun safeAudit(
        sourceId: String,
        title: Title?,
        block: suspend () -> AuditResult
    ): AuditResult = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        AuditResult(
            source = sourceId,
            title = title,
            outcome = "ERROR",
            catalog = "-",
            resolve = "-",
            media = "-",
            detail = "unhandled ${e.javaClass.simpleName}"
        )
    }

    // ============================ KODIK ============================

    private suspend fun auditKodik(title: Title): AuditResult {
        val started = now()
        val request = movieRequest(title)
        val catalogStart = now()
        when (val catalogRes = timedSuspend(KODIK_CATALOG_TIMEOUT_MS) { MovieStreamResolver.loadCatalog(request) }) {
            is TimedOutcome.Timeout -> return AuditResult(
                source = "KODIK",
                title = title,
                outcome = "TIMEOUT",
                catalog = "timeout:${KODIK_CATALOG_TIMEOUT_MS}ms",
                resolve = "not attempted",
                media = "-",
                detail = "loadCatalog did not finish in ${KODIK_CATALOG_TIMEOUT_MS}ms",
                catalogMs = elapsed(catalogStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Error -> return AuditResult(
                source = "KODIK",
                title = title,
                outcome = "ERROR",
                catalog = "error:${catalogRes.errorClass}",
                resolve = "not attempted",
                media = "-",
                detail = "loadCatalog threw ${catalogRes.errorClass}",
                catalogMs = elapsed(catalogStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Ok -> {
                val catalogMs = elapsed(catalogStart)
                when (val catalog = catalogRes.value) {
                    is MovieCatalogResult.Unavailable -> {
                        val reason = catalog.reason
                        return AuditResult(
                            source = "KODIK",
                            title = title,
                            outcome = kodikOutcome(reason),
                            catalog = "unavailable:${reason.name}",
                            resolve = "not attempted",
                            media = "-",
                            detail = "reason=${reason.name}",
                            catalogMs = catalogMs,
                            totalMs = elapsed(started)
                        )
                    }
                    is MovieCatalogResult.Available -> {
                        val candidates = catalog.candidates
                        val translationCount = candidates
                            .map { it.translationTitle ?: it.translationId ?: "default" }
                            .distinct()
                            .size
                        val catalogText = "available candidates=${candidates.size} translations=$translationCount"
                        val resolveStart = now()
                        when (val streamRes = timedSuspend(RESOLVE_TIMEOUT_MS) { MovieStreamResolver.resolveMovie(request) }) {
                            is TimedOutcome.Timeout -> return AuditResult(
                                source = "KODIK",
                                title = title,
                                outcome = "TIMEOUT",
                                catalog = catalogText,
                                resolve = "timeout:${RESOLVE_TIMEOUT_MS}ms",
                                media = "-",
                                detail = "resolveMovie did not finish in ${RESOLVE_TIMEOUT_MS}ms",
                                catalogCandidates = candidates.size,
                                catalogMs = catalogMs,
                                resolveMs = elapsed(resolveStart),
                                totalMs = elapsed(started)
                            )
                            is TimedOutcome.Error -> return AuditResult(
                                source = "KODIK",
                                title = title,
                                outcome = "ERROR",
                                catalog = catalogText,
                                resolve = "error:${streamRes.errorClass}",
                                media = "-",
                                detail = "resolveMovie threw ${streamRes.errorClass}",
                                catalogCandidates = candidates.size,
                                catalogMs = catalogMs,
                                resolveMs = elapsed(resolveStart),
                                totalMs = elapsed(started)
                            )
                            is TimedOutcome.Ok -> {
                                val resolveMs = elapsed(resolveStart)
                                when (val streamResult = streamRes.value) {
                                    is MovieStreamResult.Unavailable -> {
                                        val reason = streamResult.reason
                                        return AuditResult(
                                            source = "KODIK",
                                            title = title,
                                            outcome = kodikOutcome(reason),
                                            catalog = catalogText,
                                            resolve = "unavailable:${reason.name}",
                                            media = "-",
                                            detail = "reason=${reason.name}",
                                            catalogCandidates = candidates.size,
                                            catalogMs = catalogMs,
                                            resolveMs = resolveMs,
                                            totalMs = elapsed(started)
                                        )
                                    }
                                    is MovieStreamResult.Success -> {
                                        val stream = streamResult.stream
                                        val voiceCount = if (streamResult.translations.isNotEmpty()) {
                                            streamResult.translations.size
                                        } else {
                                            maxOf(1, candidates.count { !it.topLevelPlayerUrl.isNullOrBlank() })
                                        }
                                        val mediaStart = now()
                                        val media = checkMedia(stream.url, stream.headers)
                                        val mediaMs = elapsed(mediaStart)
                                        val outcome = if (media.ok) "PLAYABLE" else "RESOLVE_ONLY"
                                        return AuditResult(
                                            source = "KODIK",
                                            title = title,
                                            outcome = outcome,
                                            catalog = catalogText,
                                            resolve = "success translations=${streamResult.translations.size} " +
                                                "voices=$voiceCount qualities=${stream.qualities.size} url=yes",
                                            media = media.detail,
                                            detail = "candidates=${candidates.size}; ${media.detail}",
                                            catalogCandidates = candidates.size,
                                            voiceRows = voiceCount,
                                            qualities = stream.qualities.size,
                                            catalogMs = catalogMs,
                                            resolveMs = resolveMs,
                                            mediaMs = mediaMs,
                                            totalMs = elapsed(started),
                                            requests = media.requests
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

    private fun kodikOutcome(reason: MoviePlaybackFailure): String = when (reason) {
        MoviePlaybackFailure.NO_MATCHING_RESULTS -> "NO_MATCH"
        MoviePlaybackFailure.NO_PROVIDER_RESULTS -> "NO_MATCH"
        MoviePlaybackFailure.NO_PLAYABLE_REFERENCES -> "NO_PARSE"
        MoviePlaybackFailure.STREAM_EXTRACTION_FAILED -> "NO_PARSE"
        MoviePlaybackFailure.NETWORK_ERROR -> "ERROR"
        MoviePlaybackFailure.PROVIDER_ERROR -> "ERROR"
    }

    // ============================ RUTUBE ============================

    private suspend fun auditRutube(title: Title): AuditResult {
        val started = now()
        val request = movieRequest(title)
        val resolveStart = now()
        return when (val res = timedSuspend(RESOLVE_TIMEOUT_MS) { RutubeApi.resolve(request) }) {
            is TimedOutcome.Timeout -> AuditResult(
                source = "RUTUBE",
                title = title,
                outcome = "TIMEOUT",
                catalog = "-",
                resolve = "timeout:${RESOLVE_TIMEOUT_MS}ms",
                media = "-",
                detail = "RutubeApi.resolve did not finish in ${RESOLVE_TIMEOUT_MS}ms",
                resolveMs = elapsed(resolveStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Error -> AuditResult(
                source = "RUTUBE",
                title = title,
                outcome = "ERROR",
                catalog = "-",
                resolve = "error:${res.errorClass}",
                media = "-",
                detail = "RutubeApi.resolve threw ${res.errorClass}",
                resolveMs = elapsed(resolveStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Ok -> {
                val resolveMs = elapsed(resolveStart)
                val parse = res.value
                if (parse == null) {
                    val hits = when (
                        val searchRes = timedSuspend(10_000L) {
                            RutubeApi.search(title.ru) + RutubeApi.search(title.en)
                        }
                    ) {
                        is TimedOutcome.Ok -> searchRes.value
                        else -> emptyList()
                    }
                    val best = RutubeApi.pickBestHit(hits, listOf(title.ru, title.en), title.year)
                    if (best == null) {
                        AuditResult(
                            source = "RUTUBE",
                            title = title,
                            outcome = "NO_MATCH",
                            catalog = "search hits=${hits.size} bestMatch=none",
                            resolve = "null",
                            media = "-",
                            detail = "no matching full-length movie in Rutube search (hits=${hits.size})",
                            resolveMs = resolveMs,
                            totalMs = elapsed(started)
                        )
                    } else {
                        AuditResult(
                            source = "RUTUBE",
                            title = title,
                            outcome = "NO_PARSE",
                            catalog = "search hits=${hits.size} bestMatch=yes",
                            resolve = "play options failed",
                            media = "-",
                            detail = "best search hit exists (duration=${best.durationSec}s) but resolve returned null",
                            resolveMs = resolveMs,
                            totalMs = elapsed(started)
                        )
                    }
                } else {
                    val mediaStart = now()
                    val media = checkMedia(parse.url, parse.headers)
                    val mediaMs = elapsed(mediaStart)
                    val outcome = if (media.ok) "PLAYABLE" else "RESOLVE_ONLY"
                    AuditResult(
                        source = "RUTUBE",
                        title = title,
                        outcome = outcome,
                        catalog = "ok (resolve includes search)",
                        resolve = "success voiceRows=${parse.voiceRows.size} qualities=${parse.qualities.size} url=yes",
                        media = media.detail,
                        detail = media.detail,
                        voiceRows = parse.voiceRows.size,
                        tracks = parse.tracks.size,
                        qualities = parse.qualities.size,
                        resolveMs = resolveMs,
                        mediaMs = mediaMs,
                        totalMs = elapsed(started),
                        requests = media.requests
                    )
                }
            }
        }
    }

    // ============================ ALLOHA ============================

    private suspend fun auditAlloha(title: Title): AuditResult {
        val started = now()
        val resolveStart = now()
        return when (val res = timedSuspend(ALLOHA_TIMEOUT_MS) { AllohaApi.fetch(title.kp) }) {
            is TimedOutcome.Timeout -> AuditResult(
                source = "ALLOHA",
                title = title,
                outcome = "TIMEOUT",
                catalog = "-",
                resolve = "timeout:${ALLOHA_TIMEOUT_MS}ms",
                media = "-",
                detail = "AllohaApi.fetch did not finish in ${ALLOHA_TIMEOUT_MS}ms",
                resolveMs = elapsed(resolveStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Error -> AuditResult(
                source = "ALLOHA",
                title = title,
                outcome = "ERROR",
                catalog = "-",
                resolve = "error:${res.errorClass}",
                media = "-",
                detail = "AllohaApi.fetch threw ${res.errorClass}",
                resolveMs = elapsed(resolveStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Ok -> {
                val resolveMs = elapsed(resolveStart)
                val parse = res.value
                if (parse == null) {
                    val diag = withContext(Dispatchers.IO) {
                        httpGet(
                            url = "https://api.alloha.tv/",
                            headers = mapOf(
                                "Origin" to "https://alloha.tv",
                                "Referer" to "https://alloha.tv/"
                            ),
                            stage = "diag_host",
                            deadlineAt = now() + DIAG_TIMEOUT_MS,
                            maxBodyBytes = 2048L
                        )
                    }
                    val reachable = diag.errorClass == null && (diag.status ?: 0) in 200..499
                    val outcome = if (reachable) "NO_MATCH" else "ERROR"
                    AuditResult(
                        source = "ALLOHA",
                        title = title,
                        outcome = outcome,
                        catalog = "no catalog row (parse=null)",
                        resolve = "null",
                        media = "-",
                        detail = "api.alloha.tv HTTP ${diag.status ?: "-"} " +
                            "${diag.errorClass ?: ""} on ${diag.request.host ?: "-"}".trim(),
                        resolveMs = resolveMs,
                        totalMs = elapsed(started),
                        requests = listOf(diag.request)
                    )
                } else {
                    val iframe = !parse.url.startsWith("http", ignoreCase = true) || AllohaApi.isAllohaIframe(parse.url)
                    val catalogText = "available voiceRows=${parse.voiceRows.size} tracks=${parse.tracks.size} " +
                        "qualities=${parse.qualities.size}"
                    if (iframe) {
                        AuditResult(
                            source = "ALLOHA",
                            title = title,
                            outcome = "CATALOG_ONLY",
                            catalog = catalogText,
                            resolve = "iframe rows=${parse.voiceRows.size} protected=yes",
                            media = "STREAM_NOT_VERIFIABLE_JVM",
                            detail = "Alloha protected iframe player (${parse.voiceRows.size} voices); " +
                                "stream is only obtainable via Android WebView harvester",
                            voiceRows = parse.voiceRows.size,
                            tracks = parse.tracks.size,
                            qualities = parse.qualities.size,
                            resolveMs = resolveMs,
                            totalMs = elapsed(started)
                        )
                    } else {
                        val headers = parse.headersByUrl[parse.url] ?: parse.headers
                        val mediaStart = now()
                        val media = checkMedia(parse.url, headers)
                        val mediaMs = elapsed(mediaStart)
                        val outcome = if (media.ok) "PLAYABLE" else "RESOLVE_ONLY"
                        AuditResult(
                            source = "ALLOHA",
                            title = title,
                            outcome = outcome,
                            catalog = catalogText,
                            resolve = "direct media rows=${parse.voiceRows.size} qualities=${parse.qualities.size} url=yes",
                            media = media.detail,
                            detail = media.detail,
                            voiceRows = parse.voiceRows.size,
                            tracks = parse.tracks.size,
                            qualities = parse.qualities.size,
                            resolveMs = resolveMs,
                            mediaMs = mediaMs,
                            totalMs = elapsed(started),
                            requests = media.requests
                        )
                    }
                }
            }
        }
    }

    // ============================ VIDEOHUB ============================

    private suspend fun auditVideoHub(
        title: Title,
        ddbbParses: List<DdbbStreamResolver.SourceParse>,
        ddbb: DdbbBatchOutcome
    ): AuditResult {
        val started = now()
        val captured = ddbbParses.firstOrNull { it.sourceName.equals("videohub", ignoreCase = true) }
        val fetchStart = now()
        val fetchRes = timedSuspend(ALLOHA_TIMEOUT_MS) { VideoHubApi.fetch(title.kp, isSeries = false) }
        val fetchMs = elapsed(fetchStart)
        val parse: DdbbStreamResolver.SourceParse? = when (fetchRes) {
            is TimedOutcome.Ok -> fetchRes.value ?: captured
            else -> captured
        }
        val resolveMs = if (captured != null) ddbb.durationMs else fetchMs

        if (parse == null) {
            if (fetchRes is TimedOutcome.Timeout && captured == null) {
                return AuditResult(
                    source = "VIDEOHUB",
                    title = title,
                    outcome = "TIMEOUT",
                    catalog = "fetch=null",
                    resolve = "timeout:${ALLOHA_TIMEOUT_MS}ms",
                    media = "-",
                    detail = "VideoHubApi.fetch did not finish in ${ALLOHA_TIMEOUT_MS}ms",
                    resolveMs = fetchMs,
                    totalMs = elapsed(started)
                )
            }
            val playlistUrl = "https://plapi.cdnvideohub.com/api/v1/player/sv/playlist" +
                "?pub=12&aggr=kp&id=${title.kp}"
            val headers = VideoHubApi.headers() + mapOf(
                "Accept" to "application/json",
                "Referer" to "https://www.kinopoisk.ru/",
                "Origin" to "https://www.kinopoisk.ru"
            )
            val diag = withContext(Dispatchers.IO) {
                httpGet(
                    url = playlistUrl,
                    headers = headers,
                    stage = "diag_catalog",
                    deadlineAt = now() + DIAG_TIMEOUT_MS,
                    maxBodyBytes = 131_072L
                )
            }
            var items = -1
            var isSerial: Boolean? = null
            var firstVkId: String? = null
            if (diag.status == 200) {
                runCatching {
                    val root = JSONObject(diag.bodyText)
                    isSerial = root.optBoolean("isSerial", false)
                    val arr = root.optJSONArray("items")
                    items = arr?.length() ?: 0
                    firstVkId = arr?.optJSONObject(0)?.optString("vkId")?.trim()?.takeIf { it.isNotEmpty() }
                }
            }
            val status = diag.status
            val requests = ArrayList<RequestRecord>()
            requests += diag.request
            var outcome: String
            var detail: String
            when {
                diag.errorClass != null -> {
                    outcome = "ERROR"
                    detail = "playlist request failed ${diag.errorClass} on ${diag.request.host ?: "-"}"
                }
                status == 404 -> {
                    outcome = "NO_MATCH"
                    detail = "playlist HTTP 404 on ${diag.request.host ?: "-"}"
                }
                status != null && status !in 200..299 -> {
                    outcome = "ERROR"
                    detail = "playlist HTTP $status on ${diag.request.host ?: "-"}"
                }
                status == 200 && isSerial == true -> {
                    outcome = "NO_MATCH"
                    detail = "playlist HTTP 200 isSerial=true (series-only entry)"
                }
                status == 200 && items == 0 -> {
                    outcome = "NO_MATCH"
                    detail = "playlist HTTP 200 items=0"
                }
                status == 200 && items > 0 -> {
                    val vkId = firstVkId
                    if (vkId == null) {
                        outcome = "NO_PARSE"
                        detail = "playlist HTTP 200 items=$items but fetch returned null (no vkId)"
                    } else {
                        val videoDiag = withContext(Dispatchers.IO) {
                            httpGet(
                                url = "https://plapi.cdnvideohub.com/api/v1/player/sv/video/$vkId",
                                headers = headers,
                                stage = "diag_video",
                                deadlineAt = now() + DIAG_TIMEOUT_MS,
                                maxBodyBytes = 65_536L
                            )
                        }
                        requests += videoDiag.request
                        val hasSources = runCatching {
                            JSONObject(videoDiag.bodyText).optJSONObject("sources")
                                ?.let { it.keys().hasNext() } ?: false
                        }.getOrDefault(false)
                        outcome = when {
                            videoDiag.errorClass != null -> "ERROR"
                            videoDiag.status == 403 || videoDiag.status == 451 -> "REGION_RESTRICTED"
                            videoDiag.status == 200 && hasSources -> "NO_PARSE"
                            else -> "ERROR"
                        }
                        detail = "playlist HTTP 200 items=$items; video HTTP ${videoDiag.status ?: "-"} " +
                            "${videoDiag.errorClass ?: ""} sources=$hasSources " +
                            "on ${videoDiag.request.host ?: "-"} (fetch returned null; negative cache)"
                    }
                }
                else -> {
                    outcome = "NO_MATCH"
                    detail = "playlist HTTP ${status ?: "-"} on ${diag.request.host ?: "-"}"
                }
            }
            return AuditResult(
                source = "VIDEOHUB",
                title = title,
                outcome = outcome,
                catalog = "no catalog row (fetch=null)",
                resolve = "null",
                media = "-",
                detail = detail.replace(Regex("\\s+"), " ").trim(),
                resolveMs = resolveMs,
                totalMs = elapsed(started),
                requests = requests
            )
        }

        val catalogText = "available voiceRows=${parse.voiceRows.size} tracks=${parse.tracks.size} " +
            "qualities=${parse.qualities.size}"
        if (VideoHubApi.isLazyLink(parse.url)) {
            val lazyRes = timedSuspend(RESOLVE_TIMEOUT_MS) { VideoHubApi.resolveLazy(parse.url) }
            return when (lazyRes) {
                is TimedOutcome.Timeout -> AuditResult(
                    source = "VIDEOHUB",
                    title = title,
                    outcome = "TIMEOUT",
                    catalog = catalogText,
                    resolve = "lazy timeout:${RESOLVE_TIMEOUT_MS}ms",
                    media = "-",
                    detail = "VideoHubApi.resolveLazy did not finish in ${RESOLVE_TIMEOUT_MS}ms",
                    resolveMs = resolveMs,
                    totalMs = elapsed(started)
                )
                is TimedOutcome.Error -> AuditResult(
                    source = "VIDEOHUB",
                    title = title,
                    outcome = "ERROR",
                    catalog = catalogText,
                    resolve = "lazy error:${lazyRes.errorClass}",
                    media = "-",
                    detail = "VideoHubApi.resolveLazy threw ${lazyRes.errorClass}",
                    resolveMs = resolveMs,
                    totalMs = elapsed(started)
                )
                is TimedOutcome.Ok -> {
                    val stream = lazyRes.value
                    if (stream == null) {
                        AuditResult(
                            source = "VIDEOHUB",
                            title = title,
                            outcome = "NO_PARSE",
                            catalog = catalogText,
                            resolve = "lazy resolve=null",
                            media = "-",
                            detail = "lazy row resolved to null",
                            resolveMs = resolveMs,
                            totalMs = elapsed(started)
                        )
                    } else {
                        val mediaStart = now()
                        val media = checkMedia(stream.url, stream.headers)
                        val mediaMs = elapsed(mediaStart)
                        val outcome = if (media.ok) "PLAYABLE" else "RESOLVE_ONLY"
                        AuditResult(
                            source = "VIDEOHUB",
                            title = title,
                            outcome = outcome,
                            catalog = catalogText,
                            resolve = "lazy resolved qualities=${stream.qualities.size} url=yes",
                            media = media.detail,
                            detail = media.detail,
                            voiceRows = parse.voiceRows.size,
                            tracks = parse.tracks.size,
                            qualities = stream.qualities.size,
                            resolveMs = resolveMs,
                            mediaMs = mediaMs,
                            totalMs = elapsed(started),
                            requests = media.requests
                        )
                    }
                }
            }
        }

        val headers = parse.headersByUrl[parse.url] ?: parse.headers
        val mediaStart = now()
        val media = checkMedia(parse.url, headers)
        val mediaMs = elapsed(mediaStart)
        val outcome = if (media.ok) "PLAYABLE" else "RESOLVE_ONLY"
        return AuditResult(
            source = "VIDEOHUB",
            title = title,
            outcome = outcome,
            catalog = catalogText,
            resolve = "success voiceRows=${parse.voiceRows.size} qualities=${parse.qualities.size} url=yes",
            media = media.detail,
            detail = media.detail,
            voiceRows = parse.voiceRows.size,
            tracks = parse.tracks.size,
            qualities = parse.qualities.size,
            resolveMs = resolveMs,
            mediaMs = mediaMs,
            totalMs = elapsed(started),
            requests = media.requests
        )
    }

    // ============================ DDBB-derived providers ============================

    private suspend fun loadPlayersSnapshot(
        kinopoiskId: Int
    ): Pair<List<Pair<String, String>>, RequestRecord?> {
        val future = CompletableFuture.supplyAsync {
            runCatching { DdbbStreamResolver.fetchPlayersSnapshot(kinopoiskId) }.getOrDefault(emptyList())
        }
        val players = try {
            future.get(20, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            emptyList()
        } catch (e: Throwable) {
            emptyList()
        }
        if (players.isNotEmpty()) return players to null
        val diag = withContext(Dispatchers.IO) {
            httpGet(
                url = "https://p.linkpp.ink/api/players?kinopoisk=$kinopoiskId",
                headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Referer" to "https://p.linkpp.ink/"
                ),
                stage = "diag_players",
                deadlineAt = now() + 12_000L,
                maxBodyBytes = 8192L
            )
        }
        return players to diag.request
    }

    private fun playerTypes(players: List<Pair<String, String>>): List<String> =
        players.map { it.first.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()

    private suspend fun auditDdbbProvider(
        sourceId: String,
        providerKey: String,
        title: Title,
        ddbbParses: List<DdbbStreamResolver.SourceParse>,
        ddbb: DdbbBatchOutcome,
        players: List<Pair<String, String>>,
        playersDiag: RequestRecord?
    ): AuditResult {
        val started = now()
        val matches = ddbbParses.filter { it.sourceName.equals(providerKey, ignoreCase = true) }
        if (matches.isNotEmpty()) {
            val sorted = matches.sortedBy { DdbbStreamResolver.sourceRank(it.sourceName) }
            val allRequests = ArrayList<RequestRecord>()
            var lastMedia: MediaCheckResult? = null
            var chosen: DdbbStreamResolver.SourceParse? = null
            var mediaElapsed = 0L
            for (parse in sorted) {
                val headers = parse.headersByUrl[parse.url] ?: parse.headers
                val mediaStart = now()
                val media = checkMedia(parse.url, headers)
                mediaElapsed += elapsed(mediaStart)
                allRequests += media.requests
                lastMedia = media
                if (media.ok) {
                    chosen = parse
                    break
                }
            }
            val media = lastMedia!!
            val primary = chosen ?: sorted.first()
            val outcome = if (media.ok) "PLAYABLE" else "RESOLVE_ONLY"
            val sharedNote = if (ddbb.timedOut) {
                "shared fetchSourceParses timed out at ${DDBB_PARSE_TIMEOUT_MS}ms; using partial result"
            } else {
                "shared fetchSourceParses=${ddbb.durationMs}ms"
            }
            return AuditResult(
                source = sourceId,
                title = title,
                outcome = outcome,
                catalog = "available parses=${matches.size} voiceRows=${primary.voiceRows.size} " +
                    "tracks=${primary.tracks.size} qualities=${primary.qualities.size}",
                resolve = "parse url=yes qualities=${primary.qualities.size} voiceRows=${primary.voiceRows.size}",
                media = media.detail,
                detail = "parses=${matches.size}; $sharedNote",
                voiceRows = primary.voiceRows.size,
                tracks = primary.tracks.size,
                qualities = primary.qualities.size,
                resolveMs = ddbb.durationMs,
                mediaMs = mediaElapsed,
                totalMs = ddbb.durationMs + mediaElapsed,
                requests = allRequests
            )
        }

        val types = playerTypes(players)
        val sharedSources = ddbbParses.map { it.sourceName.lowercase() }.distinct().sorted()
        val playersText = "ddbbPlayers=[${types.joinToString(",")}] " +
            "sharedParses=[${sharedSources.joinToString(",")}]"
        val diagStart = now()
        return when (providerKey) {
            "turbo" -> diagTurbo(title, ddbb, players, playersText, playersDiag, diagStart, started)
            "collaps" -> diagCollaps(title, ddbb, playersText, playersDiag, diagStart, started)
            "videocdn" -> diagVideoCdn(title, ddbb, playersText, diagStart, started)
            "voidboost" -> diagVoidboost(title, ddbb, playersText, diagStart, started)
            else -> AuditResult(
                source = sourceId,
                title = title,
                outcome = "NO_PARSE",
                catalog = "no catalog row (parse=null)",
                resolve = "null",
                media = "-",
                detail = "unknown provider $providerKey; $playersText",
                resolveMs = ddbb.durationMs,
                totalMs = ddbb.durationMs + elapsed(started)
            )
        }
    }

    private suspend fun diagTurbo(
        title: Title,
        ddbb: DdbbBatchOutcome,
        players: List<Pair<String, String>>,
        playersText: String,
        playersDiag: RequestRecord?,
        diagStart: Long,
        started: Long
    ): AuditResult {
        val turboUrl = players.firstOrNull { it.first.equals("turbo", ignoreCase = true) }
            ?.second
            ?.trim()
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
        if (turboUrl == null) {
            val playersUnreachable = players.isEmpty() && (
                playersDiag?.errorClass != null ||
                    (playersDiag?.status ?: 0) !in 200..499
                )
            val outcome = if (playersUnreachable) "ERROR" else "NO_MATCH"
            val diagNote = playersDiag?.let {
                " linkppHTTP=${it.status ?: "-"}${it.errorClass?.let { e -> " err=$e" } ?: ""}"
            }.orEmpty()
            return AuditResult(
                source = "TURBO",
                title = title,
                outcome = outcome,
                catalog = "no catalog row (players=${players.size})",
                resolve = "no parse",
                media = "-",
                detail = "$playersText no turbo entry; ddbbTimedOut=${ddbb.timedOut}$diagNote",
                resolveMs = ddbb.durationMs,
                totalMs = ddbb.durationMs + elapsed(started),
                requests = listOfNotNull(playersDiag)
            )
        }
        val diag = withContext(Dispatchers.IO) {
            httpGet(
                url = turboUrl,
                headers = mapOf(
                    "Referer" to "https://ddbb.lol/",
                    "User-Agent" to BROWSER_UA
                ),
                stage = "diag_embed",
                deadlineAt = now() + DIAG_TIMEOUT_MS,
                maxBodyBytes = 65_536L
            )
        }
        val status = diag.status
        val err = diag.errorClass
        val hasPlayer = Regex("""new\s+Player\s*\(""").containsMatchIn(diag.bodyText)
        val outcome = when {
            err != null -> "ERROR"
            status == 403 || status == 451 -> "REGION_RESTRICTED"
            status == 404 -> "NO_PARSE"
            status != null && status in 200..299 -> "NO_PARSE"
            status != null && status >= 500 -> "ERROR"
            else -> "NO_PARSE"
        }
        val detail = "$playersText turbo embed HTTP ${status ?: "-"} " +
            "${err ?: ""} playerMarker=$hasPlayer on ${diag.request.host ?: "-"} " +
            "(shared parse=null; ddbbTimedOut=${ddbb.timedOut})".trim()
        return AuditResult(
            source = "TURBO",
            title = title,
            outcome = outcome,
            catalog = "no catalog row (players=${players.size})",
            resolve = "no parse",
            media = "embed HTTP ${status ?: "-"}",
            detail = detail,
            resolveMs = ddbb.durationMs,
            totalMs = ddbb.durationMs + elapsed(started),
            requests = listOfNotNull(playersDiag, diag.request)
        )
    }

    private suspend fun diagCollaps(
        title: Title,
        ddbb: DdbbBatchOutcome,
        playersText: String,
        playersDiag: RequestRecord?,
        diagStart: Long,
        started: Long
    ): AuditResult {
        val diag = withContext(Dispatchers.IO) {
            httpGet(
                url = "https://api.ortified.ws/embed/kp/${title.kp}",
                headers = mapOf(
                    "Referer" to "https://api.ortified.ws/",
                    "User-Agent" to BROWSER_UA
                ),
                stage = "diag_embed",
                deadlineAt = now() + DIAG_TIMEOUT_MS,
                maxBodyBytes = 131_072L
            )
        }
        val status = diag.status
        val err = diag.errorClass
        // Detect the real config call, not the `function makePlayer(opts)` definition that
        // exists on every page: run the same public parser the resolver uses.
        val parsed = if (status != null && status in 200..299) {
            runCatching { WebmasterStreamSources.parseCollapsMakePlayer(diag.bodyText) }.getOrNull()
        } else {
            null
        }
        val hasMovieStream = parsed != null &&
            (!parsed.movieHls.isNullOrBlank() || !parsed.movieMp4.isNullOrBlank() || parsed.seasons.isNotEmpty())
        // When the parser sees a valid config but fetchSourceParses returned nothing, the likely
        // cause is the standalone resolver's cookie jar hitting OkHttp's Android
        // PublicSuffixDatabase asset (unavailable in plain JVM unit tests without Robolectric).
        val jvmPslNote = if (hasMovieStream) {
            " parserOkButSharedMissing=true (standalone fetch blocked in JVM unit test by OkHttp " +
                "Android PublicSuffixDatabase asset / Cookie Domain parsing)"
        } else {
            ""
        }
        val outcome = when {
            err != null -> "ERROR"
            status == 403 || status == 451 -> "REGION_RESTRICTED"
            status == 404 -> "NO_MATCH"
            status != null && status in 200..299 -> if (hasMovieStream) "NO_PARSE" else "NO_MATCH"
            status != null && status >= 500 -> "ERROR"
            else -> "NO_PARSE"
        }
        val detail = "$playersText ortified embed HTTP ${status ?: "-"} " +
            "${err ?: ""} parser=${if (parsed != null) "ok" else "null"} " +
            "movieHls=${parsed?.movieHls != null} movieMp4=${parsed?.movieMp4 != null} " +
            "seasons=${parsed?.seasons?.size ?: 0} " +
            "on ${diag.request.host ?: "-"} " +
            "(shared parse=null; ddbbTimedOut=${ddbb.timedOut})$jvmPslNote".replace(Regex("\\s+"), " ").trim()
        return AuditResult(
            source = "COLLAPS",
            title = title,
            outcome = outcome,
            catalog = "no catalog row (parse=null)",
            resolve = "no parse",
            media = "embed HTTP ${status ?: "-"}",
            detail = detail,
            resolveMs = ddbb.durationMs,
            totalMs = ddbb.durationMs + elapsed(started),
            requests = listOfNotNull(playersDiag, diag.request)
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun videocdnEndpoints(): List<Triple<String, String, String>> = runCatching {
        val field = WebmasterStreamSources::class.java
            .getDeclaredField("VIDEOCDN_APIS")
            .apply { isAccessible = true }
        (field.get(WebmasterStreamSources) as? List<Triple<String, String, String>>).orEmpty()
    }.getOrDefault(emptyList())

    private suspend fun diagVideoCdn(
        title: Title,
        ddbb: DdbbBatchOutcome,
        playersText: String,
        diagStart: Long,
        started: Long
    ): AuditResult {
        val endpoints = videocdnEndpoints()
        if (endpoints.isEmpty()) {
            return AuditResult(
                source = "VIDEOCDN",
                title = title,
                outcome = "NO_PARSE",
                catalog = "no catalog row (parse=null)",
                resolve = "no parse",
                media = "-",
                detail = "$playersText endpoint diagnostic unavailable (private endpoints not readable); " +
                    "ddbbTimedOut=${ddbb.timedOut}",
                resolveMs = ddbb.durationMs,
                totalMs = ddbb.durationMs + elapsed(started)
            )
        }
        val diagnostics = coroutineScope {
            endpoints.map { (base, param, token) ->
                async(Dispatchers.IO) {
                    val url = "$base?$param=$token&kp=${title.kp}"
                    val diag = httpGet(
                        url = url,
                        headers = mapOf(
                            "User-Agent" to BROWSER_UA,
                            "Accept" to "application/json, text/plain, */*"
                        ),
                        stage = "diag_api",
                        deadlineAt = now() + DIAG_TIMEOUT_MS,
                        maxBodyBytes = 8192L
                    )
                    diag
                }
            }.awaitAll()
        }
        val statuses = diagnostics.mapNotNull { it.status }
        val errors = diagnostics.mapNotNull { it.errorClass }
        // The public VideoCDN API is retired: 401/403 (or dead mirrors) are auth/API failures,
        // not geo/VPN restrictions.
        val outcome = when {
            statuses.any { it == 401 || it == 403 || it == 451 } -> "ERROR"
            statuses.any { it in 200..299 } -> "NO_PARSE"
            errors.isNotEmpty() -> "ERROR"
            statuses.any { it >= 500 } -> "ERROR"
            else -> "NO_PARSE"
        }
        val statusText = diagnostics.joinToString(",") { d ->
            "${d.request.host ?: "-"}=${d.status ?: d.errorClass ?: "?"}"
        }
        val authNote = if (statuses.any { it == 401 || it == 403 }) " AUTH_REQUIRED/denied (retired API)" else ""
        val detail = "$playersText videocdn api $statusText$authNote " +
            "(shared parse=null; ddbbTimedOut=${ddbb.timedOut})"
        return AuditResult(
            source = "VIDEOCDN",
            title = title,
            outcome = outcome,
            catalog = "no catalog row (parse=null)",
            resolve = "no parse",
            media = "-",
            detail = detail,
            resolveMs = ddbb.durationMs,
            totalMs = ddbb.durationMs + elapsed(started),
            requests = diagnostics.map { it.request }
        )
    }

    private suspend fun diagVoidboost(
        title: Title,
        ddbb: DdbbBatchOutcome,
        playersText: String,
        diagStart: Long,
        started: Long
    ): AuditResult {
        val bases = listOf("https://voidboost.net", "https://voidboost.tv")
        val diagnostics = coroutineScope {
            bases.map { base ->
                async(Dispatchers.IO) {
                    httpGet(
                        url = "$base/embed/${title.kp}?s=1",
                        headers = mapOf(
                            "Referer" to "$base/",
                            "User-Agent" to BROWSER_UA
                        ),
                        stage = "diag_embed",
                        deadlineAt = now() + DIAG_TIMEOUT_MS,
                        maxBodyBytes = 65_536L
                    )
                }
            }.awaitAll()
        }
        val statuses = diagnostics.mapNotNull { it.status }
        val errors = diagnostics.mapNotNull { it.errorClass }
        val hasConfig = diagnostics.any {
            it.bodyText.contains("file':") || it.bodyText.contains("<select name=\"translator\"")
        }
        val outcome = when {
            statuses.any { it == 403 || it == 451 } -> "REGION_RESTRICTED"
            statuses.any { it in 200..299 } && hasConfig -> "NO_PARSE"
            statuses.any { it in 200..299 } -> "NO_MATCH"
            statuses.isNotEmpty() && statuses.all { it == 404 } -> "NO_MATCH"
            errors.isNotEmpty() && statuses.isEmpty() -> "ERROR"
            statuses.any { it >= 500 } -> "ERROR"
            else -> "NO_PARSE"
        }
        val statusText = diagnostics.joinToString(",") { d ->
            "${d.request.host ?: "-"}=${d.status ?: d.errorClass ?: "?"}"
        }
        val detail = "$playersText voidboost embed $statusText config=$hasConfig " +
            "(shared parse=null; ddbbTimedOut=${ddbb.timedOut})"
        return AuditResult(
            source = "VOIDBOOST",
            title = title,
            outcome = outcome,
            catalog = "no catalog row (parse=null)",
            resolve = "no parse",
            media = "embed HTTP ${statuses.firstOrNull() ?: "-"}",
            detail = detail,
            resolveMs = ddbb.durationMs,
            totalMs = ddbb.durationMs + elapsed(started),
            requests = diagnostics.map { it.request }
        )
    }

    // ============================ HDREZKA ============================

    private suspend fun auditHdrezka(title: Title): AuditResult {
        val started = now()
        val request = movieRequest(title)
        val resolveStart = now()
        return when (val res = timedSuspend(RESOLVE_TIMEOUT_MS) { HdrezkaApi.resolve(request) }) {
            is TimedOutcome.Timeout -> AuditResult(
                source = "HDREZKA",
                title = title,
                outcome = "TIMEOUT",
                catalog = "-",
                resolve = "timeout:${RESOLVE_TIMEOUT_MS}ms",
                media = "-",
                detail = "HdrezkaApi.resolve did not finish in ${RESOLVE_TIMEOUT_MS}ms",
                resolveMs = elapsed(resolveStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Error -> AuditResult(
                source = "HDREZKA",
                title = title,
                outcome = "ERROR",
                catalog = "-",
                resolve = "error:${res.errorClass}",
                media = "-",
                detail = "HdrezkaApi.resolve threw ${res.errorClass}",
                resolveMs = elapsed(resolveStart),
                totalMs = elapsed(started)
            )
            is TimedOutcome.Ok -> {
                val resolveMs = elapsed(resolveStart)
                val parse = res.value
                if (parse == null) {
                    val searchRes = timedSuspend(15_000L) { HdrezkaApi.searchTitles(title.ru) }
                    val hits = (searchRes as? TimedOutcome.Ok)?.value.orEmpty()
                    val expected = KodikMovieParser.normalizeTitle(title.ru)
                    val matched = hits.any { hit ->
                        val hitYear = hit.year
                        KodikMovieParser.normalizeTitle(hit.title) == expected &&
                            (hitYear == null || abs(hitYear - title.year) <= 1) &&
                            (hit.kind == MovieContentKind.MOVIE || hit.kind == MovieContentKind.UNKNOWN)
                    }
                    val detail = when {
                        matched -> "matched search hit but resolve=null (ajax/geo or all voices failed)"
                        searchRes is TimedOutcome.Timeout -> "resolve=null; search diagnostic timed out"
                        else -> "no matching HDRezka search hit (hits=${hits.size})"
                    }
                    return AuditResult(
                        source = "HDREZKA",
                        title = title,
                        outcome = "NO_PARSE",
                        catalog = "no catalog row (parse=null)",
                        resolve = "null",
                        media = "-",
                        detail = detail,
                        resolveMs = resolveMs,
                        totalMs = elapsed(started)
                    )
                }
                val catalogText = "available voiceRows=${parse.voiceRows.size} tracks=${parse.tracks.size} " +
                    "qualities=${parse.qualities.size}"
                val mediaStart = now()
                val media = checkMedia(parse.url, parse.headers)
                val mediaMs = elapsed(mediaStart)
                val outcome = when {
                    media.ok -> "PLAYABLE"
                    media.httpStatus == 403 || media.httpStatus == 404 || media.regionRestricted -> "REGION_RESTRICTED"
                    else -> "RESOLVE_ONLY"
                }
                val geoNote = if (outcome == "REGION_RESTRICTED") {
                    " (CDN geo/VPN filter; parser produced parse OK)"
                } else ""
                return AuditResult(
                    source = "HDREZKA",
                    title = title,
                    outcome = outcome,
                    catalog = catalogText,
                    resolve = "success voiceRows=${parse.voiceRows.size} qualities=${parse.qualities.size} url=yes",
                    media = media.detail,
                    detail = media.detail + geoNote,
                    voiceRows = parse.voiceRows.size,
                    tracks = parse.tracks.size,
                    qualities = parse.qualities.size,
                    resolveMs = resolveMs,
                    mediaMs = mediaMs,
                    totalMs = elapsed(started),
                    requests = media.requests
                )
            }
        }
    }

    // ============================ Legacy VEOVEO ============================

    private suspend fun auditVeoveo(): AuditResult {
        val started = now()
        val canonical = PlaybackSources.canonical("veoveo")
        val inAll = PlaybackSources.ALL.any { it.id == PlaybackSources.VEOVEO }
        val health = try {
            withTimeoutOrNull(5_000L) {
                SourceHealthChecker.check(PlaybackSources.VEOVEO, timeoutMs = 5_000L, deep = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
        val outcome = if (
            canonical == PlaybackSources.VEOVEO &&
            !inAll &&
            health?.status == SourceHealthStatus.DISABLED
        ) {
            "DISABLED"
        } else {
            "ERROR"
        }
        val detail = "canonical=$canonical inPlaybackSourcesALL=$inAll " +
            "health=${health?.status ?: "null"} ok=${health?.ok ?: "null"} " +
            "latencyMs=${health?.latencyMs ?: -1} (no network)"
        return AuditResult(
            source = PlaybackSources.VEOVEO,
            title = null,
            outcome = outcome,
            catalog = "-",
            resolve = "-",
            media = "-",
            detail = detail,
            totalMs = elapsed(started)
        )
    }

    // ============================ Media validator ============================

    private suspend fun checkMedia(
        url: String,
        headers: Map<String, String>,
        budgetMs: Long = MEDIA_TIMEOUT_MS
    ): MediaCheckResult = withContext(Dispatchers.IO) {
        val requests = ArrayList<RequestRecord>()
        val deadlineAt = now() + budgetMs
        var targetUrl = url.trim()
        if (targetUrl.startsWith("edl://", ignoreCase = true)) {
            targetUrl = edlProbeUrl(targetUrl).orEmpty()
        }
        if (!targetUrl.startsWith("http://", ignoreCase = true) &&
            !targetUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "NON_HTTP",
                errorClass = "INVALID_URL",
                requests = requests,
                detail = "url is not http(s)"
            )
        }
        val looksManifest = targetUrl.contains(".m3u8", ignoreCase = true) ||
            targetUrl.contains("/manifest", ignoreCase = true)
        val first = httpGet(
            url = targetUrl,
            headers = headers,
            stage = if (looksManifest) "media_manifest" else "media_data",
            deadlineAt = deadlineAt,
            range = if (looksManifest) null else "bytes=0-2047",
            maxBodyBytes = if (looksManifest) 512L * 1024L else 4096L
        )
        requests += first.request
        if (first.errorClass != null) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "NETWORK",
                errorClass = first.errorClass,
                requests = requests,
                detail = "GET failed ${first.errorClass} on ${first.request.host ?: "-"}"
            )
        }
        val status = first.status ?: 0
        if (status !in 200..299) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "HTTP_ERROR",
                errorClass = "HTTP_$status",
                httpStatus = status,
                regionRestricted = status == 403 || status == 404,
                requests = requests,
                detail = "GET HTTP $status on ${first.request.host ?: "-"}"
            )
        }
        val contentType = first.contentType.orEmpty().lowercase()
        val text = first.bodyText
        val trimmed = text.trimStart()
        val hlsHint = trimmed.startsWith("#EXTM3U") ||
            contentType.contains("mpegurl") ||
            looksManifest
        if (!hlsHint) {
            if (contentType.contains("text/html") || trimmed.startsWith("<")) {
                return@withContext MediaCheckResult(
                    ok = false,
                    kind = "HTML",
                    errorClass = "HTML_BODY",
                    httpStatus = status,
                    requests = requests,
                    detail = "HTTP $status returned HTML on ${first.request.host ?: "-"}"
                )
            }
            if (first.bodyBytes <= 0) {
                return@withContext MediaCheckResult(
                    ok = false,
                    kind = "EMPTY",
                    errorClass = "EMPTY_BODY",
                    httpStatus = status,
                    requests = requests,
                    detail = "HTTP $status empty body on ${first.request.host ?: "-"}"
                )
            }
            return@withContext MediaCheckResult(
                ok = true,
                kind = "BINARY",
                httpStatus = status,
                requests = requests,
                detail = "HTTP $status bytes=${first.bodyBytes} ct=${contentType.ifBlank { "unknown" }} " +
                    "on ${first.request.host ?: "-"}"
            )
        }
        if (!trimmed.startsWith("#EXTM3U")) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "HTML",
                errorClass = "NOT_PLAYLIST",
                httpStatus = status,
                requests = requests,
                detail = "HTTP $status not #EXTM3U ct=${contentType.ifBlank { "unknown" }} " +
                    "on ${first.request.host ?: "-"}"
            )
        }
        if (!isValidHls(trimmed)) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "INVALID_MANIFEST",
                errorClass = "INVALID_MANIFEST",
                httpStatus = status,
                requests = requests,
                detail = "invalid HLS playlist on ${first.request.host ?: "-"}"
            )
        }
        var currentBody = trimmed
        var currentUrl = targetUrl
        val statuses = mutableListOf("manifest=$status")
        var depth = 0
        while (isMasterPlaylist(currentBody) && depth < 2) {
            val variant = firstVariantUri(currentBody, currentUrl)
                ?: return@withContext MediaCheckResult(
                    ok = false,
                    kind = "INVALID_MANIFEST",
                    errorClass = "MISSING_VARIANT",
                    httpStatus = status,
                    requests = requests,
                    detail = "master playlist has no variant URI"
                )
            val variantResp = httpGet(
                url = variant,
                headers = headers,
                stage = "media_variant",
                deadlineAt = deadlineAt,
                maxBodyBytes = 512L * 1024L
            )
            requests += variantResp.request
            if (variantResp.errorClass != null) {
                return@withContext MediaCheckResult(
                    ok = false,
                    kind = "NETWORK",
                    errorClass = variantResp.errorClass,
                    requests = requests,
                    detail = "${statuses.joinToString(",")}; variant GET failed " +
                        "${variantResp.errorClass} on ${variantResp.request.host ?: "-"}"
                )
            }
            val variantStatus = variantResp.status ?: 0
            if (variantStatus !in 200..299) {
                return@withContext MediaCheckResult(
                    ok = false,
                    kind = "HTTP_ERROR",
                    errorClass = "HTTP_$variantStatus",
                    httpStatus = variantStatus,
                    regionRestricted = variantStatus == 403 || variantStatus == 404,
                    requests = requests,
                    detail = "master=$status, variant HTTP $variantStatus on ${variantResp.request.host ?: "-"}"
                )
            }
            val variantText = variantResp.bodyText.trimStart()
            if (!variantText.startsWith("#EXTM3U")) {
                return@withContext MediaCheckResult(
                    ok = false,
                    kind = "INVALID_MANIFEST",
                    errorClass = "VARIANT_NOT_PLAYLIST",
                    httpStatus = variantStatus,
                    requests = requests,
                    detail = "master=$status, variant HTTP $variantStatus not #EXTM3U " +
                        "on ${variantResp.request.host ?: "-"}"
                )
            }
            if (!isValidHls(variantText)) {
                return@withContext MediaCheckResult(
                    ok = false,
                    kind = "INVALID_MANIFEST",
                    errorClass = "INVALID_VARIANT",
                    httpStatus = variantStatus,
                    requests = requests,
                    detail = "invalid HLS variant playlist on ${variantResp.request.host ?: "-"}"
                )
            }
            statuses += "variant=$variantStatus"
            currentBody = variantText
            currentUrl = variant
            depth++
        }
        if (isMasterPlaylist(currentBody)) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "INVALID_MANIFEST",
                errorClass = "NESTED_MASTER",
                httpStatus = status,
                requests = requests,
                detail = "nested HLS master deeper than 2 levels"
            )
        }
        val segment = firstSegmentUri(currentBody, currentUrl)
            ?: return@withContext MediaCheckResult(
                ok = false,
                kind = "INVALID_MANIFEST",
                errorClass = "NO_SEGMENT",
                httpStatus = status,
                requests = requests,
                detail = "HLS media playlist has no segment URI"
            )
        val segmentResp = httpGet(
            url = segment,
            headers = headers,
            stage = "media_segment",
            deadlineAt = deadlineAt,
            range = "bytes=0-1023",
            maxBodyBytes = 2048L
        )
        requests += segmentResp.request
        if (segmentResp.errorClass != null) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "NETWORK",
                errorClass = segmentResp.errorClass,
                requests = requests,
                detail = "${statuses.joinToString(",")}; segment GET failed " +
                    "${segmentResp.errorClass} on ${segmentResp.request.host ?: "-"}"
            )
        }
        val segmentStatus = segmentResp.status ?: 0
        if (segmentStatus !in 200..299) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "HTTP_ERROR",
                errorClass = "HTTP_$segmentStatus",
                httpStatus = segmentStatus,
                regionRestricted = segmentStatus == 403 || segmentStatus == 404,
                requests = requests,
                detail = "${statuses.joinToString(",")}, segment HTTP $segmentStatus " +
                    "on ${segmentResp.request.host ?: "-"}"
            )
        }
        if (segmentResp.bodyBytes <= 0) {
            return@withContext MediaCheckResult(
                ok = false,
                kind = "EMPTY",
                errorClass = "EMPTY_SEGMENT",
                httpStatus = segmentStatus,
                requests = requests,
                detail = "${statuses.joinToString(",")}, segment HTTP $segmentStatus empty body"
            )
        }
        val hosts = requests.mapNotNull { it.host }.distinct().joinToString("+")
        MediaCheckResult(
            ok = true,
            kind = "HLS",
            httpStatus = segmentStatus,
            requests = requests,
            detail = "${statuses.joinToString(",")}, segment=$segmentStatus bytes=${segmentResp.bodyBytes} on $hosts"
        )
    }

    private fun edlProbeUrl(url: String): String? {
        if (!url.startsWith("edl://")) return null
        val first = url.removePrefix("edl://").substringBefore(';')
        val body = Regex("""^%\d+%(.+)$""", RegexOption.DOT_MATCHES_ALL)
            .find(first)?.groupValues?.getOrNull(1) ?: first
        return body.takeIf { it.startsWith("http") }
    }

    private fun isValidHls(body: String): Boolean {
        val lines = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty() || !lines.first().startsWith("#EXTM3U")) return false
        val hasStreamInf = lines.any { it.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) }
        val hasMediaUri = lines.any {
            it.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                it.contains("URI=", ignoreCase = true)
        }
        val hasSegment = lines.any { it.startsWith("#EXTINF", ignoreCase = true) }
        val hasUriLine = lines.any { !it.startsWith("#") }
        return (hasStreamInf && hasUriLine) || hasMediaUri || hasSegment
    }

    private fun isMasterPlaylist(body: String): Boolean =
        body.lineSequence().map { it.trim() }.any { line ->
            line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) ||
                (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) && line.contains("URI=", ignoreCase = true))
        }

    private fun firstVariantUri(master: String, baseUrl: String): String? {
        val lines = master.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        for (index in lines.indices) {
            if (lines[index].startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                val next = lines.drop(index + 1).firstOrNull { !it.startsWith("#") } ?: continue
                return resolveUri(baseUrl, next)
            }
        }
        val mediaUri = Regex("URI=\"([^\"]+)\"").find(
            lines.firstOrNull { it.startsWith("#EXT-X-MEDIA:", ignoreCase = true) && it.contains("URI=") }.orEmpty()
        )?.groupValues?.getOrNull(1) ?: return null
        return resolveUri(baseUrl, mediaUri)
    }

    private fun firstSegmentUri(playlist: String, baseUrl: String): String? {
        val line = playlist.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return null
        return resolveUri(baseUrl, line)
    }

    private fun resolveUri(baseUrl: String, uri: String): String? = runCatching {
        URI(baseUrl).resolve(uri).toString()
    }.getOrNull()?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }

    private fun httpGet(
        url: String,
        headers: Map<String, String>,
        stage: String,
        deadlineAt: Long,
        range: String? = null,
        maxBodyBytes: Long = 131_072L,
        followRedirects: Boolean = true
    ): HttpResult {
        val remaining = deadlineAt - now()
        if (remaining <= 0) {
            return HttpResult(
                errorClass = "TIMEOUT",
                request = RequestRecord(stage, schemeOf(url), hostOf(url), null, "TIMEOUT")
            )
        }
        val builder = Request.Builder().url(url)
        var hasUserAgent = false
        var hasAccept = false
        headers.forEach { (key, value) ->
            if (key.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
            if (key.equals("Accept", ignoreCase = true)) hasAccept = true
            runCatching { builder.header(key, value) }
        }
        if (!hasUserAgent) builder.header("User-Agent", BROWSER_UA)
        if (!hasAccept) builder.header("Accept", "*/*")
        if (range != null) builder.header("Range", range)
        val client = baseClient.newBuilder()
            .connectTimeout(minOf(remaining, 8_000L).coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            .readTimeout(minOf(remaining, 15_000L).coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            .callTimeout(minOf(remaining, 22_000L).coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()
        return try {
            client.newCall(builder.build()).execute().use { response ->
                val bytes = runCatching { response.peekBody(maxBodyBytes).bytes() }.getOrDefault(ByteArray(0))
                val text = if (bytes.isNotEmpty()) String(bytes, Charsets.UTF_8) else ""
                val finalUrl = response.request.url.toString()
                HttpResult(
                    status = response.code,
                    contentType = response.header("Content-Type"),
                    bodyText = text,
                    bodyBytes = bytes.size,
                    errorClass = null,
                    request = RequestRecord(stage, schemeOf(finalUrl), hostOf(finalUrl), response.code, null)
                )
            }
        } catch (e: Throwable) {
            val errorClass = errorClassOf(e)
            HttpResult(
                errorClass = errorClass,
                request = RequestRecord(stage, schemeOf(url), hostOf(url), null, errorClass)
            )
        }
    }

    private fun errorClassOf(e: Throwable): String {
        var cause: Throwable? = e
        while (cause != null) {
            when (cause) {
                is java.net.SocketTimeoutException -> return "TIMEOUT"
                is java.net.UnknownHostException -> return "DNS"
                is java.net.ConnectException, is java.net.NoRouteToHostException -> return "CONNECT"
                is javax.net.ssl.SSLException -> return "TLS"
                is java.io.InterruptedIOException -> return "TIMEOUT"
            }
            cause = cause.cause
        }
        return e.javaClass.simpleName
    }

    private fun hostOf(url: String): String? =
        runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun schemeOf(url: String): String? =
        runCatching { URI(url).scheme?.lowercase() }.getOrNull()?.takeIf { it == "http" || it == "https" }

    // ============================ Reporting ============================

    private fun orderResults(results: List<AuditResult>): List<AuditResult> {
        val bySource = results.groupBy { it.source }
        return SOURCE_ORDER.flatMap { source ->
            val rows = bySource[source].orEmpty()
            if (source == PlaybackSources.VEOVEO) {
                rows
            } else {
                rows.sortedBy { row -> TITLES.indexOfFirst { it.kp == row.title?.kp } }
            }
        }
    }

    private fun formatRow(row: AuditResult): String {
        val titleLabel = row.title?.let { "${it.ru}(${it.kp})" } ?: "-"
        return "${row.source} | ${cell(titleLabel)} | ${cell(row.catalog)} | ${cell(row.resolve)} | " +
            "${cell(row.media)} | ${row.totalMs} | ${cell(row.detail)}"
    }

    private fun formatSourceSummary(source: String, rows: List<AuditResult>): String {
        val nonSkipped = rows.filter { it.outcome != "SKIPPED" }
        val tested = nonSkipped.count { it.outcome != "DISABLED" }
        val outcomes = nonSkipped.groupingBy { it.outcome }.eachCount()
        val requestErrors = aggregateRequestErrors(rows)
        val playableTitles = rows.filter { it.outcome == "PLAYABLE" }.mapNotNull { it.title?.kp }
        val parts = ArrayList<String>()
        parts += "${source}: tested=$tested"
        for (outcome in OUTCOME_ORDER) {
            val count = outcomes[outcome] ?: 0
            if (count > 0) parts += "$outcome=$count"
        }
        if (playableTitles.isNotEmpty()) parts += "playableKps=[${playableTitles.joinToString(",")}]"
        if (requestErrors.isNotEmpty()) {
            parts += "typical=" + requestErrors.entries.sortedByDescending { it.value }
                .joinToString(",") { "${it.key}:${it.value}" }
        }
        return parts.joinToString(" ")
    }

    private fun aggregateRequestErrors(rows: List<AuditResult>): Map<String, Int> =
        rows.flatMap { it.requests }
            .mapNotNull { r ->
                when {
                    r.status != null && r.status >= 400 -> "HTTP_${r.status}"
                    r.errorClass != null && !r.errorClass.startsWith("HTTP_") -> r.errorClass
                    else -> null
                }
            }
            .groupingBy { it }
            .eachCount()

    private fun buildSummaryJson(bySource: Map<String, List<AuditResult>>): JSONObject {
        val bySourceJson = JSONObject()
        for (source in SOURCE_ORDER) {
            val rows = bySource[source].orEmpty()
            if (rows.isEmpty()) continue
            val nonSkipped = rows.filter { it.outcome != "SKIPPED" }
            val tested = nonSkipped.count { it.outcome != "DISABLED" }
            val outcomes = JSONObject()
            nonSkipped.groupingBy { it.outcome }.eachCount().forEach { (outcome, count) ->
                outcomes.put(outcome, count)
            }
            val reqErrors = JSONObject()
            aggregateRequestErrors(rows).forEach { (key, count) -> reqErrors.put(key, count) }
            val playableKps = JSONArray()
            rows.filter { it.outcome == "PLAYABLE" }.mapNotNull { it.title?.kp }.forEach { playableKps.put(it) }
            bySourceJson.put(
                source,
                JSONObject()
                    .put("tested", tested)
                    .put("totalRows", rows.size)
                    .put("outcomes", outcomes)
                    .put("playableKps", playableKps)
                    .put("requestErrors", reqErrors)
            )
        }
        return JSONObject()
            .put("totalRows", bySource.values.sumOf { it.size })
            .put("bySource", bySourceJson)
    }

    private fun resultToJson(row: AuditResult): JSONObject {
        val requestsJson = JSONArray()
        for (req in row.requests) {
            requestsJson.put(
                JSONObject()
                    .put("stage", req.stage)
                    .put("scheme", req.scheme ?: JSONObject.NULL)
                    .put("host", req.host ?: JSONObject.NULL)
                    .put("status", req.status ?: JSONObject.NULL)
                    .put("errorClass", req.errorClass ?: JSONObject.NULL)
            )
        }
        val titleJson = row.title?.let { title ->
            JSONObject()
                .put("kp", title.kp)
                .put("ru", title.ru)
                .put("en", title.en)
                .put("year", title.year)
        } ?: JSONObject.NULL
        return JSONObject()
            .put("source", row.source)
            .put("title", titleJson)
            .put("titleLabel", row.title?.let { "${it.ru}(${it.kp})" } ?: "-")
            .put("outcome", row.outcome)
            .put("catalog", row.catalog)
            .put("resolve", row.resolve)
            .put("media", row.media)
            .put("detail", row.detail)
            .put("catalogCandidates", row.catalogCandidates)
            .put("voiceRows", row.voiceRows)
            .put("tracks", row.tracks)
            .put("qualities", row.qualities)
            .put(
                "timingsMs",
                JSONObject()
                    .put("catalog", row.catalogMs)
                    .put("resolve", row.resolveMs)
                    .put("media", row.mediaMs)
                    .put("total", row.totalMs)
            )
            .put("requests", requestsJson)
    }

    private fun cell(value: String): String =
        value.replace("|", "/").replace("\r", " ").replace("\n", " ").take(320)

    private fun reportFile(): File {
        val userDir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val appDir = when {
            File(userDir, "app/build.gradle.kts").isFile -> File(userDir, "app")
            userDir.name == "app" -> userDir
            File(userDir, "build.gradle.kts").isFile -> userDir
            else -> File(userDir, "app")
        }
        return File(File(appDir, "build/reports"), "live-movie-multi-title-audit.json")
    }

    private companion object {
        const val KODIK_CATALOG_TIMEOUT_MS = 20_000L
        const val RESOLVE_TIMEOUT_MS = 35_000L
        const val DDBB_PARSE_TIMEOUT_MS = 35_000L
        const val MEDIA_TIMEOUT_MS = 35_000L
        const val ALLOHA_TIMEOUT_MS = 25_000L
        const val DIAG_TIMEOUT_MS = 15_000L
        // Sequential titles: VideoHub's per-video endpoint rate-limits bursts with HTTP 429
        // when several titles resolve in parallel, which would be an audit artifact.
        const val TITLE_CONCURRENCY = 1

        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36"

        val TITLES = listOf(
            Title(301, "Матрица", "The Matrix", 1999),
            Title(447301, "Начало", "Inception", 2010),
            Title(258687, "Интерстеллар", "Interstellar", 2014),
            Title(326, "Побег из Шоушенка", "The Shawshank Redemption", 1994),
            Title(332, "Семь самураев", "Seven Samurai", 1954),
            Title(111543, "Тёмный рыцарь", "The Dark Knight", 2008),
            Title(361, "Бойцовский клуб", "Fight Club", 1999),
            // Spare popular titles verified live in Kodik's movie catalog (kp lookup + year/title).
            Title(42664, "Иван Васильевич меняет профессию", "Ivan Vasilievich: Back to the Future", 1973),
            Title(44386, "Джентльмены удачи", "Gentlemen of Fortune", 1971)
        )

        /** HDRezka is audited on a subset per audit plan (health already verified Матрица). */
        val HDREZKA_KPS = setOf(301, 447301, 258687)

        val AUDITED_SOURCES = listOf(
            "KODIK",
            "RUTUBE",
            "COLLAPS",
            "ALLOHA",
            "VIDEOHUB",
            "TURBO",
            "VIDEOCDN",
            "VOIDBOOST",
            "HDREZKA"
        )

        val SOURCE_ORDER = AUDITED_SOURCES + PlaybackSources.VEOVEO

        val OUTCOME_ORDER = listOf(
            "PLAYABLE",
            "CATALOG_ONLY",
            "RESOLVE_ONLY",
            "REGION_RESTRICTED",
            "NO_MATCH",
            "NO_PARSE",
            "ERROR",
            "TIMEOUT",
            "DISABLED",
            "SKIPPED"
        )
    }
}
