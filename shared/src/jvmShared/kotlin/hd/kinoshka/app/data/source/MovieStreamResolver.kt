package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.KodikMovieCandidate
import hd.kinoshka.app.data.model.MovieCatalogResult
import hd.kinoshka.app.data.model.MovieEpisodeRef
import hd.kinoshka.app.data.model.MoviePlaybackFailure
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.data.model.MovieStreamResult
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

object MovieStreamResolver {
    private const val TAG = "MovieStreamResolver"

    /**
     * Жёсткий общий бюджет одного холодного `loadCatalog`/`search` (10 с): id-запросы,
     * title-эвристики и find-player делят один дедлайн, а сетевые вызовы Kodik отменяются
     * по таймауту (OkHttp call.cancel), поэтому зависший хост не может держать кино-пикер.
     */
    const val CATALOG_BUDGET_MS = 10_000L

    // Per-stage caps inside the shared budget. ID lookups are authoritative and run in
    // parallel; title/find-player are heuristics that only start while enough budget remains.
    private const val ID_LOOKUP_TIMEOUT_MS = 5_000L
    private const val TITLE_LOOKUP_TIMEOUT_MS = 3_000L
    private const val TITLE_MIN_REMAINING_MS = 1_500L
    private const val FIND_PLAYER_TIMEOUT_MS = 4_000L
    private const val FIND_PLAYER_MIN_REMAINING_MS = 3_000L

    private data class CatalogCacheEntry(
        val candidates: List<KodikMovieCandidate>,
        val timestamp: Long
    )

    // Kodik's id lookups are stable for a title; caching the accepted candidate list keeps
    // Watch→player relaunches (and the series race) from repeating a multi-request cascade.
    private val catalogCache = java.util.concurrent.ConcurrentHashMap<String, CatalogCacheEntry>()
    private const val CATALOG_TTL_MS = 5 * 60_000L

    private fun catalogCacheKey(request: MoviePlaybackRequest): String = listOf(
        request.kinopoiskId?.takeIf { it > 0 }?.toString() ?: "-",
        request.imdbId ?: "-",
        request.titles.map(KodikMovieParser::normalizeTitle).sorted().joinToString(",").take(120)
    ).joinToString("|")

