package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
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
                catalogCache[cacheKey] = System.currentTimeMillis() to catalog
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
        """(?i)\b(requiem|rekviem|chronicle|хроника|манга|manga|specials?|ova|oad|recap|клип|""" +
            """финал|final|junior\s+high|chuugakkou|спин-офф|spin-off|shippuden|сиппуден|""" +
            """season|сезон[а-я]*)\b"""
    )

    private fun isSpinoffLabel(label: String): Boolean = SPINOFF_MARKER.containsMatchIn(label)

    private fun findCatalogInternal(
        attempts: List<String>,
        base: String,
        requestedTitle: String? = null,
    ): AniStarCatalog? {
        val ordered = collectRankedArticles(attempts, requestedTitle) { query ->
            searchArticles(base, query)
        }
        for (candidate in ordered.take(6)) {
            KLog.i(TAG, "anistar trying score=${candidate.score} \"${candidate.article.label}\" (${candidate.article.path})")
            val catalog = parseArticle(base, candidate.article.path) ?: continue
            if (catalog.episodes.isNotEmpty()) return catalog
        }
        return null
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
                val score = TitleMatching.matchScore(view, query, guardTitle)
                if (score < 0) continue
                if (isSpinoffLabel(article.label) && !isSpinoffLabel(query)) {
                    KLog.i(TAG, "anistar skip spin-off \"${article.label}\" for \"$query\"")
                    continue
                }
                val previous = byPath[article.path]
                if (previous == null || score > previous.score) {
                    byPath[article.path] = ScoredArticle(article, score)
                }
            }
            if (isLatinQuery && byPath.isNotEmpty()) latinCandidateSeen = true
        }
        return byPath.values.sortedByDescending { it.score }
    }

    private fun parseArticle(base: String, articlePath: String): AniStarCatalog? {
        val articleBody = httpGet(base + articlePath, referer = "$base/") ?: return null
        val playerPath = extractPlayerPath(articleBody)
            ?: run { KLog.i(TAG, "article $articlePath has no p2p player"); return null }
        val playerBody = httpGet(base + playerPath, referer = base + articlePath) ?: return null
        val episodes = parsePlaylistPage(playerBody, base) ?: return null
        return if (episodes.isEmpty()) null else AniStarCatalog(articlePath, episodes)
    }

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
}
