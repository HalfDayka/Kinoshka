package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * VideoHUB (cdnvideohub) — a public Kinopoisk-keyed catalog with direct signed MP4 qualities.
 * It is a different codebase from ddbb: `plapi.cdnvideohub.com` keeps answering when ddbb is
 * blocked, and its playlist exposes one item per voiceover. The signed MP4 links are bound to
 * the playback User-Agent and usually to the requesting public IP, so the exact same UA must be
 * sent to both the resolver and mpv.
 *
 * Series use the same flat episode×dub playlist: rows are stored as lazy `videohub://{vkId}`
 * links and resolved only when the user picks an episode, so the picker stays fast.
 */
object VideoHubApi {
    private const val TAG = "VideoHubApi"
    private const val BASE_URL = "https://plapi.cdnvideohub.com"
    private const val PUBLICATION_ID = "12"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Mobile Safari/537.36"

    private const val MAX_VOICES = 8
    private const val CACHE_TTL_MS = 3 * 60_000L

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private data class Video(val qualities: Map<String, String>)
    private data class CacheEntry(val parse: DdbbStreamResolver.SourceParse?, val at: Long)
    private val cache = java.util.concurrent.ConcurrentHashMap<Int, CacheEntry>()
    private val resolvedLadders = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    /** Lazy series rows carry `videohub://{vkId}` and resolve on selection. */
    fun isLazyLink(url: String): Boolean =
        VideoHubNative.isLazyLink(url) ?: url.startsWith("videohub://", ignoreCase = true)

