package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Клиент плеера «Смотреть онлайн» Shikimori (страница /animes/{id}/watch): публичный API
 * cdnvideohub, который шикимориевский <video-player> дергает без авторизации и подписей.
 * Ключ — Shikimori anime id (агрегатор mali держит ту же нумерацию), видео хостится на
 * VK/OK CDN (okcdn.ru) и раздаётся прямыми HLS/DASH/MP4-ссылками с временными подписями.
 *
 * В каталоге только нелицензированные в РФ тайтлы: лицензированные (и весь хентай)
 * отвечают пустым 204 No Content — это нормальный отрицательный ответ, а не ошибка.
 * Параметр pub — id издателя Shikimori на cdnvideohub, зашит в разметку страницы просмотра.
 */
object ShikimoriVideoApi {
    private const val TAG = "ShikimoriVideoApi"

    private const val PLAYLIST_URL = "https://plapi.cdnvideohub.com/api/v1/player/sv/playlist"
    private const val VIDEO_URL = "https://plapi.cdnvideohub.com/api/v1/player/sv/video"
    private const val PUBLISHER_ID = "3058"
    private const val AGGREGATOR = "mali"

    /**
     * cdnvideohub checks this referer for /sv/video. It is only an HTTP header
     * value, not a request to the site, so a blocked mirror does not matter.
     * Default is the canonical Shikimori host; a signed remote config may
     * override it via [SourceEndpointConfig.shikimoriWebBaseUrl].
     */
    val REFERER: String
        get() = SourceEndpointConfig.shikimoriWebBaseUrl()

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Safari/537.36"

    private data class CacheEntry<T>(val data: T, val timestamp: Long)
    private const val PLAYLIST_TTL_MS = 10 * 60 * 1000L
    private const val NEGATIVE_TTL_MS = 3 * 60 * 1000L
    private const val RATE_LIMIT_RETRIES = 2
    private const val RATE_LIMIT_BACKOFF_MS = 900L

    private val playlistCache = ConcurrentHashMap<Int, CacheEntry<List<CvhItem>>>()
    private val playlistTitleCache = ConcurrentHashMap<Int, String>()
    private val resolvedCache = ConcurrentHashMap<String, CacheEntry<ResolvedVideo?>>()
    /** Serializes /sv/video misses: a burst triggers HTTP 429, and concurrent callers would just multiply it. */
    private val videoFetchMutex = Mutex()

    private val client by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /** Один элемент плейлиста: серия тайтла в конкретной озвучке/сабах. */
    data class CvhItem(
        val vkId: String,
        val voiceStudio: String,
        val voiceType: String,
        val season: Int,
        val episode: Int
    )

    /** Итог резолва vkId: играющая ссылка + лестница конкретных вариантов (пустая — если
     *  мастер-плейлист не скачался/не распарсился, тогда играем сам мастер). */
    data class ResolvedVideo(
        val url: String,
        val qualities: Map<String, String>
    )

    // ---- листинг ----

    /** Плейлист тайтла по Shikimori anime_id; кэш 10 мин (пустой — 3 мин). */
    suspend fun loadPlaylist(shikimoriId: Int): List<CvhItem> = withContext(Dispatchers.IO) {
        if (shikimoriId <= 0) return@withContext emptyList()
        playlistCache[shikimoriId]?.let { entry ->
            val age = System.currentTimeMillis() - entry.timestamp
            val valid = if (entry.data.isEmpty()) age < NEGATIVE_TTL_MS else age < PLAYLIST_TTL_MS
            if (valid) return@withContext entry.data
            playlistCache.remove(shikimoriId)
        }

        val parsed = parsePlaylist(get("$PLAYLIST_URL?pub=$PUBLISHER_ID&id=$shikimoriId&aggr=$AGGREGATOR"))
        parsed.title?.takeIf { it.isNotBlank() }?.let { playlistTitleCache[shikimoriId] = it }
        val items = parsed.items
        KLog.i(TAG, "loadPlaylist($shikimoriId): ${items.size} items, title=${parsed.title}")
        playlistCache[shikimoriId] = CacheEntry(items, System.currentTimeMillis())
        items
    }

    /** Human-readable title reported by the playlist API (used to reject a mismatched id). */
    fun playlistTitle(shikimoriId: Int): String? = playlistTitleCache[shikimoriId]

    data class ParsedPlaylist(val title: String?, val items: List<CvhItem>)

