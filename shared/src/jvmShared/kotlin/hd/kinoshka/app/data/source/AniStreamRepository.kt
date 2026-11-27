package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.repo.BoundedCache
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** A title card from the AniStream partner API. */
data class AniStreamTitle(
    val externalKey: String?,
    val title: String,
    val posterUrl: String?,
    val pageUrl: String?,
    val reactions: List<AniStreamReaction>
)

/** One streamer's reactions to a title. */
data class AniStreamReaction(
    val reactioner: AniStreamReactioner,
    val episodes: List<AniStreamEpisode>
)

data class AniStreamReactioner(
    val id: Int,
    val name: String,
    val avatarUrl: String?,
    val profileUrl: String?
)

data class AniStreamEpisode(
    val number: Int,
    val title: String,
    val releaseDate: String?,
    val durationSeconds: Int?,
    val url: String?
)

/**
 * Metadata-only client for the official AniStream partner API.
 *
 * The partner key must never ship in the APK. Calls go through our server
 * (`/kinoshka/api/v1/anistream/title`), which adds `X-Api-Key`, caches for five
 * minutes and respects AniStream's 60 req/min key limit.
 *
 * Playback is intentionally not implemented here: third-party video playback is
 * currently not allowed by AniStream; every episode carries a `url` to their page.
 */
object AniStreamRepository {
    private const val TAG = "AniStream"
    private const val PROXY_BASE = "https://kinoshka.tw1.su/kinoshka/api/v1/anistream"
    private const val WYZIE_SEARCH = "https://sub.wyzie.ru/api/tmdb/search"

    private val titleCache = BoundedCache<String, AniStreamTitle>(
        maxSize = 300,
        ttlMs = 5 * 60 * 1000L
    )
    private val tmdbCache = BoundedCache<String, String>(
        maxSize = 300,
        ttlMs = 24 * 60 * 60 * 1000L
    )

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun animeKey(shikimoriId: Int): String? =
        shikimoriId.takeIf { it > 0 }?.let { "shikimori:$it" }

    /**
     * Resolves a movie/series to a TMDB external key. The partner API has no text
     * search, so use the same Wyzie TMDB lookup the player already uses.
     */
    suspend fun filmKey(
        titleRu: String?,
        titleOriginal: String?,
        year: Int?,
        isSeries: Boolean,
        season: Int = 1
    ): String? = withContext(Dispatchers.IO) {
        val cacheKey = listOf(titleOriginal, titleRu, year, isSeries, season).joinToString("|")
        tmdbCache.get(cacheKey)?.let { return@withContext it }
        val queries = listOf(titleOriginal, titleRu)
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .distinct()
        for (query in queries) {
            val id = runCatching { searchTmdb(query, year, isSeries) }
                .onFailure { e -> KLog.w(TAG, "TMDB lookup failed: ${e.message}") }
                .getOrNull()
            if (id != null) {
                val key = if (isSeries) {
                    "tmdb:tv:$id:season:${season.coerceAtLeast(1)}"
                } else {
                    "tmdb:movie:$id"
                }
                tmdbCache.put(cacheKey, key)
                return@withContext key
            }
        }
        null
    }

