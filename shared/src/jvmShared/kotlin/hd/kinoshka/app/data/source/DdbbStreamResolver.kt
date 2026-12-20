package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Extracts direct playable streams from video-source embed pages — the ddbb aggregator's
 * embeds (Turbo/Collaps/Alloha) PLUS the standalone webmaster sources (VideoCDN,
 * Collaps, Voidboost, see [WebmasterStreamSources]) — so the native mpvEx player can play
 * movies Kodik does not carry. All sources resolve concurrently and their dub rows, episode
 * tracks and quality ladders merge into one catalog.
 *
 * Supported embed formats (detected by page content, not by host — domains rotate constantly):
 *  - Collaps/VenomPlayer style: the embed HTML contains `hls: "<master.m3u8>"`.
 *  - Turbo style: the embed HTML contains `new Player("<base64>")`, where the payload is a JSON
 *    config whose `file[]` entries hold `[quality]url` lists. The blob is salted with comment-like
 *    junk segments and a short binary prefix, both stripped/brute-forced during decoding.
 */
object DdbbStreamResolver {
    private const val TAG = "DdbbStreamResolver"

    private const val PLAYERS_API = "https://p2.ddbb.lol/api/players?kinopoisk=%d"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            // ddbb sources are commonly unreachable on RU ISPs; the in-app proxy must apply here
            // too, otherwise the user enables it and Turbo/Alloha-via-ddbb still time out.
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            // Short connect budget: p2.ddbb.lol intermittently black-holes connections (live log:
            // 10s connect timeouts twice in a row, then instant success). Failing fast leaves
            // room for more attempts inside the same resolve deadline.
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** Preferred order of ddbb sources for native playback; unknown types come last and are tried too.
     * Turbo first: it exposes plain progressive MP4s, while collaps hands out short-lived signed HLS
     * tokens whose segments intermittently 410 inside mpv even though the embed plays fine in a browser. */
    private fun typeRank(type: String): Int = when {
        type.equals("turbo", ignoreCase = true) -> 0
        type.equals("collaps", ignoreCase = true) -> 1
        else -> 2
    }

    data class DdbbStream(
        val url: String,
        val headers: Map<String, String>,
        val qualities: Map<String, String>,
        val sourceName: String,
        /** Voiceover tracks as (title, ready-to-play url); empty when the source has one dub. */
        val translations: List<Pair<String, String>> = emptyList(),
        /**
         * Structured turbo serial catalog: one entry per (dub × episode) with S/E numbers from
         * the t1 label. Empty for movies and embeds without episode structure.
         */
        val episodeTracks: List<hd.kinoshka.app.data.model.DdbbEpisodeTrack> = emptyList(),
        /**
         * Provider of each merged voiceover row (dub title → sourceName of the parse that won
         * the row, e.g. "Turbo"/"Collaps"/"HDRezka"). The merged [translations] list alone
         * cannot tell providers apart — without this every QOM row is labelled DDBB.
         */
        val translationSources: Map<String, String> = emptyMap()
    )

    /** Sources whose embeds are worth re-resolving inside a real browser environment. */
    private val HARVESTABLE_TYPES = setOf("alloha", "collaps", "turbo")

    /**
     * Cached entry point: the details screen prefetches on open and the Watch button resolves
     * again on press — without this memo the same embed would be downloaded+decoded twice.
     * Short TTL keeps expiring CDN tokens from outliving their validity.
     */
    private val resolveCache = java.util.concurrent.ConcurrentHashMap<Int, CacheEntry<DdbbStream>>()
    private const val RESOLVE_CACHE_TTL_MS = 3 * 60_000L

    /** Application-scoped executor for shared resolves. The details prefetch and the Watch-button
     * resolve overlap by seconds, and a duplicate full resolve re-downloads the same ~1MB turbo
     * embed over the same pipe (live log: 7.8s + 15.1s for one page — half the startup wait).
     * Late callers join the running job instead; the job's lifetime is decoupled from any single
     * caller, so one cancelled screen cannot kill the download another caller is awaiting. */
    private val resolveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightResolves = java.util.concurrent.ConcurrentHashMap<Int, Deferred<DdbbStream?>>()

    /** Detached helpers for providers that can black-hole a socket. A timeout must return the
     *  picker early; blocking OkHttp calls cannot observe coroutine cancellation, so they run
     *  outside the caller's coroutineScope and their late result is simply ignored. */
    private val auxiliaryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // 8 s было слишком мало для VPN/мобильной сети: Kodik/Collaps/VideoCDN успевали
    // ответить уже после отмены, и в пикере оставалась одна Alloha.
    private const val PROVIDER_PROBE_TIMEOUT_MS = 20_000L

    private fun <T> timedAux(block: suspend () -> T): Deferred<T?> =
        auxiliaryScope.async { withTimeoutOrNull(PROVIDER_PROBE_TIMEOUT_MS) { block() } }

    private suspend fun <T> Deferred<T?>.awaitTimed(timeoutMs: Long = PROVIDER_PROBE_TIMEOUT_MS): T? =
        withTimeoutOrNull(timeoutMs) { await() }