    /** Чистый разбор ответа playlist API (с нативным fast-path, если провайдер установлен). */
    fun parsePlaylist(body: String?): ParsedPlaylist = runCatching {
        ShikimoriVideoNative.parsePlaylist(body)?.let { (title, items) ->
            return ParsedPlaylist(title, items)
        }
        if (body.isNullOrBlank()) return ParsedPlaylist(null, emptyList()) // 204 лицензированных/хентая
        val root = JSONObject(body)
        val title = root.optString("titleName").takeIf { it.isNotBlank() }
        val items = root.optJSONArray("items") ?: return ParsedPlaylist(title, emptyList())
        ParsedPlaylist(title, buildList {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val vkId = item.optString("vkId").takeIf { it.isNotBlank() } ?: continue
                add(
                    CvhItem(
                        vkId = vkId,
                        voiceStudio = item.optString("voiceStudio"),
                        voiceType = item.optString("voiceType"),
                        season = item.optInt("season", 1),
                        // У полнометражек episode бывает 0 — считаем такой тайтл одной серией.
                        episode = item.optInt("episode", 0).takeIf { it > 0 } ?: 1
                    )
                )
            }
        })
    }.getOrDefault(ParsedPlaylist(null, emptyList()))

    /** Ключ ряда озвучки: студия + категория перевода. Все варианты озвучки одной студии
     *  (Многоголосый/Одноголосый/Двухголосый) — один ряд: Shikimori иногда помечает одну
     *  серию другим voiceType, и раньше такая серия откалывалась в отдельный ряд «1 эп.». */
    fun rowKey(item: CvhItem): String {
        val studio = item.voiceStudio.trim().lowercase()
        if (studio.isNotBlank()) {
            val category = if (isSubtitleType(item.voiceType)) "sub" else "voice"
            return "$studio|$category"
        }
        return "|${item.voiceType.trim().lowercase()}"
    }

    private fun isSubtitleType(type: String): Boolean =
        type.equals("Субтитры", ignoreCase = true) ||
            type.contains("субтитр", ignoreCase = true) ||
            type.equals("sub", ignoreCase = true) ||
            type.equals("subtitles", ignoreCase = true)

    /** Стабильный id ряда для persisted-ключей плеера (как у SmarthardApi). */
    fun translationIdOf(rowKey: String): String =
        "cvh" + (rowKey.hashCode() and 0x7fffffff)

    /** Название ряда: студия; без неё — тип перевода. */
    fun rowTitle(item: CvhItem): String = item.voiceStudio.ifBlank {
        when (item.voiceType) {
            "Субтитры" -> "Субтитры"
            "Оригинал" -> "Оригинал"
            else -> "Неизвестная озвучка"
        }
    }

    /** "sub" для сабов — пикер рисует иконку CC и подпись «Субтитры». */
    fun rowType(item: CvhItem): String =
        if (isSubtitleType(item.voiceType)) "sub" else "voice"

    // ---- резолв ссылки ----

    /**
     * vkId -> играющие ссылки. Основная — мастер-HLS c okcdn.ru; из него же собирается
     * лестница конкретных вариантов (RESOLUTION -> абсолютный URL варианта) для
     * переключателя качеств. okcdn не требует Referer — достаточно UA. Результат кэшируется
     * (успех 10 мин, неудача 3 мин): проба качества при листинге и последующее
     * воспроизведение серии резолвят один и тот же vkId — без кэша это дубль запросов.
     * HTTP 429/5xx и сетевые сбои не кэшируются негативно: после лимита резолв должен
     * восстановиться, а не отдавать null ещё 3 минуты.
     */
    suspend fun resolveVideo(vkId: String): ResolvedVideo? = withContext(Dispatchers.IO) {
        if (vkId.isBlank()) return@withContext null
        cachedResolution(vkId)?.let { return@withContext it.value }
        val fetch = videoFetchMutex.withLock {
            // Another coroutine may have resolved (or definitively failed) this vkId while we waited.
            cachedResolution(vkId)?.let { return@withLock VideoFetch(it.value, cacheable = false) }
            fetchVideoWithRetry(vkId)
        }
        if (fetch.cacheable) {
            resolvedCache[vkId] = CacheEntry(fetch.video, System.currentTimeMillis())
        }
        fetch.video
    }

    private data class CachedResolution(val value: ResolvedVideo?)

    private fun cachedResolution(vkId: String): CachedResolution? {
        val entry = resolvedCache[vkId] ?: return null
        val age = System.currentTimeMillis() - entry.timestamp
        val valid = if (entry.data == null) age < NEGATIVE_TTL_MS else age < PLAYLIST_TTL_MS
        if (valid) return CachedResolution(entry.data)
        resolvedCache.remove(vkId)
        return null
    }

    private data class VideoFetch(val video: ResolvedVideo?, val cacheable: Boolean)

    /** HTTP 429 from cdnvideohub is a transient per-IP limit, not a verdict on the video. */
    fun shouldRetryShikimoriVideoRequest(statusCode: Int?, attempt: Int): Boolean =
        statusCode == 429 && attempt < RATE_LIMIT_RETRIES

    /** Only definitive failures may poison the 3-minute negative cache; 429/5xx/network may recover. */
    fun isDefinitiveShikimoriVideoFailure(statusCode: Int?): Boolean =
        statusCode != null && statusCode != 429 && statusCode < 500

    private suspend fun fetchVideoWithRetry(vkId: String): VideoFetch {
        var attempt = 0
        while (true) {
            val result = httpGet("$VIDEO_URL/$vkId")
            val statusCode = result?.code
            if (shouldRetryShikimoriVideoRequest(statusCode, attempt)) {
                attempt++
                KLog.w(TAG, "resolveVideo($vkId): HTTP $statusCode, retry $attempt")
                delay(RATE_LIMIT_BACKOFF_MS * attempt)
                continue
            }
            if (result == null || statusCode !in 200..299) {
                KLog.w(TAG, "resolveVideo($vkId): failed (${statusCode ?: "network"})")
                return VideoFetch(null, cacheable = isDefinitiveShikimoriVideoFailure(statusCode))
            }
            val hls = parseVideoHlsUrl(result.body) ?: run {
                KLog.w(TAG, "resolveVideo($vkId): no hlsUrl in response")
                return VideoFetch(null, cacheable = true)
            }
            return VideoFetch(
                video = ResolvedVideo(url = hls, qualities = parseMasterVariants(hls)),
                cacheable = true
            )
        }
    }

    /**
     * Выбрасывает кэш резолва: с конкретным vkId — только его, без — весь. Нужен авто-retry
     * плеера: переигранная из кэша подписанная ссылка (CDN отвечал 400) лечится только
     * свежим резолвом с новой подписью.
     */
    fun evictResolveCache(vkId: String?) {
        if (vkId == null) resolvedCache.clear() else resolvedCache.remove(vkId)
    }

    /** HLS URL из JSON ответа /sv/video (`sources.hlsUrl`); принимаются только http(s)-ссылки. */
    fun parseVideoHlsUrl(body: String?): String? = body
        ?.let { runCatching { JSONObject(it).optJSONObject("sources")?.optString("hlsUrl") }.getOrNull() }
        ?.takeIf { it.startsWith("http") }

    /** Варианты из мастер-плейлиста: "720p" -> URL уровня; одинаковые высоты — первый. */
    private suspend fun parseMasterVariants(masterUrl: String): Map<String, String> {
        val text = get(masterUrl) ?: return emptyMap()
        return parseMasterVariantsFromText(text, masterUrl)
    }

    /**
     * Чистый разбор уже скачанного мастер-плейлиста: "720p" -> абсолютный URL варианта.
     * Относительные ссылки разрешаются от [masterUrl]; одинаковые высоты — первый вариант.
     */
    fun parseMasterVariantsFromText(masterBody: String, masterUrl: String): Map<String, String> {
        ShikimoriVideoNative.parseMasterVariants(masterBody, masterUrl)?.let { return it }
        val variants = LinkedHashMap<String, String>()
        var pendingHeight = 0
        for (raw in masterBody.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF") -> {
                    pendingHeight = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val height = pendingHeight
                    pendingHeight = 0
                    if (height <= 0) continue
                    val absolute = runCatching { java.net.URI(masterUrl).resolve(line).toString() }
                        .getOrNull() ?: continue
                    variants.putIfAbsent("${height}p", absolute)
                }
            }
        }
        if (variants.isEmpty()) {
            KLog.d(TAG, "parseMasterVariants: no RESOLUTION levels in master")
        }
        return variants
    }

    /**
     * Origin для веб-базы Shikimori (`scheme://host[:port]`, без завершающего `/`).
     * cdnvideohub требует его в паре с Referer для `/sv/video` — без Origin отвечает 403.
     * Для не-URL значения (fallback) возвращает строку без хвостовых слэшей.
     */
    fun originOf(baseUrl: String): String {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull()
        val scheme = uri?.scheme
        val host = uri?.host
        if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
            return if (uri.port > 0) "$scheme://$host:${uri.port}" else "$scheme://$host"
        }
        return trimmed.trimEnd('/')
    }

    /**
     * Заголовки GET-запросов к cdnvideohub/okcdn: Origin всегда согласован с Referer
     * (включая remote-config override `shikimori.web`).
     */
    fun requestHeaders(referer: String = REFERER): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        put("Referer", referer)
        originOf(referer).takeIf { it.isNotBlank() }?.let { put("Origin", it) }
        put("Accept", "application/json")
    }

    private data class HttpResult(val code: Int, val body: String)

    private fun httpGet(url: String): HttpResult? = runCatching {
        val builder = Request.Builder().url(url)
        requestHeaders().forEach { (name, value) -> builder.header(name, value) }
        val request = builder.build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                KLog.w(TAG, "GET -> HTTP ${response.code}")
            }
            HttpResult(response.code, body)
        }
    }.getOrNull()

    private fun get(url: String): String? =
        httpGet(url)?.takeIf { it.code in 200..299 }?.body
}