    suspend fun titleByKey(externalKey: String): AniStreamTitle? {
        if (externalKey.isBlank()) return null
        titleCache.get(externalKey)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val url = "$PROXY_BASE/title".toHttpUrlOrNull()
                    ?.newBuilder()
                    ?.addQueryParameter("key", externalKey)
                    ?.build()
                    ?: return@runCatching null
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.code == 404) return@use null
                    if (!response.isSuccessful) {
                        KLog.w(TAG, "partner title HTTP ${response.code}")
                        return@use null
                    }
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) null else parseTitleJson(body)
                }
            }.onFailure { e ->
                KLog.w(TAG, "partner title failed: ${e.message}")
            }.getOrNull()?.also { titleCache.put(externalKey, it) }
        }
    }

    /** Parses a partner title card; public so the JSON contract can be unit-tested. */
    fun parseTitleJson(body: String): AniStreamTitle? = runCatching {
        parseTitle(JSONObject(body))
    }.onFailure { e ->
        KLog.w(TAG, "partner title parse failed: ${e.message}")
    }.getOrNull()

    private fun searchTmdb(query: String, year: Int?, isSeries: Boolean): Int? {
        val url = "$WYZIE_SEARCH?q=${URLEncoder.encode(query, "UTF-8")}"
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val root = JSONObject(response.body?.string().orEmpty())
            val results = root.optJSONArray("results") ?: return null
            val desiredType = if (isSeries) "tv" else "movie"
            val wanted = normalize(query)
            val candidates = (0 until results.length()).mapNotNull { index ->
                val row = results.optJSONObject(index) ?: return@mapNotNull null
                val type = row.optString("mediaType").ifBlank { row.optString("media_type") }
                    .lowercase()
                if (type != desiredType) return@mapNotNull null
                val title = row.optString("title").ifBlank { row.optString("name") }
                val release = row.optString("releaseYear").ifBlank { row.optString("release_date") }
                val yearValue = release.take(4).toIntOrNull()
                val id = row.optInt("id")
                if (id <= 0) return@mapNotNull null
                Triple(id, normalize(title), yearValue)
            }
            val exactYear = candidates.firstOrNull { candidate ->
                (year == null || candidate.third == null || abs(candidate.third!! - year) <= 1) &&
                    (candidate.second == wanted || candidate.second.contains(wanted) || wanted.contains(candidate.second))
            }
            return (exactYear ?: candidates.firstOrNull())?.first
        }
    }

    private fun parseTitle(root: JSONObject): AniStreamTitle? {
        val data = root.optJSONObject("data") ?: root
        val reactionRows = data.optJSONArray("reactions") ?: return null
        val reactions = (0 until reactionRows.length()).mapNotNull { index ->
            parseReaction(reactionRows.optJSONObject(index) ?: return@mapNotNull null)
        }
        if (reactions.isEmpty()) return null
        return AniStreamTitle(
            externalKey = pickString(data, "external_key", "externalKey"),
            title = pickString(data, "title", "name", "russian") ?: "",
            posterUrl = pickString(data, "poster", "poster_url", "image", "cover"),
            pageUrl = pickString(data, "url", "watch_url", "link"),
            reactions = reactions
        )
    }

    private fun parseReaction(row: JSONObject): AniStreamReaction? {
        val reactionerObj = row.optJSONObject("reactioner")
        val reactioner = if (reactionerObj != null) {
            parseReactioner(reactionerObj)
        } else {
            val fallbackName = pickString(row, "reactioner_name", "name") ?: return null
            AniStreamReactioner(
                id = row.optInt("reactioner_id"),
                name = fallbackName,
                avatarUrl = pickString(row, "reactioner_avatar", "avatar", "avatar_url"),
                profileUrl = pickString(row, "reactioner_url", "profile_url")
            )
        }
        val episodeRows = row.optJSONArray("episodes") ?: JSONArray()
        val episodes = (0 until episodeRows.length()).mapNotNull { index ->
            parseEpisode(episodeRows.optJSONObject(index) ?: return@mapNotNull null, index)
        }
        return AniStreamReaction(reactioner = reactioner, episodes = episodes)
    }

    private fun parseReactioner(row: JSONObject): AniStreamReactioner = AniStreamReactioner(
        id = row.optInt("id"),
        name = pickString(row, "name", "title") ?: "Стример",
        avatarUrl = pickString(row, "avatar", "avatar_url", "image"),
        profileUrl = pickString(row, "url", "profile_url", "link")
    )

    private fun parseEpisode(row: JSONObject, index: Int): AniStreamEpisode {
        val number = row.optInt("number").takeIf { it > 0 }
            ?: row.optInt("episode_number").takeIf { it > 0 }
            ?: (index + 1)
        return AniStreamEpisode(
            number = number,
            title = pickString(row, "title", "name") ?: "Серия $number",
            releaseDate = pickString(row, "release_date", "aired_at", "date"),
            durationSeconds = row.optInt("duration").takeIf { it > 0 }
                ?: row.optInt("duration_seconds").takeIf { it > 0 },
            url = pickString(row, "url", "watch_url", "link")
        )
    }

    private fun pickString(row: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            if (!row.has(key) || row.isNull(key)) continue
            val value = row.optString(key).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun normalize(value: String): String =
        value.lowercase()
            .replace(Regex("[^a-zа-яё0-9]+"), " ")
            .trim()
}
