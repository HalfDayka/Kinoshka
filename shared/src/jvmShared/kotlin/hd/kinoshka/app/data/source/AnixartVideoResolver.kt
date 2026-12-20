package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.api.ApiClient
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.QUALITY_PREFERENCE_DESC
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Видео-источник Anixart для аниме-пикера: агрегатор озвучек
 * (Kodik/Sibnet/Libria/...) поверх цепочки release → озвучки → источники → серии.
 *
 * Цепочка (сверено живьём 09.09.2026, гостевой доступ без токена работает):
 * - GET release/{id}?extended_mode=true — счётчики серий, is_play_disabled
 * - GET episode/{id} — types[] озвучек (id, name, is_sub, view_count, pinned)
 * - GET episode/{id}/{dubber} — sources[] (id, name)
 * - GET episode/{id}/{dubber}/{source}?sort=1 — episodes[] (position, name, url, iframe)
 * - GET episode/target/{id}/{source}/{position} — подписанная ссылка (?d &s &ip,
 *   живёт минуты: резолвить в момент воспроизведения, листинг её не кэширует)
 * - POST search/releases/{page} {query, searchBy:0} + header Api-Version: v2
 *   (без заголовка зеркало отвечает 404) — резолюция anixart id по названию
 *
 * Токен опционален: [tokenProvider] отдаёт сессию залогиненного юзера
 * (ставится из KinoApp), без него — гостевой режим. Зеркала ротируются по
 * [ApiClient.ANIXART_HOSTS] при IOException и retryable HTTP (геоблок/рассинхрон).
 */
object AnixartVideoResolver {
    private const val TAG = "AnixartVideo"

    /** Поставщик токена сессии (null — гость). Ставится один раз из KinoApp. */
    @Volatile
    var tokenProvider: (() -> String?)? = null

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private const val APP_USER_AGENT =
        "AnixartApp/9.0 BETA 7-25082901 (Android 9; SDK 28; x86_64; ROG ASUS AI2201_B; ru)"

    /** HTTP-коды, при которых пробуем следующее зеркало. */
    private val RETRYABLE_CODES = setOf(403, 404, 408, 429, 500, 502, 503, 504)

    private const val LISTING_TTL_MS = 10 * 60 * 1000L
    private const val NEGATIVE_TTL_MS = 3 * 60 * 1000L

    /** A dead mirror is not retried on every request: 4 dead hosts * 9s was the old 60s hang. */
    private const val HOST_COOLDOWN_MS = 30_000L
    private const val RATE_LIMIT_COOLDOWN_MS = 30_000L

