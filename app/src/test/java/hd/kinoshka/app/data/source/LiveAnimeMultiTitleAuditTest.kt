package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Opt-in live audit of the six anime picker sources through the REAL public resolver entry
 * points ([AnimeStreamResolver.fetchSourceMedia] -> [AnimeStreamResolver.resolveStream]) plus a
 * real media probe (HLS master/media playlist + first segment, or ranged MP4/direct file).
 *
 * Skipped by default so the regular unit-test suite never touches the network. Run with:
 * `KINO_LIVE_MULTI_AUDIT=1` (Gradle `--tests` for this class).
 *
 * Output:
 *  - stdout table SOURCE | TITLE | PICKER | RESOLVE | MEDIA | ms | detail and per-source summary;
 *  - JSON report `app/build/reports/live-anime-multi-title-audit.json` (best-effort copy to
 *    `C:\Temp\opencode\live-anime-multi-title-audit.json`).
 *
 * Reports contain ONLY scheme/host, HTTP status, sanitized error class, counts and timings —
 * never full URLs, query strings, tokens, cookies or header values.
 */
class LiveAnimeMultiTitleAuditTest {

    @Before
    fun requireLiveOptIn() {
        assumeTrue(
            "Live multi-title anime audit is opt-in: set KINO_LIVE_MULTI_AUDIT=1 to run it",
            System.getenv("KINO_LIVE_MULTI_AUDIT") == "1"
        )
    }

    @Test
    fun `live multi-title audit of anime sources`() {
        val generatedAt = Instant.now().toString()
        val started = System.currentTimeMillis()
        val results = runBlocking { runAudit() }
        val durationMs = elapsedSince(started)

        val summaries = PlaybackSources.ANIME_IDS.associateWith { id ->
            summarizeSource(id, results.filter { it.sourceId == id })
        }

        printReport(generatedAt, durationMs, results, summaries)
        writeReports(generatedAt, durationMs, results, summaries)
    }

    // ============================ Audit driver ============================

