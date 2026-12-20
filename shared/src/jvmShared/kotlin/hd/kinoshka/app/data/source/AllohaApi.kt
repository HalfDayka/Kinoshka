package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Direct Alloha source (api.alloha.tv). Alloha exposes a public JSON catalog by Kinopoisk id:
 * one iframe per translation for movies, or per (season × episode × translation) for series.
 * The iframe is a protected player page, not a media file — playback resolves it through the
 * headless-WebView harvester, which boots Alloha's own JS (it computes the per-session `Borth`
 * anti-bot header) and captures the signed HLS/MP4 URL.
 *
 * The ddbb aggregator used to be the only way to reach Alloha; when ddbb is blocked by an ISP
 * the source disappeared entirely. This catalog is independent of ddbb, so the row survives.
 */
object AllohaApi {
    private const val TAG = "AllohaApi"

    // Public token used by the Lampa ecosystem. It is a client token, not a secret.
    private const val API_BASE = "https://api.alloha.tv/"
    private const val TOKEN = "04941a9a3ca3ac16e2b4327347bbc1"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36"

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    // Защищённые iframe-токены Alloha живут минуты, а не часы. Держим каталог
    // недолго, иначе выбранная через пару минут озвучка уже отдаёт 403.
    private const val CACHE_TTL_MS = 90_000L
    private const val NEGATIVE_TTL_MS = 30_000L
    private data class CacheEntry(val parse: DdbbStreamResolver.SourceParse?, val at: Long)
    private val cache = java.util.concurrent.ConcurrentHashMap<Int, CacheEntry>()

    /** Drops the cached catalog for [kinopoiskId]; the iframe token is short-lived. */
    fun evict(kinopoiskId: Int) {
        cache.remove(kinopoiskId)
    }

    /** Drops every cached catalog; a failed load means the signed iframe is stale. */
    fun evictAll() {
        cache.clear()
    }

    /** True for Alloha's protected iframe pages (the player host rotates, the query does not). */
    fun isAllohaIframe(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        // A direct media playlist/file is never the protected player page — Alloha sometimes
        // serves its own mp4/m3u8 rows and the harvester must not try to boot them.
        val lower = trimmed.lowercase()
        if (MEDIA_URL_HINTS.any { lower.contains(it) }) return false
        // Native answers true authoritatively; a native `false` only means "not one of the
        // stable markers", so the tolerant Kotlin heuristics still get a chance.
        AllohaNative.isIframe(trimmed)?.let { if (it) return true }
        if (trimmed.contains("token_movie=", ignoreCase = true)) return true
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        if (host.contains("stravers.live")) return true
        // `api.alloha.tv` serves the JSON catalog, never a player page.
        if (host.contains("alloha") && !host.startsWith("api.")) return true
        // Rotated hosts: /player with both `translation=` and `token=` is Alloha's player
        // shape. Require a player path and exclude obvious media/CDN hosts to stay
        // conservative.
        val path = uri.path.orEmpty().lowercase()
        if (path.contains("/player") &&
            trimmed.contains("translation=", ignoreCase = true) &&
            trimmed.contains("token=", ignoreCase = true) &&
            MEDIA_HOST_HINTS.none { host.contains(it) }
        ) {
            return true
        }
        return false
    }

    private val MEDIA_URL_HINTS = listOf(".m3u8", ".mp4", ".webm", ".mpd", "/manifest")
    private val MEDIA_HOST_HINTS = listOf(
        "cdn", "vod", "stream", "media", "video", "userplay", "edge", "api.",
    )

    /** Catalog rows for [kinopoiskId], cached briefly (the API is slow and rate-limited). */
    suspend fun fetch(kinopoiskId: Int): DdbbStreamResolver.SourceParse? = withContext(Dispatchers.IO) {
        if (kinopoiskId <= 0) return@withContext null
        cache[kinopoiskId]?.let { entry ->
            val age = System.currentTimeMillis() - entry.at
            val valid = if (entry.parse == null) age < NEGATIVE_TTL_MS else age < CACHE_TTL_MS
            if (valid) return@withContext entry.parse
            cache.remove(kinopoiskId)
        }
        val parse = runCatching { fetchInternal(kinopoiskId) }
            .onFailure { KLog.w(TAG, "fetch($kinopoiskId) failed: ${it.javaClass.simpleName}") }
            .getOrNull()
        cache[kinopoiskId] = CacheEntry(parse, System.currentTimeMillis())
        parse
    }

