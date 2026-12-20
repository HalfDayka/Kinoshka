package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Rutube as a movie source: the public search API plus the player's HLS balancer.
 *
 * Unlike the pirate providers, this endpoint is reachable from RU ISPs where
 * Rezka/VideoCDN/Collaps are blocked. It needs no token and no WebView: search by
 * title, match the Kinopoisk title/year, then read the signed m3u8 from
 * `/api/play/options/{id}/`. The balancer URL is short-lived, so it is only
 * fetched when the user actually picks the source.
 */
object RutubeApi {
    private const val TAG = "RutubeApi"
    private const val BASE = "https://rutube.ru"

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36"

    /** Trailers/reviews are shorter than this; a feature film is longer. */
    private const val MIN_MOVIE_SECONDS = 20 * 60

    private const val SEARCH_CACHE_MS = 5 * 60_000L
    private const val PLAY_CACHE_MS = 5 * 60_000L

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    data class Hit(
        val id: String,
        val title: String,
        val durationSec: Int,
        val videoUrl: String,
        val year: Int?,
        val contentType: String? = null
    )

    private data class PlayInfo(val m3u8: String, val durationSec: Int)
    private data class Cached<T>(val value: T, val at: Long = System.currentTimeMillis())

    private val searchCache = java.util.concurrent.ConcurrentHashMap<String, Cached<List<Hit>>>()
    private val playCache = java.util.concurrent.ConcurrentHashMap<String, Cached<PlayInfo?>>()

    /**
     * Resolves a movie: search the supplied titles, rank hits by normalized title/year,
     * then fetch the signed HLS master and its quality ladder. Series are skipped for
     * now because a Rutube "episode" is a separate upload and matching a season pack
     * reliably needs a different catalog API.
     */
    suspend fun resolve(request: MoviePlaybackRequest): DdbbStreamResolver.SourceParse? =
        withContext(Dispatchers.IO) {
            if (request.kind == MovieContentKind.SERIES) return@withContext null
            val queries = request.titles
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(3)
            if (queries.isEmpty()) return@withContext null

            val hits = coroutineScope {
                queries.map { query -> async { search(query) } }.awaitAll().flatten()
            }
            val best = pickBestHit(hits, queries, request.year) ?: run {
                KLog.i(TAG, "no match for ${queries.firstOrNull()} (${hits.size} hits)")
                return@withContext null
            }
            val play = playOptions(best.id) ?: run {
                KLog.w(TAG, "play options unavailable for ${best.id}")
                return@withContext null
            }
            // The signed URL is fetched here so the picker shows concrete qualities.
            val headers = playHeaders(best.id)
            val master = runCatching { getText(play.m3u8, headers) }.getOrNull()
            // Rutube's master is ultrawide: 1920x800 is Full HD by width, while a
            // height-only parser called it 800p and the player's ABR often settled
            // on the 424x176 variant. Parse RESOLUTION here and start on the best rung.
            val ladder = master?.let { runCatching { parseLadder(it, play.m3u8) }.getOrNull() }.orEmpty()
            val qualities = ladder.ifEmpty { mapOf("Auto" to play.m3u8) }
            val bestRung = pickBestRung(qualities)
            val bestKey = bestRung?.first
            val bestUrl = bestRung?.second ?: play.m3u8
            KLog.i(
                TAG,
                "resolved ${best.title} (${best.durationSec / 60} min, ${qualities.keys}, playing=$bestKey)"
            )
            DdbbStreamResolver.SourceParse(
                sourceName = "Rutube",
                url = bestUrl,
                headers = headers,
                qualities = qualities,
                voiceRows = listOf("Rutube" to bestUrl),
                ladders = mapOf(bestUrl to qualities)
            )
        }

