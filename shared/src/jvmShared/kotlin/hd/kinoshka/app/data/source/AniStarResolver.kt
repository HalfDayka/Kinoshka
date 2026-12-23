package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Резолвер каталога AniStar — общий для аниме-пикера (AnimeStreamResolver) и хентай-щитка
 * (HentaiStreamResolver, провайдер ANISTAR).
 *
 * Статья (DLE; поиск ?do=search&subaction=search&story=…) встраивает плеер iframe-ом
 * /test/player2/videoas_p2p_new.php?id=N&hash=H, чей скрипт — JS-массив
 * var playlst=[{title:"Серия N", files:[{title:"360"|"720", file:HLS}], files_mp4:[… прогрессивные MP4]}].
 * Предпочтение — files_mp4 (sfhd.an-media.org, подпись живёт ~сутки); HLS-варианты
 * (sf2/sfv.an-media.org) идут фолбэком. Весь CDN требует Referer страницы AniStar —
 * без него 403, поэтому ссылки играются только вместе с [streamHeaders].
 *
 * Адрес сайта мигрирует при блокировках; актуальный публикуется на
 * https://anistar2.ew.r.appspot.com/ (страница «актуальный адрес»), откуда он
 * вытаскивается регэкспом и кэшируется.
 */
object AniStarResolver {
    private const val TAG = "AniStarResolver"

    private const val DEFAULT_BASE = "https://v1.astar.pw"
    private const val ADDRESS_PAGE = "https://anistar2.ew.r.appspot.com/"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    /** Подписанные ссылки живут ~сутки, HLS-токены меньше — кэш короче их жизни. */
    private const val EPISODES_TTL_MS = 30 * 60 * 1000L

    /** Как часто перечитывать страницу актуального адреса (см. refreshBase). */
    private const val ADDRESS_CHECK_TTL_MS = 10 * 60 * 1000L

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Короткий клиент новых площадок: зависший кандидат не должен съедать бюджет серии. */
    private val platformClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Кандидат нового плеера: площадка (site) и нормализованный URL. */
    data class NewPlayerCandidate(
        val site: String,
        val url: String,
    )

    /** Серия нового плеера (/playlist_anistar2.php): номер, подпись и кандидаты площадок. */
    data class NewPlayerEpisode(
        val number: Int,
        val label: String,
        val candidates: List<NewPlayerCandidate>,
    )

    /** Серия из скрытого Kodik-плеера (serial-страница). */
    data class KodikEpisode(
        val number: Int,
        val label: String,
        val id: String,
        val hash: String,
    )

    /** Заголовок и список серий Kodik serial-страницы. */
    data class KodikSerial(
        val title: String?,
        val episodes: List<KodikEpisode>,
    )

    /** Одна серия: номер и карта «360p/720p → прямая ссылка» (MP4 приоритетнее HLS). */
    data class AniStarEpisode(
        val number: Int,
        val label: String,
        val qualities: Map<String, String>
    ) {
        val bestQuality: String? get() = qualities.keys.maxByOrNull { qualityRankOf(it) }
        val bestUrl: String? get() = bestQuality?.let { qualities[it] }
    }

    @Volatile private var cachedBase: String? = null
    @Volatile private var addressCheckedAtMs = 0L
    private val catalogCache = ConcurrentHashMap<String, Pair<Long, AniStarCatalog>>()

    /** The article that produced [episodes]; encoded into the picker's translationId so
     *  playback opens exactly the same article instead of searching (and possibly matching
     *  a different season) again. */
    data class AniStarCatalog(
        val articlePath: String,
        val episodes: List<AniStarEpisode>,
    )

    /** Заголовки для проигрывания ссылок an-media.org (Referer обязателен, иначе 403). */
    fun streamHeaders(): Map<String, String> = headersForBase(currentBaseKey())

    fun headersForBase(base: String): Map<String, String> =
        mapOf("User-Agent" to USER_AGENT, "Referer" to "$base/")