    /**
     * Pure lazy-link id extraction for `videohub://{vkId}` (scheme is case-insensitive,
     * the id is trimmed; blank/foreign links yield null). Public for unit tests.
     */
    fun lazyId(link: String): String? =
        if (isLazyLink(link)) {
            link.substring("videohub://".length).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

    fun headers(): Map<String, String> = mapOf("User-Agent" to UA)

    /**
     * Pure playlist parser, public for unit/parity tests. Series playlists turn
     * into lazy rows; films need one network resolution per voice, so the pure
     * parser returns null for them and [fetch] keeps the Kotlin movie path.
     */
    fun parsePlaylist(playlistJson: String, isSeries: Boolean): DdbbStreamResolver.SourceParse? {
        VideoHubNative.parsePlaylist(playlistJson, isSeries)?.let { return it }
        val playlist = runCatching { JSONObject(playlistJson) }.getOrNull() ?: return null
        if (!isSeries || !playlist.optBoolean("isSerial", false)) return null
        return parseSeriesPlaylist(playlist)
    }

    /**
     * Pure `sources.mpeg*Url` ladder, public for unit/parity tests. The native
     * path returns null for invalid/empty payloads, then the Kotlin parser runs.
     */
    fun parseVideo(json: JSONObject): Map<String, String>? {
        VideoHubNative.parseVideo(json.toString())?.let { return it }
        return parseVideoKotlin(json)
    }

    /** Ladder of an already-resolved MP4 URL (used by the player's quality badges). */
    fun cachedLadderFor(url: String): Map<String, String>? = resolvedLadders[url]

    suspend fun fetch(kinopoiskId: Int): DdbbStreamResolver.SourceParse? =
        fetch(kinopoiskId, isSeries = false)

    suspend fun fetch(kinopoiskId: Int, isSeries: Boolean): DdbbStreamResolver.SourceParse? =
        withContext(Dispatchers.IO) {
            if (kinopoiskId <= 0) return@withContext null
            val cacheKey = if (isSeries) kinopoiskId + 1_000_000_000 else kinopoiskId
            cache[cacheKey]?.let { entry ->
                if (System.currentTimeMillis() - entry.at < CACHE_TTL_MS) return@withContext entry.parse
                cache.remove(cacheKey)
            }
            val parse = runCatching {
                if (isSeries) fetchSeriesInternal(kinopoiskId) else fetchInternal(kinopoiskId)
            }.onFailure { KLog.w(TAG, "fetch($kinopoiskId, series=$isSeries) failed: ${it.javaClass.simpleName}") }
                .getOrNull()
            cache[cacheKey] = CacheEntry(parse, System.currentTimeMillis())
            parse
        }

    /** Resolves one lazy `videohub://{vkId}` row into a playable concrete-quality stream. */
    suspend fun resolveLazy(link: String): hd.kinoshka.app.data.model.AnimeMediaStream? =
        withContext(Dispatchers.IO) {
            // isLazyLink is case-insensitive; lazyId extracts by length so `VIDEOHUB://`
            // resolves as well.
            val vkId = lazyId(link) ?: return@withContext null
            val video = resolveVideo(vkId) ?: return@withContext null
            val bestKey = VideoHubNative.bestQualityKey(video.qualities)
                ?: return@withContext null
            val bestUrl = video.qualities.getValue(bestKey)
            video.qualities.forEach { (_, url) -> resolvedLadders[url] = video.qualities }
            hd.kinoshka.app.data.model.AnimeMediaStream(
                url = bestUrl,
                qualities = video.qualities,
                headers = headers(),
                quality = bestKey,
            )
        }

    private suspend fun fetchSeriesInternal(kinopoiskId: Int): DdbbStreamResolver.SourceParse? {
        val playlistUrl = "$BASE_URL/api/v1/player/sv/playlist?pub=$PUBLICATION_ID&aggr=kp&id=$kinopoiskId"
        val playlist = getJson(playlistUrl) ?: return null
        return parsePlaylist(playlist.toString(), isSeries = true)
    }

    /** Kotlin fallback for [parsePlaylist]; mirrors the historical parser. */
    private fun parseSeriesPlaylist(
        playlist: JSONObject
    ): DdbbStreamResolver.SourceParse? {
        val items = playlist.optJSONArray("items") ?: return null
        val voiceIds = LinkedHashMap<String, String>()
        val tracks = ArrayList<hd.kinoshka.app.data.model.DdbbEpisodeTrack>()
        var firstLink: String? = null
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val vkId = item.optString("vkId").trim().takeIf { it.isNotBlank() } ?: continue
            val season = item.optInt("season", 0).takeIf { it > 0 } ?: continue
            val episode = item.optInt("episode", 0).takeIf { it > 0 } ?: continue
            val studio = item.optString("voiceStudio").trim()
            val type = item.optString("voiceType").trim()
            val title = voiceTitle(studio, type, "Оригинал")
            val dubKey = "videohub|$studio|$type".trim()
            val link = "videohub://$vkId"
            voiceIds.putIfAbsent(title, link)
            tracks += hd.kinoshka.app.data.model.DdbbEpisodeTrack(
                dubId = dubKey,
                dubTitle = title,
                seasonNumber = season,
                episodeNumber = episode,
                title = null,
                playerUrl = link,
            )
            if (firstLink == null) firstLink = link
            if (tracks.size >= 1500) break
        }
        val first = firstLink ?: return null
        return DdbbStreamResolver.SourceParse(
            sourceName = "VideoHub",
            url = first,
            headers = headers(),
            qualities = mapOf("Auto" to first),
            voiceRows = voiceIds.entries.map { it.key to it.value },
            tracks = tracks,
            headersByUrl = tracks.map { it.playerUrl }.distinct().associateWith { headers() },
        )
    }

    private suspend fun fetchInternal(kinopoiskId: Int): DdbbStreamResolver.SourceParse? {
        val playlistUrl = "$BASE_URL/api/v1/player/sv/playlist?pub=$PUBLICATION_ID&aggr=kp&id=$kinopoiskId"
        val playlist = getJson(playlistUrl) ?: return null
        if (playlist.optBoolean("isSerial", false)) return null
        val items = playlist.optJSONArray("items") ?: return null
        val voices = ArrayList<Pair<Int, JSONObject>>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            if (item.optString("vkId").isBlank()) continue
            voices += index to item
            if (voices.size >= MAX_VOICES) break
        }
        if (voices.isEmpty()) return null