    suspend fun loadCatalog(request: MoviePlaybackRequest): MovieCatalogResult = withContext(Dispatchers.IO) {
        val catalogStarted = System.currentTimeMillis()
        val cacheKey = catalogCacheKey(request)
        catalogCache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < CATALOG_TTL_MS) {
                KLog.d(TAG, "Catalog cache hit in ${System.currentTimeMillis() - catalogStarted}ms")
                return@withContext MovieCatalogResult.Available(entry.candidates)
            }
            catalogCache.remove(cacheKey)
        }

        val result = loadCatalogInternal(request)
        if (result is MovieCatalogResult.Available) {
            catalogCache[cacheKey] = CatalogCacheEntry(result.candidates, System.currentTimeMillis())
        }
        KLog.d(
            TAG,
            "Catalog loaded in ${System.currentTimeMillis() - catalogStarted}ms available=${result is MovieCatalogResult.Available}"
        )
        result
    }

    private suspend fun loadCatalogInternal(request: MoviePlaybackRequest): MovieCatalogResult = withContext(Dispatchers.IO) {
        val budget = MovieSearchBudget(CATALOG_BUDGET_MS)
        // Safety net for anything that manages to ignore the per-stage timeouts: the OkHttp
        // calls are cancellable, so withTimeoutOrNull really stops the cascade at the deadline.
        val searchResults = withTimeoutOrNull(budget.remainingMs().coerceAtLeast(1L)) {
            search(request, budget)
        } ?: SearchResults(
            raw = emptyList(),
            accepted = emptyList(),
            failure = AnimeStreamResolver.KodikSearchFailure.NETWORK
        )
        if (searchResults.raw.isEmpty()) {
            val failure = when (searchResults.failure) {
                AnimeStreamResolver.KodikSearchFailure.PROVIDER -> MoviePlaybackFailure.PROVIDER_ERROR
                AnimeStreamResolver.KodikSearchFailure.NETWORK -> MoviePlaybackFailure.NETWORK_ERROR
                AnimeStreamResolver.KodikSearchFailure.NONE -> MoviePlaybackFailure.NO_PROVIDER_RESULTS
            }
            return@withContext MovieCatalogResult.Unavailable(failure)
        }
        if (searchResults.accepted.isEmpty()) {
            KLog.w(TAG, "Catalog rejected: ${searchResults.raw.size} provider results, no identity match (kp=${request.kinopoiskId}, imdb=${request.imdbId}, titles=$request.titles)")
            return@withContext MovieCatalogResult.Unavailable(MoviePlaybackFailure.NO_MATCHING_RESULTS)
        }
        // Kodik's `type` is unreliable, so the requested kind is a preference, not a filter:
        // keep anything playable and merely prefer rows matching the requested shape.
        val playable = searchResults.accepted.filter { candidate ->
            candidate.topLevelPlayerUrl != null || candidate.episodes.isNotEmpty()
        }
        if (playable.isEmpty()) {
            return@withContext MovieCatalogResult.Unavailable(MoviePlaybackFailure.NO_PLAYABLE_REFERENCES)
        }
        KLog.i(TAG, "Catalog: ${searchResults.raw.size} results, ${playable.size} accepted playable candidates")
        MovieCatalogResult.Available(playable)
    }

    /**
     * Kodik-only movie resolution. The ddbb fallback lives in the CALLER ([DdbbStreamResolver]),
     * which races it in parallel — running it here serially added its full latency on top of
     * Kodik's for every title Kodik could not serve.
     */
    suspend fun resolveMovie(request: MoviePlaybackRequest): MovieStreamResult = withContext(Dispatchers.IO) {
        when (val catalog = loadCatalog(request)) {
            is MovieCatalogResult.Unavailable -> MovieStreamResult.Unavailable(catalog.reason)
            is MovieCatalogResult.Available -> {
                val references = catalog.candidates.flatMap { candidate -> movieReferences(candidate).map { candidate to it } }
                val base = resolveReferences(references, null)
                if (base is MovieStreamResult.Success && catalog.candidates.size > 1) {
                    // Voiceover options for the player dropdown: each dub's own player link is kept
                    // raw and extracted lazily on switch, so startup stays fast.
                    val translations = catalog.candidates
                        .filter { !it.topLevelPlayerUrl.isNullOrBlank() }
                        .distinctBy { it.translationId ?: it.translationTitle ?: "default" }
                        .map { candidate ->
                            hd.kinoshka.app.data.model.FlatTranslation(
                                source = hd.kinoshka.app.data.model.AnimeSourceType.KODIK,
                                translationId = candidate.translationId ?: candidate.translationTitle ?: "default",
                                title = candidate.translationTitle ?: "Озвучка ${candidate.translationId ?: "default"}",
                                episodes = listOf(
                                    hd.kinoshka.app.data.model.AnimeEpisode(
                                        number = 1,
                                        title = candidate.translationTitle,
                                        link = candidate.topLevelPlayerUrl
                                    )
                                )
                            )
                        }
                    base.copy(translations = translations)
                } else base
            }
        }
    }

    suspend fun resolveEpisode(
        request: MoviePlaybackRequest,
        episode: MovieEpisodeRef,
        candidates: List<KodikMovieCandidate>? = null,
        translationId: String? = null
    ): MovieStreamResult = withContext(Dispatchers.IO) {
        val available0 = candidates ?: when (val catalog = loadCatalog(request)) {
            is MovieCatalogResult.Available -> catalog.candidates
            is MovieCatalogResult.Unavailable -> return@withContext MovieStreamResult.Unavailable(catalog.reason)
        }
        // Voiceover switching narrows the candidate pool to one dub before episode matching.
        val available = translationId?.let { trId -> available0.filter { it.translationId == trId }.ifEmpty { available0 } } ?: available0
        val references = available.flatMap { candidate ->
            candidate.episodes
                .filter { it.seasonNumber == episode.seasonNumber && it.episodeNumber == episode.episodeNumber }
                .map { candidate to it.playerUrl }
        }
        if (references.isNotEmpty()) {
            return@withContext resolveReferences(references, episode)
        }

        // Rows discovered via find-player carry only a whole-title player link (no season/episode
        // map). Resolving that link yields the provider's default episode — a functional start for
        // series that would otherwise fall straight back to the web player.
        val wholeTitleLinks = available.mapNotNull { it.topLevelPlayerUrl }
        if (wholeTitleLinks.isNotEmpty()) {
            KLog.w(TAG, "No episode refs for S${episode.seasonNumber}E${episode.episodeNumber}, resolving whole-title links")
            return@withContext resolveReferences(available.map { it to it.topLevelPlayerUrl!! }, episode)
        }
        resolveReferences(emptyList(), episode)
    }

    private data class SearchResults(
        val raw: List<JSONObject>,
        val accepted: List<KodikMovieCandidate>,
        val failure: AnimeStreamResolver.KodikSearchFailure = AnimeStreamResolver.KodikSearchFailure.NONE
    )

    private suspend fun search(request: MoviePlaybackRequest, budget: MovieSearchBudget): SearchResults {
        val allRaw = mutableListOf<JSONObject>()
        val allAccepted = mutableListOf<KodikMovieCandidate>()
        var failure = AnimeStreamResolver.KodikSearchFailure.NONE

        fun evaluate(
            result: AnimeStreamResolver.KodikMovieSearchResult,
            origin: KodikMovieParser.MatchOrigin
        ) {
            allRaw += result.items
            if (result.failure != AnimeStreamResolver.KodikSearchFailure.NONE) failure = result.failure
            allAccepted += accept(request, result.items, origin)
        }

        // Both ID lookups are authoritative, so run both — but CONCURRENTLY: they are independent,
        // and serially paying two full token×base cascades doubled the catalog latency for every
        // title the first lookup could not serve (live-action series like The Boys among them).
        // Each lookup is bounded by the per-lookup cap AND the shared deadline; the first batch
        // that yields accepted candidates cancels the other lookup so a hanging call cannot
        // delay an already usable movie.
        val idTimeoutMs = budget.capRemaining(ID_LOOKUP_TIMEOUT_MS)
        if (idTimeoutMs > 0) {
            val outcomes = Channel<Pair<AnimeStreamResolver.KodikMovieSearchResult, KodikMovieParser.MatchOrigin>>(Channel.UNLIMITED)
            coroutineScope {
                val jobs = buildList {
                    request.kinopoiskId?.takeIf { it > 0 }?.let { id ->
                        add(async {
                            val result = timedMovieLookup(idTimeoutMs) {
                                AnimeStreamResolver.kodikSearchMovieByKinopoiskId(id)
                            }
                            outcomes.trySend(result to KodikMovieParser.MatchOrigin.KINOPOISK_ID)
                        })
                    }
                    KodikMovieParser.normalizeImdb(request.imdbId)?.let { imdb ->
                        add(async {
                            val result = timedMovieLookup(idTimeoutMs) {
                                AnimeStreamResolver.kodikSearchMovieByImdbId(imdb)
                            }
                            outcomes.trySend(result to KodikMovieParser.MatchOrigin.IMDB_ID)
                        })
                    }
                }
                try {
                    for (i in jobs.indices) {
                        val outcome = withTimeoutOrNull(budget.remainingMs().coerceAtLeast(1L)) {
                            outcomes.receive()
                        } ?: break
                        evaluate(outcome.first, outcome.second)
                        if (allAccepted.isNotEmpty()) break
                    }
                } finally {
                    jobs.forEach { it.cancel() }
                    outcomes.close()
                }
            }
        }
        // Title queries are heuristic and cost one request each: only spend them when the
        // authoritative lookups produced nothing, cap the variants and stop as soon as one
        // returns an accepted row. The ddbb race covers titles Kodik's fuzzy search would
        // only find deep into the list anyway.
        if (allAccepted.isEmpty()) {
            for (title in request.titles.distinctBy(KodikMovieParser::normalizeTitle).take(3)) {
                if (allAccepted.isNotEmpty()) break
                if (!budget.canStartFallback(TITLE_MIN_REMAINING_MS)) break
                val timeoutMs = budget.capRemaining(TITLE_LOOKUP_TIMEOUT_MS)
                if (timeoutMs <= 0) break
                evaluate(
                    timedMovieLookup(timeoutMs) {
                        AnimeStreamResolver.kodikSearchMovieByTitle(title)
                    },
                    KodikMovieParser.MatchOrigin.TITLE
                )
            }
        }
        // Last resort: kodik.info/find-player consults Kodik's site DB directly and serves rows
        // the public API hides (some live-action series index under ids the API search never
        // returns). The scraped player link is trusted — the provider itself joined it to our id.
        // Skip it when the remaining deadline cannot cover at least one short site round-trip.
        if (allAccepted.isEmpty() && budget.canStartFallback(FIND_PLAYER_MIN_REMAINING_MS)) {
            request.kinopoiskId?.takeIf { it > 0 }?.let { kpId ->
                val timeoutMs = budget.capRemaining(FIND_PLAYER_TIMEOUT_MS)
                if (timeoutMs > 0) {
                    val found = try {
                        withTimeoutOrNull(timeoutMs) {
                            AnimeStreamResolver.kodikFindPlayerByExternalId("kinopoisk_id", kpId)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        null
                    }
                    if (found != null) {
                        evaluate(
                            AnimeStreamResolver.KodikMovieSearchResult(
                                items = listOf(found),
                                failure = AnimeStreamResolver.KodikSearchFailure.NONE
                            ),
                            KodikMovieParser.MatchOrigin.KINOPOISK_ID
                        )
                    }
                }
            }
        }
        KLog.d(
            TAG,
            "search done in ${budget.elapsedMs()}ms raw=${allRaw.size} accepted=${allAccepted.size} failure=$failure"
        )
        // rank() applies distinctBy(candidateKey), so merging batches cannot duplicate references.
        return SearchResults(allRaw, KodikMovieParser.rank(request, allAccepted), failure)
    }

    private suspend fun timedMovieLookup(
        timeoutMs: Long,
        block: suspend () -> AnimeStreamResolver.KodikMovieSearchResult
    ): AnimeStreamResolver.KodikMovieSearchResult = try {
        withTimeoutOrNull(timeoutMs) { block() }
            ?: AnimeStreamResolver.KodikMovieSearchResult(
                failure = AnimeStreamResolver.KodikSearchFailure.NETWORK
            )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        AnimeStreamResolver.KodikMovieSearchResult(
            failure = AnimeStreamResolver.KodikSearchFailure.NETWORK
        )
    }

    private fun accept(
        request: MoviePlaybackRequest,
        raw: List<JSONObject>,
        origin: KodikMovieParser.MatchOrigin
    ): List<KodikMovieCandidate> =
        KodikMovieParser.acceptedCandidates(request, KodikMovieParser.parseCandidates(raw), origin)

    // A film is sometimes published as a single-episode "serial" row with no top-level link.
    // Fall back to its episode links so such rows remain playable as a movie.
    private fun movieReferences(candidate: KodikMovieCandidate): List<String> =
        (listOfNotNull(candidate.topLevelPlayerUrl) + candidate.episodes.map { it.playerUrl }).distinct()

    /**
     * Резолв одного даба фильма по его сырым player-url (Kodik HLS-извлечение по очереди,
     * первый живой побеждает). Публичный для кино-пикера и очереди скачивания: оба
     * резолвят конкретный даб, а не весь каталог.
     */
    suspend fun resolveMovieUrls(urls: List<String>): AnimeMediaStream? = withContext(Dispatchers.IO) {
        for (raw in urls) {
            val qualities = runCatching {
                AnimeStreamResolver.resolveKodikHls(AnimeStreamResolver.absoluteKodikUrl(raw))
            }.onFailure {
                KLog.w(TAG, "Movie dub url extraction failed: ${it.javaClass.simpleName}")
            }.getOrDefault(emptyMap())
            if (qualities.isNotEmpty()) {
                val bestKey = QUALITY_PREFERENCE_DESC.firstOrNull { qualities.containsKey(it) } ?: qualities.keys.first()
                KLog.i(TAG, "Resolved movie dub url at $bestKey")
                return@withContext AnimeMediaStream(
                    url = qualities.getValue(bestKey),
                    qualities = qualities,
                    headers = AnimeStreamResolver.kodikPlaybackHeaders(),
                    quality = bestKey
                )
            }
        }
        null
    }

    private suspend fun resolveReferences(
        references: List<Pair<KodikMovieCandidate, String>>,
        episode: MovieEpisodeRef?
    ): MovieStreamResult {
        if (references.isEmpty()) return MovieStreamResult.Unavailable(MoviePlaybackFailure.NO_PLAYABLE_REFERENCES)
        references.forEachIndexed { index, (_, playerUrl) ->
            // Alloha's link is a protected player page, not a Kodik HLS url. Boot it in the
            // headless browser (iframe wrapper + alloha.tv referer) and use the captured stream.
            if (AllohaApi.isAllohaIframe(playerUrl)) {
                val harvested = DdbbStreamResolver.resolveAllohaIframe(playerUrl)
                if (harvested != null) {
                    KLog.i(TAG, "Resolved Alloha candidate ${index + 1}/${references.size}")
                    return MovieStreamResult.Success(harvested, episode)
                }
                return@forEachIndexed
            }
            val qualities = runCatching {
                AnimeStreamResolver.resolveKodikHls(AnimeStreamResolver.absoluteKodikUrl(playerUrl))
            }.onFailure {
                KLog.w(TAG, "Candidate ${index + 1} extraction failed: ${it.javaClass.simpleName}")
            }.getOrDefault(emptyMap())
            if (qualities.isNotEmpty()) {
                // Max quality first (shared ladder constant), then a deterministic walk so
                // unknown variants still resolve instead of depending on map insertion order.
                val bestKey = QUALITY_PREFERENCE_DESC.firstOrNull { qualities.containsKey(it) } ?: qualities.keys.first()
                val url = qualities.getValue(bestKey)
                KLog.i(TAG, "Resolved candidate ${index + 1}/${references.size} at $bestKey")
                return MovieStreamResult.Success(
                    AnimeMediaStream(
                        url = url,
                        qualities = qualities,
                        headers = AnimeStreamResolver.kodikPlaybackHeaders(),
                        quality = bestKey
                    ),
                    episode
                )
            }
        }
        return MovieStreamResult.Unavailable(MoviePlaybackFailure.STREAM_EXTRACTION_FAILED)
    }
}

/**
 * Общий дедлайн для этапов кино-поиска. Чистый helper (инжектируемые часы), чтобы
 * тесты могли проверять остаток бюджета и гейты fallback-эвристик без сети.
 */
class MovieSearchBudget(
    totalMs: Long,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val startedAtMs = nowMs()
    private val deadlineAtMs = startedAtMs + totalMs.coerceAtLeast(0L)

    fun elapsedMs(): Long = (nowMs() - startedAtMs).coerceAtLeast(0L)

    fun remainingMs(): Long = (deadlineAtMs - nowMs()).coerceAtLeast(0L)

    /** Хватает ли оставшегося времени, чтобы начинать ещё один запрос/эвристику. */
    fun canStartFallback(minRemainingMs: Long): Boolean {
        val remaining = remainingMs()
        return remaining > 0L && remaining >= minRemainingMs.coerceAtLeast(0L)
    }

    /** Остаток, ограниченный сверху per-stage таймаутом. */
    fun capRemaining(maxMs: Long): Long = minOf(remainingMs(), maxMs.coerceAtLeast(0L))
}