    private fun fetchInternal(kinopoiskId: Int): DdbbStreamResolver.SourceParse? {
        val request = Request.Builder()
            .url("$API_BASE?token=$TOKEN&kp=$kinopoiskId")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Origin", "https://alloha.tv")
            .header("Referer", "https://alloha.tv/")
            .build()
        val body = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "HTTP ${response.code} for kp=$kinopoiskId")
                return null
            }
            response.body.string()
        }
        return parseCatalogBody(kinopoiskId, body)
    }

    /** Alloha marks original-audio rows as "Не требуется"; that is not a dub name users understand. */
    private fun normalizeTranslationName(raw: String): String {
        AllohaNative.normalizeName(raw)?.let { return it }
        val name = raw.trim()
        return when (name.lowercase()) {
            "", "не требуется", "none", "null", "-" -> "Оригинал"
            else -> name
        }
    }

    /**
     * Parses a raw catalog response body: malformed JSON or a non-object root yields null
     * instead of throwing. Public for unit tests.
     */
    fun parseCatalogBody(kinopoiskId: Int, body: String): DdbbStreamResolver.SourceParse? =
        runCatching { JSONObject(body) }.getOrNull()?.let { parseCatalog(kinopoiskId, it) }

    /** Pure parser, public for unit tests (network and cache live in [fetch]). */
    fun parseCatalog(kinopoiskId: Int, root: JSONObject): DdbbStreamResolver.SourceParse? {
        AllohaNative.parseCatalog(kinopoiskId, root.toString())?.let { return it }
        if (!root.optString("status").equals("success", ignoreCase = true)) {
            KLog.d(TAG, "status=${root.optString("status")} for kp=$kinopoiskId")
            return null
        }
        val data = root.optJSONObject("data") ?: return null
        val voiceRows = LinkedHashMap<String, String>()
        val ladders = LinkedHashMap<String, Map<String, String>>()
        val tracks = ArrayList<DdbbEpisodeTrack>()

        fun addLink(name: String, iframe: String) {
            if (iframe.isBlank()) return
            val cleanName = normalizeTranslationName(name)
            if (cleanName.isNotBlank()) voiceRows.putIfAbsent(cleanName, iframe)
            ladders.putIfAbsent(iframe, mapOf("Auto" to iframe))
        }

        // Movies (and whole-title series links): one iframe per translation.
        data.optJSONObject("translation_iframe")?.let { translations ->
            for (key in translations.keys()) {
                val tr = translations.optJSONObject(key) ?: continue
                val iframe = tr.optString("iframe").takeIf { it.startsWith("http") } ?: continue
                addLink(normalizeTranslationName(tr.optString("name")).ifBlank { "Alloha $key" }, iframe)
            }
        }

        // Series: seasons → episodes → translations. Every row carries its own iframe.
        data.optJSONObject("seasons")?.let { seasons ->
            for (seasonKey in seasons.keys()) {
                val season = seasons.optJSONObject(seasonKey) ?: continue
                val seasonNumber = season.optInt("season", seasonKey.toIntOrNull() ?: 1)
                val episodes = season.optJSONObject("episodes") ?: continue
                for (episodeKey in episodes.keys()) {
                    val episode = episodes.optJSONObject(episodeKey) ?: continue
                    val episodeNumber = episode.optInt("episode", episodeKey.toIntOrNull() ?: 1)
                    val translations = episode.optJSONObject("translation") ?: continue
                    for (trKey in translations.keys()) {
                        val tr = translations.optJSONObject(trKey) ?: continue
                        val iframe = tr.optString("iframe").takeIf { it.startsWith("http") } ?: continue
                        val name = normalizeTranslationName(tr.optString("translation"))
                            .ifBlank { "Alloha $trKey" }
                        addLink(name, iframe)
                        tracks += DdbbEpisodeTrack(
                            dubId = "alloha|$trKey",
                            dubTitle = name,
                            seasonNumber = seasonNumber,
                            episodeNumber = episodeNumber,
                            title = episode.optString("title").takeIf { it.isNotBlank() },
                            playerUrl = iframe,
                        )
                    }
                }
            }
        }

        // Single link fallback (`data.iframe`): some movie entries expose only the default dub.
        if (voiceRows.isEmpty() && tracks.isEmpty()) {
            val iframe = data.optString("iframe").takeIf { it.startsWith("http") } ?: return null
            addLink(data.optString("name").ifBlank { "Alloha" }, iframe)
        }
        val firstUrl = tracks.firstOrNull()?.playerUrl
            ?: voiceRows.values.firstOrNull()
            ?: return null
        val dedupedTracks = tracks
            .distinctBy { it.dubId to (it.seasonNumber to it.episodeNumber) }
            .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        KLog.i(
            TAG,
            "kp=$kinopoiskId: ${voiceRows.size} dubs, ${dedupedTracks.size} episode tracks, " +
                "${dedupedTracks.map { it.dubTitle }.distinct().size} dub titles"
        )
        return DdbbStreamResolver.SourceParse(
            sourceName = "Alloha",
            url = firstUrl,
            headers = emptyMap(),
            qualities = ladders[firstUrl] ?: mapOf("Auto" to firstUrl),
            voiceRows = voiceRows.entries.map { it.key to it.value },
            tracks = dedupedTracks,
            ladders = ladders,
        )
    }
}