    /**
     * The working baproxy mirror resolves through plain system DNS in ~0.2s; the global
     * DoH-first resolver can burn the whole call timeout on blocked resolver IPs. Keep DoH
     * for the streaming hosts, but use the system resolver for the demo proxy.
     */
    private val anixartDns = object : Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> =
            if (hostname.endsWith("ds1nc.ru", ignoreCase = true)) {
                Dns.SYSTEM.lookup(hostname)
            } else {
                hd.kinoshka.app.utils.DohFallbackDns.lookup(hostname)
            }
    }

    private val client by lazy {
        OkHttpClient.Builder()
            .dns(anixartDns)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Mirror fallback must fit inside the picker's 25s budget: 4-5 dead hosts × 15s never did. */
    private val mirrorClient by lazy {
        client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .build()
    }

    /** Last mirror that actually answered; retried first so a working proxy is not buried again. */
    @Volatile
    private var lastWorkingHost: String? = null

    /** host -> epoch ms until which the host is skipped (timeout/dead/rate-limited). */
    private val hostCooldownUntil = ConcurrentHashMap<String, Long>()

    private fun orderedHosts(): List<String> {
        val now = System.currentTimeMillis()
        val hosts = ApiClient.ANIXART_HOSTS.filter { (hostCooldownUntil[it] ?: 0L) <= now }
        val last = lastWorkingHost?.takeIf { it in hosts } ?: return hosts
        return listOf(last) + hosts.filterNot { it == last }
    }

    private fun coolDown(host: String, durationMs: Long) {
        hostCooldownUntil[host] = System.currentTimeMillis() + durationMs
    }

    private data class CacheEntry<T>(val data: T, val timestamp: Long)

    /** Warm the likely-first dub's episode URLs after the picker renders, so Play is instant. */
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val releaseIdCache = ConcurrentHashMap<String, CacheEntry<Int?>>()
    private val dubbersCache = ConcurrentHashMap<Int, CacheEntry<List<Dubber>>>()
    private val sourcesCache = ConcurrentHashMap<String, CacheEntry<List<VideoSource>>>()
    private val episodesCache = ConcurrentHashMap<String, CacheEntry<List<Episode>>>()
    private val sourcesInFlight = ConcurrentHashMap<String, CompletableDeferred<List<VideoSource>>>()

    /** Drops cached listings/negative entries after a failed source or a VPN/network switch. */
    fun evictAll() {
        releaseIdCache.clear()
        dubbersCache.clear()
        sourcesCache.clear()
        episodesCache.clear()
        sourcesInFlight.clear()
    }

    /** Озвучка релиза. */
    data class Dubber(
        val id: Int,
        val name: String,
        val isSub: Boolean,
        val viewCount: Int,
        val pinned: Boolean,
        /** `types[].episodes_count` from Anixart; 0 when the mirror omits it. */
        val episodesCount: Int = 0
    )

    /** Источник озвучки (Kodik, Sibnet, Libria, ...). */
    data class VideoSource(
        val id: Int,
        val name: String
    )

    /** Серия источника. */
    data class Episode(
        val position: Int,
        val name: String,
        val url: String,
        val iframe: Boolean
    )

    // ---- translationId: "releaseId:dubberId" (v2; v1 "releaseId:dubberId:sourceId" тоже читается) ----
    //
    // Один translation на озвучку: хосты (Kodik/Sibnet/Libria/...) сливаются, конкретный
    // рабочий подбирается авто-фолбэком в момент резолва. Отдельный ряд на каждый хост
    // плодил одинаковые строки «Anixart» на шаге источников и дубли «Озвучка · Kodik»,
    // ломавшие группировку DubGroup на шаге озвучек (суффикс менял ключ группы).

    fun encodeTranslationId(releaseId: Int, dubberId: Int): String =
        "$releaseId:$dubberId"

    data class TranslationRef(
        val releaseId: Int,
        val dubberId: Int,
        /** null — все источники озвучки с авто-фолбэком (v2); иначе один хост (legacy v1). */
        val sourceId: Int? = null
    )

    fun decodeTranslationId(translationId: String): TranslationRef? {
        val parts = translationId.split(":").map { it.toIntOrNull() ?: return null }
        return when {
            parts.size == 2 && parts.all { it > 0 } -> TranslationRef(parts[0], parts[1])
            parts.size == 3 && parts.all { it > 0 } -> TranslationRef(parts[0], parts[1], parts[2])
            else -> null
        }
    }

    /** Anixart помечает мёртвые источники в имени («Источник 3 (не работает)»). */
    fun isUnusableSourceName(name: String?): Boolean =
        Regex("""не\s*работает""", RegexOption.IGNORE_CASE).containsMatchIn(name.orEmpty())

    fun dubberType(isSub: Boolean): String = if (isSub) "sub" else "voice"

    // ---- сеть с ротацией зеркал ----

    private fun token(): String? = runCatching { tokenProvider?.invoke() }.getOrNull()

    private fun urlFor(host: String, path: String, query: Map<String, String> = emptyMap()): String {
        val sb = StringBuilder("https://").append(host).append(path)
        val params = query.toMutableMap()
        token()?.takeIf { it.isNotBlank() }?.let { params["token"] = it }
        if (params.isNotEmpty()) {
            sb.append("?")
            sb.append(params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            })
        }
        return sb.toString()
    }

    private fun executeWithMirrors(requestFor: (host: String) -> Request): String? {
        var lastError: Exception? = null
        for (host in orderedHosts()) {
            val request = runCatching { requestFor(host) }.getOrNull() ?: continue
            var retried = false
            while (true) {
                try {
                    mirrorClient.newCall(request).execute().use { response ->
                        if (response.code == 429) {
                            // The demo proxy rate-limits bursts. Back off on this host
                            // instead of paying for every dead mirror in the list.
                            coolDown(host, RATE_LIMIT_COOLDOWN_MS)
                            KLog.w(TAG, "$host -> HTTP 429, backing off")
                            return@use
                        }
                        if (response.code in RETRYABLE_CODES) {
                            coolDown(host, 60_000L)
                            KLog.w(TAG, "$host -> HTTP ${response.code}, next mirror")
                            return@use
                        }
                        if (!response.isSuccessful) {
                            KLog.w(TAG, "$host -> HTTP ${response.code}")
                            return@use
                        }
                        val body = response.body?.string()?.takeIf { it.isNotBlank() }
                        if (body != null) {
                            lastWorkingHost = host
                            hostCooldownUntil.remove(host)
                        }
                        return body
                    }
                } catch (e: Exception) {
                    lastError = e
                    // One transient read timeout is common on the demo proxy; retry the same
                    // host once before cooling it down. Falling through to the dead mirrors
                    // used to turn this into a 15-25s playback stall.
                    if (!retried && e is java.io.InterruptedIOException) {
                        retried = true
                        KLog.w(TAG, "$host timeout, retrying once")
                        runCatching { Thread.sleep(600L) }
                        continue
                    }
                    coolDown(host, HOST_COOLDOWN_MS)
                    KLog.w(TAG, "$host failed: ${e.javaClass.simpleName}")
                    break
                }
            }
        }
        if (lastError != null) KLog.w(TAG, "all mirrors failed, last: ${lastError.javaClass.simpleName}")
        return null
    }

    /** Parses a JSON object body, returning null on blank or malformed payloads. */
    fun parseJsonObjectOrNull(body: String?): JSONObject? {
        val raw = body?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun getJson(path: String, query: Map<String, String> = emptyMap()): JSONObject? {
        val body = executeWithMirrors { host ->
            Request.Builder()
                .url(urlFor(host, path, query))
                .header("User-Agent", APP_USER_AGENT)
                .header("Accept", "application/json")
                .header("Api-Version", "v2")
                .get()
                .build()
        } ?: return null
        return parseJsonObjectOrNull(body)
    }

    private fun postSearchJson(query: String): JSONObject? {
        val payload = JSONObject().put("query", query).put("searchBy", 0).toString()
        val body = executeWithMirrors { host ->
            Request.Builder()
                .url(urlFor(host, "/search/releases/0"))
                .header("User-Agent", APP_USER_AGENT)
                .header("Accept", "application/json")
                .header("Api-Version", "v2")
                .post(payload.toRequestBody(JSON_MEDIA))
                .build()
        } ?: return null
        return parseJsonObjectOrNull(body)
    }

    // ---- резолюция anixart id ----

    /**
     * Проверка живости для экрана «Источники»: поиск заведомо существующего тайтла.
     * Важен сам факт parseable-ответа API (code == 0), а не нахождение: пустая выдача —
     * тоже ответ, а не авария.
     */
    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        val resp = runCatching { postSearchJson("наруто") }.getOrNull() ?: return@withContext false
        resp.optInt("code", -1) == 0
    }

    /**
     * Точный нормализованный матч названия (пуш пишет в чужой аккаунт — тут тоже
     * не гадаем: только точное совпадение ru/original/en с кандидатом).
     */
    suspend fun findReleaseId(titles: List<String>): Int? = withContext(Dispatchers.IO) {
        val candidates = titles.mapNotNull { it.trim().takeIf { t -> t.isNotEmpty() } }
            .distinct().take(8)
        if (candidates.isEmpty()) return@withContext null
        val cacheKey = candidates.joinToString("|").lowercase()
        releaseIdCache[cacheKey]?.let { entry ->
            val age = System.currentTimeMillis() - entry.timestamp
            val valid = if (entry.data == null) age < NEGATIVE_TTL_MS else age < LISTING_TTL_MS
            if (valid) return@withContext entry.data
            releaseIdCache.remove(cacheKey)
        }

        var found: Int? = null
        var sawSearchResponse = false
        for (query in candidates) {
            val resp = postSearchJson(query) ?: continue
            if (resp.optInt("code", -1) != 0) continue
            sawSearchResponse = true
            val views = releaseSearchViews(resp) ?: continue
            for (title in candidates) {
                val id = TitleMatching.pickBest(views, title)?.toIntOrNull()
                if (id != null && id > 0) {
                    found = id
                    KLog.i(TAG, "matched \"$title\" -> release $id (${views.size} title variants)")
                    break
                }
            }
            if (found != null) break
        }
        // A transient API failure must not poison the negative cache for three minutes:
        // otherwise one rate-limited title hides Anixart for every subsequent title too.
        if (found != null || sawSearchResponse) {
            releaseIdCache[cacheKey] = CacheEntry(found, System.currentTimeMillis())
        }
        found
    }

    /**
     * Visible title variants of every valid hit in a search/releases response.
     * Anixart uses title_ru/title_original/title_en/name_ru; exact equality alone missed
     * long localized titles, so every variant is scored through TitleMatching.
     * Returns null when the response is an error or has no hits array.
     */
    fun releaseSearchViews(resp: JSONObject): List<TitleMatching.CandidateView>? {
        if (resp.optInt("code", -1) != 0) return null
        val hits = resp.optJSONArray("releases") ?: resp.optJSONArray("content") ?: return null
        val views = mutableListOf<TitleMatching.CandidateView>()
        for (i in 0 until hits.length()) {
            val hit = hits.optJSONObject(i) ?: continue
            val id = hit.optInt("id", 0)
            if (id <= 0) continue
            val related = hit.optJSONObject("related")
            val titlesForHit = buildList {
                listOf(
                    "title_ru", "title_original", "title_en", "title_alt",
                    "name_ru", "name", "title"
                ).forEach { key ->
                    hit.optString(key).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
                related?.optString("name_ru")?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }.distinct()
            titlesForHit.forEach { title ->
                views += TitleMatching.CandidateView(id.toString(), title)
            }
        }
        return views
    }

    // ---- листинг ----

    /** Озвучки релиза: сначала закреплённые, потом по просмотрам (как в anixapp). */
    suspend fun fetchDubbers(releaseId: Int): List<Dubber> = withContext(Dispatchers.IO) {
        if (releaseId <= 0) return@withContext emptyList()
        dubbersCache[releaseId]?.let { entry ->
            val age = System.currentTimeMillis() - entry.timestamp
            val valid = if (entry.data.isEmpty()) age < NEGATIVE_TTL_MS else age < LISTING_TTL_MS
            if (valid) return@withContext entry.data
            dubbersCache.remove(releaseId)
        }
        val resp = getJson("/episode/$releaseId") ?: run {
            dubbersCache[releaseId] = CacheEntry(emptyList(), System.currentTimeMillis())
            return@withContext emptyList()
        }
        if (resp.optInt("code", -1) != 0) {
            dubbersCache[releaseId] = CacheEntry(emptyList(), System.currentTimeMillis())
            return@withContext emptyList()
        }
        val sorted = parseDubbersResponse(resp)
        dubbersCache[releaseId] = CacheEntry(sorted, System.currentTimeMillis())
        sorted
    }

    /**
     * Parses `/episode/{release}` types[] into sorted dubbers. `types[]` already carries the
     * per-dub episode count. Keeping it here is what lets the picker render every voiceover
     * without the old release->dubber->source->episodes cascade.
     */
    fun parseDubbersResponse(resp: JSONObject): List<Dubber> {
        if (resp.optInt("code", -1) != 0) return emptyList()
        val counts = dubberEpisodeCounts(resp)
        AnixartNative.parseDubbers(resp)?.let { native ->
            return native.map { dubber ->
                dubber.copy(episodesCount = counts[dubber.id] ?: dubber.episodesCount)
            }
        }
        val out = mutableListOf<Dubber>()
        val types = resp.optJSONArray("types") ?: JSONArray()
        for (i in 0 until types.length()) {
            val t = types.optJSONObject(i) ?: continue
            val id = t.optInt("id", 0)
            if (id <= 0) continue
            out += Dubber(
                id = id,
                name = t.optString("name").ifBlank { "Озвучка $id" },
                isSub = t.optBoolean("is_sub", false),
                viewCount = t.optInt("view_count", 0),
                pinned = t.optBoolean("pinned", false),
                episodesCount = counts[id] ?: 0
            )
        }
        return out.sortedWith(compareByDescending<Dubber> { it.pinned }.thenByDescending { it.viewCount })
    }

    private fun dubberEpisodeCounts(resp: JSONObject): Map<Int, Int> {
        val types = resp.optJSONArray("types") ?: return emptyMap()
        val out = HashMap<Int, Int>()
        for (i in 0 until types.length()) {
            val t = types.optJSONObject(i) ?: continue
            val id = t.optInt("id", 0)
            if (id <= 0) continue
            val count = t.optInt("episodes_count", 0).takeIf { it > 0 }
                ?: t.optInt("episode_count", 0)
            if (count > 0) out[id] = count
        }
        return out
    }

    /**
     * Источники озвучки. Официальный список иногда пуст (Anixart прячет мёртвые) —
     * тогда добираем id из episode/updates (первые 5 страниц), как делает anixapp.
     */
    suspend fun fetchSources(releaseId: Int, dubberId: Int): List<VideoSource> = withContext(Dispatchers.IO) {
        if (releaseId <= 0 || dubberId <= 0) return@withContext emptyList()
        val cacheKey = "$releaseId:$dubberId"
        sourcesCache[cacheKey]?.let { entry ->
            val age = System.currentTimeMillis() - entry.timestamp
            val valid = if (entry.data.isEmpty()) age < NEGATIVE_TTL_MS else age < LISTING_TTL_MS
            if (valid) return@withContext entry.data
            sourcesCache.remove(cacheKey)
        }
        // The background warm-up and the player's resolve may ask for the same dub at the same
        // time; share one request instead of paying two proxy timeouts.
        val pending = CompletableDeferred<List<VideoSource>>()
        val existing = sourcesInFlight.putIfAbsent(cacheKey, pending)
        if (existing != null) return@withContext existing.await()
        try {
            val result = fetchSourcesNetwork(releaseId, dubberId)
            sourcesCache[cacheKey] = CacheEntry(result, System.currentTimeMillis())
            pending.complete(result)
            result
        } catch (e: Throwable) {
            pending.completeExceptionally(e)
            throw e
        } finally {
            sourcesInFlight.remove(cacheKey, pending)
        }
    }

    private fun fetchSourcesNetwork(releaseId: Int, dubberId: Int): List<VideoSource> {
        val resp = getJson("/episode/$releaseId/$dubberId")
        val official = resp?.let(::parseSourcesResponse).orEmpty()
        return if (official.isNotEmpty()) official else fetchSourcesFromUpdates(releaseId, dubberId)
    }

    /** Parses `/episode/{release}/{dubber}` sources[], dropping dead or invalid entries. */
    fun parseSourcesResponse(resp: JSONObject): List<VideoSource> {
        if (resp.optInt("code", -1) != 0) return emptyList()
        val native = AnixartNative.parseSources(resp)
        if (native != null) return native
        val out = mutableListOf<VideoSource>()
        val sources = resp.optJSONArray("sources") ?: JSONArray()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val id = s.optInt("id", 0)
            if (id <= 0) continue
            val name = s.optString("name").ifBlank { "Источник $id" }
            if (isUnusableSourceName(name)) continue
            out += VideoSource(id, name)
        }
        return out
    }

    private fun fetchSourcesFromUpdates(releaseId: Int, dubberId: Int): List<VideoSource> {
        val found = linkedMapOf<Int, VideoSource>()
        for (page in 0 until 5) {
            val resp = getJson("/episode/updates/$releaseId/$page") ?: break
            if (resp.optInt("code", -1) != 0) break
            val rows = resp.optJSONArray("content") ?: break
            if (rows.length() == 0) break
            for (row in parseSourcesFromUpdatesResponse(resp, dubberId)) {
                found.putIfAbsent(row.id, row)
            }
            if (resp.optInt("total_page_count", 1) <= page + 1) break
        }
        return found.values.toList()
    }

    /**
     * Parses one `/episode/updates/{release}/{page}` page for source ids that belong to
     * [dubberId]; duplicate ids and dead sources are dropped, first occurrence wins.
     */
    fun parseSourcesFromUpdatesResponse(resp: JSONObject, dubberId: Int): List<VideoSource> {
        if (resp.optInt("code", -1) != 0) return emptyList()
        val rows = resp.optJSONArray("content") ?: return emptyList()
        if (rows.length() == 0) return emptyList()
        val nativeRows = AnixartNative.parseSourcesFromUpdates(resp, dubberId)
        if (nativeRows != null) {
            val out = linkedMapOf<Int, VideoSource>()
            for (row in nativeRows) out.putIfAbsent(row.id, row)
            return out.values.toList()
        }
        val found = linkedMapOf<Int, VideoSource>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optInt("last_episode_type_update_id", 0) != dubberId) continue
            val id = row.optInt("last_episode_source_update_id", 0)
            if (id <= 0 || found.containsKey(id)) continue
            val name = row.optString("last_episode_source_update_name").ifBlank { "Источник $id" }
            if (isUnusableSourceName(name)) continue
            found[id] = VideoSource(id, name)
        }
        return found.values.toList()
    }

    /** Серии источника (листинговые URL не подписываются — подпись даёт target). */
    suspend fun fetchEpisodes(releaseId: Int, dubberId: Int, sourceId: Int): List<Episode> =
        withContext(Dispatchers.IO) {
            if (releaseId <= 0 || dubberId <= 0 || sourceId <= 0) return@withContext emptyList()
            val cacheKey = "$releaseId:$dubberId:$sourceId"
            episodesCache[cacheKey]?.let { entry ->
                val age = System.currentTimeMillis() - entry.timestamp
                val valid = if (entry.data.isEmpty()) age < NEGATIVE_TTL_MS else age < LISTING_TTL_MS
                if (valid) return@withContext entry.data
                episodesCache.remove(cacheKey)
            }
            val resp = getJson("/episode/$releaseId/$dubberId/$sourceId", mapOf("sort" to "1"))
            if (resp == null || resp.optInt("code", -1) != 0) {
                episodesCache[cacheKey] = CacheEntry(emptyList(), System.currentTimeMillis())
                return@withContext emptyList()
            }
            val sorted = parseEpisodesResponse(resp)
            episodesCache[cacheKey] = CacheEntry(sorted, System.currentTimeMillis())
            sorted
        }

    /** Parses a source episode listing, keeping the first row per position sorted by position. */
    fun parseEpisodesResponse(resp: JSONObject): List<Episode> {
        if (resp.optInt("code", -1) != 0) return emptyList()
        AnixartNative.parseEpisodes(resp)?.let { return it }
        val out = mutableListOf<Episode>()
        val episodes = resp.optJSONArray("episodes") ?: JSONArray()
        for (i in 0 until episodes.length()) {
            val e = episodes.optJSONObject(i) ?: continue
            val url = e.optString("url").takeUnless { it.isBlank() } ?: continue
            out += Episode(
                position = e.optInt("position", -1).takeIf { it >= 0 } ?: continue,
                name = e.optString("name").ifBlank { "Серия" },
                url = url,
                iframe = e.optBoolean("iframe", false)
            )
        }
        return out.distinctBy { it.position }.sortedBy { it.position }
    }

    /** Подписанная ссылка серии для воспроизведения (живёт минуты — не кэшировать). */
    suspend fun fetchTargetUrl(releaseId: Int, sourceId: Int, position: Int): Episode? =
        withContext(Dispatchers.IO) {
            if (releaseId <= 0 || sourceId <= 0 || position < 0) return@withContext null
            val resp = getJson("/episode/target/$releaseId/$sourceId/$position") ?: return@withContext null
            parseTargetEpisodeResponse(resp, position)
        }

    /** Parses a signed `/episode/target` response, falling back to [fallbackPosition]. */
    fun parseTargetEpisodeResponse(resp: JSONObject, fallbackPosition: Int): Episode? {
        if (resp.optInt("code", -1) != 0) return null
        AnixartNative.parseTargetEpisode(resp, fallbackPosition)?.let { return it }
        val e = resp.optJSONObject("episode") ?: return null
        val url = e.optString("url").takeUnless { it.isBlank() } ?: return null
        return Episode(
            position = e.optInt("position", fallbackPosition),
            name = e.optString("name").ifBlank { "Серия" },
            url = url,
            iframe = e.optBoolean("iframe", false)
        )
    }

    /**
     * Anixart stores a movie as position 0 while the picker/player uses episode number 1;
     * episode 1 may therefore fall back to the position-0 entry.
     */
    fun matchesEpisodePosition(episodePosition: Int, episodeNumber: Int): Boolean =
        episodePosition == episodeNumber || (episodeNumber == 1 && episodePosition == 0)

    fun findEpisodeForPlayback(episodes: List<Episode>, episodeNumber: Int): Episode? =
        episodes.firstOrNull { matchesEpisodePosition(it.position, episodeNumber) }

    /**
     * Порядок перебора хостов при резолве: быстрые одностраничные (Libria/Sibnet/прямые)
     * раньше медленного Kodik-скрапа (3–25 запросов). Эвристика по имени — только порядок,
     * не фильтр: Kodik-варианты остаются фолбэком, когда нативный Kodik-поиск playlist не нашёл.
     */
    fun orderSourcesForResolve(sources: List<VideoSource>): List<VideoSource> =
        // Kodik is the one host that reliably resolves without VPN (its player pages are
        // reachable while kodik-api.com is not). Try it first so Libria/Sibnet failures do
        // not add their two timeout cycles before the working link.
        sources.sortedByDescending { if (it.name.contains("kodik", ignoreCase = true)) 1 else 0 }

    /**
     * Объединение серий хостов озвучки: список — от самого полного хоста, подсказка
     * качества каждой позиции — лучшая по всем хостам.
     */
    data class UnitedEpisodes(
        val episodes: List<Episode>,
        val bestQuality: Map<Int, String> = emptyMap()
    )

    fun unionEpisodes(perSource: List<List<Episode>>): UnitedEpisodes {
        AnixartNative.unionEpisodes(perSource)?.let { return it }
        val bestQuality = mutableMapOf<Int, String>()
        val names = mutableMapOf<Int, String>()
        for (episodes in perSource) {
            for (ep in episodes) {
                AnimeStreamResolver.qualityFromLink(ep.url)?.let { q ->
                    val cur = bestQuality[ep.position]
                    if (cur == null || hd.kinoshka.app.data.model.qualityRank(q) > hd.kinoshka.app.data.model.qualityRank(cur)) {
                        bestQuality[ep.position] = q
                    }
                }
                // Имя серии — первое непустое по хостам (подписаны по-разному).
                if (!names.containsKey(ep.position)) {
                    ep.name.takeIf { n -> n.isNotBlank() && n != "Серия" }?.let { names[ep.position] = it }
                }
            }
        }
        val richest = perSource.maxByOrNull { it.size } ?: return UnitedEpisodes(emptyList())
        val episodes = richest.distinctBy { it.position }.sortedBy { it.position }.map { ep ->
            names[ep.position]?.let { ep.copy(name = it) } ?: ep
        }
        return UnitedEpisodes(episodes, bestQuality)
    }

    // ---- фасад для AnimeStreamResolver ----

    /**
     * Все озвучки тайтла как FlatTranslation — строго по одной на озвучку:
     * title — имя команды без хоста (группировка DubGroup на шаге озвучек тогда
     * схлопывается с одноимёнными рядами других провайдеров), серии — объединение
     * хостов, конкретный хост подбирается в [resolveStream] авто-фолбэком.
     */
    suspend fun fetchFlatTranslations(
        shikimoriId: Int,
        animeTitle: String,
        titleAliases: List<String> = emptyList(),
    ): List<FlatTranslation> =
        withContext(Dispatchers.IO) {
            val queries = linkedSetOf(animeTitle.trim())
            titleAliases.map { it.trim() }.filter { it.isNotEmpty() }.forEach(queries::add)
            runCatching { queries += AnimeStreamResolver.buildAnimeSearchQueries(animeTitle) }
            val releaseId = findReleaseId(queries.toList()) ?: run {
                KLog.i(TAG, "no anixart release for \"$animeTitle\"")
                return@withContext emptyList()
            }
            val info = getJson("/release/$releaseId", mapOf("extended_mode" to "true"))
                ?.optJSONObject("release")
            if (info != null && info.optBoolean("is_play_disabled", false)) {
                KLog.i(TAG, "release $releaseId play disabled")
                return@withContext emptyList()
            }
            val dubbers = fetchDubbers(releaseId)
            if (dubbers.isEmpty()) return@withContext emptyList()
            // A popular release has 30+ dubs and each dub may expose 1-3 hosts. Fetching every
            // /episode/{release}/{dub}/{source} listing took 60s+ and tripped the proxy's 429
            // limit. /episode/{release} already gives an accurate per-dub episode count, which
            // is all the picker needs; the actual link is resolved lazily by resolveStream().
            val releaseEpisodes = listOf(
                info?.optInt("episodes_released", 0) ?: 0,
                info?.optInt("episodes_total", 0) ?: 0
            ).maxOrNull()?.coerceAtLeast(1) ?: 1
            val rows = dubbers.mapNotNull { dubber ->
                val count = dubber.episodesCount.takeIf { it > 0 } ?: releaseEpisodes
                FlatTranslation(
                    source = hd.kinoshka.app.data.model.AnimeSourceType.ANIXART,
                    translationId = encodeTranslationId(releaseId, dubber.id),
                    title = dubber.name,
                    type = dubberType(dubber.isSub),
                    episodes = (1..count).map { number ->
                        AnimeEpisode(number = number, title = "Серия $number")
                    }
                )
            }
            // Do not delay the picker for this: after a short pause, fetch the first dub's
            // source list + episode URLs into the same caches resolveStream() reads. If the
            // proxy is busy/fails, playback falls back to the normal target path.
            dubbers.firstOrNull()?.let { top ->
                prefetchScope.launch {
                    delay(700L)
                    runCatching {
                        val sources = fetchSources(releaseId, top.id)
                        val source = sources.firstOrNull { it.name.contains("Kodik", true) }
                            ?: sources.firstOrNull()
                        if (source != null) fetchEpisodes(releaseId, top.id, source.id)
                    }
                }
            }
            rows
        }

    /**
     * Играемая ссылка серии: хосты озвучки перебираются по [orderSourcesForResolve],
     * подписанный target каждого резолвится в момент вызова (подпись живёт минуты —
     * листинг её не кэширует). Первый успешно разрешившийся хост побеждает.
     */
    suspend fun resolveStream(translationId: String, episodeNumber: Int): AnimeMediaStream? =
        withContext(Dispatchers.IO) {
            val ref = decodeTranslationId(translationId) ?: return@withContext null
            val allSources = fetchSources(ref.releaseId, ref.dubberId)
            if (allSources.isEmpty()) return@withContext null
            // Legacy v1-id с конкретным хостом: пробуем только его.
            val candidates = ref.sourceId?.let { only -> allSources.filter { it.id == only } }
                ?.takeIf { it.isNotEmpty() } ?: orderSourcesForResolve(allSources)
            for (source in candidates) {
                // Prefer a clean player URL if an older picker/prefetch already cached it.
                val cachedEpisodes = episodesCache["${ref.releaseId}:${ref.dubberId}:${source.id}"]
                    ?.data.orEmpty()
                val cached = findEpisodeForPlayback(cachedEpisodes, episodeNumber)
                if (cached != null) {
                    val stream = resolveEpisodeUrl(cached.url, cached.iframe)
                    if (stream != null) return@withContext stream
                    KLog.w(TAG, "cached host ${source.name} failed r=${ref.releaseId} ep=$episodeNumber, next")
                }
                // The picker no longer downloads every dub's episode list, so the fast path is
                // the signed target for just this episode: one small request, no 100-request
                // catalogue cascade. It is also IP-bound, but it is fetched at play time.
                val target = fetchTargetUrl(ref.releaseId, source.id, episodeNumber)
                    ?: (if (episodeNumber == 1) fetchTargetUrl(ref.releaseId, source.id, 0) else null)
                if (target != null) {
                    val stream = resolveEpisodeUrl(target.url, target.iframe)
                    if (stream != null) return@withContext stream
                }
                // Last resort for mirrors where /episode/target is unavailable: fetch the
                // single source's episode list and use its clean URL.
                val episodes = cachedEpisodes.ifEmpty {
                    runCatching { fetchEpisodes(ref.releaseId, ref.dubberId, source.id) }
                        .getOrDefault(emptyList())
                }
                val fallback = findEpisodeForPlayback(episodes, episodeNumber)
                if (fallback != null && fallback !== cached) {
                    val stream = resolveEpisodeUrl(fallback.url, fallback.iframe)
                    if (stream != null) return@withContext stream
                }
                KLog.w(TAG, "host ${source.name} failed r=${ref.releaseId} ep=$episodeNumber, next")
            }
            KLog.w(TAG, "all hosts failed r=${ref.releaseId} d=${ref.dubberId} ep=$episodeNumber")
            null
        }

    private suspend fun resolveEpisodeUrl(episodeUrl: String, iframe: Boolean): AnimeMediaStream? {
        var url = if (episodeUrl.startsWith("http")) episodeUrl else "https:$episodeUrl"
        val host = runCatching { java.net.URL(url).host.lowercase() }.getOrDefault("")
        val isKodik = host.contains("kodikplayer.com") || host.contains("kodik.info") ||
            host.contains("aniqit.com") || host.contains("anixis.com") || host.contains("aniqart.com")
        val isSibnet = host.contains("sibnet.ru")
        // Anixart marks Libria's iframe.php as iframe=false, so trusting that flag alone
        // passed an HTML player page straight to mpv. mpv then tried to parse HTML (503/404
        // from libria.fun) and the whole title failed even though the same dub also has a
        // working Kodik host. Treat this page as an embed, so a failed sniff falls through
        // to the next source instead of becoming a playable URL.
        val isHtmlPage = iframe || isHtmlEmbedPage(url)

        if (isKodik) {
            // Подпись Anixart (?d &s &ip) Kodik-механике мешает — чистим до path,
            // как делает anixapp (stripKodikQueryParams).
            val clean = url.substringBefore("?")
            val ladder = runCatching { AnimeStreamResolver.resolveKodikHls(clean) }.getOrNull()
            if (ladder.isNullOrEmpty()) return null
            val pick = QUALITY_PREFERENCE_DESC.firstOrNull { ladder.containsKey(it) }
                ?: ladder.keys.firstOrNull() ?: return null
            return AnimeMediaStream(
                url = ladder.getValue(pick),
                qualities = ladder,
                headers = AnimeStreamResolver.kodikPlaybackHeaders(),
                quality = pick
            )
        }

        if (!isHtmlPage && isDirectFile(url)) {
            return AnimeMediaStream(url = url, qualities = mapOf("Auto" to url))
        }

        // Sibnet shell.php и Libria iframe.php: скрап/сниф прямых ссылок.
        // Sibnet требует Referer — он приходит внутри ResolvedLink.headers.
        val resolved = runCatching { SmarthardApi.resolveLink(url) }.getOrNull()
        if (resolved != null) {
            val qualities = linkedMapOf<String, String>()
            AnimeStreamResolver.qualityFromLink(resolved.url, "720p")?.let { qualities[it] = resolved.url }
            if (qualities.isEmpty()) qualities["Auto"] = resolved.url
            return AnimeMediaStream(
                url = resolved.url,
                qualities = qualities,
                headers = resolved.headers,
                quality = qualities.keys.first()
            )
        }

        // Сырая ссылка без iframe-флага — честно отдаём как есть (плеер/WebView
        // разберётся); iframe-страницы без прямого видео не играем нативом.
        if (!isHtmlPage && !isSibnet) {
            KLog.w(TAG, "unresolved direct-ish url, passing through: $host")
            return AnimeMediaStream(url = url, qualities = mapOf("Auto" to url))
        }
        KLog.w(TAG, "unplayable embed without direct video: $host iframe=$iframe")
        return null
    }

    /** HTML-плеер Libria (iframe.php) — не медиафайл, mpv его не откроет. */
    fun isHtmlEmbedPage(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host.lowercase() }.getOrDefault("")
        return host.contains("libria.fun") ||
            url.contains("/iframe.php", ignoreCase = true)
    }

    private fun isDirectFile(url: String): Boolean =
        Regex("""\.(mp4|m3u8|webm|mpd|mkv)([?#].*)?$""", RegexOption.IGNORE_CASE).containsMatchIn(url)

    /** Сброс кэшей листинга (авто-retry плеера после смены озвучки/зеркала). */
    fun evictCaches() {
        releaseIdCache.clear()
        dubbersCache.clear()
        sourcesCache.clear()
        episodesCache.clear()
        sourcesInFlight.clear()
    }
}