    /** Health check: the search endpoint answers and returns a known film. */
    suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        search("матрица").isNotEmpty()
    }

    // --- Search -----------------------------------------------------------------------

    suspend fun search(query: String): List<Hit> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext emptyList()
        searchCache[clean.lowercase()]?.let { entry ->
            if (System.currentTimeMillis() - entry.at < SEARCH_CACHE_MS) return@withContext entry.value
        }
        val url = "$BASE/api/search/video/?query=${URLEncoder.encode(clean, "UTF-8")}&limit=25"
        val body = getText(url) ?: return@withContext emptyList()
        val hits = parseSearchBody(body)
        searchCache[clean.lowercase()] = Cached(hits)
        hits
    }

    /** Public for unit tests. Malformed or empty response bodies yield an empty list. */
    fun parseSearchBody(body: String): List<Hit> =
        runCatching { parseSearch(JSONObject(body)) }
            .onFailure { KLog.w(TAG, "search parse failed: ${it.javaClass.simpleName}") }
            .getOrDefault(emptyList())

    /** Public for unit tests. */
    fun parseSearch(root: JSONObject): List<Hit> {
        val arr = root.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Hit>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("is_deleted") || o.optBoolean("is_hidden") ||
                o.optBoolean("is_livestream") || o.optBoolean("is_audio")
            ) {
                continue
            }
            val id = o.optString("id").trim().takeIf { it.isNotEmpty() } ?: continue
            val title = o.optString("title").trim().takeIf { it.isNotEmpty() } ?: continue
            val videoUrl = o.optString("video_url").trim()
                .takeIf { it.startsWith("http") } ?: "$BASE/video/$id/"
            val duration = o.optInt("duration", 0)
            val contentType = o.optJSONObject("movie_meta")?.optString("content_type")?.trim()
            out += Hit(
                id = id,
                title = title,
                durationSec = duration,
                videoUrl = videoUrl,
                year = yearOf(title),
                contentType = contentType?.takeIf { it.isNotEmpty() }
            )
        }
        return out
    }

    /**
     * Best hit for the requested titles. Exact normalized title wins; sequels only after
     * the exact entry. A known year filters out same-named remakes, and the duration
     * floor drops trailers, reviews and clips.
     */
    fun pickBestHit(hits: List<Hit>, wantedTitles: List<String>, wantedYear: Int?): Hit? {
        val wanted = wantedTitles
            .map { normalizeTitleForMatch(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (wanted.isEmpty()) return null
        var best: Hit? = null
        var bestScore = 0
        for (hit in hits) {
            if (hit.durationSec < MIN_MOVIE_SECONDS) continue
            if (hit.contentType?.contains("сериал", ignoreCase = true) == true) continue
            val title = normalizeTitleForMatch(hit.title)
            if (title.isEmpty()) continue
            // A season/episode upload can be longer than 20 minutes; don't offer it as a movie.
            if (title.contains("сериал") || title.contains("серия") || title.contains("сезон")) {
                continue
            }
            var titleScore = 0
            for (query in wanted) {
                val score = when {
                    title == query -> 100
                    title.startsWith("$query ") || title.startsWith(query) -> 78
                    title.contains(query) -> 60
                    else -> 0
                }
                if (score > titleScore) titleScore = score
            }
            if (titleScore == 0) continue
            var score = titleScore
            if (wantedYear != null && hit.year != null) {
                score = if (hit.year == wantedYear) score + 25
                else if (kotlin.math.abs(hit.year - wantedYear) <= 1) score + 8
                else continue
            }
            // Prefer a full-length upload when two identical titles tie.
            score += (hit.durationSec / 60).coerceAtMost(120) / 20
            if (score > bestScore) {
                bestScore = score
                best = hit
            }
        }
        return best
    }

    // --- Playback ---------------------------------------------------------------------

    private fun playOptions(videoId: String): PlayInfo? {
        playCache[videoId]?.let { entry ->
            if (System.currentTimeMillis() - entry.at < PLAY_CACHE_MS) return entry.value
        }
        val url = "$BASE/api/play/options/$videoId/?no_404=true"
        val body = getText(url, playHeaders(videoId)) ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optJSONObject("acl_access")?.optBoolean("allowed") == false) return null
        val balancer = root.optJSONObject("video_balancer") ?: run {
            playCache[videoId] = Cached(null)
            return null
        }
        val m3u8 = balancer.optString("m3u8").ifBlank { balancer.optString("default") }.trim()
        if (!m3u8.startsWith("http")) {
            playCache[videoId] = Cached(null)
            return null
        }
        val info = PlayInfo(m3u8, root.optInt("duration", 0))
        playCache[videoId] = Cached(info)
        return info
    }

    private val QUALITY_ORDER = listOf("144p", "240p", "360p", "480p", "720p", "1080p", "1440p", "2160p")

    private fun qualityRank(label: String): Int =
        QUALITY_ORDER.indexOf(label).let { if (it < 0) -1 else it }

    private fun qualityLabel(width: Int, height: Int): String {
        val byHeight = when {
            height >= 2000 -> "2160p"
            height >= 1400 -> "1440p"
            height >= 1000 -> "1080p"
            height >= 700 -> "720p"
            height >= 460 -> "480p"
            height >= 340 -> "360p"
            height >= 220 -> "240p"
            else -> "144p"
        }
        val byWidth = when {
            width >= 3600 -> "2160p"
            width >= 2500 -> "1440p"
            width >= 1880 -> "1080p"
            width >= 1200 -> "720p"
            width >= 820 -> "480p"
            width >= 620 -> "360p"
            width >= 400 -> "240p"
            else -> "144p"
        }
        // 1920x800 must be Full HD, not 800p; 1440x1080 stays 1080p.
        return if (qualityRank(byWidth) > qualityRank(byHeight)) byWidth else byHeight
    }

    /**
     * Width-aware Rutube master parser. Prefers the official `*.rutube.ru`
     * CDN over the regional `rtbcdn.ru` edge for the same rung: the regional
     * edge intermittently returns 404 for HLS segments on mobile.
     */
    fun parseLadder(master: String, baseUrl: String): Map<String, String> {
        val lines = master.lineSequence().map { it.trim() }.toList()
        val best = LinkedHashMap<String, Pair<Int, String>>() // label -> (score, url)
        for (i in lines.indices) {
            val line = lines[i]
            if (!line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
            val resolution = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line) ?: continue
            val width = resolution.groupValues[1].toIntOrNull() ?: continue
            val height = resolution.groupValues[2].toIntOrNull() ?: continue
            val bandwidth = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val next = lines.getOrNull(i + 1)?.takeIf { it.isNotBlank() && !it.startsWith("#") } ?: continue
            val absolute = runCatching { java.net.URI(baseUrl).resolve(next).toString() }.getOrDefault(next)
            val label = qualityLabel(width, height)
            // Official Rutube CDN wins over the regional rtbcdn edge.
            val score = (if (absolute.contains(".rutube.ru/", ignoreCase = true)) 1_000_000 else 0) + bandwidth
            val current = best[label]
            if (current == null || score > current.first) best[label] = score to absolute
        }
        return best.mapValues { it.value.second }
    }

    /** Public for unit tests. Unknown labels (including "Auto") rank below known rungs. */
    fun pickBestRung(qualities: Map<String, String>): Pair<String, String>? {
        val bestKey = qualities.keys.maxByOrNull(::qualityRank) ?: return null
        return bestKey to qualities.getValue(bestKey)
    }

    private fun playHeaders(videoId: String): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to "$BASE/video/$videoId/",
        "Origin" to BASE
    )

    private fun getText(url: String, headers: Map<String, String> = emptyMap()): String? =
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, text/plain, */*")
                .apply { headers.forEach { (key, value) -> header(key, value) } }
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    KLog.w(TAG, "HTTP ${response.code} ${request.url.encodedPath}")
                    null
                } else {
                    response.body.string()
                }
            }
        }.onFailure { KLog.w(TAG, "request failed: ${it.javaClass.simpleName}") }
            .getOrNull()

    // --- Matching helpers -------------------------------------------------------------

    private val YEAR_REGEX = Regex("""(?:19|20)\d{2}""")

    private fun yearOf(raw: String): Int? =
        // The release year usually comes last in Rutube's "Название (фильм, 2009)";
        // the first match would break titles that themselves contain a year ("2012").
        YEAR_REGEX.findAll(raw).lastOrNull()?.value?.toIntOrNull()

    /** Lowercase, drop parentheses/year decorations and punctuation, fold ё/э. */
    fun normalizeTitleForMatch(raw: String): String =
        raw.lowercase()
            .replace('ё', 'е')
            .replace('э', 'е')
            .replace(Regex("""\([^)]*\)"""), " ")
            .replace(Regex("""[^\p{L}\p{Nd}]+"""), " ")
            .trim()
}