    /**
     * Проверка живости для экрана «Источники»: отвечает ли сам сайт (главная, HTTP 200).
     * Полный поиск тайтла для пробы не годится — отсутствие статьи («Наруто» в каталоге
     * может не быть) не означает мёртвый источник, а резолв при этом работает.
     */
    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        if (pingBase(currentBaseKey())) return@withContext true
        if (refreshBase()) pingBase(currentBaseKey()) else false
    }

    private fun pingBase(base: String): Boolean {
        val body = httpGet("$base/", referer = null) ?: return false
        return body.isNotBlank()
    }

    private fun currentBaseKey(): String = cachedBase ?: DEFAULT_BASE

    /**
     * Эпизоды тайтла по списку поисковых запросов (ромадзи / русский / транслит / алиасы).
     * null — статья не найдена или плеер не распарсился. Результат кэшируется.
     */
    suspend fun findEpisodes(queries: List<String>): List<AniStarEpisode>? =
        findCatalog(queries)?.episodes

    suspend fun findCatalog(
        queries: List<String>,
        guardTitle: String? = null,
    ): AniStarCatalog? =
        withContext(Dispatchers.IO) {
            val attempts = queries.filter { it.isNotBlank() }.distinct().take(6)
            if (attempts.isEmpty()) return@withContext null
            val cacheKey = attempts.joinToString("|").lowercase()
            catalogCache[cacheKey]?.let { (at, cached) ->
                if (System.currentTimeMillis() - at < EPISODES_TTL_MS) return@withContext cached
                catalogCache.remove(cacheKey)
            }

            // Обновляем адрес ДО первого поиска (не чаще раза в 10 минут): закешированный
            // хост мог умереть, а один таймаут съедает весь бюджет inline-резолва в ленте.
            refreshBase()
            var catalog = runCatching {
                findCatalogInternal(attempts, currentBaseKey(), guardTitle)
            }.getOrNull()
            // Если поиск всё же не удался — пробуем ещё раз после обновления адреса.
            if (catalog == null && refreshBase()) {
                catalog = runCatching {
                    findCatalogInternal(attempts, currentBaseKey(), guardTitle)
                }.getOrNull()
            }
            if (catalog != null) {
                val now = System.currentTimeMillis()
                catalogCache[cacheKey] = now to catalog
                catalogCache["article|${catalog.articlePath}".lowercase()] = now to catalog
            }
            catalog
        }

    /** Resolve an article that the picker already matched; used by playback. */
    suspend fun findCatalogByArticle(articlePath: String): AniStarCatalog? =
        withContext(Dispatchers.IO) {
            val clean = articlePath.trim().takeIf { it.startsWith("/") } ?: return@withContext null
            val cacheKey = "article|$clean".lowercase()
            catalogCache[cacheKey]?.let { (at, cached) ->
                if (System.currentTimeMillis() - at < EPISODES_TTL_MS) return@withContext cached
                catalogCache.remove(cacheKey)
            }
            val base = currentBaseKey()
            val catalog = runCatching { parseArticle(base, clean) }.getOrNull() ?: return@withContext null
            catalogCache[cacheKey] = System.currentTimeMillis() to catalog
            catalog
        }

    /** Markers of spin-offs/specials that should not win a query for the base series. */
    private val SPINOFF_MARKER = Regex(
        """(?iu)(?<![\p{L}\p{N}])(?:реквием|requiem|rekviem|chronicle|хроника|манга|manga|""" +
            """specials?|ova|oad|спешл[а-я]*|спецвыпуск[а-я]*|ова|recap|клип|""" +
            """финал|final|junior\s+high|chuugakkou|спин-офф|spin-off|shippu+den|[шс]ип+у+ден|""" +
            """(?:[2-9]|\d{2,})(?:-?[йи])?\s*сезон[а-я]*|сезон[а-я]*\s*(?:[2-9]|\d{2,})|""" +
            """season\s*(?:[2-9]|\d{2,})|(?:[2-9]|\d{2,})(?:nd|rd|th)?\s+season|""" +
            """movies?|films?|фильм[а-я]*|alternative|альтернатив[а-я]*)(?![\p{L}\p{N}])"""
    )

    private fun isSpinoffLabel(label: String): Boolean = SPINOFF_MARKER.containsMatchIn(label)

    /** Явный сезонный тег каталога AniStar в квадратных скобках: [ТВ-1], [ТВ-2], [TV-1]. */
    private val BRACKETED_TV_TAG = Regex(
        """\[\s*(?:[Тт][Вв]|[Tt][Vv])\s*[-–—]?\s*\d+\s*]"""
    )

    private suspend fun findCatalogInternal(
        attempts: List<String>,
        base: String,
        requestedTitle: String? = null,
    ): AniStarCatalog? {
        val guardTitle = requestedTitle ?: attempts.firstOrNull()
        val ordered = collectRankedArticles(attempts, guardTitle) { query ->
            searchArticles(base, query)
        }
        for (candidate in selectCandidateArticles(ordered)) {
            KLog.i(TAG, "anistar trying score=${candidate.score} \"${candidate.article.label}\" (${candidate.article.path})")
            val catalog = parseArticle(base, candidate.article.path, guardTitle) ?: continue
            if (catalog.episodes.isNotEmpty()) return catalog
        }
        return null
    }

    /**
     * Only the best-scoring articles are tried (up to 6): a failed player on the top article
     * must not fall back to a lower-scoring spin-off/sequel/film. Equal-score ties stay.
     */
    fun selectCandidateArticles(ordered: List<ScoredArticle>): List<ScoredArticle> {
        val top = ordered.firstOrNull() ?: return emptyList()
        return ordered.take(6).takeWhile { it.score == top.score }
    }

    /**
     * Runs the search cascade over [attempts], scores every article against every query
     * (spin-offs are skipped unless the query itself asks for one) and returns candidates
     * best-first. Once a Latin/romaji query produced candidates, pure-Cyrillic DLE queries
     * are skipped: the alias is authoritative and the Cyrillic DLE search is very slow.
     * [search] is injected so the selection logic stays testable offline.
     */
    fun collectRankedArticles(
        attempts: List<String>,
        requestedTitle: String? = null,
        search: (String) -> List<Article>,
    ): List<ScoredArticle> {
        // Derived queries must not downgrade a special/sequel to its base season.
        val guardTitle = requestedTitle ?: attempts.firstOrNull()
        val byPath = LinkedHashMap<String, ScoredArticle>()
        var latinCandidateSeen = false
        for (query in attempts) {
            val isLatinQuery = query.any { it in 'A'..'Z' || it in 'a'..'z' }
            // Once a romaji/English alias produced candidates, do not also spend 25s on a
            // Cyrillic DLE query. The alias is authoritative and the original is only needed
            // when the Latin query returned nothing.
            if (!isLatinQuery && latinCandidateSeen) {
                KLog.i(TAG, "anistar skip slow cyrillic query \"$query\" (latin alias matched)")
                continue
            }
            val articles = runCatching { search(query) }
                .onFailure { KLog.w(TAG, "search failed for \"$query\": ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
            KLog.i(TAG, "anistar \"$query\" -> ${articles.size} articles")
            for (article in articles) {
                // Score against every query: an exact romaji alias ("Shingeki no Kyojin")
                // must outrank a weak Russian prefix match on a one-episode spin-off
                // ("Атака титанов: Реквием").
                val view = TitleMatching.CandidateView(
                    article.path,
                    "${article.label} ${TitleMatching.slugWords(article.path)}"
                )
                val matched = TitleMatching.matchScore(view, query, guardTitle)
                if (matched < 0) continue
                if (isSpinoffLabel(article.label) && !isSpinoffLabel(query)) {
                    KLog.i(TAG, "anistar skip spin-off \"${article.label}\" for \"$query\"")
                    continue
                }
                val score = if (BRACKETED_TV_TAG.containsMatchIn(article.label)) matched + 12 else matched
                val previous = byPath[article.path]
                if (previous == null || score > previous.score) {
                    byPath[article.path] = ScoredArticle(article, score)
                }
            }
            if (isLatinQuery && byPath.isNotEmpty()) latinCandidateSeen = true
        }
        return byPath.values.sortedByDescending { it.score }
    }

    private suspend fun parseArticle(
        base: String,
        articlePath: String,
        guardTitle: String? = null,
    ): AniStarCatalog? {
        val articleUrl = base + articlePath
        val articleBody = httpGetSanitized(articleUrl, referer = "$base/", client = httpClient) ?: return null
        val newPlayerPath = extractNewPlayerPath(articleBody)
        val oldPlayerPath = extractPlayerPath(articleBody)
        val kodikRef = parseKodikPlayerRef(articleBody)

        if (newPlayerPath != null) {
            val newCatalog = resolveNewPlayerCatalog(base, articlePath, newPlayerPath, articleUrl)
            if (newCatalog != null && isCatalogCompatible(newCatalog.episodes, guardTitle)) {
                return newCatalog
            }
            KLog.i(TAG, "anistar article $articlePath new player unusable, trying fallbacks")
        }

        if (oldPlayerPath != null) {
            val playerBody = httpGetSanitized(base + oldPlayerPath, referer = articleUrl, client = httpClient)
            val episodes = playerBody?.let { parsePlaylistPage(it, base) }
            if (!episodes.isNullOrEmpty()) {
                if (isCatalogCompatible(episodes, guardTitle)) {
                    return AniStarCatalog(articlePath, episodes)
                }
                KLog.i(TAG, "anistar article $articlePath old player incompatible with guard")
            } else {
                KLog.i(TAG, "anistar article $articlePath old player empty")
            }
        }

        if (kodikRef != null) {
            val kodikEpisodes = resolveKodikEpisodes(kodikRef, articleUrl, guardTitle)
            if (!kodikEpisodes.isNullOrEmpty()) {
                if (isCatalogCompatible(kodikEpisodes, guardTitle)) {
                    return AniStarCatalog(articlePath, kodikEpisodes)
                }
                KLog.i(TAG, "anistar article $articlePath kodik incompatible with guard")
            }
        }

        if (newPlayerPath == null && oldPlayerPath == null && kodikRef == null) {
            KLog.i(TAG, "article $articlePath has no supported player")
        }
        return null
    }

    /**
     * Пригодность каталога запросу по виду. Фильмовый каталог (все подписи серий —
     * «Фильм»/Movie/Film) не подходит немо-фильмовому guard (обычно kind == null),
     * а многосерийный ТВ-каталог не подходит запросу с явным kind == "movie".
     * guardTitle == null — проверка не требуется (например, открытие статьи по пути).
     */
    fun isCatalogCompatible(episodes: List<AniStarEpisode>, guardTitle: String?): Boolean {
        if (episodes.isEmpty()) return false
        if (guardTitle == null) return true
        val guardKind = guardKindOf(guardTitle)
        val movieCatalog = episodes.all { isMovieLikeLabel(it.label) }
        if (guardKind == "movie") return episodes.size <= 1
        return !movieCatalog
    }

    fun isCatalogCompatible(catalog: AniStarCatalog, guardTitle: String?): Boolean =
        isCatalogCompatible(catalog.episodes, guardTitle)

    private fun guardKindOf(guardTitle: String?): String? {
        if (guardTitle == null) return null
        val parsed = TitleMatching.parseSeasonKindRaw(guardTitle).kind
        if (parsed != null) return parsed
        // normalizeTitle() транслитерирует кириллицу, поэтому «Фильм» русским
        // регэкспом в TitleMatching не ловится — проверяем исходную строку.
        return if (isMovieLikeLabel(guardTitle)) "movie" else null
    }

    private fun isMovieLikeLabel(label: String): Boolean {
        val lower = label.lowercase()
        if (lower.contains("фильм")) return true
        return Regex("""\b(?:gekijouban|eiga|movies?|films?)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(label)
    }

    // ============================ новый плеер и площадки ============================

    private suspend fun resolveNewPlayerCatalog(
        base: String,
        articlePath: String,
        newPlayerPath: String,
        articleUrl: String,
    ): AniStarCatalog? {
        val playerUrl = base + newPlayerPath
        val playerBody = httpGetSanitized(playerUrl, referer = articleUrl)
        if (playerBody == null) {
            KLog.i(TAG, "anistar new player fetch failed path=$articlePath")
            return null
        }
        val groups = parseNewPlayerPage(playerBody, base)
        if (groups.isEmpty()) {
            KLog.i(TAG, "anistar new player has no episodes path=$articlePath")
            return null
        }
        val episodes = resolveNewPlayerEpisodes(groups, base)
        KLog.i(TAG, "anistar new player path=$articlePath resolved ${episodes.size}/${groups.size} episodes")
        return if (episodes.isEmpty()) null else AniStarCatalog(articlePath, episodes)
    }

    private suspend fun resolveNewPlayerEpisodes(
        groups: List<NewPlayerEpisode>,
        base: String,
    ): List<AniStarEpisode> = coroutineScope {
        val semaphore = Semaphore(6)
        groups.map { group ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    resolveNewPlayerEpisode(group, base)
                }
            }
        }.awaitAll().filterNotNull().sortedBy { it.number }
    }

    private suspend fun resolveNewPlayerEpisode(
        group: NewPlayerEpisode,
        base: String,
    ): AniStarEpisode? {
        for (candidate in orderNewPlayerCandidates(group.candidates)) {
            val priority = newPlayerCandidatePriority(candidate)
            if (priority >= 99) continue
            val qualities = when {
                priority == 0 -> mapOf("Auto" to candidate.url)
                candidate.site == "rutube" -> resolveRutubeCandidate(candidate.url)
                candidate.site == "sibnet" -> resolveSibnetCandidate(candidate.url)
                else -> emptyMap()
            }
            if (qualities.isNotEmpty()) {
                KLog.i(TAG, "anistar new player ep=${group.number} resolved via site=${candidate.site}")
                return AniStarEpisode(group.number, group.label, qualities)
            }
        }
        return null
    }

    /** Площадки, которые не резолвим без сети (мёртвые/закрытые/без no-login извлечения). */
    private val SKIPPED_NEW_PLAYER_SITES =
        setOf("myvi", "kiwi", "vk", "anistar", "youtube", "dailymotion")

    private val DIRECT_MEDIA_SUFFIX_REGEX =
        Regex("""\.(?:mp4|m3u8|webm|mpd)$""", RegexOption.IGNORE_CASE)

    private fun isDirectMediaUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#')
        return DIRECT_MEDIA_SUFFIX_REGEX.containsMatchIn(clean)
    }

    private fun newPlayerCandidatePriority(candidate: NewPlayerCandidate): Int {
        if (candidate.site in SKIPPED_NEW_PLAYER_SITES) return 99
        return when {
            isDirectMediaUrl(candidate.url) -> 0
            candidate.site == "rutube" -> 1
            candidate.site == "sibnet" -> 2
            else -> 99
        }
    }

    /** Порядок попыток: прямой файл (0), Rutube (1), Sibnet (2), остальные (99 — пропуск). */
    fun orderNewPlayerCandidates(candidates: List<NewPlayerCandidate>): List<NewPlayerCandidate> =
        candidates.distinctBy { it.url }.sortedBy { newPlayerCandidatePriority(it) }

    private suspend fun resolveRutubeCandidate(url: String): Map<String, String> {
        val id = extractRutubeId(url) ?: return emptyMap()
        val endpoint = "https://rutube.ru/api/play/options/$id/?no_404=true"
        val body = httpGetSanitized(
            url = endpoint,
            referer = "https://rutube.ru/video/$id/",
            headers = mapOf(
                "Accept" to "application/json",
                "Origin" to "https://rutube.ru",
            ),
        ) ?: return emptyMap()
        val m3u8 = parseRutubePlayOptions(body) ?: return emptyMap()
        KLog.i(TAG, "anistar rutube options ok path=${sanitizedUrl(endpoint)}")
        return mapOf("Auto" to m3u8)
    }

    private suspend fun resolveSibnetCandidate(url: String): Map<String, String> {
        val shellUrl = normalizeSibnetShellUrl(url) ?: return emptyMap()
        val html = httpGetSanitized(shellUrl, referer = "https://video.sibnet.ru/") ?: return emptyMap()
        val qualities = parseSibnetQualities(html) ?: return emptyMap()
        KLog.i(TAG, "anistar sibnet shell ok path=${sanitizedUrl(shellUrl)}")
        return qualities
    }

    private data class KodikPlayerRef(
        val host: String,
        val type: String,
        val id: String,
        val hash: String,
        val quality: String,
    ) {
        val url: String get() = "https://$host/$type/$id/$hash/$quality"
    }

    private val KODIK_PLAYER_URL_REGEX = Regex(
        """(?:https?:)?//(kodikplayer\.[a-z0-9.-]+)/(serial|video|seria)/([a-zA-Z0-9_-]+)/([a-zA-Z0-9_-]+)/(\d{3,4})p""",
        RegexOption.IGNORE_CASE
    )

    private fun parseKodikPlayerRef(articleBody: String): KodikPlayerRef? {
        val m = KODIK_PLAYER_URL_REGEX.find(articleBody) ?: return null
        return KodikPlayerRef(
            host = m.groupValues[1].lowercase(),
            type = m.groupValues[2].lowercase(),
            id = m.groupValues[3],
            hash = m.groupValues[4],
            quality = "${m.groupValues[5]}p",
        )
    }

    private suspend fun resolveKodikEpisodes(
        ref: KodikPlayerRef,
        articleUrl: String,
        guardTitle: String?,
    ): List<AniStarEpisode>? {
        val guardKind = guardKindOf(guardTitle)
        return when (ref.type) {
            "serial" -> {
                if (guardKind == "movie") {
                    KLog.i(TAG, "anistar kodik serial skipped: guard is movie")
                    null
                } else {
                    resolveKodikSerial(ref, articleUrl)
                }
            }
            "video" -> {
                if (guardKind == "tv") {
                    KLog.i(TAG, "anistar kodik video skipped: guard is tv")
                    null
                } else {
                    val qualities = resolveKodikSingle(ref.url)
                    if (qualities.isEmpty()) null else listOf(AniStarEpisode(1, "Фильм", qualities))
                }
            }
            "seria" -> {
                val qualities = resolveKodikSingle(ref.url)
                if (qualities.isEmpty()) null else listOf(AniStarEpisode(1, "Серия 1", qualities))
            }
            else -> null
        }
    }

    private suspend fun resolveKodikSingle(episodeUrl: String): Map<String, String> =
        try {
            AnimeStreamResolver.resolveKodikHls(episodeUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            KLog.w(TAG, "anistar kodik single failed: ${e.javaClass.simpleName}")
            emptyMap()
        }

    private suspend fun resolveKodikSerial(
        ref: KodikPlayerRef,
        articleUrl: String,
    ): List<AniStarEpisode>? {
        val html = httpGetSanitized(ref.url, referer = articleUrl) ?: return null
        val serial = parseKodikSerial(html)
        val episodes = serial.episodes
        if (episodes.isEmpty()) {
            KLog.i(TAG, "anistar kodik serial no episodes host=${ref.host}")
            return null
        }
        if (episodes.size > MAX_KODIK_FALLBACK_EPISODES) {
            KLog.i(TAG, "anistar kodik serial skipped: ${episodes.size} episodes > $MAX_KODIK_FALLBACK_EPISODES")
            return null
        }
        val resolved = coroutineScope {
            val semaphore = Semaphore(6)
            episodes.map { ep ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val episodeUrl = "https://${ref.host}/seria/${ep.id}/${ep.hash}/${ref.quality}"
                        val qualities = resolveKodikSingle(episodeUrl)
                        if (qualities.isEmpty()) null else AniStarEpisode(ep.number, ep.label, qualities)
                    }
                }
            }.awaitAll().filterNotNull().sortedBy { it.number }
        }
        KLog.i(TAG, "anistar kodik serial host=${ref.host} resolved=${resolved.size}/${episodes.size}")
        return resolved.ifEmpty { null }
    }

    private const val MAX_KODIK_FALLBACK_EPISODES = 80

    /**
     * Player iframe path embedded in an AniStar article. Prefers the p2p player (progressive
     * MP4) and falls back to the legacy videoas.php player; HTML `&amp;` becomes `&`.
     */
    fun extractPlayerPath(articleBody: String): String? =
        Regex("""/test/player2/videoas(?:_p2p_new)?\.php\?id=\d+&(?:amp;)?hash=[a-f0-9]+""")
            .findAll(articleBody)
            .map { it.value.replace("&amp;", "&") }
            .distinct()
            .let { paths -> paths.firstOrNull { it.contains("_p2p_new") } ?: paths.firstOrNull() }

    // ============================ новый плеер (чистые парсеры) ============================

    private fun decodeHtmlEntities(text: String): String =
        text.replace("&amp;", "&", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'")
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)

    /** Путь нового плеера /playlist_anistar2.php?link=… (relative/absolute, &amp; → &). */
    fun extractNewPlayerPath(articleBody: String): String? {
        val match = Regex("""/playlist_anistar2\.php\?[^"'\s<>]+""", RegexOption.IGNORE_CASE)
            .find(articleBody) ?: return null
        return match.value.replace("&amp;", "&", ignoreCase = true)
    }

    private fun siteFromHandler(handler: String): String {
        val h = handler.lowercase()
        return when {
            h.startsWith("rutube") -> "rutube"
            h.startsWith("sibnet") -> "sibnet"
            h.startsWith("myvi") -> "myvi"
            h.startsWith("kivi") || h.startsWith("kiwi") -> "kiwi"
            h.startsWith("anistar") -> "anistar"
            h.startsWith("dailymotion") -> "dailymotion"
            h.startsWith("youtube") || h.startsWith("tube") -> "youtube"
            h.startsWith("vk") -> "vk"
            h.startsWith("kodik") -> "kodik"
            else -> h
        }
    }

    private fun normalizeNewPlayerUrl(rawUrl: String, base: String): String? {
        val url = decodeHtmlEntities(rawUrl.trim())
        if (url.isEmpty()) return null
        val lower = url.lowercase()
        val resolved = when {
            url.startsWith("//") -> "https:$url"
            lower.startsWith("http://") || lower.startsWith("https://") -> url
            url.startsWith("/") -> base.trimEnd('/') + url
            Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""").containsMatchIn(url) -> return null
            else -> "https://$url"
        }
        return resolved.takeIf {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
    }

    private fun cleanPlayerLabel(raw: String): String {
        var text = decodeHtmlEntities(raw.replace(Regex("""<[^>]*>"""), " "))
            .replace('\u00A0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
        while (true) {
            val next = text
                .replace(Regex("""\s*\[[^\]]*]\s*$"""), "")
                .replace(Regex("""\s*\(\s*\d{3,4}\s*p?\s*\)\s*$""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (next == text) break
            text = next
        }
        return text
    }

    /**
     * Чистый разбор страницы /playlist_anistar2.php: span[onclick=play<site>('url', this)]
     * группируются по номеру серии (первые 1–3 цифры подписи; иначе — следующий номер).
     * Поддерживаются одинарные/двойные кавычки атрибута и URL, &amp;, пробелы и их отсутствие
     * между атрибутами, protocol-relative/relative URL и URL без схемы.
     */
    fun parseNewPlayerPage(body: String, base: String): List<NewPlayerEpisode> {
        if (body.isBlank()) return emptyList()
        val spanRegex = Regex("""<span\b([^>]*)>([\s\S]*?)</span\s*>""", RegexOption.IGNORE_CASE)
        val onclickRegex = Regex(
            """(?<![A-Za-z0-9_-])onclick\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
            RegexOption.IGNORE_CASE
        )
        val callRegex = Regex(
            """play([A-Za-z0-9_]+)\s*\(\s*(?:"([^"]*)"|'([^']*)')\s*,\s*this\s*\)""",
            RegexOption.IGNORE_CASE
        )
        val numberToLabel = LinkedHashMap<Int, String>()
        val numberToCandidates = LinkedHashMap<Int, MutableList<NewPlayerCandidate>>()
        var fallbackNumber = 1
        for (span in spanRegex.findAll(body)) {
            val attrs = span.groupValues[1]
            val onclickMatch = onclickRegex.find(attrs) ?: continue
            val rawOnclick = onclickMatch.groups[1]?.value
                ?: onclickMatch.groups[2]?.value
                ?: onclickMatch.groups[3]?.value
                ?: continue
            val call = callRegex.find(decodeHtmlEntities(rawOnclick)) ?: continue
            val handler = call.groupValues[1]
            val rawUrl = call.groups[2]?.value ?: call.groups[3]?.value ?: continue
            val url = normalizeNewPlayerUrl(rawUrl, base) ?: continue
            val site = siteFromHandler(handler)
            val label = cleanPlayerLabel(span.groupValues[2])
            val parsedNumber = Regex("""(\d{1,3})""").find(label)?.groupValues?.get(1)?.toIntOrNull()
            val number = parsedNumber ?: run {
                while (numberToLabel.containsKey(fallbackNumber)) fallbackNumber++
                fallbackNumber
            }
            if (!numberToLabel.containsKey(number)) {
                numberToLabel[number] = label.ifEmpty { "Серия $number" }
                numberToCandidates[number] = mutableListOf()
            }
            val candidates = numberToCandidates.getValue(number)
            if (candidates.none { it.url == url }) {
                candidates.add(NewPlayerCandidate(site, url))
            }
        }
        return numberToLabel.keys.sorted().map { number ->
            NewPlayerEpisode(
                number = number,
                label = numberToLabel.getValue(number),
                candidates = numberToCandidates.getValue(number).toList(),
            )
        }
    }

    /** Скрытый Kodik-плеер из статьи: //kodikplayer.* / (serial|video|seria) / id / hash / NNNp. */
    fun extractKodikPlayerUrl(articleBody: String): String? =
        parseKodikPlayerRef(articleBody)?.url

    private fun extractHtmlTitle(html: String): String? =
        Regex("""<title[^>]*>([\s\S]*?)</title\s*>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?.let { cleanHtmlText(it) }
            ?.takeIf { it.isNotEmpty() }

    private fun cleanHtmlText(raw: String): String =
        decodeHtmlEntities(raw.replace(Regex("""<[^>]*>"""), " "))
            .replace('\u00A0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun htmlAttr(attrs: String, name: String): String? {
        val regex = Regex(
            """(?:^|\s)${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
            RegexOption.IGNORE_CASE
        )
        val m = regex.find(attrs) ?: return null
        val raw = m.groups[1]?.value ?: m.groups[2]?.value ?: m.groups[3]?.value ?: return null
        return decodeHtmlEntities(raw)
    }

    private val KODIK_SERIAL_BOX_REGEX = Regex(
        """<div\b[^>]*class\s*=\s*(?:"[^"]*\bserial-series-box\b[^"]*"|'[^']*\bserial-series-box\b[^']*')[^>]*>""",
        RegexOption.IGNORE_CASE
    )

    private fun kodikDesktopSelectHtml(html: String): String? {
        val box = KODIK_SERIAL_BOX_REGEX.find(html) ?: return null
        val rest = html.substring(box.range.last + 1)
        val select = Regex("""<select\b[^>]*>([\s\S]*?)</select\s*>""", RegexOption.IGNORE_CASE)
            .find(rest) ?: return null
        return select.groupValues[1]
    }

    private fun parseKodikOptions(html: String): List<KodikEpisode> {
        val optionRegex = Regex("""<option\b([^>]*)>([\s\S]*?)</option\s*>""", RegexOption.IGNORE_CASE)
        val episodes = mutableListOf<KodikEpisode>()
        val seenIds = HashSet<String>()
        var index = 0
        for (m in optionRegex.findAll(html)) {
            val attrs = m.groupValues[1]
            val id = htmlAttr(attrs, "data-id")?.trim().orEmpty()
            val hash = htmlAttr(attrs, "data-hash")?.trim().orEmpty()
            if (id.isEmpty() || hash.isEmpty()) continue
            if (!seenIds.add(id)) continue
            val value = htmlAttr(attrs, "value")?.trim()
            val dataTitle = htmlAttr(attrs, "data-title")?.let { cleanHtmlText(it) }?.takeIf { it.isNotEmpty() }
            val inner = cleanHtmlText(m.groupValues[2]).takeIf { it.isNotEmpty() }
            val rawLabel = dataTitle ?: inner
            val number = value?.let { v -> Regex("""\d+""").find(v)?.value?.toIntOrNull() }
                ?: rawLabel?.let { l -> Regex("""(\d{1,3})""").find(l)?.groupValues?.get(1)?.toIntOrNull() }
                ?: (index + 1)
            val label = rawLabel ?: "Серия $number"
            episodes.add(KodikEpisode(number, label, id, hash))
            index++
        }
        return episodes
    }

    /** Заголовок и серии Kodik serial-страницы (первый .serial-series-box, иначе все options). */
    fun parseKodikSerial(html: String): KodikSerial {
        val title = extractHtmlTitle(html)
        val desktop = kodikDesktopSelectHtml(html)?.let { parseKodikOptions(it) }.orEmpty()
        val episodes = desktop.ifEmpty { parseKodikOptions(html) }
        return KodikSerial(title, episodes)
    }

    fun parseKodikSerialPage(html: String): List<KodikEpisode> = parseKodikSerial(html).episodes

    /** Rutube ID из video.rutube.ru/ID, /video/ID, /video/embed/ID, /play/embed/ID. */
    fun extractRutubeId(url: String): String? {
        val clean = decodeHtmlEntities(url.trim())
        if (clean.isEmpty()) return null
        val withScheme = when {
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("http://", ignoreCase = true) ||
                clean.startsWith("https://", ignoreCase = true) -> clean
            clean.startsWith("/") -> return null
            else -> "https://$clean"
        }
        val match = Regex(
            """^(https?)://([^/?#]+)(/[^?#]*)?(?:\?[^#]*)?(?:#.*)?$""",
            RegexOption.IGNORE_CASE
        ).matchEntire(withScheme) ?: return null
        val host = match.groupValues[2].lowercase().substringBefore(':')
        val labels = host.split('.')
        val isRutubeHost = labels.any { it == "rutube" } &&
            (host.endsWith(".ru") || host.endsWith(".invalid"))
        if (!isRutubeHost) return null
        val path = match.groupValues[3].trim('/').split('/').filter { it.isNotEmpty() }
        val id = when {
            path.size == 1 && host.startsWith("video.") -> path[0]
            path.size >= 2 && path[0] == "embed" -> path[1]
            path.size >= 3 && path[0] == "video" && path[1] == "embed" -> path[2]
            path.size >= 2 && path[0] == "video" && path[1] != "embed" && path[1] != "private" -> path[1]
            path.size >= 3 && path[0] == "play" && path[1] == "embed" -> path[2]
            else -> null
        } ?: return null
        return id.takeIf { Regex("""^[A-Za-z0-9_-]+$""").matches(it) }
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    /** m3u8 из Rutube API play/options: video_balancer.m3u8, иначе default; acl_access.allowed != false. */
    fun parseRutubePlayOptions(json: String): String? {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val acl = obj.opt("acl_access")
        if (acl is Boolean && !acl) return null
        if (acl is JSONObject && acl.has("allowed") && !acl.optBoolean("allowed", true)) return null
        val balancer = obj.optJSONObject("video_balancer")
        val balancerUrl = if (balancer != null && !balancer.isNull("m3u8")) {
            balancer.optString("m3u8", "").trim().takeIf { isHttpUrl(it) }
        } else null
        if (balancerUrl != null) return balancerUrl
        val defaultUrl = if (!obj.isNull("default")) obj.optString("default", "").trim() else ""
        return defaultUrl.takeIf { isHttpUrl(it) }
    }

    /** Sibnet shell URL: // → https, shell.swf → shell.php, только shell с videoid. */
    fun normalizeSibnetShellUrl(url: String): String? {
        var clean = decodeHtmlEntities(url.trim())
        if (clean.isEmpty()) return null
        clean = when {
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("http://", ignoreCase = true) ||
                clean.startsWith("https://", ignoreCase = true) -> clean
            clean.startsWith("/") -> return null
            else -> "https://$clean"
        }
        val match = Regex(
            """^(https?)://([^/?#]+)(/[^?#]*)?(?:\?([^#]*))?(?:#.*)?$""",
            RegexOption.IGNORE_CASE
        ).matchEntire(clean) ?: return null
        val scheme = match.groupValues[1].lowercase()
        val host = match.groupValues[2].lowercase().substringBefore(':')
        val labels = host.split('.')
        val isSibnetHost = labels.any { it == "sibnet" } &&
            (host.endsWith(".ru") || host.endsWith(".invalid"))
        if (!isSibnetHost) return null
        val path = match.groupValues[3]
        val query = match.groupValues[4]
        if (path.isEmpty() || query.isEmpty()) return null
        val isSwf = path.equals("/shell.swf", ignoreCase = true)
        val isPhp = path.equals("/shell.php", ignoreCase = true)
        if (!isSwf && !isPhp) return null
        if (!Regex("""(?:^|&)videoid=[^&]+""").containsMatchIn(query)) return null
        val normalizedPath = if (isSwf) "/shell.php" else path
        return "$scheme://$host$normalizedPath?$query"
    }

    /** Чистый разбор Sibnet shell-страницы в карту качеств (Auto → прямой файл). */
    fun parseSibnetQualities(html: String): Map<String, String>? {
        val resolved = SmarthardApi.parseSibnetHtml(html) ?: return null
        val url = resolved.url.trim()
        if (!isHttpUrl(url)) return null
        return mapOf("Auto" to url)
    }

    /**
     * Extracts the current AniStar host from the address-stub page. Only full http(s) URLs
     * count: the old broad regex took the first "AniStar" word from the page title and tried
     * https://anistar as the API host. appspot/service URLs are ignored; v* mirrors win.
     */
    fun extractBaseHostFromAddressPage(body: String): String? {
        val hosts = Regex("""https?://([a-z0-9.-]+)""", RegexOption.IGNORE_CASE)
            .findAll(body)
            .map { it.groupValues[1].lowercase().trimEnd('.') }
            .filter { it.contains("astar.", ignoreCase = true) && !it.contains("appspot") }
            .distinct()
            .toList()
        return hosts.firstOrNull { it.startsWith("v") } ?: hosts.firstOrNull()
    }

    /**
     * Страница-заглушка с актуальным адресом. true — адрес реально сменился
     * (иначе повторять поиск с тем же хостом бессмысленно). Проверяется не чаще
     * раза в 10 минут: тайтлов вне каталога AniStar много, и без троттлинга каждый
     * промах платил лишним запросом к appspot.
     */
    private fun refreshBase(): Boolean {
        val now = System.currentTimeMillis()
        if (now - addressCheckedAtMs < ADDRESS_CHECK_TTL_MS) return false
        addressCheckedAtMs = now
        val body = httpGet(ADDRESS_PAGE) ?: run {
            KLog.w(TAG, "address page unreachable")
            return false
        }
        val host = extractBaseHostFromAddressPage(body)
            ?: run { KLog.w(TAG, "no astar address on the address page"); return false }
        val base = "https://$host"
        if (base == currentBaseKey()) return false
        KLog.i(TAG, "anistar moved: ${currentBaseKey()} -> $base")
        cachedBase = base
        catalogCache.clear()
        return true
    }

    // ============================ разбор страниц ============================

    data class Article(val path: String, val label: String)

    data class ScoredArticle(val article: Article, val score: Int)

    /** AniStar's DLE is Windows-1251; UTF-8 percent-encoding silently returns zero results. */
    fun encodeSearchQuery(query: String): String {
        val bytes = runCatching { query.toByteArray(charset("windows-1251")) }
            .getOrElse { query.toByteArray(Charsets.UTF_8) }
        val hex = "0123456789ABCDEF"
        val out = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            val c = value.toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
                c == '-' || c == '_' || c == '.' || c == '~'
            ) {
                out.append(c)
            } else {
                out.append('%').append(hex[value ushr 4]).append(hex[value and 0x0F])
            }
        }
        return out.toString()
    }

    /** Статьи лежат в корне: /<id>-<slug>.html (без категории, в отличие от allhentai). */
    private fun searchArticles(base: String, query: String): List<Article> {
        val url = "$base/index.php?do=search&subaction=search&story=${encodeSearchQuery(query)}"
        val body = httpGet(url, referer = "$base/") ?: return emptyList()
        return parseSearchArticles(body)
    }

    /** Parses search-result HTML into article paths with cleaned anchor labels. */
    fun parseSearchArticles(body: String): List<Article> =
        Regex(
            """<a[^>]+href="(?:https?://[a-z0-9.-]+)?/(\d{2,6}-[a-z0-9_-]+\.html)"[^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
            .findAll(body)
            .mapNotNull { m ->
                val path = "/${m.groupValues[1]}"
                // Use the anchor text, not the slug: it carries "[ТВ-2]" / "2 сезон" and the
                // episode count, which lets TitleMatching reject a same-name sequel.
                val label = m.groupValues[2]
                    .replace(Regex("""<[^>]+>"""), " ")
                    .replace("&nbsp;", " ")
                    .replace("&amp;", "&")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                if (label.isBlank() || label.equals("Смотреть", ignoreCase = true)) return@mapNotNull null
                Article(path, label)
            }
            .distinctBy { it.path }
            .toList()

    /**
     * var playlst=[{title:"Серия N", media_id:"…", files:[{title:"360",file:HLS},…],
     * files_mp4:[{title:"720",file:MP4},…]}, …] — элементы режутся по паре
     * title+media_id: внутренние {title:"360", file:…} media_id не имеют и в сплиттинг
     * не попадают, иначе чанк серии обрывался бы до её массивов файлов.
     *
     * Легаси-плеер (videoas.php) вместо массивов держит file:"/test/player2/playlist_hls.php?360=…&720=…":
     * обёртка — master-HLS, но её 720-вариант по мёртвому токену роняет выбор ffmpeg,
     * поэтому декодируем только живой статичный 360 (sf2, Referer-зависимый).
     */
    fun parsePlaylistPage(body: String, base: String): List<AniStarEpisode>? {
        AniStarNative.episodes(body, base)?.let { return mergeEpisodeVariants(it) }

        if (!body.contains("playlst")) return null
        val starts = Regex("""\{\s*title:"([^"]+)"\s*,\s*media_id:""").findAll(body).toList()
        if (starts.isEmpty()) return null
        val episodes = mutableListOf<AniStarEpisode>()
        for ((index, start) in starts.withIndex()) {
            val end = starts.getOrNull(index + 1)?.range?.first ?: body.length
            val chunk = body.substring(start.range.first, end)
            val qualities = linkedMapOf<String, String>()
            parseFileArray(chunk, "files_mp4").forEach { (q, u) -> if (u.startsWith("http")) qualities.putIfAbsent(q, u) }
            parseFileArray(chunk, "files").forEach { (q, u) -> if (u.startsWith("http")) qualities.putIfAbsent(q, u) }
            if (qualities.isEmpty()) {
                val raw = Regex("""\bfile:"([^"]+)"""").find(chunk)?.groupValues?.get(1)?.trim() ?: continue
                val decoded360 = Regex("""[?&]360=([^&"]+)""").find(raw)?.groupValues?.get(1)
                    ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                when {
                    decoded360 != null && decoded360.startsWith("http") -> qualities["360p"] = decoded360
                    raw.startsWith("http") -> qualities["Auto"] = raw
                    raw.startsWith("/") -> qualities["Auto"] = base + raw
                    else -> continue
                }
            }
            val label = start.groupValues[1].trim()
            val number = Regex("""(\d{1,3})""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: (episodes.size + 1)
            episodes.add(AniStarEpisode(number = number, label = label, qualities = qualities))
        }
        return mergeEpisodeVariants(episodes)
    }

    /**
     * AniStar often lists the same episode three times: original audio, Russian dub and
     * subtitles. Each entry has its own files; merge them into one episode by number and
     * keep the first label. Without this, a 12-episode season rendered as 36 rows.
     */
    fun mergeEpisodeVariants(episodes: List<AniStarEpisode>): List<AniStarEpisode> =
        episodes.groupBy { it.number }
            .map { (number, variants) ->
                val merged = linkedMapOf<String, String>()
                variants.forEach { variant ->
                    variant.qualities.forEach { (quality, url) -> merged.putIfAbsent(quality, url) }
                }
                AniStarEpisode(number, variants.first().label, merged)
            }
            .filter { it.qualities.isNotEmpty() }
            .sortedBy { it.number }

    /** [{title:"720", file:"https://…"}] → map("720p" to url). Прогрессивные MP4 важнее HLS. */
    fun parseFileArray(chunk: String, arrayName: String): List<Pair<String, String>> {
        val arrayBody = Regex("""$arrayName\s*:\s*\[([\s\S]*?)\]""").find(chunk)?.groupValues?.get(1)
            ?: return emptyList()
        return Regex("""\{\s*title:\s*"([^"]*)"\s*,\s*file:\s*"([^"]+)""").findAll(arrayBody)
            .map { m ->
                val quality = m.groupValues[1].trim().removeSuffix("p").let { if (it.isEmpty()) "Auto" else "${it}p" }
                quality to m.groupValues[2].trim()
            }
            .toList()
    }

    private fun qualityRankOf(quality: String): Int =
        hd.kinoshka.app.data.model.qualityRank(quality)

    // ============================ торренты со статей ============================

    /** Раздача со страницы статьи AniStar (DLE-блок «Скачать»). */
    data class AniStarTorrent(
        val label: String,
        val torrentUrl: String?,
        val magnet: String?
    ) {
        val primaryUri: String? get() = magnet ?: torrentUrl
    }

    /**
     * Торренты тайтла: поиск статьи тем же каскадом, что и серии, затем выемка ссылок
     * .torrent / magnet / DLE-«скачать» из её HTML (тело статьи уже скачивается резолвером
     * серий — здесь оно просто читается заново под другим углом). Пусто — блока нет.
     */
    suspend fun fetchTorrents(queries: List<String>): List<AniStarTorrent> =
        withContext(Dispatchers.IO) {
            val attempts = queries.filter { it.isNotBlank() }.distinct().take(6)
            if (attempts.isEmpty()) return@withContext emptyList()
            var torrents = fetchTorrentsInternal(attempts, currentBaseKey())
            if (torrents.isEmpty() && refreshBase()) {
                torrents = fetchTorrentsInternal(attempts, currentBaseKey())
            }
            torrents
        }

    private fun fetchTorrentsInternal(attempts: List<String>, base: String): List<AniStarTorrent> {
        for (query in attempts) {
            val articles = runCatching { searchArticles(base, query) }.getOrDefault(emptyList())
            val picked = TitleMatching.pickBest(
                articles.map { TitleMatching.CandidateView(it.path, "${it.label} ${TitleMatching.slugWords(it.path)}") },
                query
            ) ?: continue
            val matched = articles.first { it.path == picked }
            val articleBody = httpGet(base + matched.path, referer = "$base/") ?: continue
            val found = extractTorrents(articleBody, base)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    /** Мультипаттерн: прямые .torrent, magnet, DLE-/engine/download.php только с «торрент»-текстом. */
    fun extractTorrents(articleBody: String, base: String): List<AniStarTorrent> {
        AniStarNative.torrents(articleBody, base)?.let { return it }

        val results = linkedMapOf<String, AniStarTorrent>()

        fun add(label: String?, url: String?, magnet: String?) {
            val key = (url ?: magnet) ?: return
            val cleanLabel = label
                ?.replace(Regex("""<[^>]+>"""), " ")
                ?.replace(Regex("""\s+"""), " ")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            results.putIfAbsent(
                key,
                AniStarTorrent(
                    label = cleanLabel ?: url?.substringAfterLast('/')?.substringBefore(".torrent") ?: "Торрент",
                    torrentUrl = url,
                    magnet = magnet
                )
            )
        }

        Regex("""<a[^>]+href="([^"]+\.torrent(?:\?[^"]*)?)"""", RegexOption.IGNORE_CASE)
            .findAll(articleBody)
            .forEach { m ->
                val href = m.groupValues[1]
                val anchor = anchorText(articleBody, m.range.first)
                add(anchor, if (href.startsWith("//")) "https:$href" else if (href.startsWith("/")) base + href else href, null)
            }

        Regex("""href="(magnet:\?[^"]+)"""", RegexOption.IGNORE_CASE)
            .findAll(articleBody)
            .forEach { m -> add(anchorText(articleBody, m.range.first), null, m.groupValues[1]) }

        Regex("""<a[^>]+href="((?:https?://[^"]+)?/engine/download\.php\?id=\d+[^"]*)"[^>]*>([\s\S]{0,120}?)</a>""", RegexOption.IGNORE_CASE)
            .findAll(articleBody)
            .forEach { m ->
                val text = m.groupValues[2]
                // DLE-скачивание ведёт и на скриншоты/архивы: берём только явно торрентовые подписи.
                if (text.contains("торрент", ignoreCase = true) || text.contains("torrent", ignoreCase = true)) {
                    val href = m.groupValues[1]
                    add(text, if (href.startsWith("/")) base + href else href, null)
                }
            }

        return results.values.toList()
    }

    private fun anchorText(body: String, anchorStart: Int): String? {
        val region = body.substring(anchorStart, minOf(body.length, anchorStart + 600))
        return Regex(""">(.*?)</a>""", RegexOption.DOT_MATCHES_ALL).find(region)?.groupValues?.get(1)
    }

    private fun httpGet(url: String, referer: String? = null): String? = runCatching {
        val builder = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        referer?.let { builder.header("Referer", it) }
        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "GET $url -> ${response.code}")
                null
            } else {
                response.body.string()
            }
        }
    }.onFailure { KLog.w(TAG, "GET $url failed: ${it.javaClass.simpleName}") }
        .getOrNull()

    /** Только scheme://host/path — без query/token/подписей. */
    private fun sanitizedUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull()
        if (parsed != null) return "${parsed.scheme}://${parsed.host}${parsed.encodedPath}"
        return url.substringBefore('?').substringBefore('#').take(160)
    }

    /** AniStar-страницы бывают windows-1251 без явного charset: пробуем UTF-8, затем cp1251. */
    private fun decodeBodyBytes(bytes: ByteArray, contentType: String?): String {
        val declaredName = contentType.orEmpty()
            .substringAfter("charset=", "")
            .substringBefore(';')
            .trim()
            .trim('"', '\'')
        val declared = declaredName.takeIf { it.isNotEmpty() }
            ?.let { runCatching { Charset.forName(it) }.getOrNull() }
        if (declared != null) return String(bytes, declared)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Throwable) {
            runCatching { String(bytes, Charset.forName("windows-1251")) }
                .getOrDefault(String(bytes, Charsets.UTF_8))
        }
    }

    private fun httpGetSanitized(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        client: OkHttpClient = platformClient,
    ): String? = runCatching {
        val builder = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        referer?.let { builder.header("Referer", it) }
        headers.forEach { (name, value) -> builder.header(name, value) }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "GET ${sanitizedUrl(url)} -> ${response.code}")
                null
            } else {
                val bytes = response.body.bytes()
                decodeBodyBytes(bytes, response.header("Content-Type"))
            }
        }
    }.onFailure { KLog.w(TAG, "GET ${sanitizedUrl(url)} failed: ${it.javaClass.simpleName}") }
        .getOrNull()
}