    /**
     * [onLateSources] fires when sources still in flight finish after the winner returned:
     * the merged catalog (winner + late sources) re-registers, refreshes the 3-min cache and
     * lets the caller refresh its dropdown without a relaunch.
     */
    suspend fun resolveMovieStream(
        kinopoiskId: Int,
        onLateSources: ((DdbbStream) -> Unit)? = null,
    ): DdbbStream? = withContext(Dispatchers.IO) {
        if (kinopoiskId <= 0) return@withContext null
        resolveCache[kinopoiskId]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < RESOLVE_CACHE_TTL_MS) return@withContext entry.data
            resolveCache.remove(kinopoiskId)
        }
        while (true) {
            val running = inFlightResolves[kinopoiskId]
            if (running != null && running.isActive) {
                try {
                    return@withContext running.await()
                } catch (e: CancellationException) {
                    // The shared job was cancelled under us (evictResolveCache on a dead-stream
                    // retry): re-run the loop and start our own resolve — unless the cancellation
                    // came from THIS caller going away, which must keep propagating.
                    currentCoroutineContext().ensureActive()
                }
            }
            val job = resolveScope.async {
                // The result is cached inside the job, not by the joining caller: the first
                // caller can be cancelled mid-await without losing the finished work.
                resolveMovieStreamInternal(kinopoiskId, onLateSources).also { resolved ->
                    if (resolved != null) {
                        resolveCache[kinopoiskId] = CacheEntry(resolved, System.currentTimeMillis())
                    }
                }
            }
            if (inFlightResolves.putIfAbsent(kinopoiskId, job) == null) {
                try {
                    return@withContext job.await()
                } finally {
                    inFlightResolves.remove(kinopoiskId, job)
                }
            }
            job.cancel()
        }
        // The loop above only exits via return/exception; this keeps the lambda's type explicit.
        return@withContext null
    }

    /**
     * One direct source's parse result, before the cross-source merge: the default stream +
     * its ladder, the dub rows (title → best-quality url), structured episode tracks, per-url
     * quality ladders and the headers its urls must be played with. Public for unit tests.
     */
    data class SourceParse(
        val sourceName: String,
        val url: String,
        val headers: Map<String, String>,
        val qualities: Map<String, String>,
        val voiceRows: List<Pair<String, String>> = emptyList(),
        val tracks: List<hd.kinoshka.app.data.model.DdbbEpisodeTrack> = emptyList(),
        val ladders: Map<String, Map<String, String>> = emptyMap(),
        val headersByUrl: Map<String, Map<String, String>> = emptyMap()
    )

    /** Playback priority across direct sources: turbo's multi-dub catalog first, then the
     *  webmaster API trio, then ddbb's single-stream embeds. Public for unit tests. */
    fun sourceRank(sourceName: String): Int = when {
        sourceName.equals("turbo", ignoreCase = true) -> 0
        sourceName.equals("hdrezka", ignoreCase = true) -> 1
        sourceName.equals("videocdn", ignoreCase = true) -> 2
        sourceName.equals("collaps", ignoreCase = true) -> 3
        sourceName.equals("voidboost", ignoreCase = true) -> 4
        else -> 5
    }

    /**
     * Resolves [kinopoiskId] across ALL direct sources CONCURRENTLY - ddbb's embeds (Turbo,
     * Collaps, Alloha) and the webmaster trio (VideoCDN, Collaps, Voidboost).
     *
     * PLAYBACK RETURNS AS SOON AS ONE SOURCE'S URL ANSWERS A PROBE (one attempt per arriving
     * parse; the shared probe budget guards dead sources). Sources still in flight run on the
     * detached [resolveScope] and merge into the catalog late — blocking the launch on the
     * slowest source was the 23s-startup regression (live log kp=685246: turbo ready at 16s,
     * resolve waited for the failing webmaster trio until the deadline killed a fully-parsed
     * winner).
     */
    private suspend fun resolveMovieStreamInternal(
        kinopoiskId: Int,
        onLateSources: ((DdbbStream) -> Unit)?,
    ): DdbbStream? = withContext(Dispatchers.IO) {
        if (kinopoiskId <= 0) return@withContext null
        val players = timedAux { fetchPlayers(kinopoiskId) }.awaitTimed()
            ?: emptyList<Pair<String, String>>().also {
                KLog.w(TAG, "ddbb players timed out for kp=$kinopoiskId — continuing with independent sources")
            }
        KLog.i(TAG, "ddbb offered ${players.size} sources for kp=$kinopoiskId: ${players.map { it.first }}")
        val deadline = System.currentTimeMillis() + RESOLVE_DEADLINE_MS

        val pending = mutableListOf<Deferred<SourceParse?>>()
        for ((type, iframeUrl) in players) {
            if (type.equals("alloha", ignoreCase = true)) continue
            if (type.equals("veoveo", ignoreCase = true)) continue
            pending += resolveScope.async {
                val html = fetchHtml(iframeUrl)
                if (html == null) {
                    KLog.w(TAG, "${type.lowercase()}: embed fetch failed")
                    return@async null
                }
                parseDdbbSource(kinopoiskId, type, iframeUrl, html)
            }
        }
        // Alloha playback is a protected HTML player: without a WebView
        // harvester (desktop) the iframe cannot become a media URL. Do not let
        // it win the race and hand a 404 page to mpv.
        if (DdbbHarvestBridge.harvester != null) {
            pending += timedAux {
                runCatching { AllohaApi.fetch(kinopoiskId) }
                    .onFailure { KLog.w(TAG, "alloha: resolve failed", it) }
                    .getOrNull()
            }
        }
        // VideoHUB is also a PENDING source, not only a picker row: it carries
        // direct MP4 ladders and is independent of ddbb. Without it desktop
        // movies that only have Alloha/Webmaster sources end in
        // NO_MATCHING_RESULTS even though VideoHUB has the title.
        pending += timedAux {
            runCatching { VideoHubApi.fetch(kinopoiskId, isSeries = false) }
                .onFailure { KLog.w(TAG, "videohub: resolve failed", it) }
                .getOrNull()
        }
        pending += timedAux {
            runCatching { WebmasterStreamSources.resolveVideoCdn(kinopoiskId) }
                .onFailure { KLog.w(TAG, "videocdn: resolve failed", it) }
                .getOrNull()
        }
        pending += timedAux {
            runCatching { WebmasterStreamSources.resolveCollaps(kinopoiskId) }
                .onFailure { KLog.w(TAG, "collaps: resolve failed", it) }
                .getOrNull()
        }
        pending += timedAux {
            runCatching { WebmasterStreamSources.resolveVoidboost(kinopoiskId) }
                .onFailure { KLog.w(TAG, "voidboost: resolve failed", it) }
                .getOrNull()
        }

        val parses = ArrayList<SourceParse>()
        val budget = intArrayOf(LAUNCH_PROBE_MAX_ATTEMPTS)
        var early: DdbbStream? = null
        while (pending.isNotEmpty() && early == null) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val outcome = withTimeoutOrNull(remaining) {
                select<Pair<Deferred<SourceParse?>, SourceParse?>> {
                    for (deferred in pending) deferred.onAwait { deferred to it }
                }
            } ?: break
            val (done, parse) = outcome
            pending.remove(done)
            if (parse == null) continue
            parses += parse
            parses.sortBy { sourceRank(it.sourceName) }
            if (budget[0] > 0) {
                budget[0] -= 1
                if (validateDirectUrl(parse.url, parse.headers)) {
                    KLog.i(TAG, "launch probe OK: ${parse.url.take(90)}")
                    early = buildStream(
                        kinopoiskId, parse, parses.toList(),
                        LaunchChoice(parse.url, parse.qualities.ifEmpty { mapOf("Auto" to parse.url) }, verified = true),
                    )
                } else {
                    KLog.w(TAG, "launch probe dead: ${parse.url.take(90)}")
                }
            }
        }

        if (early == null) {
            if (parses.isEmpty()) {
                // Nothing parsed from any source: one headless-WebView harvest for sources
                // whose streams hide behind JS bootstrapping or region checks.
                harvestDdbbSource(players, deadline)?.let { harvested ->
                    parses += harvested
                    parses.sortBy { sourceRank(it.sourceName) }
                }
            }
            parses.minByOrNull { sourceRank(it.sourceName) }?.let { winner ->
                // Everything parsed, nothing verified: walk the priority winner's ladders/dubs
                // while budget and deadline remain, otherwise play it unverified — a full walk
                // must never end in "resolve failed" while a parsed stream exists.
                val choice = if (System.currentTimeMillis() < deadline && budget[0] > 0) {
                    pickPlayableLaunch(
                        defaultUrl = winner.url,
                        defaultLadder = winner.qualities.ifEmpty { mapOf("Auto" to winner.url) },
                        candidateLadders = winner.ladders,
                        headers = winner.headers,
                        budget = budget,
                    )
                } else {
                    LaunchChoice(winner.url, winner.qualities.ifEmpty { mapOf("Auto" to winner.url) }, verified = false)
                }
                early = buildStream(kinopoiskId, winner, parses.toList(), choice)
            }
        }

        if (pending.isNotEmpty()) {
            // Late continuation: the sources still in flight (or abandoned at the deadline)
            // merge into the catalog when they finish, refresh the cache and notify.
            val earlyParses = parses.toList()
            resolveScope.launch {
                val late = pending.awaitAll().filterNotNull()
                if (late.isEmpty()) return@launch
                // A dead-stream retry evicts the cache; don't resurface stale entries after it.
                if (resolveCache[kinopoiskId] == null) return@launch
                buildMergedStream(kinopoiskId, earlyParses + late)?.let { merged ->
                    resolveCache[kinopoiskId] = CacheEntry(merged, System.currentTimeMillis())
                    KLog.i(TAG, "late sources merged for kp=$kinopoiskId: +${late.map { it.sourceName }}, " +
                        "dubs=${merged.translations.size}, tracks=${merged.episodeTracks.size}")
                    onLateSources?.invoke(merged)
                }
            }
        }
        early
    }

    /**
     * Extraction of ONE ddbb embed into a [SourceParse] — no network probing and no catalog
     * registration here: all sources race first, the merged catalog is registered once.
     */
    private fun parseDdbbSource(kinopoiskId: Int, type: String, iframeUrl: String, html: String): SourceParse? {
        val lowerType = type.lowercase()
        val (headers, qualities) = extractFromEmbed(html, iframeUrl) ?: return null
        if (qualities.isEmpty()) return null
        // Non-turbo embeds (Collaps/Venom HLS) carry no per-dub blob: build their rows from
        // the makePlayer config instead of dropping the extracted stream — previously this
        // branch fell into "no stream extracted" and the source never appeared in the picker.
        if (lowerType != "turbo") {
            return collapsEmbedParse(type, headers, qualities, html)
        }
        // extractTurboTracks must receive the obfuscated config blob, not the whole embed page:
        // findTurboWindow scans a short base64 prefix, and feeding it the full HTML made the
        // window search fail → voiceover list silently empty.
        val turboBlob = turboBlob(html)
        // Single decode feeds both consumers: flat dub rows for the movie dropdown and
        // structured dub×episode rows for series playback.
        val turboEntries = turboBlob?.let { extractTurboEntries(it) }.orEmpty()
        val translations = voiceoverRowsFromEntries(turboEntries)
            .ifEmpty { cachedVoiceoverRows(kinopoiskId).orEmpty() }
        val serialParse = buildSerialParse(turboEntries)
        val perDubLadders = buildLadders(turboEntries)
        if (serialParse.tracks.isEmpty() && translations.isEmpty()) {
            KLog.w(TAG, "$lowerType: no stream extracted")
            return null
        }
        if (serialParse.tracks.isNotEmpty()) {
            KLog.i(TAG, "$lowerType: structured serial catalog: " +
                "${serialParse.tracks.map { it.dubTitle }.distinct().size} dubs, " +
                "${serialParse.tracks.map { it.seasonNumber to it.episodeNumber }.distinct().size} episodes")
        }
        // The launch stream must be ONE dub's ladder, not a whole-blob scan (see buildLadders).
        val defaultDubUrl = translations.firstOrNull()?.second
        val defaultUrl = defaultDubUrl
            ?: qualities.getValue(qualityPreference.firstOrNull { qualities.containsKey(it) } ?: qualities.keys.first())
        KLog.i(TAG, "$lowerType: extracted ${qualities.size} qualities, using ${defaultLadderLabel(defaultUrl, perDubLadders, qualities)}")
        return SourceParse(
            sourceName = type.replaceFirstChar { it.uppercase() },
            url = defaultUrl,
            headers = headers,
            qualities = defaultDubUrl?.let { perDubLadders[it] } ?: qualities,
            voiceRows = translations,
            tracks = serialParse.tracks,
            ladders = perDubLadders
        )
    }

    private fun defaultLadderLabel(url: String, perDubLadders: Map<String, Map<String, String>>, embedQualities: Map<String, String>): String =
        perDubLadders[url]?.keys?.joinToString("/") ?: embedQualities.keys.firstOrNull() ?: "Auto"

    /**
     * One non-turbo ddbb embed (Collaps/Venom HLS) as a [SourceParse]: series carry per-episode
     * HLS rows in the makePlayer config, movies a single HLS with audio names. Row mapping
     * mirrors [WebmasterStreamSources.resolveCollaps], minus its network fetch.
     * Public for unit tests (:app depends on :shared as a separate module).
     */
    fun collapsEmbedParse(
        type: String,
        headers: Map<String, String>,
        qualities: Map<String, String>,
        html: String,
    ): SourceParse? {
        GenericEmbedNative.collaps(type, headers, qualities, html)?.let { return it }
        if (qualities.isEmpty()) return null
        val sourceName = type.replaceFirstChar { it.uppercase() }
        val collaps = runCatching { WebmasterStreamSources.parseCollapsMakePlayer(html) }.getOrNull()
        val tracks = collaps?.seasons.orEmpty().flatMap { season ->
            season.episodes.flatMap { ep ->
                // The HLS master is the streaming URL. The `download` proxy is a progressive
                // MP4 but is capped (4 downloads/IP/day), so it must not be used for playback.
                val playable = ep.hls
                val names = ep.audioNames.ifEmpty { listOf(sourceName) }
                names.mapIndexed { index, name ->
                    hd.kinoshka.app.data.model.DdbbEpisodeTrack(
                        dubId = "collaps:$index",
                        dubTitle = name,
                        seasonNumber = season.number,
                        episodeNumber = ep.number,
                        title = ep.title,
                        playerUrl = playable,
                        audioTrackIndex = index.takeIf { ep.audioNames.isNotEmpty() }
                    )
                }
            }
        }
        val ladders = LinkedHashMap<String, Map<String, String>>()
        tracks.forEach { ladders.putIfAbsent(it.playerUrl, mapOf("Auto" to it.playerUrl)) }
        val movieUrl = collaps?.movieHls ?: collaps?.movieMp4
        val movieAudio = collaps?.movieAudio.orEmpty()
        val voiceRows = if (tracks.isEmpty() && movieUrl != null) {
            listOf((movieAudio.firstOrNull()?.takeIf { it.isNotEmpty() } ?: sourceName) to movieUrl)
        } else emptyList()
        val movieHls = movieUrl
        for ((_, url) in voiceRows) ladders.putIfAbsent(url, mapOf("Auto" to url))
        if (tracks.isEmpty() && voiceRows.isEmpty()) {
            // The makePlayer shape changed or is unparsed, but a direct HLS was extracted:
            // expose it as one row rather than hiding a playable source.
            val bestKey = qualityPreference.firstOrNull { qualities.containsKey(it) } ?: qualities.keys.first()
            val bestUrl = qualities.getValue(bestKey)
            KLog.w(TAG, "$type: makePlayer unparsed, exposing raw HLS row")
            return SourceParse(
                sourceName = sourceName,
                url = bestUrl,
                headers = headers,
                qualities = qualities,
                voiceRows = listOf(sourceName to bestUrl),
                ladders = mapOf(bestUrl to qualities)
            )
        }
        val defaultUrl = voiceRows.firstOrNull()?.second
            ?: tracks.firstOrNull()?.playerUrl
            ?: return null
        KLog.i(TAG, "$type: collaps embed: ${tracks.size} episode tracks, movie=${movieHls != null}")
        return SourceParse(
            sourceName = sourceName,
            url = defaultUrl,
            headers = headers,
            qualities = ladders[defaultUrl] ?: mapOf("Auto" to defaultUrl),
            voiceRows = voiceRows,
            tracks = tracks,
            ladders = ladders
        )
    }

    /**
     * Full parse of an ARBITRARY embed page (custom sources, variant A): turbo blob →
     * dub rows + episode tracks + ladders, Collaps/Venom HLS → movie/serial rows, else null.
     * Unlike [parseDdbbSource] carries no kinopoiskId (no voiceover-row cache fallback — чужой
     * кэш сюда подмешивать нельзя) and namespaces every track dubId with [dubIdPrefix]
     * (custom tracks must never merge into built-in providers' dubs).
     * Public for [CustomSourceResolver] (:app depends on :shared as a separate module).
     */
    fun parseGenericEmbed(
        sourceName: String,
        dubIdPrefix: String,
        embedUrl: String,
        html: String,
        headers: Map<String, String>,
    ): SourceParse? {
        GenericEmbedNative.parse(sourceName, dubIdPrefix, embedUrl, html, headers)
            ?.let { return it }
        val (_, qualities) = extractFromEmbed(html, embedUrl) ?: return null
        if (qualities.isEmpty()) return null
        val turboBlob = turboBlob(html)
        if (turboBlob != null) {
            val turboEntries = extractTurboEntries(turboBlob)
            val translations = voiceoverRowsFromEntries(turboEntries)
            val serialParse = buildSerialParse(turboEntries)
            val perDubLadders = buildLadders(turboEntries)
            if (serialParse.tracks.isEmpty() && translations.isEmpty()) {
                KLog.w(TAG, "$sourceName: turbo blob present but no rows decoded")
                return null
            }
            val defaultDubUrl = translations.firstOrNull()?.second
            val defaultUrl = defaultDubUrl
                ?: qualities.getValue(qualityPreference.firstOrNull { qualities.containsKey(it) } ?: qualities.keys.first())
            KLog.i(TAG, "$sourceName: generic turbo parse: ${translations.size} dubs, " +
                "${serialParse.tracks.size} tracks")
            return SourceParse(
                sourceName = sourceName,
                url = defaultUrl,
                headers = headers,
                qualities = defaultDubUrl?.let { perDubLadders[it] } ?: qualities,
                voiceRows = translations,
                tracks = serialParse.tracks.map { it.copy(dubId = dubIdPrefix + it.dubId) },
                ladders = perDubLadders
            )
        }
        // Non-turbo (Collaps/Venom HLS): row mapping mirrors collapsEmbedParse, dubIds — with prefix.
        return collapsEmbedParse(sourceName, headers, qualities, html)?.let { parse ->
            parse.copy(tracks = parse.tracks.map { it.copy(dubId = dubIdPrefix + it.dubId) })
        }
    }

    /** Raw turbo config blob of an embed page, null when the page carries no turbo player.
     * Public for unit tests and the source health check. */
    fun turboBlob(html: String): String? = TURBO_BLOB_REGEX.find(html)?.groupValues?.get(1)

    /** One headless-WebView harvest of the highest-ranked harvestable ddbb embed. */
    private suspend fun harvestDdbbSource(players: List<Pair<String, String>>, deadline: Long): SourceParse? {
        if (System.currentTimeMillis() >= deadline) return null
        val (type, iframeUrl) = players.firstOrNull { it.first.lowercase() in HARVESTABLE_TYPES } ?: return null
        KLog.i(TAG, "${type.lowercase()}: direct extraction failed, harvesting embed in a headless browser…")
        val lowerType = type.lowercase()
        val providerOrigin = when (lowerType) {
            "alloha" -> "https://alloha.tv/"
            "veoveo" -> "https://veoveo.tv/"
            else -> "https://ddbb.lol/"
        }
        val harvested = DdbbHarvestBridge.harvest(
            embedUrl = iframeUrl,
            pageReferer = providerOrigin,
            timeoutMs = HARVEST_TIMEOUT_MS,
            // Alloha/Veoveo replace their body with "content unavailable" when loaded as the
            // top-level document; an iframe wrapper is what lets their player boot at all.
            framed = lowerType == "alloha" || lowerType == "veoveo",
            wrapperBaseUrl = providerOrigin,
        ) ?: run {
            KLog.w(TAG, "${type.lowercase()}: harvest found nothing")
            return null
        }
        val referer = harvested.referer
            ?: runCatching { java.net.URI(iframeUrl) }.getOrNull()?.let { "${it.scheme}://${it.host}/" }
            ?: "https://ddbb.lol/"
        KLog.i(TAG, "${type.lowercase()}: harvested ${harvested.url.take(100)}")
        val headers = buildMap {
            put("Referer", referer)
            put("User-Agent", USER_AGENT)
            // ddbb sometimes exposes Alloha directly; its CDN validates the iframe origin.
            if (type.equals("alloha", ignoreCase = true)) {
                allohaIframeOrigin(iframeUrl)?.let { put("Origin", it) }
            }
        }
        return SourceParse(
            sourceName = type.replaceFirstChar { it.uppercase() },
            url = harvested.url,
            headers = headers,
            qualities = linkedMapOf("Auto" to harvested.url)
        )
    }

    /** Origin of the protected iframe page; userplay validates it on the manifest. */
    fun allohaIframeOrigin(iframeUrl: String): String? = runCatching {
        val uri = java.net.URI(iframeUrl)
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: return@runCatching null
        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
        if (uri.port > 0) "$scheme://$host:${uri.port}" else "$scheme://$host"
    }.getOrNull()

    /**
     * Provider of each merged voiceover row: first parse (priority order) wins the row,
     * mirroring [mergeSourceParses]' voiceRows putIfAbsent. Public for unit tests.
     */
    fun translationSources(parses: List<SourceParse>): Map<String, String> {
        SourceParseNative.translationSources(parses)?.let { return it }
        val out = LinkedHashMap<String, String>()
        for (parse in parses) {
            for ((title, _) in parse.voiceRows) out.putIfAbsent(title, parse.sourceName)
        }
        return out
    }

    /**
     * Resolves one Alloha protected iframe into a playable stream through the headless-WebView
     * harvester (the page generates its own anti-bot `Borth` header; no HTTP-only extractor can
     * reproduce it). Public: the movie picker and the in-player episode switcher both use it.
     *
     * [forceRefresh] drops a cached harvest first and is used after a failed playback: the signed
     * `userplay` token in the cached URL is dead and replaying it only 403s again.
     */
    suspend fun resolveAllohaIframe(
        iframeUrl: String,
        timeoutMs: Long = ALLOHA_HARVEST_TIMEOUT_MS,
        forceRefresh: Boolean = false,
    ): hd.kinoshka.app.data.model.AnimeMediaStream? = withContext(Dispatchers.IO) {
        // Desktop has no WebView harvester: fail in milliseconds instead of eating the whole
        // harvest budget (and, worse, letting the picker wait on a page we can never boot).
        if (DdbbHarvestBridge.harvester == null) {
            KLog.w(TAG, "Alloha requires Android WebView — harvester bridge is not installed")
            return@withContext null
        }
        val normalizedUrl = normalizeAllohaIframeUrl(iframeUrl)
        if (normalizedUrl.isBlank() || !AllohaApi.isAllohaIframe(normalizedUrl)) {
            return@withContext null
        }
        if (forceRefresh) {
            // A playback failure invalidates every cached link for this iframe — including a
            // legacy entry stored under the un-normalized variant.
            allohaHarvestCache.remove(normalizedUrl)
            allohaHarvestCache.remove(iframeUrl)
        } else {
            allohaHarvestCache[normalizedUrl]?.let { entry ->
                if (System.currentTimeMillis() - entry.timestamp < ALLOHA_HARVEST_TTL_MS) {
                    return@withContext entry.data
                }
                allohaHarvestCache.remove(normalizedUrl)
            }
        }
        // Two boots: the first can land on a player page that is still warming up (Alloha's
        // anti-bot handshake intermittently answers 404/403 on a cold WebView). Nothing is
        // cached on failure, so the retry always starts from a fresh WebView + cookie jar.
        val firstHarvest = harvestAllohaIframe(normalizedUrl, timeoutMs)
        val harvested = if (firstHarvest != null) {
            firstHarvest
        } else {
            allohaHarvestCache.remove(normalizedUrl)
            KLog.w(TAG, "Alloha harvest empty after ${timeoutMs}ms, retrying once")
            harvestAllohaIframe(normalizedUrl, maxOf(ALLOHA_RETRY_TIMEOUT_MS, timeoutMs))
        } ?: run {
            KLog.w(TAG, "Alloha harvest failed twice (iframe host=${HostCooldown.hostOf(normalizedUrl)})")
            return@withContext null
        }
        // userplay checks the Origin of the page that owns the player. The iframe lives on
        // the provider host (miyagi-as.stravers.live / stravers.live), NOT on alloha.tv;
        // sending the wrapper origin (or no Origin at all) is a guaranteed 403.
        val iframeOrigin = allohaIframeOrigin(normalizedUrl)
        val baseHeaders = buildMap {
            // Forward the player's own fetch headers: userplay signs the manifest with
            // `authorizations`/`accepts-controls`; a bare Referer gets HTTP 403.
            harvested.headers.forEach { (key, value) ->
                when {
                    key.equals("origin", true) || key.equals("referer", true) ||
                        key.equals("user-agent", true) -> Unit
                    // WebView may hand the headers back lowercased; mpv matches header names
                    // case-insensitively, but keep the player's own spelling for readability
                    // and for the Accepts-Controls/Authorizations sniffing on retry.
                    key.equals("borth", true) -> put("Borth", value)
                    key.equals("authorizations", true) -> put("Authorizations", value)
                    else -> put(key, value)
                }
            }
            iframeOrigin?.let { put("Origin", it) }
            harvested.referer?.let { put("Referer", it) }
            put("User-Agent", USER_AGENT)
        }
        // Hosts only: the query carries the signed movie/translation tokens.
        KLog.i(
            TAG,
            "Alloha resolved: iframeHost=${HostCooldown.hostOf(normalizedUrl)} " +
                "harvestHost=${HostCooldown.hostOf(harvested.url)} headers=${baseHeaders.keys}"
        )
        // Do NOT pre-fetch the master before playback: userplay rate-limits repeated
        // requests and some edges invalidate the signed token after a second fetch.
        // The WebView harvest is the only request we make; mpv fetches the master and
        // all variants itself through the Rust proxy.
        val workingHeaders = baseHeaders
        // The harvester returns the player's master URL. Probe it once: this both yields the
        // real HLS ladder and rejects an already-dead signed token before mpv shows its
        // "stream not found" card. A non-HLS 200 (MP4) stays playable with Auto.
        val probe = runCatching { probeAllohaMaster(harvested.url, workingHeaders) }
            .getOrDefault(true to emptyMap())
        if (!probe.first) {
            KLog.w(TAG, "Alloha master rejected (403/404), dropping harvested URL")
            allohaHarvestCache.remove(normalizedUrl)
            return@withContext null
        }
        val ladder = probe.second
        val qualities = if (ladder.isNotEmpty()) ladder else linkedMapOf("Auto" to harvested.url)
        val bestKey = QUALITY_PREFERENCE_DESC.firstOrNull { qualities.containsKey(it) }
            ?: qualities.keys.firstOrNull() ?: "Auto"
        KLog.i(
            TAG,
            "Alloha master: " + if (ladder.isEmpty()) "auto-only" else "variants=${ladder.keys.joinToString("/")}"
        )
        hd.kinoshka.app.data.model.AnimeMediaStream(
            // Keep the verified master URL as the fallback/cast target; the quality menu
            // uses concrete variant URLs parsed from it.
            url = harvested.url,
            qualities = qualities,
            headers = workingHeaders,
            quality = bestKey,
        ).also { allohaHarvestCache[normalizedUrl] = CacheEntry(it, System.currentTimeMillis()) }
    }

    /**
     * Reads one HLS master. [first] is false only when the CDN explicitly rejected the URL
     * (HTTP 4xx/5xx); a network timeout stays optimistic so a transient probe failure does
     * not discard a stream the player could still open.
     */
    private fun probeAllohaMaster(
        url: String,
        headers: Map<String, String>,
    ): Pair<Boolean, Map<String, String>> {
        if (url.isBlank()) return false to emptyMap()
        val request = Request.Builder().url(url).apply {
            headers.forEach { (key, value) ->
                if (value.isNotBlank() && !key.equals("User-Agent", ignoreCase = true)) {
                    runCatching { header(key, value) }
                }
            }
            if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                runCatching { header("User-Agent", USER_AGENT) }
            }
        }.build()
        return httpClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .build()
            .newCall(request)
            .execute()
            .use { response ->
                if (!response.isSuccessful) {
                    KLog.w(TAG, "Alloha master probe HTTP ${response.code}")
                    return@use false to emptyMap<String, String>()
                }
                val body = response.peekBody(96L * 1024L).string()
                if (!body.trimStart().startsWith("#EXTM3U")) {
                    // Direct MP4/WebM: playable, but there is no quality ladder.
                    KLog.i(TAG, "Alloha master is not HLS; keeping Auto")
                    return@use true to emptyMap<String, String>()
                }
                parseHlsVariantLadder(body, url).also { ladder ->
                    KLog.i(TAG, "Alloha master probe HTTP=${response.code} variants=${ladder.keys}")
                }.let { true to it }
            }
    }

    /** `//host/...` and scheme-less iframe URLs come out of the rotated Alloha hosts. */
    private fun normalizeAllohaIframeUrl(iframeUrl: String): String {
        val trimmed = iframeUrl.trim()
        return when {
            trimmed.isEmpty() -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> "https://$trimmed"
        }
    }

    /** One Alloha player boot; never throws, null means "no candidate this time". */
    private suspend fun harvestAllohaIframe(
        iframeUrl: String,
        timeoutMs: Long,
    ): DdbbHarvestBridge.Harvested? =
        try {
            DdbbHarvestBridge.harvest(
                embedUrl = iframeUrl,
                pageReferer = ALLOHA_WRAPPER_ORIGIN,
                timeoutMs = timeoutMs,
                // Alloha replaces its body with "контент доступен только на нашем ресурсе" when
                // it is the top-level document; only a real iframe lets its player boot.
                framed = true,
                wrapperBaseUrl = ALLOHA_WRAPPER_ORIGIN,
            )
        } catch (e: CancellationException) {
            // A cancelled caller (screen closed / per-attempt timeout) must not be turned
            // into a "harvest failed" result that starts another boot.
            throw e
        } catch (e: Exception) {
            KLog.w(TAG, "Alloha harvest error: ${e.javaClass.simpleName}")
            null
        }

    /** Pure master-playlist parser (unit-tested): one URL per concrete height, best bitrate wins. */
    fun parseHlsVariantLadder(body: String, masterUrl: String): Map<String, String> {
        SourceParseNative.parseHlsVariantLadder(body, masterUrl)?.let { return it }
        val lines = body.lineSequence().map { it.trim() }.toList()
        val best = LinkedHashMap<String, Pair<String, Long>>()
        for (index in lines.indices) {
            val line = lines[index]
            if (!line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
            val height = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: continue
            if (height < 144) continue
            val bandwidth = Regex("BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val uri = lines.drop(index + 1)
                .firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: continue
            val absolute = if (uri.startsWith("http", ignoreCase = true)) uri
            else runCatching { java.net.URI(masterUrl).resolve(uri).toString() }.getOrDefault(uri)
            val quality = "${height}p"
            val previous = best[quality]
            if (previous == null || bandwidth >= previous.second) {
                best[quality] = absolute to bandwidth
            }
        }
        return best.entries
            .sortedByDescending { it.key.removeSuffix("p").toIntOrNull() ?: 0 }
            .associateTo(LinkedHashMap()) { it.key to it.value.first }
    }

    private val allohaHarvestCache =
        java.util.concurrent.ConcurrentHashMap<String, CacheEntry<hd.kinoshka.app.data.model.AnimeMediaStream>>()
    private const val ALLOHA_HARVEST_TTL_MS = 4 * 60_000L
    private const val ALLOHA_HARVEST_TIMEOUT_MS = 25_000L
    private const val ALLOHA_RETRY_TIMEOUT_MS = 30_000L
    private const val ALLOHA_WRAPPER_ORIGIN = "https://alloha.tv/"

    /** Playback headers for an already-harvested Alloha iframe (referer is required by userplay). */
    fun allohaHeadersFor(iframeUrl: String): Map<String, String> =
        (allohaHarvestCache[normalizeAllohaIframeUrl(iframeUrl)] ?: allohaHarvestCache[iframeUrl])
            ?.takeIf { System.currentTimeMillis() - it.timestamp < ALLOHA_HARVEST_TTL_MS }
            ?.data?.headers
            .orEmpty()

    /**
     * Drops every harvested Alloha URL. A failed load means the signed `userplay` token is
     * dead (expired/IP/edge rejection); replaying it through the cache guarantees another
     * 403, so the next resolve must run a fresh WebView harvest instead.
     */
    fun evictAllohaHarvestCache() {
        allohaHarvestCache.clear()
    }

    /**
     * Drops all network-sensitive caches of the ddbb pipeline (resolved streams,
     * Alloha harvest tokens, ddbb players list, turbo catalogs) without touching
     * user data. Called by [SourceCacheInvalidator] on network/VPN change.
     */
    fun evictNetworkSensitiveCaches() {
        resolveCache.clear()
        allohaHarvestCache.clear()
        playersCache.clear()
        turboCatalogs.clear()
    }

    /** Registers and builds the stream for an already-parsed set of sources (no probing). */
    private fun buildMergedStream(kinopoiskId: Int, parses: List<SourceParse>): DdbbStream? {
        if (parses.isEmpty()) return null
        val ordered = parses.sortedBy { sourceRank(it.sourceName) }
        val merged = mergeSourceParses(ordered)
        if (merged.voiceRows.isEmpty() && merged.tracks.isEmpty()) return null
        registerTurboCatalog(
            kinopoiskId,
            merged.headers,
            TurboSerialParse(merged.tracks, merged.ladders),
            merged.voiceRows,
            merged.headersByUrl
        )
        return DdbbStream(
            url = merged.url,
            headers = merged.headers,
            qualities = merged.qualities,
            sourceName = merged.sourceName,
            translations = merged.voiceRows,
            episodeTracks = merged.tracks,
            translationSources = translationSources(ordered)
        )
    }

    private suspend fun buildStream(
        kinopoiskId: Int,
        winner: SourceParse,
        parses: List<SourceParse>,
        choice: LaunchChoice,
    ): DdbbStream {
        // mergeSourceParses keeps the FIRST parse's stream/headers — the verified winner must
        // lead even when a higher-rank parse is already in the list.
        val ordered = listOf(winner) + parses.filter { it !== winner }
        val merged = mergeSourceParses(ordered)
        if (merged.voiceRows.isNotEmpty() || merged.tracks.isNotEmpty()) {
            registerTurboCatalog(
                kinopoiskId,
                winner.headers,
                TurboSerialParse(merged.tracks, merged.ladders),
                merged.voiceRows,
                merged.headersByUrl
            )
        }
        val chosenLadder = linkedMapOf<String, String>().apply {
            directLadderPreference.forEach { q -> choice.ladder[q]?.let { put(q, it) } }
            choice.ladder.forEach { (q, u) -> if (!containsKey(q)) put(q, u) }
        }
        // Collaps master lists every audio rendition twice (normal + failover) and is very
        // slow to open in mpv. Rewrite it once into a small local playlist with one audio
        // track and the real 720p/360p variants; this also gives the player a quality menu.
        val finalLadder = if (winner.sourceName.equals("Collaps", ignoreCase = true) && winner.tracks.isEmpty()) {
            WebmasterStreamSources.collapsQualityLadder(winner.url, 0, winner.headers) ?: chosenLadder
        } else {
            chosenLadder
        }
        KLog.i(TAG, "direct catalog merged: winner=${winner.sourceName}, dubs=${merged.voiceRows.size}, " +
            "tracks=${merged.tracks.size}, ladders=${merged.ladders.size}, sources=${parses.map { it.sourceName }}")
        hd.kinoshka.app.data.diagnostics.SharedDiag.event(
            "direct sources: winner=${winner.sourceName}, dubs=${merged.voiceRows.size}, tracks=${merged.tracks.size} (${parses.joinToString { it.sourceName }})"
        )
        return DdbbStream(
            url = choice.url,
            headers = winner.headers,
            qualities = finalLadder,
            sourceName = winner.sourceName,
            translations = merged.voiceRows,
            episodeTracks = merged.tracks,
            translationSources = translationSources(ordered)
        )
    }

    /**
     * Unions [parses] into one catalog-shaped parse: the FIRST entry (the priority winner)
     * keeps its stream/headers, every source contributes its dub rows, episode tracks, quality
     * ladders and per-url playback headers. Public for unit tests.
     */
    fun mergeSourceParses(parses: List<SourceParse>): SourceParse {
        SourceParseNative.merge(parses)?.let { return it }
        if (parses.size <= 1) return parses.firstOrNull() ?: SourceParse("none", "", emptyMap(), emptyMap())
        val winner = parses.first()
        val tracks = LinkedHashMap<Triple<String, Int, Int>, hd.kinoshka.app.data.model.DdbbEpisodeTrack>()
        val ladders = LinkedHashMap<String, Map<String, String>>()
        val voiceRows = LinkedHashMap<String, String>()
        val headersByUrl = LinkedHashMap<String, Map<String, String>>()
        for (parse in parses) {
            for (track in parse.tracks) {
                tracks.putIfAbsent(Triple(track.dubId, track.seasonNumber, track.episodeNumber), track)
            }
            for ((url, ladder) in parse.ladders) ladders.putIfAbsent(url, ladder)
            for ((title, url) in parse.voiceRows) voiceRows.putIfAbsent(title, url)
            // Headers are per-source (turbo needs its embed Referer, videocdn needs none):
            // index every url the source can serve so the player picks the right ones per stream.
            val urls = buildSet {
                add(parse.url)
                addAll(parse.qualities.values)
                addAll(parse.voiceRows.map { it.second })
                addAll(parse.tracks.map { it.playerUrl })
                addAll(parse.ladders.keys)
                parse.ladders.values.forEach { addAll(it.values) }
            }
            for (url in urls) if (url.isNotBlank()) headersByUrl.putIfAbsent(url, parse.headers)
        }
        return winner.copy(
            voiceRows = voiceRows.map { it.key to it.value },
            tracks = tracks.values.toList(),
            ladders = ladders,
            headersByUrl = headersByUrl
        )
    }

    private const val HARVEST_TIMEOUT_MS = 15_000L

    private const val RESOLVE_DEADLINE_MS = 20_000L

    /** Bounded probe budget: worst case (every candidate dead) adds a few seconds to startup. */
    private const val LAUNCH_PROBE_MAX_ATTEMPTS = 8
    // 2.5s cut live winners: the turbo CDN answered >2.5s on two cold probes and 0.9s once warm
    // (Rick and Morty, 13s startup) — the extra headroom turns that triple probe into one.
    private const val LAUNCH_PROBE_TIMEOUT_MS = 4_000L

    /**
     * 2-byte Range GET against a direct CDN url with the playback headers. Returns true on any
     * <400 answer — content-type/body are irrelevant, we only need the token to be alive.
     */
    private fun validateDirectUrl(url: String, headers: Map<String, String>): Boolean =
        runCatching {
            val probeUrl = edlProbeUrl(url) ?: return@runCatching false
            val builder = Request.Builder()
                .url(probeUrl)
                .header("Range", "bytes=0-1")
                .header("User-Agent", USER_AGENT)
            headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true)) {
                    try { builder.header(k, v) } catch (_: IllegalArgumentException) { }
                }
            }
            httpClient.newBuilder()
                .connectTimeout(LAUNCH_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(LAUNCH_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .callTimeout(LAUNCH_PROBE_TIMEOUT_MS * 2, TimeUnit.MILLISECONDS)
                .build()
                .newCall(builder.build())
                .execute()
                .use { response -> response.code < 400 }
        }.getOrDefault(false)

    /**
     * Health-probe target for a playback url: plain HTTP(S) stays as is; an mpv EDL
     * (`edl://%n%https…;!new_stream;…`) probes its first remote stream, the video playlist.
     */
    private fun edlProbeUrl(url: String): String? {
        if (!url.startsWith("edl://")) return url
        val first = url.removePrefix("edl://").substringBefore(';')
        val body = Regex("""^%\d+%(.+)$""", RegexOption.DOT_MATCHES_ALL)
            .find(first)?.groupValues?.getOrNull(1)
            ?: first
        return body.takeIf { it.startsWith("http") }
    }

    /** Public health probe for the player: is this direct CDN url (its token) still answering? */
    suspend fun isDirectUrlAlive(url: String, headers: Map<String, String>): Boolean =
        withContext(Dispatchers.IO) { validateDirectUrl(url, headers) }

    /** Cheap local ranking mirroring [directLadderPreference] without re-encoding entries. */
    private val probeQualityOrder = QUALITY_PREFERENCE_DESC.filter { it != "1440p" }

    private data class LaunchChoice(val url: String, val ladder: Map<String, String>, val verified: Boolean)

    /**
     * Chooses the START stream by probing candidates in priority order:
     * 1) preferred default url (+ its ladder rungs top-down),
     * 2) every other dub's ladder rungs top-down.
     * The first candidate that answers HTTP<400 wins; the returned ladder stays the FULL
     * winner's ladder so quality switching keeps every rung visible. [budget] is a shared
     * one-element probe counter ([LAUNCH_PROBE_MAX_ATTEMPTS]) spent across every candidate
     * source of the resolve, so a dead first source cannot multiply the probe cost.
     */
    private suspend fun pickPlayableLaunch(
        defaultUrl: String,
        defaultLadder: Map<String, String>,
        candidateLadders: Map<String, Map<String, String>>,
        headers: Map<String, String>,
        budget: IntArray,
    ): LaunchChoice = withContext(Dispatchers.IO) {
        var attempts = 0
        // Default first: its own best-rung preference then walk down; identity handled via
        // visiting its ladder exactly once before the other dubs.
        val ordered = LinkedHashMap<String, Map<String, String>>()
        ordered[defaultUrl] = defaultLadder.ifEmpty { mapOf("Auto" to defaultUrl) }
        for ((bestUrl, ladder) in candidateLadders) {
            if (!ordered.containsKey(bestUrl)) ordered[bestUrl] = ladder
        }
        if (!ordered.containsKey(defaultUrl) || budget[0] <= 0) {
            return@withContext LaunchChoice(defaultUrl, defaultLadder, verified = false)
        }

        for ((base, ladder) in ordered) {
            if (budget[0] <= 0) break
            // Probe top-down through this dub's rungs, falling back to the base itself.
            val candidates = (probeQualityOrder.mapNotNull { q -> ladder[q] } + base).distinct()
            for (url in candidates) {
                if (budget[0] <= 0) break
                budget[0] -= 1
                attempts += 1
                if (validateDirectUrl(url, headers)) {
                    KLog.i(TAG, "launch probe OK after $attempts attempt(s): ${url.take(90)}")
                    return@withContext LaunchChoice(url, ladder, verified = true)
                }
                KLog.w(TAG, "launch probe dead ($attempts): ${url.take(90)}")
            }
        }
        // Everything dead (or budget spent): hand back the original default and let the
        // player's tracked retry handle it — probing cannot block playback entirely.
        KLog.w(TAG, "launch probe exhausted ($attempts attempts), using default url")
        LaunchChoice(defaultUrl, defaultLadder, verified = false)
    }

    // --- Session caches -------------------------------------------------------------------
    // Re-entering a title (Watch → back → Watch, or episode switches in the player) must not
    // re-download the players list or re-decode a ~1MB turbo blob every time.

    private data class CacheEntry<T>(val data: T, val timestamp: Long)

    private val playersCache = java.util.concurrent.ConcurrentHashMap<Int, CacheEntry<List<Pair<String, String>>>>()
    private val playersCacheTtlMs = 5 * 60_000L

    private class TurboCatalog(
        val headers: Map<String, String>,
        val tracks: List<hd.kinoshka.app.data.model.DdbbEpisodeTrack>,
        /** bestUrl -> (quality -> url) for the player's on-demand quality menu. */
        val ladders: Map<String, Map<String, String>>,
        /** Movie-path dub rows (cleaned title -> best-quality url) of this parse. */
        val voiceovers: List<Pair<String, String>> = emptyList(),
        /** url -> playback headers of the source serving it (merged multi-source catalogs). */
        val headersByUrl: Map<String, Map<String, String>> = emptyMap()
    )

    private val turboCatalogs = java.util.concurrent.ConcurrentHashMap<Int, CacheEntry<TurboCatalog>>()
    private const val TURBO_CATALOG_TTL_MS = 30 * 60_000L

    // internal: WebmasterStreamSources registers its own catalogs here so the
    // player's quality menus and the movie dropdown see new-source rows like turbo's.
    internal fun registerTurboCatalog(
        kinopoiskId: Int,
        headers: Map<String, String>,
        parse: TurboSerialParse,
        voiceovers: List<Pair<String, String>> = emptyList(),
        headersByUrl: Map<String, Map<String, String>> = emptyMap(),
    ) {
        if (kinopoiskId <= 0) return
        if (parse.tracks.isEmpty() && voiceovers.isEmpty()) return
        turboCatalogs[kinopoiskId] = CacheEntry(
            TurboCatalog(headers, parse.tracks, parse.ladders, voiceovers, headersByUrl),
            System.currentTimeMillis()
        )
    }

    /**
     * Voiceover rows remembered from a previous successful turbo parse for this title. A fresh
     * blob decode varies run-to-run (junk segments shift the base64 phase), so without this
     * fallback a worse decode silently SHRANK the dub list between launches of the same movie.
     */
    fun cachedVoiceoverRows(kinopoiskId: Int): List<Pair<String, String>>? =
        turboCatalogs[kinopoiskId]
            ?.takeIf { System.currentTimeMillis() - it.timestamp < TURBO_CATALOG_TTL_MS }
            ?.data?.voiceovers
            ?.takeIf { it.isNotEmpty() }

    /** Ladder of a direct url across any fresh turbo catalog (player quality menu on switches). */
    fun cachedLadderFor(url: String): Map<String, String>? =
        turboCatalogs.values.firstOrNull { entry ->
            System.currentTimeMillis() - entry.timestamp < TURBO_CATALOG_TTL_MS &&
                entry.data.ladders.containsKey(url)
        }?.data?.ladders?.get(url)

    /**
     * Drops the memoized embed resolve for [kinopoiskId]: a tracked-load retry after mpv reported
     * a dead stream must not be handed the SAME expired url back from the 3-minute cache — that
     * burned the whole retry budget on an identical failure ("фильм иногда не запускается").
     */
    fun evictResolveCache(kinopoiskId: Int) {
        if (kinopoiskId > 0) {
            resolveCache.remove(kinopoiskId)
            // The turbo catalog's ladders/voiceover links share the same dated CDN tokens —
            // serving them to a retry just re-hands the expired urls.
            turboCatalogs.remove(kinopoiskId)
            // A still-running shared resolve would hand its in-progress result to the retry via
            // the join path — cancel it so the next resolve starts fresh.
            inFlightResolves.remove(kinopoiskId)?.cancel()
        }
    }

    /** Snapshot of the ddbb players list (health checks, picker diagnostics). */
    fun fetchPlayersSnapshot(kinopoiskId: Int): List<Pair<String, String>> =
        fetchPlayers(kinopoiskId)

    /**
     * Per-source parses for the movie selection page: every ddbb embed (Turbo/Collaps/
     * Alloha) plus the webmaster trio (VideoCDN/Collaps/Voidboost) plus user
     * custom embed sources resolved CONCURRENTLY, returned unmerged and unprobed —
     * the picker groups dub/episode rows by [SourceParse.sourceName] itself.
     * Sources in [disabledIds] (PlaybackSources ids) are skipped outright.
     */
    suspend fun fetchSourceParses(
        kinopoiskId: Int,
        disabledIds: Set<String> = emptySet(),
        imdbId: String? = null,
        customSources: List<CustomSource> = emptyList(),
        isSeries: Boolean = false,
        /** Called as each provider finishes, so the picker can show rows before slow ones time out. */
        onParse: (suspend (SourceParse) -> Unit)? = null,
    ): List<SourceParse> = withContext(Dispatchers.IO) {
        if (kinopoiskId <= 0) return@withContext emptyList()
        val disabled = disabledIds.map { it.trim().lowercase() }.toSet()
        fun isDisabled(vararg names: String): Boolean =
            names.any { it.trim().lowercase() in disabled }

        coroutineScope {
            val jobs = mutableListOf<Deferred<SourceParse?>>()
            fun track(job: Deferred<SourceParse?>) {
                jobs += job
                if (onParse != null) {
                    launch {
                        job.await()?.let { parse ->
                            runCatching { onParse(parse) }
                                .onFailure { KLog.w(TAG, "picker partial callback failed", it) }
                        }
                    }
                }
            }

            // Independent providers start BEFORE the ddbb players lookup: on a blocked ddbb
            // that lookup burns its full 8s timeout, and Alloha used to wait for it.
            if (
                DdbbHarvestBridge.harvester != null &&
                !isDisabled("alloha", PlaybackSources.ALLOHA)
            ) {
                track(timedAux { AllohaApi.fetch(kinopoiskId) })
            }
            // VideoHUB exposes a flat episode×dub playlist; rows stay lazy (`videohub://`)
            // and resolve one video endpoint when the user picks an episode/dub.
            if (!isDisabled("videohub", PlaybackSources.VIDEOHUB)) {
                track(timedAux { VideoHubApi.fetch(kinopoiskId, isSeries) })
            }
            if (!isDisabled("videocdn", PlaybackSources.VIDEOCDN)) {
                track(timedAux {
                    runCatching { WebmasterStreamSources.resolveVideoCdn(kinopoiskId) }
                        .onFailure { KLog.w(TAG, "videocdn: picker resolve failed", it) }
                        .getOrNull()
                })
            }
            if (!isDisabled("collaps", PlaybackSources.COLLAPS)) {
                track(timedAux {
                    runCatching { WebmasterStreamSources.resolveCollaps(kinopoiskId) }
                        .onFailure { KLog.w(TAG, "collaps: picker resolve failed", it) }
                        .getOrNull()
                })
            }
            if (!isDisabled("voidboost", PlaybackSources.VOIDBOOST)) {
                track(timedAux {
                    runCatching { WebmasterStreamSources.resolveVoidboost(kinopoiskId) }
                        .onFailure { KLog.w(TAG, "voidboost: picker resolve failed", it) }
                        .getOrNull()
                })
            }
            // Свои источники: тем же конкуррентным пулом, в порядке добавления.
            // STREMIO-сериалы скипаются внутри резолва (v1: только фильмы).
            for (custom in customSources) {
                if (isDisabled(custom.id)) continue
                track(async {
                    runCatching { CustomSourceResolver.resolveOne(custom, kinopoiskId, imdbId, isSeries) }
                        .onFailure { KLog.w(TAG, "custom ${custom.id}: picker resolve failed", it) }
                        .getOrNull()
                })
            }

            val players = timedAux { fetchPlayers(kinopoiskId) }.awaitTimed()
                ?: emptyList<Pair<String, String>>().also {
                    KLog.w(TAG, "ddbb players timed out for kp=$kinopoiskId — continuing with independent sources")
                }
            KLog.i(TAG, "picker parses: ddbb offered ${players.size} sources for kp=$kinopoiskId")
            for ((type, iframeUrl) in players) {
                // Alloha is queried through its own API above: the ddbb embed disappears entirely
                // when ddbb.lol is blocked, while api.alloha.tv keeps answering.
                if (type.equals("alloha", ignoreCase = true)) continue
                // Veoveo has no native extractor and is no longer offered (web player removed).
                if (type.equals("veoveo", ignoreCase = true)) continue
                if (isDisabled(type, PlaybackSources.idToDdbbSourceName(type))) continue
                track(async {
                    val html = withTimeoutOrNull(PROVIDER_PROBE_TIMEOUT_MS) {
                        fetchHtml(iframeUrl)
                    }
                    if (html == null) {
                        KLog.w(TAG, "${type.lowercase()}: embed fetch failed (picker)")
                        return@async null
                    }
                    parseDdbbSource(kinopoiskId, type, iframeUrl, html)
                })
            }

            jobs.awaitAll().filterNotNull().sortedBy { sourceRank(it.sourceName) }
        }
    }


    /**
     * Concrete quality variants of a direct turbo url from the cached serial catalog, or null
     * when the catalog is absent/expired — the player then offers plain Auto playback.
     */
    fun directQualities(kinopoiskId: Int, url: String): Map<String, String>? {
        val entry = turboCatalogs[kinopoiskId]?.takeIf {
            System.currentTimeMillis() - it.timestamp < TURBO_CATALOG_TTL_MS
        } ?: return null
        return entry.data.ladders[url]
    }

    /** Headers required to play direct turbo urls of the cached catalog for [kinopoiskId]. */
    fun directHeaders(kinopoiskId: Int): Map<String, String> =
        turboCatalogs[kinopoiskId]
            ?.takeIf { System.currentTimeMillis() - it.timestamp < TURBO_CATALOG_TTL_MS }
            ?.data?.headers
            .orEmpty()

    /**
     * Headers for ONE direct url of the cached catalog for [kinopoiskId]: the merged catalog
     * can carry dubs from several providers whose urls need different headers (turbo requires
     * its embed's Referer, VideoCDN needs none), so the lookup is per-url with the winner's
     * headers as fallback.
     */
    fun directHeaders(kinopoiskId: Int, url: String): Map<String, String> {
        val entry = turboCatalogs[kinopoiskId]
            ?.takeIf { System.currentTimeMillis() - it.timestamp < TURBO_CATALOG_TTL_MS }
            ?: return emptyMap()
        return entry.data.headersByUrl[url] ?: entry.data.headers
    }

    // Best-first: the resolver's default pick doubles as the player's "Auto" quality, and Auto
    // means "start at the best variant, step down if the network can't sustain it" (the player
    // runs a stall watchdog that walks this ladder downwards).
    private val qualityPreference = listOf("2160p", "1080p", "720p", "480p", "360p", "240p", "Auto")

    private fun fetchPlayers(kinopoiskId: Int): List<Pair<String, String>> {
        playersCache[kinopoiskId]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < playersCacheTtlMs) return entry.data
            playersCache.remove(kinopoiskId)
        }
        // Kinobox/linkpp answers from networks where ddbb.lol is filtered, and carries the
        // same Collaps/Turbo embeds. Prefer it; ddbb stays as a fallback for titles the
        // gateway does not know (or when p.linkpp.ink itself is down).
        var result = runCatching { LinkppApi.embedPlayers(kinopoiskId) }
            .onFailure { KLog.w(TAG, "linkpp players failed", it) }
            .getOrDefault(emptyList())
        if (result.isEmpty()) result = fetchDdbbPlayers(kinopoiskId)
        if (result.isNotEmpty()) {
            playersCache[kinopoiskId] = CacheEntry(result, System.currentTimeMillis())
        }
        return result
    }

    private fun fetchDdbbPlayers(kinopoiskId: Int): List<Pair<String, String>> {
        val host = "p2.ddbb.lol"
        if (HostCooldown.shouldSkip(host)) {
            KLog.i(TAG, "players api skipped (cooldown)")
            return emptyList()
        }
        // Three quick attempts beat two slow ones: the host intermittently drops connects for
        // a few seconds at a time, so an extra try usually lands (live-verified on Rick&Morty).
        var sawConnectivityFailure = false
        for (attempt in 0..2) {
            runCatching {
                val req = Request.Builder()
                    .url(String.format(java.util.Locale.US, PLAYERS_API, kinopoiskId))
                    .addHeader("User-Agent", USER_AGENT)
                    .addHeader("Origin", "https://ddbb.lol")
                    .addHeader("Referer", "https://ddbb.lol/")
                    .build()
                httpClient.newCall(req).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching
                    val body = response.body.string()
                    val arr = org.json.JSONObject(body).optJSONArray("data") ?: return@runCatching
                    val seen = mutableSetOf<String>()
                    val result = mutableListOf<Pair<String, String>>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val type = obj.optString("type", "").trim()
                        val url = obj.optString("iframeUrl", "").trim()
                        if (!url.startsWith("http")) continue
                        if (type.isEmpty() || !seen.add(type.lowercase())) continue
                        result += type to url
                    }
                    if (result.isNotEmpty()) {
                        HostCooldown.recordSuccess(host)
                        return result.sortedBy { typeRank(it.first) }
                    }
                }
            }.onFailure {
                KLog.w(TAG, "players api attempt $attempt failed", it)
                if (HostCooldown.isConnectivityFailure(it)) sawConnectivityFailure = true
            }
        }
        if (sawConnectivityFailure) HostCooldown.recordFailure(host)
        return emptyList()
    }

    private fun fetchHtml(url: String): String? {
        val host = HostCooldown.hostOf(url)
        if (host.isNotEmpty() && HostCooldown.shouldSkip(host)) {
            KLog.i(TAG, "${host.take(40)} embed skipped (cooldown)")
            return null
        }
        return try {
            val req = Request.Builder()
                .url(url)
                .addHeader("User-Agent", USER_AGENT)
                .addHeader("Referer", "https://ddbb.lol/")
                .build()
            httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body.string().takeIf { it.isNotEmpty() }?.also {
                    if (host.isNotEmpty()) HostCooldown.recordSuccess(host)
                }
            }
        } catch (e: Exception) {
            KLog.w(TAG, "${host.take(40)} embed fetch failed: ${e.javaClass.simpleName}")
            if (host.isNotEmpty() && HostCooldown.isConnectivityFailure(e)) HostCooldown.recordFailure(host)
            null
        }
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

    // --- Extraction -------------------------------------------------------

    // Collaps' embed used to carry a JS literal (`hls: "…"`); the 2026 VenomPlayer page
    // embeds the same field as JSON (`"hls":"…"`). The old pattern only matched the JS
    // spelling, so every Collaps-only title (e.g. Breaking Bad, The Sopranos) silently
    // disappeared from the movie picker even though the page held a full season playlist.
    private val COLLAPS_HLS_REGEX = Regex("""(?:hls\s*:\s*|"hls"\s*:\s*)"([^"]+\.m3u8[^"]*)"""")
    private val TURBO_BLOB_REGEX = Regex("""new\s+Player\s*\(\s*"([A-Za-z0-9+/=\s]+)"\s*\)""")
    private val TURBO_JUNK_REGEX = Regex("""//[A-Za-z0-9+/]*=[A-Z]?""")
    // Turbo labels every stream "[240p]url,..." — and the urls are deliberately extension-less
    // obfuscated paths (the CDN only resolves them with the embed's Referer), so the match must
    // NOT require a .m3u8/.mp4 suffix; it just runs to the next separator.
    private val TURBO_FILE_REGEX = Regex("""\[([^\[\],]+)\]((?:https?:)(?:\\/|[^,"])+)""")
    private val QUALITY_MARKER_REGEX = Regex("""\[\d{3,4}p\]""")
    private val TURBO_LABEL_REGEX = Regex("""^(Auto|[0-9]{3,4}[pi])$""", RegexOption.IGNORE_CASE)

    /**
     * Returns `(headers, qualities)` for the first recognized embed format, where headers must be
     * sent alongside every request to the returned URLs (some CDNs check the embed's own origin).
     */
    // Public for unit tests (:app depends on :shared as a separate module, internal is invisible there).
    fun extractFromEmbed(html: String, embedUrl: String): Pair<Map<String, String>, Map<String, String>>? {
        GenericEmbedNative.extract(html, embedUrl)?.let { return it }
        COLLAPS_HLS_REGEX.find(html)?.let { match ->
            val hls = match.groupValues[1].trim()
            if (hls.startsWith("http")) {
                // The CDN rejects (410) audio sub-playlists without the embed origin as
                // Referer, even though the master URL itself opens fine.
                val origin = runCatching { java.net.URI(embedUrl) }.getOrNull()
                    ?.let { "${it.scheme}://${it.host}/" }
                    ?: "https://ddbb.lol/"
                return mapOf(
                    "Referer" to origin,
                    "User-Agent" to USER_AGENT
                ) to mapOf("Auto" to hls)
            }
        }

        TURBO_BLOB_REGEX.find(html)?.let { match ->
            val qualities = extractTurboQualities(match.groupValues[1])
            if (qualities.isNotEmpty()) {
                val origin = runCatching { java.net.URI(embedUrl) }.getOrNull()
                    ?.let { "${it.scheme}://${it.host}/" }
                    ?: "https://${runCatching { java.net.URI(embedUrl).host }.getOrNull().orEmpty()}/"
                return mapOf(
                    "Referer" to origin,
                    "User-Agent" to USER_AGENT
                ) to qualities
            }
            KLog.w(TAG, "turbo blob present but no stream harvested")
        }
        return null
    }

    // Public for unit tests (see extractFromEmbed above).
    fun decodeTurboConfig(blob: String): String? =
        DdbbTurboNative.windowProvider?.invoke(blob) ?: findTurboWindow(blob)

    /** True when a decoded window looks like a real player config (markers + plausible head). */
    private fun looksLikeTurboPayload(decoded: String?): Boolean =
        decoded != null &&
            QUALITY_MARKER_REGEX.containsMatchIn(decoded) &&
            decoded.contains("https")

    private fun isPlausibleJsonHead(decoded: String?): Boolean {
        val trimmed = decoded?.trimStart() ?: return false
        return trimmed.startsWith("[") || trimmed.startsWith("{")
    }

    private val BASE64_CLEAN_FILTER: (Char) -> Boolean = { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }

    /** One base64 decode of [clean] from [offset] to the nearest 4-char boundary. */

    /**
     * Finds base64 alignments whose decodes contain stream markers.
     *
     * Junk-segment removal shifts the base64 phase mid-stream, so each of the four possible
     * phases (offset % 4) decodes DIFFERENT regions cleanly — verified live on The Boys, where
     * one phase yielded 30 episodes and the union of four yielded the complete 40-episode
     * catalog. Decoding is cheap (≤4 full passes), so every phase is always returned; callers
     * merge parsed entries across windows.
     */
    private fun findTurboWindows(blob: String): List<String> {
        val stripped = blob.replace(TURBO_JUNK_REGEX, "")
        val windows = ArrayList<String>(4)
        for (candidate in listOf(stripped, blob)) {
            val clean = candidate.filter(BASE64_CLEAN_FILTER)
            if (clean.length < 8) continue
            for (phase in 0..3) {
                val decoded = fullDecodeAt(clean, phase) ?: continue
                if (looksLikeTurboPayload(decoded) && decoded !in windows) windows += decoded
            }
            if (windows.isNotEmpty()) {
                // JSON-head windows first (structural parse succeeds there), then richest fuzzy.
                return windows.sortedWith(
                    compareByDescending<String> { isPlausibleJsonHead(it) }.thenByDescending { it.length }
                )
            }
        }
        return emptyList()
    }

    private fun findTurboWindow(blob: String): String? = findTurboWindows(blob).firstOrNull()

    /** One base64 decode of [clean] from [offset] to the nearest 4-char boundary. */
    private fun fullDecodeAt(clean: String, offset: Int): String? {
        val length = clean.length - offset
        if (length < 4) return null
        val usable = clean.substring(offset, offset + length / 4 * 4)
        return runCatching {
            String(java.util.Base64.getDecoder().decode(usable), Charsets.UTF_8)
        }.getOrNull()
    }

    /**
     * Harvests "[quality]url" pairs straight from the obfuscated blob: walks base64 alignments,
     * and for each decode window that contains quality markers regexes out every stream URL.
     * A window whose URLs were all corrupted by junk stripping is simply skipped in favour of
     * the next alignment, making the extraction resilient to single-byte corruption.
     */
    internal fun extractTurboQualities(blob: String): Map<String, String> {
        // Native first (desktop): base64+regex разбор идёт в Rust. Пустой ответ
        // проверяем Kotlin-путём — так баг нативного парсера не «съедает»
        // источник молча; успешный разбор (частый путь) остаётся нативным.
        DdbbTurboNative.qualitiesProvider?.invoke(blob)?.takeIf { it.isNotEmpty() }?.let { pairs ->
            return linkedMapOf<String, String>().apply { putAll(pairs) }
        }
        val decoded = findTurboWindow(blob) ?: return emptyMap()
        val qualities = linkedMapOf<String, String>()
        collectFileFieldQualities(decoded, qualities)
        return qualities
    }

    private val UNESCAPE_UNICODE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")
    private val TITLE_MARKER_REGEX = Regex("""\{"title":""")

    private fun unescapeJsonUnicode(value: String): String =
        UNESCAPE_UNICODE_REGEX.replace(value) { m -> m.groupValues[1].toInt(16).toChar().toString() }
            .replace("\\/", "/")
            // Turbo wraps some dub labels in escaped quotes ("title":"\"(RU) DUB\""); left in,
            // they leak into the picker and break the "(RU)"-prefix cleanup.
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")

    /**
     * Every voiceover track of a turbo config as (display title, best-quality url).
     *
     * Movie path: a movie blob holds one entry per dub with no episode labels, so every entry
     * becomes one dropdown row — now with human-readable names instead of raw "(RU) MVO | …".
     */
    internal fun extractTurboTracks(blob: String): List<Pair<String, String>> =
        voiceoverRowsFromEntries(extractTurboEntries(blob))

    /** Flat dub rows for the movie dropdown: cleaned name → best-quality url of its entry. */
    private fun voiceoverRowsFromEntries(entries: List<TurboEntry>): List<Pair<String, String>> {
        val rows = LinkedHashMap<String, String>()
        val seenUrls = HashSet<String>()
        var genericIndex = 0
        for (entry in entries) {
            val best = bestOfLadder(entry.ladder) ?: continue
            // Same stream under two labels = one voiceover, not two.
            if (!seenUrls.add(best.second.substringBefore('#').substringBefore('?'))) continue
            var cleaned = cleanDdbbDubTitle(entry.rawTitle)
            if (cleaned.isBlank()) {
                genericIndex += 1
                cleaned = "Озвучка $genericIndex"
            }
            rows.putIfAbsent(cleaned, best.second)
        }
        return rows.map { it.key to it.value }
    }

    /** One parsed entry of a turbo config: raw dub label, optional t1 episode label, quality ladder. */
    internal data class TurboEntry(val rawTitle: String, val label: String?, val ladder: Map<String, String>)

    /** Structured result of a turbo config parse: playable serial rows plus their full ladders. */
    internal data class TurboSerialParse(
        val tracks: List<hd.kinoshka.app.data.model.DdbbEpisodeTrack>,
        /** bestUrl -> (quality -> url); feeds the player's on-demand quality menu. */
        val ladders: Map<String, Map<String, String>>
    )

    private fun isValidStreamUrl(url: String): Boolean {
        if (url.contains('�')) return false
        if (url.any { it.code < 32 || it.code > 126 }) return false
        return runCatching { java.net.URI(url); true }.getOrDefault(false)
    }

    /** Public for unit tests: parses turbo's `file` field into an ordered quality ladder. */
    fun parseLadder(fileField: String): Map<String, String> {
        SourceParseNative.parseLadder(fileField)?.let { return it }
        val out = linkedMapOf<String, String>()
        TURBO_FILE_REGEX.findAll(fileField).forEach { match ->
            val label = match.groupValues[1].trim()
            if (!TURBO_LABEL_REGEX.matches(label)) return@forEach
            val url = match.groupValues[2].trim()
            if (!url.startsWith("http") || url.length < 20) return@forEach
            if (!isValidStreamUrl(url)) return@forEach
            if (!out.containsKey(label)) out[label] = url
        }
        return out
    }

    // Best-first rung order for direct episode ladders. Unlike [qualityPreference] (embed-level
    // "Auto" pick), this prefers 720p: the player's stall watchdog starts at stream.url and steps
    // down, so booting a phone at 2160p would stall before ever settling.
    // The direct URL chosen for a dub is also the key into its per-dub ladder.  It must agree
    // with the resolver's Auto policy: picking 720p here made a Turbo dub start at 720 even
    // though its ladder (and the embed's default) contained 1080p.
    private val directLadderPreference = listOf("2160p", "1080p", "720p", "480p", "360p", "240p")

    /** (quality, url) of a ladder's best rung per [directLadderPreference]. Public for unit tests. */
    fun bestOfLadder(ladder: Map<String, String>): Pair<String, String>? =
        ladder.entries.minByOrNull { entry ->
            directLadderPreference.indexOf(entry.key).let { if (it < 0) Int.MAX_VALUE else it }
        }?.let { it.key to it.value }

    /**
     * Parses a turbo config into structured serial rows.
     *
     * Serial blobs are flat arrays of dub×episode entries: {"title":"(RU) MVO | GoShows",
     * "t1":"S05E07 - Name","file":"[240p]url,[720p]url,…"} — the previous parser collapsed this
     * to ONE row per dub (first entry won), which lost every episode beyond the first and showed
     * raw technical labels. Entries whose t1 carries no S/E numbers are ignored here (movie
     * configs go through [extractTurboTracks]).
     */
    internal fun extractTurboSerial(blob: String): TurboSerialParse =
        buildSerialParse(extractTurboEntries(blob))

    /**
     * Decodes a turbo blob and lists its raw entries (title, optional t1 label, quality ladder).
     *
     * Entries are parsed from EVERY phase window and merged by (title, t1): junk-segment removal
     * shifts the base64 phase mid-stream, so each window recovers different regions — the merge
     * is what makes the full episode catalog visible.
     */
    internal fun extractTurboEntries(blob: String): List<TurboEntry> {
        // Native first (desktop). Пустой/недоступный результат проверяем
        // Kotlin-путём: успешный разбор идёт из Rust, а ошибка или регрессия
        // нативной библиотеки не теряет источник.
        DdbbTurboNative.entriesProvider?.invoke(blob)?.takeIf { it.isNotEmpty() }?.let { nativeEntries ->
            return nativeEntries.map { entry ->
                TurboEntry(
                    rawTitle = entry.rawTitle,
                    label = entry.label,
                    ladder = linkedMapOf<String, String>().apply { putAll(entry.ladder) }
                )
            }
        }
        val windows = findTurboWindows(blob)
        if (windows.isEmpty()) return emptyList()

        val merged = LinkedHashMap<String, TurboEntry>()
        for (decoded in windows) {
            for (entry in parseEntriesFromWindow(decoded)) {
                if (entry.ladder.isEmpty()) continue
                val key = "${entry.rawTitle.lowercase()}\u0000${entry.label.orEmpty()}"
                val existing = merged[key]
                if (existing == null) {
                    merged[key] = entry
                } else if (existing.label.isNullOrBlank() && !entry.label.isNullOrBlank()) {
                    // Strictly-better metadata only: a corrupted window can stitch one entry's
                    // title to ANOTHER dub's file field (with a longer, concatenated ladder) —
                    // overriding by ladder size used to let that wrong pairing win, making two
                    // dropdown dubs play the same audio. First clean decode wins.
                    merged[key] = entry
                }
            }
        }
        KLog.i(TAG, "turbo entries: ${merged.size} merged from ${windows.size} phase window(s)")
        return merged.values.toList()
    }

    /** Structural JSON parse of one decoded window, falling back to positional scanning. */
    private fun parseEntriesFromWindow(decoded: String): List<TurboEntry> {
        // Preferred path: the JSON-first window decode parses as the player config — read
        // entries structurally so titles/labels survive unicode escapes and punctuation.
        val jsonEntries = runCatching {
            val root = org.json.JSONObject(decoded)
            val arr = root.optJSONArray("file")
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val title = unescapeJsonUnicode(obj.optString("title")).trim()
                        val label = unescapeJsonUnicode(obj.optString("t1")).trim().takeIf { it.isNotEmpty() }
                        val ladder = parseLadder(obj.optString("file").replace("\\/", "/"))
                        if (ladder.isNotEmpty()) add(TurboEntry(title, label, ladder))
                    }
                }
            }
        }.getOrNull().orEmpty()

        if (jsonEntries.isNotEmpty()) return jsonEntries
        return positionalScanEntries(decoded)
    }

    /**
     * Fallback for corrupted decodes (junk-stripped base64): walk segments delimited by
     * `{"title":"` markers and associate each segment's t1 label with its own `[q]url` ladder.
     */
    private fun positionalScanEntries(decoded: String): List<TurboEntry> {
        val markers = TITLE_MARKER_REGEX.findAll(decoded).toList()
        if (markers.isEmpty()) return emptyList()
        return buildList {
            for (i in markers.indices) {
                val start = markers[i].range.last + 1
                val end = markers.getOrNull(i + 1)?.range?.first ?: decoded.length
                val segment = decoded.substring(start, minOf(decoded.length, end))
                val title = unescapeJsonUnicode(
                    segment.substringBefore("\",").trim()
                ).trim()
                val label = Regex("""\"t1\"\s*:\s*\"((?:[^"\\]|\\.)*)\"""").find(segment)
                    ?.let { unescapeJsonUnicode(it.groupValues[1]).trim() }?.takeIf { it.isNotEmpty() }
                val ladder = parseLadder(segment.take(12_000).replace("\\/", "/"))
                if (ladder.isNotEmpty()) add(TurboEntry(title, label, ladder))
            }
        }
    }

    /**
     * Per-dub quality ladders of ANY turbo config (movie or serial), keyed by the entry's
     * best-quality url. Feeds the player's on-demand quality menu: after a voiceover switch the
     * active stream's ladder must come from THAT dub's own file field, not from a whole-blob
     * label scan that mixes urls across dubs.
     */
    private fun buildLadders(entries: List<TurboEntry>): Map<String, Map<String, String>> {
        val ladders = LinkedHashMap<String, Map<String, String>>()
        for (entry in entries) {
            val best = bestOfLadder(entry.ladder) ?: continue
            ladders.putIfAbsent(best.second, entry.ladder)
        }
        return ladders
    }

    private fun buildSerialParse(entries: List<TurboEntry>): TurboSerialParse {
        val labeled = entries.filter { parseEpisodeNumbers(it.label) != null }
        if (labeled.isEmpty()) return TurboSerialParse(emptyList(), emptyMap())

        val anyProperDub = labeled.any { cleanDdbbDubTitle(it.rawTitle).isNotBlank() }
        val tracks = LinkedHashMap<Triple<String, Int, Int>, hd.kinoshka.app.data.model.DdbbEpisodeTrack>()
        val ladders = HashMap<String, Map<String, String>>()
        // (season, episode) -> stream urls already registered under some dub. The provider lists
        // the same track under several labels, and a corrupted decode can stitch a title to
        // another dub's file — either way two dropdown entries would play IDENTICAL audio.
        // Different dubs always have different stream paths, so an url collision means duplicate.
        val seenStreamUrls = HashMap<Pair<Int, Int>, HashSet<String>>()
        var duplicateRows = 0
        var genericIndex = 0

        for (entry in labeled) {
            val (season, episode) = parseEpisodeNumbers(entry.label!!) ?: continue
            var cleaned = cleanDdbbDubTitle(entry.rawTitle)
            if (cleaned.isBlank()) {
                // Orphan episode rows without an attributable dub: drop them when real dubs
                // exist, otherwise surface under a generic name so nothing becomes unplayable.
                if (anyProperDub) continue
                genericIndex += 1
                cleaned = "Озвучка $genericIndex"
            }
            val (bestQ, bestUrl) = bestOfLadder(entry.ladder) ?: continue
            val streamKey = bestUrl.substringBefore('#').substringBefore('?')
            val seasonUrls = seenStreamUrls.getOrPut(season to episode) { HashSet() }
            if (!seasonUrls.add(streamKey)) {
                duplicateRows += 1
                continue
            }
            val dubId = "turbo|" + cleaned.lowercase().replace(Regex("[^a-zа-я0-9]+"), "-").trim('-')
            val key = Triple(dubId, season, episode)
            if (tracks.containsKey(key)) continue
            tracks[key] = hd.kinoshka.app.data.model.DdbbEpisodeTrack(
                dubId = dubId,
                dubTitle = cleaned,
                seasonNumber = season,
                episodeNumber = episode,
                title = episodeNameFromLabel(entry.label),
                playerUrl = bestUrl
            )
            ladders[bestUrl] = entry.ladder
        }
        if (duplicateRows > 0) KLog.i(TAG, "turbo serial parse: dropped $duplicateRows duplicate-stream rows")
        val seasons = tracks.values.map { it.seasonNumber }.distinct().sorted()
        KLog.i(TAG, "turbo serial parse: ${tracks.size} rows, ${ladders.size} ladders, seasons=$seasons")
        return TurboSerialParse(tracks.values.toList(), ladders)
    }

    /** S05E07 / 5x07 prefix of a t1 label → (season, episode); null when absent. */
    private fun parseEpisodeNumbers(label: String?): Pair<Int, Int>? {
        val text = label?.trim().orEmpty()
        if (text.isEmpty()) return null
        Regex("""(?i)^S(\d{1,2})E(\d{1,3})""").find(text)?.let {
            return (it.groupValues[1].toInt() to it.groupValues[2].toInt())
        }
        Regex("""(?i)^(\d{1,2})x(\d{1,3})""").find(text)?.let {
            return (it.groupValues[1].toInt() to it.groupValues[2].toInt())
        }
        return null
    }

    /** "S05E07 - Blood and Bone" → "Blood and Bone" (null when the label carries no name). */
    private fun episodeNameFromLabel(label: String): String? {
        val idx = label.indexOfFirst { it == '-' }
        if (idx < 0) return null
        return label.substring(idx + 1).trim().takeIf { it.isNotEmpty() }
    }

    // --- Dub label cleanup ---------------------------------------------------------------

    private val DUB_KIND_LABELS = mapOf(
        "MVO" to "озвучка",
        "VO" to "закадровая",
        "DUB" to "дубляж",
        "DVO" to "двухголосая",
        "SUB" to "субтитры",
        "SUBTITLES" to "субтитры"
    )

    /** Kind suffix appended in parentheses when it adds meaning ("Кубик в Кубе (двухголосая)"). */
    private val DUB_KIND_SUFFIXES = mapOf(
        "MVO" to null,
        "VO" to "закадровая",
        "DUB" to "дубляж",
        "DVO" to "двухголосая",
        "SUB" to "субтитры",
        "SUBTITLES" to "субтитры"
    )

    /**
     * "(RU) DVO | Кубик в Кубе | Kubik³" → "Кубик в Кубе (двухголосая)";
     * "(RU) MVO | GoShows" → "GoShows". Strips language tags and provider jargon so the picker
     * shows names a viewer recognises; unknown formats pass through trimmed.
     */
    internal fun cleanDdbbDubTitle(raw: String): String {
        var text = raw.trim().trim('"', '\'').trim()
        if (text.isEmpty()) return ""
        text = text.replace(Regex("""^[\[(]\s*[A-Za-z]{2,3}\s*[\])]\s*"""), "")
        val parts = text.split('|', '/', '•')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        var kindKey: String? = null
        var studio = ""
        for (part in parts) {
            val upper = part.uppercase()
            if (kindKey == null && DUB_KIND_LABELS.containsKey(upper)) {
                kindKey = upper
                continue
            }
            if (studio.isEmpty() && !DUB_KIND_LABELS.containsKey(upper)) {
                studio = part
                // A second segment after the studio is usually a latin alias ("Kubik³") — ignore.
                break
            }
        }
        val suffix = kindKey?.let { DUB_KIND_SUFFIXES[it] }
        return when {
            studio.isNotBlank() && suffix != null -> "$studio ($suffix)"
            studio.isNotBlank() -> studio
            kindKey != null -> DUB_KIND_LABELS[kindKey]!!.replaceFirstChar(Char::uppercase)
            else -> parts.firstOrNull() ?: text
        }
    }

    private fun collectFileFieldQualities(fileField: String, qualities: MutableMap<String, String>) {
        TURBO_FILE_REGEX.findAll(fileField).forEach { match ->
            val label = match.groupValues[1].trim()
            val url = match.groupValues[2].replace("\\/", "/").trim()
            // Quality labels only ("720p", "Auto") — this skips subtitle tracks "[Russian]...srt"
            // and poster fields that share the same bracket syntax.
            if (!TURBO_LABEL_REGEX.matches(label)) return@forEach
            if (!isValidStreamUrl(url)) return@forEach
            if (url.startsWith("http") && url.length > 20 && !qualities.containsKey(label)) {
                qualities[label] = url
            }
        }
    }
}