        val resolved = coroutineScope {
            voices.map { (index, item) ->
                async {
                    val vkId = item.optString("vkId")
                    val video = runCatching { resolveVideo(vkId) }
                        .onFailure { KLog.w(TAG, "video $vkId failed: ${it.javaClass.simpleName}") }
                        .getOrNull()
                    Triple(index, item, video)
                }
            }.awaitAll()
        }

        val voiceRows = LinkedHashMap<String, String>()
        val ladders = LinkedHashMap<String, Map<String, String>>()
        var firstUrl: String? = null
        resolved.forEach { (_, item, video) ->
            val qualities = video?.qualities.orEmpty()
            if (qualities.isEmpty()) return@forEach
            val studio = item.optString("voiceStudio").trim()
            val type = item.optString("voiceType").trim()
            val title = voiceTitle(studio, type, "Оригинал")
            val bestUrl = VideoHubNative.bestQualityKey(qualities)
                ?.let { qualities.getValue(it) } ?: return@forEach
            voiceRows.putIfAbsent(title, bestUrl)
            ladders[bestUrl] = qualities
            if (firstUrl == null) firstUrl = bestUrl
        }
        val url = firstUrl ?: return null
        return DdbbStreamResolver.SourceParse(
            sourceName = "VideoHub",
            url = url,
            headers = mapOf("User-Agent" to UA),
            qualities = ladders[url] ?: mapOf("1080p" to url),
            voiceRows = voiceRows.entries.map { it.key to it.value },
            ladders = ladders,
            headersByUrl = ladders.keys.associateWith { mapOf("User-Agent" to UA) },
        )
    }

    private fun resolveVideo(vkId: String): Video? {
        val json = getJson("$BASE_URL/api/v1/player/sv/video/$vkId") ?: return null
        val qualities = parseVideo(json) ?: return null
        return Video(qualities)
    }

    /** Kotlin fallback for [parseVideo]; field names are sent by the upstream API. */
    private fun parseVideoKotlin(json: JSONObject): Map<String, String>? {
        val sources = json.optJSONObject("sources") ?: return null
        val qualities = LinkedHashMap<String, String>()
        // Field names are historical and counter-intuitive: mpeg2kUrl is the 4K encode,
        // mpeg4kUrl is 2K, while the rest match their labels.
        listOf(
            "mpeg2kUrl" to "2160p",
            "mpeg4kUrl" to "1440p",
            "mpegQhdUrl" to "1440p",
            "mpegFullHdUrl" to "1080p",
            "mpegHighUrl" to "720p",
            "mpegMediumUrl" to "480p",
            "mpegLowUrl" to "360p",
            "mpegLowestUrl" to "240p",
            "mpegTinyUrl" to "144p",
        ).forEach { (field, quality) ->
            val value = sources.optString(field).trim()
            if (value.startsWith("https://", ignoreCase = true)) {
                qualities.putIfAbsent(quality, value)
            }
        }
        return qualities.takeIf { it.isNotEmpty() }
    }

    private fun voiceTitle(studio: String, type: String, fallback: String): String {
        val parts = listOf(studio, type)
            .map { it.trim() }
            .filter {
                it.isNotBlank() &&
                    !it.equals("неизвестный", ignoreCase = true) &&
                    !it.equals("не требуется", ignoreCase = true) &&
                    !it.equals("без перевода", ignoreCase = true) &&
                    !it.equals("unknown", ignoreCase = true)
            }
            .distinct()
        return parts.joinToString(" • ").ifBlank { fallback }
    }

    private fun getJson(url: String): JSONObject? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", UA)
            // The video endpoint rejects requests without a Kinopoisk referer (403);
            // the playlist endpoint tolerates it, so send it for both.
            .header("Referer", "https://www.kinopoisk.ru/")
            .header("Origin", "https://www.kinopoisk.ru")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "HTTP ${response.code} for ${response.request.url.encodedPath}")
                null
            } else {
                JSONObject(response.body.string())
            }
        }
    }.onFailure { KLog.w(TAG, "request failed: ${it.javaClass.simpleName}") }
        .getOrNull()
}
