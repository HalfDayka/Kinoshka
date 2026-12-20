package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Kinobox/linkpp gateway — the player registry behind the `kinopoisk.cx` mirror chain.
 *
 * `https://p.linkpp.ink/api/players?kinopoisk=<id>` returns ONE JSON document with every
 * provider that carries the title (Alloha, Vibix, Veoveo, Turbo, Collaps), each with its
 * per-translation embed URL. Unlike the ddbb aggregator this host answers from Russian
 * networks without a VPN, so it restores the embed-backed sources when ddbb.lol is filtered.
 *
 * Only providers with a native embed extractor are handed to [DdbbStreamResolver] here:
 * Collaps (`makePlayer` HLS) and Turbo (`new Player("...")` blob). Alloha is resolved by
 * [AllohaApi]/the WebView harvester, Vibix and Veoveo need a browser-side player boot.
 */
object LinkppApi {
    private const val TAG = "LinkppApi"
    private const val API_BASE = "https://p.linkpp.ink/api/players?kinopoisk="
    private const val REFERER = "https://p.linkpp.ink/"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36"

    data class Translation(
        val name: String,
        val quality: String?,
        val iframeUrl: String?
    )

    data class Player(
        val type: String,
        val iframeUrl: String?,
        val translations: List<Translation>
    )

    /** Types whose embed pages the shared extractor understands today. */
    private val EXTRACTABLE_TYPES = setOf("collaps", "turbo")

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private const val CACHE_TTL_MS = 2 * 60_000L
    private data class CacheEntry(val players: List<Player>, val at: Long)
    private val cache = java.util.concurrent.ConcurrentHashMap<Int, CacheEntry>()

    fun evict(kinopoiskId: Int) {
        cache.remove(kinopoiskId)
    }

    /** Сбрасывает весь кэш игроков linkpp (смена сети/VPN, [SourceCacheInvalidator]). */
    fun evictNetworkSensitive() {
        cache.clear()
    }

    /**
     * Fetches and caches the provider bundle for [kinopoiskId]. Blocking on purpose: every
     * caller already runs on Dispatchers.IO and the response is a single ~10 KB JSON.
     */
    fun fetch(kinopoiskId: Int): List<Player> {
        if (kinopoiskId <= 0) return emptyList()
        cache[kinopoiskId]?.let { entry ->
            if (System.currentTimeMillis() - entry.at < CACHE_TTL_MS) return entry.players
            cache.remove(kinopoiskId)
        }
        val players = runCatching { request(kinopoiskId) }
            .onFailure { KLog.w(TAG, "players request failed for kp=$kinopoiskId", it) }
            .getOrDefault(emptyList())
        if (players.isNotEmpty()) {
            cache[kinopoiskId] = CacheEntry(players, System.currentTimeMillis())
        }
        return players
    }

    /** Collaps/Turbo embed rows in the `(type, iframeUrl)` shape the resolver already consumes. */
    fun embedPlayers(kinopoiskId: Int): List<Pair<String, String>> =
        fetch(kinopoiskId)
            .asSequence()
            .filter { it.type.lowercase() in EXTRACTABLE_TYPES }
            .mapNotNull { player ->
                val url = player.iframeUrl?.trim().orEmpty()
                if (url.startsWith("http")) player.type to url else null
            }
            .distinctBy { it.first.lowercase() }
            .toList()

    private fun request(kinopoiskId: Int): List<Player> {
        val req = Request.Builder()
            .url(API_BASE + kinopoiskId)
            .addHeader("User-Agent", USER_AGENT)
            .addHeader("Referer", REFERER)
            .build()
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "players HTTP ${response.code} for kp=$kinopoiskId")
                return emptyList()
            }
            val body = response.body.string()
            val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val result = mutableListOf<Player>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val type = obj.optString("type", "").trim().takeIf { it.isNotEmpty() } ?: continue
                val translations = mutableListOf<Translation>()
                obj.optJSONArray("translations")?.let { trArr ->
                    for (j in 0 until trArr.length()) {
                        val tr = trArr.optJSONObject(j) ?: continue
                        translations += Translation(
                            name = tr.optString("name", "").trim(),
                            quality = tr.optString("quality", "").trim().takeIf { it.isNotEmpty() },
                            iframeUrl = tr.optString("iframeUrl", "").trim().takeIf { it.startsWith("http") }
                        )
                    }
                }
                result += Player(
                    type = type,
                    iframeUrl = obj.optString("iframeUrl", "").trim().takeIf { it.startsWith("http") },
                    translations = translations
                )
            }
            KLog.i(TAG, "kp=$kinopoiskId players=${result.map { it.type }}")
            return result
        }
    }
}