    private suspend fun runAudit(): List<TitleAuditResult> {
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // One lane per source: titles are checked sequentially inside a lane (no burst
            // against the same API / rate limiter), while all six sources run concurrently.
            val lanes = PlaybackSources.ANIME_IDS.map { sourceId ->
                val sourceType = PlaybackSources.animeSourceTypeFor(sourceId)
                workScope.async(Dispatchers.IO) {
                    AUDIT_TITLES.map { title -> auditTitle(workScope, sourceId, sourceType, title) }
                }
            }
            return lanes.awaitAll().flatten()
        } finally {
            workScope.cancel()
        }
    }

    private suspend fun auditTitle(
        workScope: CoroutineScope,
        sourceId: String,
        sourceType: AnimeSourceType,
        title: AuditTitle,
    ): TitleAuditResult {
        val titleStarted = System.currentTimeMillis()
        val picker = fetchPicker(workScope, sourceType, title)
        if (picker.outcome != "OK") {
            return TitleAuditResult(
                sourceId = sourceId,
                sourceType = sourceType,
                title = title,
                outcome = picker.outcome, // EMPTY / ERROR / TIMEOUT
                durationMs = elapsedSince(titleStarted),
                picker = picker,
                resolve = null,
                media = null,
                requests = emptyList(),
                detail = picker.detail
            )
        }

        val usable = picker.rows.filter { it.episodes.isNotEmpty() }.take(MAX_RESOLVE_ATTEMPTS)
        val attempts = mutableListOf<ResolveAttemptResult>()
        var successStream: AnimeMediaStream? = null
        var resolveOutcome = "NO_STREAM"
        var resolveErrorClass: String? = null
        var resolveDuration = 0L

        for ((index, row) in usable.withIndex()) {
            if (index > 0) {
                // Retry only when the first translation returned null/exception; a network
                // timeout in the stage guard is treated as a source-level timeout.
                val previous = attempts.lastOrNull()?.outcome
                if (previous == "TIMEOUT") break
            }
            val episodeNumber = row.episodes.minByOrNull { it.number }?.number ?: 1
            AnimeStreamResolver.evictEpisodeResolveCache(
                title.shikimoriId, title.titleRu, sourceType, row.translationId, episodeNumber
            )
            val stage = timedStage(workScope, RESOLVE_TIMEOUT_MS) {
                AnimeStreamResolver.resolveStream(
                    shikimoriId = title.shikimoriId,
                    animeTitle = title.titleRu,
                    sourceType = sourceType,
                    translationId = row.translationId,
                    episodeNumber = episodeNumber
                )
            }
            val attempt = when (stage) {
                is StageResult.Ok -> {
                    val stream = stage.value
                    ResolveAttemptResult(
                        attempt = index + 1,
                        translationId = row.translationId,
                        translationTitle = row.title,
                        episodeNumber = episodeNumber,
                        outcome = if (stream != null) "OK" else "NO_STREAM",
                        durationMs = stage.durationMs,
                        errorClass = null
                    ).also { if (stream != null) successStream = stream }
                }
                is StageResult.Err -> ResolveAttemptResult(
                    attempt = index + 1,
                    translationId = row.translationId,
                    translationTitle = row.title,
                    episodeNumber = episodeNumber,
                    outcome = "ERROR",
                    durationMs = stage.durationMs,
                    errorClass = stage.errorClass
                )
                is StageResult.TimedOut -> ResolveAttemptResult(
                    attempt = index + 1,
                    translationId = row.translationId,
                    translationTitle = row.title,
                    episodeNumber = episodeNumber,
                    outcome = "TIMEOUT",
                    durationMs = stage.durationMs,
                    errorClass = null
                )
            }
            attempts += attempt
            resolveDuration += attempt.durationMs
            if (successStream != null) {
                resolveOutcome = "OK"
                break
            }
            val last = attempt
            resolveOutcome = when (last.outcome) {
                "TIMEOUT" -> "TIMEOUT"
                "ERROR" -> "ERROR"
                else -> "NO_STREAM"
            }
            resolveErrorClass = last.errorClass
        }
        if (successStream == null && attempts.isEmpty()) {
            resolveOutcome = "NO_STREAM"
        }

        val resolve = ResolveStageResult(
            outcome = resolveOutcome,
            attempts = attempts,
            durationMs = resolveDuration,
            errorClass = resolveErrorClass
        )

        val stream = successStream
        if (stream == null) {
            return TitleAuditResult(
                sourceId = sourceId,
                sourceType = sourceType,
                title = title,
                outcome = resolveOutcome, // NO_STREAM / ERROR / TIMEOUT
                durationMs = elapsedSince(titleStarted),
                picker = picker,
                resolve = resolve,
                media = null,
                requests = emptyList(),
                detail = "resolve=$resolveOutcome${resolveErrorClass?.let { "($it)" }.orEmpty()}"
            )
        }

        val media = checkMedia(workScope, stream)
        val outcome = if (media.playable) "PLAYABLE" else "RESOLVE_ONLY"
        return TitleAuditResult(
            sourceId = sourceId,
            sourceType = sourceType,
            title = title,
            outcome = outcome,
            durationMs = elapsedSince(titleStarted),
            picker = picker,
            resolve = resolve,
            media = media,
            requests = media.requests,
            detail = media.detail
        )
    }

    private suspend fun fetchPicker(
        workScope: CoroutineScope,
        sourceType: AnimeSourceType,
        title: AuditTitle,
    ): PickerStageResult {
        val stage = timedStage(workScope, FETCH_TIMEOUT_MS) {
            AnimeStreamResolver.fetchSourceMedia(
                shikimoriId = title.shikimoriId,
                animeTitle = title.titleRu,
                source = sourceType,
                titleAliases = title.aliases
            )
        }
        return when (stage) {
            is StageResult.Ok -> {
                val rows = stage.value
                val translations = rows.size
                val episodes = rows.sumOf { it.episodes.size }
                val usable = rows.any { it.episodes.isNotEmpty() }
                if (rows.isEmpty() || !usable) {
                    PickerStageResult(
                        outcome = "EMPTY",
                        translations = translations,
                        episodes = episodes,
                        durationMs = stage.durationMs,
                        errorClass = null,
                        rows = rows,
                        detail = "translations=$translations episodes=$episodes"
                    )
                } else {
                    PickerStageResult(
                        outcome = "OK",
                        translations = translations,
                        episodes = episodes,
                        durationMs = stage.durationMs,
                        errorClass = null,
                        rows = rows,
                        detail = "translations=$translations episodes=$episodes"
                    )
                }
            }
            is StageResult.Err -> PickerStageResult(
                outcome = "ERROR",
                translations = 0,
                episodes = 0,
                durationMs = stage.durationMs,
                errorClass = stage.errorClass,
                rows = emptyList(),
                detail = "error=${stage.errorClass}"
            )
            is StageResult.TimedOut -> PickerStageResult(
                outcome = "TIMEOUT",
                translations = 0,
                episodes = 0,
                durationMs = stage.durationMs,
                errorClass = null,
                rows = emptyList(),
                detail = "timeout>${FETCH_TIMEOUT_MS}ms"
            )
        }
    }

    // ============================ Media check ============================

    private suspend fun checkMedia(
        workScope: CoroutineScope,
        stream: AnimeMediaStream,
    ): MediaStageResult {
        val started = System.currentTimeMillis()
        val requests = mutableListOf<RequestRecord>()
        val headers = mediaHeaders(stream)
        val initialEndpoint = endpointOf(stream.url)

        val initial = probeWithGuard(
            workScope = workScope,
            stage = "stream",
            url = stream.url,
            headers = headers,
            range = "bytes=0-2047",
            maxBytes = 2048,
            requestRecordSink = requests
        )
        val initialRaw = initial.raw
        val initialFail = mediaFailure(
            raw = initialRaw,
            stage = "stream",
            endpoint = initialEndpoint
        )
        if (initialFail != null) {
            return failedMedia(requests, initialFail, elapsedSince(started), stream.qualities.size)
        }

        val raw = initialRaw
        val text = raw.bodyText
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val looksHls = raw.isHlsContent || trimmed.startsWith("#EXTM3U")

        if (looksHls) {
            return checkHlsMedia(workScope, stream, headers, raw, requests, started)
        }

        // MP4 / direct file path: ranged GET was already performed above (Range bytes=0-2047).
        if (trimmed.startsWith("<") || raw.contentKind == "html") {
            val fail = MediaFailure(
                code = "HTML_NOT_MEDIA",
                host = initialEndpoint.host,
                scheme = initialEndpoint.scheme,
                httpStatus = raw.status,
                errorClass = null,
                detail = "HTML response instead of media host=${initialEndpoint.host} status=${raw.status}"
            )
            return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
        }
        if (raw.contentKind == "json") {
            val fail = MediaFailure(
                code = "JSON_NOT_MEDIA",
                host = initialEndpoint.host,
                scheme = initialEndpoint.scheme,
                httpStatus = raw.status,
                errorClass = null,
                detail = "JSON response instead of media host=${initialEndpoint.host} status=${raw.status}"
            )
            return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
        }
        if (raw.bytesRead <= 0) {
            val fail = MediaFailure(
                code = "EMPTY_BODY",
                host = initialEndpoint.host,
                scheme = initialEndpoint.scheme,
                httpStatus = raw.status,
                errorClass = null,
                detail = "empty body host=${initialEndpoint.host} status=${raw.status}"
            )
            return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
        }
        if (raw.contentKind == "text" && !raw.looksBinary) {
            val fail = MediaFailure(
                code = "TEXT_NOT_MEDIA",
                host = initialEndpoint.host,
                scheme = initialEndpoint.scheme,
                httpStatus = raw.status,
                errorClass = null,
                detail = "text/plain body instead of media host=${initialEndpoint.host} status=${raw.status}"
            )
            return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
        }

        val playable = raw.status == 200 || raw.status == 206
        val detail = "MP4/direct status=${raw.status} bytes=${raw.bytesRead} host=${initialEndpoint.host}"
        return MediaStageResult(
            outcome = "OK",
            kind = "MP4_DIRECT",
            playable = playable,
            qualities = stream.qualities.size,
            hlsStatus = null,
            httpStatus = raw.status,
            host = initialEndpoint.host,
            scheme = initialEndpoint.scheme,
            errorClass = null,
            durationMs = elapsedSince(started),
            detail = detail,
            requests = requests
        )
    }

    private suspend fun checkHlsMedia(
        workScope: CoroutineScope,
        stream: AnimeMediaStream,
        headers: Map<String, String>,
        initialRaw: RawProbe,
        requests: MutableList<RequestRecord>,
        started: Long,
    ): MediaStageResult {
        val initialEndpoint = endpointOf(initialRaw.initialUrl)
        val initialDetails = parseHls(initialRaw.bodyText, initialRaw.finalUrl ?: initialRaw.initialUrl)
        if (!initialDetails.startsWithExtM3u) {
            val fail = MediaFailure(
                code = "HLS_NO_EXTM3U",
                host = initialEndpoint.host,
                scheme = initialEndpoint.scheme,
                httpStatus = initialRaw.status,
                errorClass = null,
                detail = "no #EXTM3U host=${initialEndpoint.host} status=${initialRaw.status}"
            )
            return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
        }

        var raw = initialRaw
        var details = initialDetails
        val truncatedRange = raw.status == 206 && raw.bytesRead >= raw.maxBytes && raw.maxBytes <= 2048

        // A range response may cut a master/variant playlist before its first URI line.
        if ((details.isMaster && details.firstVariant == null) ||
            (!details.isMaster && !details.hasMediaMarkers && truncatedRange)
        ) {
            val full = probeWithGuard(
                workScope = workScope,
                stage = "hls_playlist_full",
                url = raw.finalUrl ?: stream.url,
                headers = headers,
                range = null,
                maxBytes = 512 * 1024,
                requestRecordSink = requests
            )
            val fullRaw = full.raw
            val fullFail = mediaFailure(fullRaw, "hls_playlist_full", endpointOf(fullRaw.initialUrl))
            if (fullFail != null) {
                return failedMedia(requests, fullFail, elapsedSince(started), stream.qualities.size)
            }
            raw = fullRaw
            val text = raw.bodyText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (!text.startsWith("#EXTM3U")) {
                val fail = MediaFailure(
                    code = "HLS_NO_EXTM3U",
                    host = endpointOf(fullRaw.initialUrl).host,
                    scheme = endpointOf(fullRaw.initialUrl).scheme,
                    httpStatus = fullRaw.status,
                    errorClass = null,
                    detail = "full playlist no #EXTM3U host=${endpointOf(fullRaw.initialUrl).host} status=${fullRaw.status}"
                )
                return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
            }
            details = parseHls(raw.bodyText, raw.finalUrl ?: raw.initialUrl)
        }

        if (details.isMaster) {
            val variantUrl = details.firstVariant
            if (variantUrl == null) {
                val fail = MediaFailure(
                    code = "HLS_MASTER_NO_VARIANT",
                    host = initialEndpoint.host,
                    scheme = initialEndpoint.scheme,
                    httpStatus = raw.status,
                    errorClass = null,
                    detail = "master playlist without variant URI host=${initialEndpoint.host}"
                )
                return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
            }
            val variantEndpoint = endpointOf(variantUrl)
            val variant = probeWithGuard(
                workScope = workScope,
                stage = "hls_variant",
                url = variantUrl,
                headers = headers,
                range = null,
                maxBytes = 512 * 1024,
                requestRecordSink = requests
            )
            val variantRaw = variant.raw
            val variantFail = mediaFailure(variantRaw, "hls_variant", variantEndpoint)
            if (variantFail != null) {
                return failedMedia(requests, variantFail, elapsedSince(started), stream.qualities.size)
            }
            val variantDetails = parseHls(variantRaw.bodyText, variantRaw.finalUrl ?: variantUrl)
            if (!variantDetails.startsWithExtM3u) {
                val fail = MediaFailure(
                    code = "HLS_VARIANT_NOT_M3U8",
                    host = variantEndpoint.host,
                    scheme = variantEndpoint.scheme,
                    httpStatus = variantRaw.status,
                    errorClass = null,
                    detail = "variant no #EXTM3U host=${variantEndpoint.host} status=${variantRaw.status}"
                )
                return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
            }
            if (!variantDetails.hasMediaMarkers) {
                val fail = MediaFailure(
                    code = "HLS_VARIANT_NOT_MEDIA",
                    host = variantEndpoint.host,
                    scheme = variantEndpoint.scheme,
                    httpStatus = variantRaw.status,
                    errorClass = null,
                    detail = "variant lacks #EXTINF/#EXT-X-TARGETDURATION host=${variantEndpoint.host}"
                )
                return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
            }
            val segmentResult = checkFirstSegment(
                workScope, variantDetails, headers, requests
            )
            val ok = segmentResult.ok
            return MediaStageResult(
                outcome = "OK",
                kind = "HLS_MASTER",
                playable = ok,
                qualities = stream.qualities.size,
                hlsStatus = "MASTER_OK_MEDIA_OK_${segmentResult.tag}",
                httpStatus = variantRaw.status,
                host = variantEndpoint.host,
                scheme = variantEndpoint.scheme,
                errorClass = segmentResult.errorClass,
                durationMs = elapsedSince(started),
                detail = "HLS master->media ok (${variantEndpoint.host}), ${segmentResult.detail}",
                requests = requests
            )
        }

        // Direct media playlist.
        if (!details.hasMediaMarkers) {
            val fail = MediaFailure(
                code = "HLS_NOT_MEDIA_PLAYLIST",
                host = initialEndpoint.host,
                scheme = initialEndpoint.scheme,
                httpStatus = raw.status,
                errorClass = null,
                detail = "playlist lacks #EXTINF/#EXT-X-TARGETDURATION host=${initialEndpoint.host}"
            )
            return failedMedia(requests, fail, elapsedSince(started), stream.qualities.size)
        }
        val segmentResult = checkFirstSegment(workScope, details, headers, requests)
        return MediaStageResult(
            outcome = "OK",
            kind = "HLS_MEDIA",
            playable = segmentResult.ok,
            qualities = stream.qualities.size,
            hlsStatus = "MEDIA_OK_${segmentResult.tag}",
            httpStatus = raw.status,
            host = initialEndpoint.host,
            scheme = initialEndpoint.scheme,
            errorClass = segmentResult.errorClass,
            durationMs = elapsedSince(started),
            detail = "HLS media playlist ok (${initialEndpoint.host}), ${segmentResult.detail}",
            requests = requests
        )
    }

    private suspend fun checkFirstSegment(
        workScope: CoroutineScope,
        playlist: HlsPlaylistInfo,
        headers: Map<String, String>,
        requests: MutableList<RequestRecord>,
    ): SegmentCheckResult {
        val segmentUrl = playlist.firstSegment ?: return SegmentCheckResult(
            ok = true,
            tag = "SEG_SKIPPED",
            errorClass = null,
            detail = "segment=none"
        )
        val endpoint = endpointOf(segmentUrl)
        val segment = probeWithGuard(
            workScope = workScope,
            stage = "hls_segment",
            url = segmentUrl,
            headers = headers,
            range = "bytes=0-1023",
            maxBytes = 1024,
            requestRecordSink = requests
        )
        val raw = segment.raw
        val fail = mediaFailure(raw, "hls_segment", endpoint)
        if (fail != null) {
            return SegmentCheckResult(
                ok = false,
                tag = if (raw.status != null) "SEG_HTTP_${raw.status}" else "SEG_${raw.errorClass ?: "ERROR"}",
                errorClass = fail.errorClass ?: fail.code,
                detail = "segment=${raw.status ?: (raw.errorClass ?: "error")} host=${endpoint.host}"
            )
        }
        if (raw.bytesRead <= 0 || raw.contentKind == "html") {
            return SegmentCheckResult(
                ok = false,
                tag = "SEG_EMPTY",
                errorClass = null,
                detail = "segment=empty/html status=${raw.status} host=${endpoint.host}"
            )
        }
        return SegmentCheckResult(
            ok = true,
            tag = "SEG_HTTP_${raw.status}",
            errorClass = null,
            detail = "segment=HTTP ${raw.status} bytes=${raw.bytesRead} host=${endpoint.host}"
        )
    }

    private fun mediaFailure(
        raw: RawProbe,
        stage: String,
        endpoint: Endpoint,
    ): MediaFailure? {
        val status = raw.status
        val httpOk = status == 200 || status == 206
        if (raw.errorClass == null && httpOk && raw.bytesRead > 0) return null
        val code: String
        val errorClass: String?
        val detail: String
        when {
            raw.errorClass != null -> {
                code = "ERROR_${raw.errorClass}"
                errorClass = raw.errorClass
                detail = "$stage ${raw.errorClass} host=${endpoint.host}"
            }
            status != null && !httpOk -> {
                code = "HTTP_$status"
                errorClass = null
                detail = "$stage HTTP $status host=${endpoint.host}"
            }
            status != null && raw.bytesRead <= 0 -> {
                code = "EMPTY_BODY"
                errorClass = null
                detail = "$stage empty body HTTP $status host=${endpoint.host}"
            }
            else -> {
                code = "FAILED"
                errorClass = null
                detail = "$stage failed host=${endpoint.host}"
            }
        }
        return MediaFailure(
            code = code,
            host = endpoint.host,
            scheme = endpoint.scheme,
            httpStatus = status,
            errorClass = errorClass,
            detail = detail
        )
    }

    private fun failedMedia(
        requests: List<RequestRecord>,
        failure: MediaFailure,
        durationMs: Long,
        qualities: Int,
    ): MediaStageResult = MediaStageResult(
        outcome = failure.code,
        kind = failure.code,
        playable = false,
        qualities = qualities,
        hlsStatus = failure.code,
        httpStatus = failure.httpStatus,
        host = failure.host,
        scheme = failure.scheme,
        errorClass = failure.errorClass,
        durationMs = durationMs,
        detail = failure.detail,
        requests = requests
    )

    private fun mediaHeaders(stream: AnimeMediaStream): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        stream.headers.forEach { (name, value) ->
            if (name.isNotBlank()) headers[name.trim()] = value
        }
        fun hasHeader(name: String): Boolean = headers.keys.any { it.equals(name, ignoreCase = true) }
        if (!hasHeader("User-Agent")) headers["User-Agent"] = BROWSER_USER_AGENT
        if (!hasHeader("Accept")) headers["Accept"] = "*/*"
        return headers
    }

    // ============================ HTTP probing ============================

    private data class GuardedProbe(val raw: RawProbe)

    private suspend fun probeWithGuard(
        workScope: CoroutineScope,
        stage: String,
        url: String,
        headers: Map<String, String>,
        range: String?,
        maxBytes: Int,
        requestRecordSink: MutableList<RequestRecord>,
    ): GuardedProbe {
        // Record initial scheme/host before the request (request may be malformed).
        val initialEndpoint = endpointOf(url)
        val started = System.currentTimeMillis()
        val stageResult = timedStage(workScope, MEDIA_STAGE_TIMEOUT_MS) {
            probeBlocking(url, headers, range, maxBytes, stage)
        }
        return when (stageResult) {
            is StageResult.Ok -> {
                val raw = stageResult.value
                requestRecordSink += raw.toRecord(stage, range != null)
                GuardedProbe(raw)
            }
            is StageResult.Err -> {
                val raw = RawProbe(
                    status = null,
                    errorClass = stageResult.errorClass,
                    initialUrl = url,
                    initialScheme = initialEndpoint.scheme,
                    initialHost = initialEndpoint.host,
                    finalUrl = null,
                    finalHost = null,
                    finalScheme = null,
                    bodyText = "",
                    bytesRead = 0,
                    maxBytes = maxBytes,
                    isHlsContent = false,
                    contentKind = "none",
                    looksBinary = false,
                    durationMs = stageResult.durationMs,
                )
                requestRecordSink += raw.toRecord(stage, range != null)
                GuardedProbe(raw)
            }
            is StageResult.TimedOut -> {
                val raw = RawProbe(
                    status = null,
                    errorClass = "Timeout",
                    initialUrl = url,
                    initialScheme = initialEndpoint.scheme,
                    initialHost = initialEndpoint.host,
                    finalUrl = null,
                    finalHost = null,
                    finalScheme = null,
                    bodyText = "",
                    bytesRead = 0,
                    maxBytes = maxBytes,
                    isHlsContent = false,
                    contentKind = "none",
                    looksBinary = false,
                    durationMs = elapsedSince(started),
                )
                requestRecordSink += raw.toRecord(stage, range != null)
                GuardedProbe(raw)
            }
        }
    }

    private fun probeBlocking(
        url: String,
        headers: Map<String, String>,
        range: String?,
        maxBytes: Int,
        stage: String,
    ): RawProbe {
        val started = System.currentTimeMillis()
        val endpoint = endpointOf(url)
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (range != null) builder.header("Range", range)
        builder.get()
        return try {
            mediaClient.newCall(builder.build()).execute().use { response ->
                val code = response.code
                val finalUrl = response.request.url.toString()
                val preview = response.peekBody(maxBytes.toLong()).bytes()
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                val text = decodePreview(preview)
                val kind = classifyPreview(contentType, text, preview)
                RawProbe(
                    status = code,
                    errorClass = null,
                    initialUrl = url,
                    initialScheme = endpoint.scheme,
                    initialHost = endpoint.host,
                    finalUrl = finalUrl,
                    finalHost = endpointOf(finalUrl).host,
                    finalScheme = endpointOf(finalUrl).scheme,
                    bodyText = text,
                    bytesRead = preview.size,
                    maxBytes = maxBytes,
                    isHlsContent = kind == "hls",
                    contentKind = kind,
                    looksBinary = looksBinary(preview),
                    durationMs = elapsedSince(started),
                )
            }
        } catch (e: Throwable) {
            RawProbe(
                status = null,
                errorClass = e.javaClass.simpleName.ifBlank { "Throwable" },
                initialUrl = url,
                initialScheme = endpoint.scheme,
                initialHost = endpoint.host,
                finalUrl = null,
                finalHost = null,
                finalScheme = null,
                bodyText = "",
                bytesRead = 0,
                maxBytes = maxBytes,
                isHlsContent = false,
                contentKind = "none",
                looksBinary = false,
                durationMs = elapsedSince(started),
            )
        }
    }

    private fun classifyPreview(contentType: String, text: String, bytes: ByteArray): String {
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (contentType.contains("mpegurl") || contentType.contains("m3u")) return "hls"
        if (trimmed.startsWith("#EXTM3U")) return "hls"
        if (contentType.contains("text/html") || contentType.contains("xhtml") ||
            trimmed.startsWith("<!doctype", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true)
        ) return "html"
        if (contentType.contains("json") ||
            (trimmed.startsWith("{") && trimmed.length > 1) ||
            (trimmed.startsWith("[") && trimmed.length > 1)
        ) return "json"
        if (contentType.startsWith("video/") || contentType.startsWith("audio/") ||
            contentType.contains("octet-stream") || contentType.contains("mp4")
        ) return "video"
        if (contentType.startsWith("text/") || contentType.contains("xml")) return "text"
        if (bytes.isNotEmpty() && looksBinary(bytes)) return "binary"
        return "other"
    }

    private fun decodePreview(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
    }

    private fun looksBinary(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, 256)
        if (limit == 0) return false
        var suspicious = 0
        for (i in 0 until limit) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) return true
            if (b < 0x09 || (b in 0x0E..0x1F)) suspicious++
        }
        return suspicious * 10 > limit
    }

    private fun endpointOf(url: String): Endpoint {
        val parsed = url.trim().toHttpUrlOrNull()
        if (parsed != null) {
            return Endpoint(parsed.scheme.lowercase(), parsed.host.lowercase())
        }
        return Endpoint("invalid", "invalid")
    }

    // ============================ HLS parsing ============================

    private data class HlsPlaylistInfo(
        val startsWithExtM3u: Boolean,
        val isMaster: Boolean,
        val hasMediaMarkers: Boolean,
        val firstVariant: String?,
        val firstSegment: String?,
    )

    private fun parseHls(body: String, baseUrl: String): HlsPlaylistInfo {
        val text = body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val starts = text.startsWith("#EXTM3U")
        val lines = text.lineSequence().map { it.trim() }.toList()
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
        val hasMedia = lines.any { it.startsWith("#EXTINF") || it.startsWith("#EXT-X-TARGETDURATION") }
        val firstVariant = if (isMaster) {
            nextUriAfter(lines) { it.startsWith("#EXT-X-STREAM-INF") }
                ?.let { resolveUrl(baseUrl, it) }
        } else null
        val firstSegment = nextUriAfter(lines) { it.startsWith("#EXTINF") }
            ?.let { resolveUrl(baseUrl, it) }
        return HlsPlaylistInfo(
            startsWithExtM3u = starts,
            isMaster = isMaster,
            hasMediaMarkers = hasMedia,
            firstVariant = firstVariant,
            firstSegment = firstSegment
        )
    }

    private fun nextUriAfter(lines: List<String>, predicate: (String) -> Boolean): String? {
        var armed = false
        for (line in lines) {
            if (!armed) {
                if (predicate(line)) armed = true
                continue
            }
            if (line.isEmpty() || line.startsWith("#")) continue
            return line
        }
        return null
    }

    private fun resolveUrl(baseUrl: String, reference: String): String? {
        if (reference.startsWith("http://") || reference.startsWith("https://")) return reference
        return runCatching { java.net.URI(baseUrl).resolve(reference).toString() }.getOrNull()
            ?: runCatching { java.net.URL(java.net.URL(baseUrl), reference).toString() }.getOrNull()
    }

    // ============================ Timed stage helper ============================

    private class Boxed<T>(val value: T)

    private sealed class StageResult<out T> {
        data class Ok<T>(val value: T, val durationMs: Long) : StageResult<T>()
        data class Err(val errorClass: String, val durationMs: Long) : StageResult<Nothing>()
        data class TimedOut(val durationMs: Long) : StageResult<Nothing>()
    }

    private suspend fun <T> timedStage(
        workScope: CoroutineScope,
        timeoutMs: Long,
        block: suspend () -> T,
    ): StageResult<T> {
        val started = System.currentTimeMillis()
        val deferred = workScope.async(Dispatchers.IO) { Boxed(block()) }
        return try {
            val boxed = withTimeoutOrNull(timeoutMs) { deferred.await() }
            val duration = elapsedSince(started)
            if (boxed == null) {
                deferred.cancel()
                StageResult.TimedOut(duration)
            } else {
                StageResult.Ok(boxed.value, duration)
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            deleteQuietly(deferred)
            StageResult.Err("CancellationException", elapsedSince(started))
        } catch (e: Throwable) {
            deleteQuietly(deferred)
            StageResult.Err(e.javaClass.simpleName.ifBlank { "Throwable" }, elapsedSince(started))
        }
    }

    private fun deleteQuietly(deferred: kotlinx.coroutines.Deferred<*>) {
        runCatching { deferred.cancel() }
    }

    // ============================ Report models ============================

    private data class AuditTitle(
        val shikimoriId: Int,
        val titleRu: String,
        val aliases: List<String>,
    )

    private data class Endpoint(val scheme: String, val host: String)

    private data class RawProbe(
        val status: Int?,
        val errorClass: String?,
        val initialUrl: String,
        val initialScheme: String,
        val initialHost: String,
        val finalUrl: String?,
        val finalHost: String?,
        val finalScheme: String?,
        val bodyText: String,
        val bytesRead: Int,
        val maxBytes: Int,
        val isHlsContent: Boolean,
        val contentKind: String,
        val looksBinary: Boolean,
        val durationMs: Long,
    ) {
        fun toRecord(stage: String, rangeUsed: Boolean): RequestRecord = RequestRecord(
            stage = stage,
            scheme = initialScheme,
            host = initialHost,
            finalHost = finalHost?.takeIf { it != initialHost },
            status = status,
            errorClass = errorClass,
            durationMs = durationMs,
            bytesRead = bytesRead,
            rangeUsed = rangeUsed,
            ok = errorClass == null && (status == 200 || status == 206) && bytesRead > 0,
            contentKind = contentKind.takeIf { it != "none" }
        )
    }

    private data class RequestRecord(
        val stage: String,
        val scheme: String,
        val host: String,
        val finalHost: String?,
        val status: Int?,
        val errorClass: String?,
        val durationMs: Long,
        val bytesRead: Int,
        val rangeUsed: Boolean,
        val ok: Boolean,
        val contentKind: String?,
    )

    private data class PickerStageResult(
        val outcome: String,
        val translations: Int,
        val episodes: Int,
        val durationMs: Long,
        val errorClass: String?,
        val rows: List<FlatTranslation>,
        val detail: String,
    )

    private data class ResolveAttemptResult(
        val attempt: Int,
        val translationId: String,
        val translationTitle: String,
        val episodeNumber: Int,
        val outcome: String,
        val durationMs: Long,
        val errorClass: String?,
    )

    private data class ResolveStageResult(
        val outcome: String,
        val attempts: List<ResolveAttemptResult>,
        val durationMs: Long,
        val errorClass: String?,
    )

    private data class MediaFailure(
        val code: String,
        val host: String,
        val scheme: String,
        val httpStatus: Int?,
        val errorClass: String?,
        val detail: String,
    )

    private data class SegmentCheckResult(
        val ok: Boolean,
        val tag: String,
        val errorClass: String?,
        val detail: String,
    )

    private data class MediaStageResult(
        val outcome: String,
        val kind: String,
        val playable: Boolean,
        val qualities: Int,
        val hlsStatus: String?,
        val httpStatus: Int?,
        val host: String?,
        val scheme: String?,
        val errorClass: String?,
        val durationMs: Long,
        val detail: String,
        val requests: List<RequestRecord>,
    )

    private data class TitleAuditResult(
        val sourceId: String,
        val sourceType: AnimeSourceType,
        val title: AuditTitle,
        val outcome: String,
        val durationMs: Long,
        val picker: PickerStageResult,
        val resolve: ResolveStageResult?,
        val media: MediaStageResult?,
        val requests: List<RequestRecord>,
        val detail: String,
    )

    // ============================ Summary + output ============================

    private fun summarizeSource(sourceId: String, results: List<TitleAuditResult>): SourceSummary {
        val outcomes = results.associate { it.title.titleRu to it.outcome }
        val errors = results.mapNotNull { result ->
            when (result.outcome) {
                "PLAYABLE" -> null
                "EMPTY" -> "${result.title.titleRu}: EMPTY(${result.picker.translations}t/${result.picker.episodes}e)"
                "NO_STREAM" -> "${result.title.titleRu}: NO_STREAM(${result.resolve?.attempts?.size ?: 0} attempts)"
                else -> "${result.title.titleRu}: ${result.outcome}(${result.detail})"
            }
        }
        return SourceSummary(
            sourceId = sourceId,
            total = results.size,
            playable = results.count { it.outcome == "PLAYABLE" },
            resolveOnly = results.count { it.outcome == "RESOLVE_ONLY" },
            noStream = results.count { it.outcome == "NO_STREAM" },
            empty = results.count { it.outcome == "EMPTY" },
            error = results.count { it.outcome == "ERROR" },
            timeout = results.count { it.outcome == "TIMEOUT" },
            skipped = results.count { it.outcome == "SKIPPED" },
            outcomes = outcomes,
            mainErrors = errors
        )
    }

    private data class SourceSummary(
        val sourceId: String,
        val total: Int,
        val playable: Int,
        val resolveOnly: Int,
        val noStream: Int,
        val empty: Int,
        val error: Int,
        val timeout: Int,
        val skipped: Int,
        val outcomes: Map<String, String>,
        val mainErrors: List<String>,
    )

    private fun printReport(
        generatedAt: String,
        durationMs: Long,
        results: List<TitleAuditResult>,
        summaries: Map<String, SourceSummary>,
    ) {
        println("=== KINO LIVE ANIME MULTI-TITLE AUDIT ===")
        println("generatedAt=$generatedAt durationMs=$durationMs titles=${AUDIT_TITLES.size} sources=${PlaybackSources.ANIME_IDS.size}")
        println("SOURCE | TITLE | PICKER(cat) | RESOLVE | MEDIA | ms | detail")
        for (result in results) {
            val picker = "${result.picker.outcome}(t=${result.picker.translations},e=${result.picker.episodes})"
            val resolve = when {
                result.resolve == null -> "-"
                result.resolve.outcome == "OK" -> {
                    val okAttempt = result.resolve.attempts.firstOrNull { it.outcome == "OK" }
                    "OK(a=${okAttempt?.attempt ?: 1},ep=${okAttempt?.episodeNumber ?: 1},q=${result.media?.qualities ?: 0})"
                }
                result.resolve.outcome == "TIMEOUT" -> "TIMEOUT"
                result.resolve.outcome == "ERROR" -> "ERROR(${result.resolve.errorClass ?: "-"})"
                else -> "NO_STREAM(a=${result.resolve.attempts.size})"
            }
            val media = result.media?.let { m ->
                if (m.outcome == "OK") {
                    val seg = m.hlsStatus?.substringAfterLast("_", "") ?: ""
                    "${m.kind}(http=${m.httpStatus},q=${m.qualities}${if (seg.isNotBlank()) ",seg=$seg" else ""})"
                } else {
                    m.outcome
                }
            } ?: "-"
            println(
                "${result.sourceId} | ${result.title.titleRu} | $picker | $resolve | $media | " +
                    "${result.durationMs} | ${result.detail}"
            )
        }
        println("--- SUMMARY BY SOURCE ---")
        for (id in PlaybackSources.ANIME_IDS) {
            val s = summaries.getValue(id)
            val errors = s.mainErrors.joinToString("; ").ifBlank { "none" }
            println(
                "${s.sourceId}: PLAYABLE=${s.playable}/${s.total} RESOLVE_ONLY=${s.resolveOnly} " +
                    "NO_STREAM=${s.noStream} EMPTY=${s.empty} ERROR=${s.error} TIMEOUT=${s.timeout} " +
                    "| non-playable: $errors"
            )
        }
    }

    private fun writeReports(
        generatedAt: String,
        durationMs: Long,
        results: List<TitleAuditResult>,
        summaries: Map<String, SourceSummary>,
    ) {
        val report = buildJsonReport(generatedAt, durationMs, results, summaries)
        val reportFile = appReportFile()
        try {
            reportFile.parentFile?.mkdirs()
            reportFile.writeText(report.toString(2), Charsets.UTF_8)
            println("REPORT: ${reportFile.absolutePath}")
        } catch (e: Throwable) {
            println("REPORT WRITE FAILED: ${e.javaClass.simpleName}")
        }
        try {
            val copyFile = File(COPIED_REPORT_PATH)
            copyFile.parentFile?.mkdirs()
            copyFile.writeText(report.toString(2), Charsets.UTF_8)
            println("REPORT COPY: ${copyFile.absolutePath}")
        } catch (e: Throwable) {
            println("REPORT COPY FAILED: ${e.javaClass.simpleName}")
        }
    }

    private fun buildJsonReport(
        generatedAt: String,
        durationMs: Long,
        results: List<TitleAuditResult>,
        summaries: Map<String, SourceSummary>,
    ): JSONObject {
        val config = JSONObject()
            .put("fetchTimeoutMs", FETCH_TIMEOUT_MS)
            .put("resolveTimeoutMs", RESOLVE_TIMEOUT_MS)
            .put("mediaStageTimeoutMs", MEDIA_STAGE_TIMEOUT_MS)
            .put("maxResolveAttempts", MAX_RESOLVE_ATTEMPTS)
        val titlesArray = JSONArray()
        AUDIT_TITLES.forEach { title ->
            titlesArray.put(
                JSONObject()
                    .put("shikimoriId", title.shikimoriId)
                    .put("titleRu", title.titleRu)
                    .put("aliases", JSONArray(title.aliases))
            )
        }
        config.put("titles", titlesArray)
        config.put("sources", JSONArray(PlaybackSources.ANIME_IDS))

        val resultsArray = JSONArray()
        for (r in results) {
            val picker = JSONObject()
                .put("outcome", r.picker.outcome)
                .put("translations", r.picker.translations)
                .put("episodes", r.picker.episodes)
                .put("durationMs", r.picker.durationMs)
                .put("errorClass", nullable(r.picker.errorClass))
            val resolveObj = r.resolve?.let { res ->
                val attempts = JSONArray()
                res.attempts.forEach { attempt ->
                    attempts.put(
                        JSONObject()
                            .put("attempt", attempt.attempt)
                            .put("translationId", attempt.translationId)
                            .put("translationTitle", attempt.translationTitle)
                            .put("episodeNumber", attempt.episodeNumber)
                            .put("outcome", attempt.outcome)
                            .put("durationMs", attempt.durationMs)
                            .put("errorClass", nullable(attempt.errorClass))
                    )
                }
                JSONObject()
                    .put("outcome", res.outcome)
                    .put("attempts", attempts.length())
                    .put("durationMs", res.durationMs)
                    .put("errorClass", nullable(res.errorClass))
                    .put("attemptDetails", attempts)
            } ?: JSONObject.NULL
            val mediaObj = r.media?.let { m ->
                JSONObject()
                    .put("outcome", m.outcome)
                    .put("kind", m.kind)
                    .put("playable", m.playable)
                    .put("qualities", m.qualities)
                    .put("hlsStatus", nullable(m.hlsStatus))
                    .put("httpStatus", nullable(m.httpStatus))
                    .put("scheme", nullable(m.scheme))
                    .put("host", nullable(m.host))
                    .put("errorClass", nullable(m.errorClass))
                    .put("durationMs", m.durationMs)
                    .put("detail", m.detail)
            } ?: JSONObject.NULL
            val requestsArray = JSONArray()
            r.requests.forEach { req ->
                requestsArray.put(
                    JSONObject()
                        .put("stage", req.stage)
                        .put("scheme", req.scheme)
                        .put("host", req.host)
                        .put("finalHost", nullable(req.finalHost))
                        .put("status", nullable(req.status))
                        .put("errorClass", nullable(req.errorClass))
                        .put("durationMs", req.durationMs)
                        .put("bytesRead", req.bytesRead)
                        .put("range", req.rangeUsed)
                        .put("ok", req.ok)
                        .put("contentKind", nullable(req.contentKind))
                )
            }
            resultsArray.put(
                JSONObject()
                    .put("sourceId", r.sourceId)
                    .put("sourceType", r.sourceType.name)
                    .put("shikimoriId", r.title.shikimoriId)
                    .put("titleRu", r.title.titleRu)
                    .put("titleAliases", JSONArray(r.title.aliases))
                    .put("outcome", r.outcome)
                    .put("durationMs", r.durationMs)
                    .put("detail", r.detail)
                    .put("picker", picker)
                    .put("resolve", resolveObj)
                    .put("media", mediaObj)
                    .put("requests", requestsArray)
            )
        }

        val summaryObj = JSONObject()
        for (id in PlaybackSources.ANIME_IDS) {
            val s = summaries.getValue(id)
            val outcomesObj = JSONObject()
            s.outcomes.forEach { (title, outcome) -> outcomesObj.put(title, outcome) }
            summaryObj.put(
                id,
                JSONObject()
                    .put("sourceId", s.sourceId)
                    .put("total", s.total)
                    .put("playable", s.playable)
                    .put("resolveOnly", s.resolveOnly)
                    .put("noStream", s.noStream)
                    .put("empty", s.empty)
                    .put("error", s.error)
                    .put("timeout", s.timeout)
                    .put("skipped", s.skipped)
                    .put("outcomes", outcomesObj)
                    .put("mainErrors", JSONArray(s.mainErrors))
            )
        }

        return JSONObject()
            .put("generatedAt", generatedAt)
            .put("durationMs", durationMs)
            .put("config", config)
            .put("results", resultsArray)
            .put("summary", summaryObj)
    }

    private fun nullable(value: Any?): Any = value ?: JSONObject.NULL

    private fun appReportFile(): File {
        val userDir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val appDir = when {
            File(userDir, "app/build.gradle.kts").isFile -> File(userDir, "app")
            userDir.name == "app" -> userDir
            File(userDir, "build.gradle.kts").isFile -> userDir
            else -> File(userDir, "app")
        }
        return File(File(appDir, "build/reports"), "live-anime-multi-title-audit.json")
    }

    private fun elapsedSince(started: Long): Long =
        (System.currentTimeMillis() - started).coerceAtLeast(0L)

    private companion object {
        const val FETCH_TIMEOUT_MS = 28_000L
        const val RESOLVE_TIMEOUT_MS = 28_000L
        const val MEDIA_STAGE_TIMEOUT_MS = 22_000L
        const val MAX_RESOLVE_ATTEMPTS = 2
        const val COPIED_REPORT_PATH = "C:\\Temp\\opencode\\live-anime-multi-title-audit.json"
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36"

        // Shikimori ids/titles verified live against https://shiki-mori.com/api/animes/{id}.
        val AUDIT_TITLES = listOf(
            AuditTitle(1, "Ковбой Бибоп", listOf("Cowboy Bebop")),
            AuditTitle(20, "Наруто", listOf("Naruto")),
            AuditTitle(16498, "Атака титанов", listOf("Shingeki no Kyojin", "Attack on Titan")),
            AuditTitle(1535, "Тетрадь смерти", listOf("Death Note")),
            // Spare classics in case a title is legitimately licensed/missing on a source.
            AuditTitle(11757, "Мастера Меча Онлайн", listOf("Sword Art Online")),
            AuditTitle(5114, "Стальной алхимик: Братство", listOf("Fullmetal Alchemist: Brotherhood"))
        )

        // Ranged probe for the stream URL: 20s call timeout matches the audit requirement.
        val mediaClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(hd.kinoshka.app.utils.DohFallbackDns)
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }
}
