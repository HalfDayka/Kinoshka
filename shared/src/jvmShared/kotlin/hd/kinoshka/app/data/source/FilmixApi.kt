package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Filmix: фильмы и сериалы через API `filmixapp.cyou/api/v2/`.
 *
 * Как и Lampa-плагин, источник работает только с привязанным аккаунтом: анонимный
 * `post/<id>` отдаёт пустой `player_links`, поэтому `resolve` без токена сразу
 * возвращает ошибку NOT_LINKED без сетевых запросов. Привязка — device-code flow:
 * `token_request` выдаёт `user_code` (вводится на filmix.ac/consoles) и будущий
 * `user_dev_token = code`; до подтверждения `user_profile` возвращает пустой ответ,
 * после подтверждения — `user_data` (login/PRO-флаги).
 *
 * Токен и URL с токеном никогда не логируются. Заголовки потоков — только
 * браузерный User-Agent (Lampa играет прямые ссылки без Referer).
 */
object FilmixApi {
    private const val TAG = "FilmixApi"

    const val API_BASE = "http://filmixapp.cyou/api/v2/"

    private const val AUTH_APK = "1.1.3"
    private const val CONTENT_APK = "2.0.1"
    private const val DEVICE_NAME = "Xiaomi"
    private const val DEVICE_OS = "11"
    private const val DEVICE_VENDOR = "Xiaomi"

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private const val MIN_QUALITY = 144
    private const val MAX_QUALITY = 4320

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val streamHeaders: Map<String, String> = mapOf("User-Agent" to USER_AGENT)

    private val qualityPreference = listOf("2160p", "1440p", "1080p", "720p", "480p", "360p", "240p")

    // ---------------------------------------------------------------- models

    data class FilmixSearchItem(
        val id: String,
        val title: String,
        val originalTitle: String? = null,
        val year: Int? = null,
        val altName: String? = null,
        val kind: MovieContentKind = MovieContentKind.MOVIE
    )

    data class FilmixMovieLink(
        val translation: String,
        val link: String,
        val qualities: List<Int> = emptyList()
    )

    data class FilmixEpisodeLink(
        val voice: String,
        val season: Int,
        val episode: Int,
        val link: String,
        val qualities: List<Int> = emptyList()
    )

    data class FilmixPostData(
        val movieLinks: List<FilmixMovieLink> = emptyList(),
        val episodes: List<FilmixEpisodeLink> = emptyList()
    )

    /**
     * Ответ `token_request`. [expireSec] — значение поля `expire` как его отдал API:
     * live-сервер возвращает абсолютную Unix-метку в секундах, но маленькие значения
     * трактуются как TTL. [expiresAtMs] нормализует оба варианта.
     */
    data class FilmixLinkCode(
        val status: String,
        val code: String,
        val userCode: String,
        val expireSec: Long? = null
    ) {
        val isOk: Boolean
            get() = status.equals("ok", ignoreCase = true) && code.isNotBlank() && userCode.isNotBlank()

        fun expiresAtMs(nowMs: Long = System.currentTimeMillis()): Long? {
            val raw = expireSec ?: return null
            if (raw <= 0L) return null
            return if (raw >= 1_000_000_000L) raw * 1000L else nowMs + raw * 1000L
        }

        override fun toString(): String =
            "FilmixLinkCode(status=$status, code=<redacted>, userCode=$userCode, expireSec=$expireSec)"
    }

    data class FilmixProfile(
        val login: String? = null,
        val isPro: Boolean = false,
        val isProPlus: Boolean = false,
        val proDate: String? = null
    )

    sealed interface FilmixFetchResult<out T> {
        data class Success<T>(val value: T) : FilmixFetchResult<T>
        data class AuthInvalid(val httpStatus: Int? = null) : FilmixFetchResult<Nothing>
        data class HttpError(val code: Int, val retryAfter: String? = null) : FilmixFetchResult<Nothing>
        data class NetworkError(val error: Throwable) : FilmixFetchResult<Nothing>
        data class ParseError(val format: String? = null) : FilmixFetchResult<Nothing>
    }

    enum class FilmixResolveFailure {
        NOT_LINKED,
        AUTH_INVALID,
        NETWORK,
        NO_MATCH,
        NO_LINKS,
        PARSE_ERROR
    }

    sealed interface FilmixResolveResult {
        data class Success(val parse: DdbbStreamResolver.SourceParse) : FilmixResolveResult
        data class Failure(
            val reason: FilmixResolveFailure,
            val httpStatus: Int? = null
        ) : FilmixResolveResult
    }

    // ---------------------------------------------------------------- auth endpoints

    /** Запрос кода привязки устройства. Возвращает null при сети/ошибке/не-ok ответе. */
    suspend fun requestLinkCode(deviceId: String): FilmixLinkCode? {
        val id = deviceId.trim()
        if (id.isEmpty()) return null
        return when (val response = get(tokenRequestUrl(id))) {
            is RawResponse.Ok -> parseLinkCode(response.body)
            is RawResponse.HttpError -> {
                KLog.w(TAG, "token_request HTTP ${response.code}")
                null
            }
            is RawResponse.NetworkError -> {
                KLog.w(TAG, "token_request failed: ${response.error.javaClass.simpleName}")
                null
            }
        }
    }

    /** Public for unit tests. */
    fun parseLinkCode(body: String): FilmixLinkCode? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        val status = root.string("status").orEmpty()
        val code = root.string("code").orEmpty()
        val userCode = (root.string("user_code") ?: root.string("userCode")).orEmpty()
        val expire = root.long("expire") ?: root.long("expire_sec") ?: root.long("expires_in")
        if (!status.equals("ok", ignoreCase = true)) return null
        if (code.isBlank() || userCode.isBlank()) return null
        return FilmixLinkCode(
            status = status,
            code = code,
            userCode = userCode.trim(),
            expireSec = expire
        )
    }

    /**
     * Профиль привязанного устройства. Пустой ответ `{}` / отсутствие `user_data`
     * (код ещё не подтверждён или токен отозван) — [FilmixFetchResult.AuthInvalid].
     */
    suspend fun fetchProfileOutcome(deviceId: String, token: String): FilmixFetchResult<FilmixProfile> {
        val id = deviceId.trim()
        val cleanToken = token.trim()
        if (id.isEmpty() || cleanToken.isEmpty()) return FilmixFetchResult.AuthInvalid(null)
        return when (val response = get(userProfileUrl(id, cleanToken))) {
            is RawResponse.Ok -> parseProfileOutcome(response.body)
            is RawResponse.HttpError -> if (response.code == 401) {
                FilmixFetchResult.AuthInvalid(response.code)
            } else {
                FilmixFetchResult.HttpError(response.code, response.retryAfter)
            }
            is RawResponse.NetworkError -> FilmixFetchResult.NetworkError(response.error)
        }
    }

    suspend fun fetchProfile(deviceId: String, token: String): FilmixProfile? =
        (fetchProfileOutcome(deviceId, token) as? FilmixFetchResult.Success)?.value

    /** Public for unit tests. */
    fun parseProfileOutcome(body: String): FilmixFetchResult<FilmixProfile> {
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: return FilmixFetchResult.ParseError("invalid_json")
        val root = element as? JsonObject ?: return FilmixFetchResult.ParseError("not_object")
        val userData = root["user_data"] as? JsonObject
            ?: return FilmixFetchResult.AuthInvalid(null)
        if (userData.isEmpty()) return FilmixFetchResult.AuthInvalid(null)
        val login = userData.string("login")?.takeIf { it.isNotBlank() }
        val hasAnyKnownField = login != null ||
            userData.containsKey("is_pro") ||
            userData.containsKey("is_pro_plus")
        if (!hasAnyKnownField) return FilmixFetchResult.AuthInvalid(null)
        return FilmixFetchResult.Success(
            FilmixProfile(
                login = login,
                isPro = userData.bool("is_pro"),
                isProPlus = userData.bool("is_pro_plus"),
                proDate = userData.string("pro_date")?.takeIf { it.isNotBlank() }
            )
        )
    }

    fun parseProfile(body: String): FilmixProfile? =
        (parseProfileOutcome(body) as? FilmixFetchResult.Success)?.value

    // ---------------------------------------------------------------- search / post endpoints

    suspend fun searchResult(
        query: String,
        token: String = ""
    ): FilmixFetchResult<List<FilmixSearchItem>> {
        val clean = query.trim()
        if (clean.isEmpty()) return FilmixFetchResult.Success(emptyList())
        return when (val response = get(searchUrl(clean, token.trim()))) {
            is RawResponse.Ok -> parseSearchOutcome(response.body)
            is RawResponse.HttpError -> if (response.code == 401) {
                FilmixFetchResult.AuthInvalid(response.code)
            } else {
                FilmixFetchResult.HttpError(response.code, response.retryAfter)
            }
            is RawResponse.NetworkError -> FilmixFetchResult.NetworkError(response.error)
        }
    }

    suspend fun search(query: String, token: String = ""): List<FilmixSearchItem> =
        (searchResult(query, token) as? FilmixFetchResult.Success)?.value.orEmpty()

    /** Public for unit tests. Malformed bodies yield an empty list. */
    fun parseSearch(body: String): List<FilmixSearchItem> =
        (runCatching { parseSearchOutcome(body) }.getOrNull() as? FilmixFetchResult.Success)?.value.orEmpty()

    private fun parseSearchOutcome(body: String): FilmixFetchResult<List<FilmixSearchItem>> {
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: return FilmixFetchResult.ParseError("invalid_json")
        val items = when (element) {
            is JsonArray -> parseSearchArray(element)
            is JsonObject -> {
                val wrapped = sequenceOf("results", "items", "posts", "data", "search")
                    .mapNotNull { element[it] }
                    .firstOrNull { it is JsonArray || it is JsonObject }
                when (wrapped) {
                    is JsonArray -> parseSearchArray(wrapped)
                    is JsonObject -> parseSearchObject(wrapped)
                    else -> if (element.values.any { it is JsonObject && (it.string("title") != null || it.string("original_title") != null) }) {
                        parseSearchObject(element)
                    } else {
                        return FilmixFetchResult.ParseError("unexpected_shape")
                    }
                }
            }
            else -> return FilmixFetchResult.ParseError("unexpected_shape")
        }
        return FilmixFetchResult.Success(items)
    }

    private fun parseSearchArray(array: JsonArray): List<FilmixSearchItem> =
        array.mapNotNull { element -> (element as? JsonObject)?.let(::parseSearchItem) }

    private fun parseSearchObject(obj: JsonObject): List<FilmixSearchItem> =
        obj.values.mapNotNull { element -> (element as? JsonObject)?.let(::parseSearchItem) }

    private fun parseSearchItem(obj: JsonObject): FilmixSearchItem? {
        val id = obj.string("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val title = obj.string("title")?.trim().orEmpty()
        val original = obj.string("original_title")?.trim()?.takeIf { it.isNotEmpty() }
        if (title.isBlank() && original.isNullOrBlank()) return null
        val altName = obj.string("alt_name")?.trim()?.takeIf { it.isNotEmpty() }
        val year = obj.int("year")?.takeIf { it in 1800..2200 } ?: yearFromAltName(altName)
        val kind = if (isSeriesItem(obj)) MovieContentKind.SERIES else MovieContentKind.MOVIE
        return FilmixSearchItem(
            id = id,
            title = title.ifBlank { original.orEmpty() },
            originalTitle = original,
            year = year,
            altName = altName,
            kind = kind
        )
    }

    private fun isSeriesItem(obj: JsonObject): Boolean = when (val element = obj["serial_stats"]) {
        null, is JsonNull -> false
        is JsonArray -> element.isNotEmpty()
        is JsonObject -> element.isNotEmpty()
        is JsonPrimitive -> {
            val raw = element.contentOrNull?.trim()?.lowercase().orEmpty()
            raw.isNotEmpty() && raw != "null" && raw != "0" && raw != "false" && raw != "[]" && raw != "{}"
        }
    }

    private fun yearFromAltName(altName: String?): Int? {
        val slug = altName?.trim().orEmpty()
        if (slug.isEmpty()) return null
        val tail = slug.split('-').lastOrNull()?.toIntOrNull()
        if (tail != null && tail in 1800..2200) return tail
        return Regex("""(?:19|20)\d{2}""").findAll(slug).lastOrNull()?.value?.toIntOrNull()
    }

    /**
     * Лучший релиз из выдачи поиска. Требуется точное нормализованное совпадение
     * с `title` или `original_title`; kind (если известен) и год (±2) фильтруют
     * однофамильцев и ремейки. Без года запроса точное совпадение названия допускается.
     */
    fun matchRelease(
        items: List<FilmixSearchItem>,
        titles: List<String>,
        year: Int?,
        kind: MovieContentKind = MovieContentKind.UNKNOWN
    ): FilmixSearchItem? {
        val wanted = titles.map { KodikMovieParser.normalizeTitle(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (wanted.isEmpty() || items.isEmpty()) return null
        var best: FilmixSearchItem? = null
        var bestScore = Int.MIN_VALUE
        for (item in items) {
            if (kind != MovieContentKind.UNKNOWN && item.kind != kind) continue
            val candidateTitles = listOfNotNull(item.title, item.originalTitle)
                .map { KodikMovieParser.normalizeTitle(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            val matchedIndex = candidateTitles
                .map { wanted.indexOf(it) }
                .filter { it >= 0 }
                .minOrNull() ?: continue
            var score = 0
            val itemYear = item.year
            if (year != null && itemYear != null) {
                val diff = kotlin.math.abs(itemYear - year)
                if (diff > 2) continue
                score += when (diff) {
                    0 -> 200
                    1 -> 120
                    2 -> 40
                    else -> 0
                }
            }
            if (kind != MovieContentKind.UNKNOWN) score += 30
            score += (wanted.size - matchedIndex).coerceAtLeast(0) * 2
            if (KodikMovieParser.normalizeTitle(item.title) in wanted) score += 2
            if (score > bestScore) {
                bestScore = score
                best = item
            }
        }
        return best
    }

    suspend fun fetchPostResult(id: String, token: String): FilmixFetchResult<FilmixPostData> {
        val cleanId = id.trim()
        val cleanToken = token.trim()
        if (cleanId.isEmpty()) return FilmixFetchResult.ParseError("empty_id")
        if (cleanToken.isEmpty()) return FilmixFetchResult.AuthInvalid(null)
        return when (val response = get(postUrl(cleanId, cleanToken))) {
            is RawResponse.Ok -> parsePostOutcome(response.body)
            is RawResponse.HttpError -> if (response.code == 401) {
                FilmixFetchResult.AuthInvalid(response.code)
            } else {
                FilmixFetchResult.HttpError(response.code, response.retryAfter)
            }
            is RawResponse.NetworkError -> FilmixFetchResult.NetworkError(response.error)
        }
    }

    private fun parsePostOutcome(body: String): FilmixFetchResult<FilmixPostData> {
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: return FilmixFetchResult.ParseError("invalid_json")
        val root = element as? JsonObject ?: return FilmixFetchResult.ParseError("not_object")
        return FilmixFetchResult.Success(parsePostObject(root))
    }

    /** Public for unit tests. Broken JSON yields empty data. */
    fun parsePost(body: String): FilmixPostData {
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return FilmixPostData()
        val root = element as? JsonObject ?: return FilmixPostData()
        return parsePostObject(root)
    }

    fun parseMovieLinks(body: String): List<FilmixMovieLink> = parsePost(body).movieLinks

    fun parsePlaylist(body: String): List<FilmixEpisodeLink> = parsePost(body).episodes

    private fun parsePostObject(root: JsonObject): FilmixPostData {
        val links = resolvePlayerLinks(root)
        val movieLinks = parseMovieLinksElement(links?.get("movie"))
        val episodes = parsePlaylistElement(links?.get("playlist"))
        return FilmixPostData(movieLinks = movieLinks, episodes = episodes)
    }

    private fun resolvePlayerLinks(root: JsonObject): JsonObject? {
        val raw = root["player_links"]
        val resolved: JsonObject? = when (raw) {
            is JsonObject -> raw
            is JsonPrimitive -> raw.contentOrNull?.trim()
                ?.takeIf { it.startsWith("{") }
                ?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() as? JsonObject }
            else -> null
        }
        if (resolved != null) return resolved
        // Tolerate callers passing the player_links object itself.
        if (root.containsKey("movie") || root.containsKey("playlist")) return root
        return null
    }

    private fun parseMovieLinksElement(element: JsonElement?): List<FilmixMovieLink> {
        if (element == null || element is JsonNull) return emptyList()
        val entries = ArrayList<Pair<String?, JsonElement>>()
        when (element) {
            is JsonArray -> element.forEach { entries += null to it }
            is JsonObject -> element.forEach { (key, value) -> entries += key to value }
            is JsonPrimitive -> {
                val nested = element.contentOrNull?.trim()
                if (!nested.isNullOrEmpty() && (nested.startsWith("[") || nested.startsWith("{"))) {
                    val parsed = runCatching { json.parseToJsonElement(nested) }.getOrNull()
                    if (parsed != null) return parseMovieLinksElement(parsed)
                }
                return emptyList()
            }
        }
        val out = ArrayList<FilmixMovieLink>()
        entries.forEachIndexed { index, (key, value) ->
            val obj = value as? JsonObject
            val rawLink = when (value) {
                is JsonPrimitive -> value.contentOrNull
                is JsonObject -> obj?.string("link") ?: obj?.string("file") ?: obj?.string("url") ?: obj?.string("src")
                else -> null
            }
            val link = normalizeStreamUrl(rawLink) ?: return@forEachIndexed
            val fallbackTranslation = key?.trim()?.takeIf { it.isNotEmpty() && it.toIntOrNull() == null }
            val translation = obj?.string("translation")?.trim()?.takeIf { it.isNotEmpty() }
                ?: obj?.string("voice")?.trim()?.takeIf { it.isNotEmpty() }
                ?: obj?.string("name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackTranslation
                ?: "Озвучка ${index + 1}"
            val fromLink = extractPlaceholderQualities(link)
            val fromField = parseQualities(obj?.get("qualities"))
            val qualities = if (fromLink.isNotEmpty()) fromLink else fromField
            out += FilmixMovieLink(translation = translation, link = link, qualities = qualities)
        }
        return out
    }

    private fun parsePlaylistElement(element: JsonElement?): List<FilmixEpisodeLink> {
        if (element == null || element is JsonNull) return emptyList()
        val out = ArrayList<FilmixEpisodeLink>()
        when (element) {
            is JsonArray -> element.forEachIndexed { index, seasonElement ->
                parseSeasonElement(seasonElement, fallbackSeason = index + 1, out = out)
            }
            is JsonObject -> {
                val singleVoice = element.containsKey("episodes") &&
                    (element.containsKey("translation") || element.containsKey("voice") || element.containsKey("name"))
                if (singleVoice) {
                    val voice = element.string("translation")
                        ?: element.string("voice")
                        ?: element.string("name")
                        ?: "Filmix"
                    parseVoiceElement(element["episodes"], voice, fallbackSeason = 1, out = out)
                } else {
                    element.entries.forEachIndexed { index, (seasonKey, seasonValue) ->
                        val fallbackSeason = seasonKey.toIntOrNull()?.takeIf { it > 0 } ?: (index + 1)
                        parseSeasonElement(seasonValue, fallbackSeason, out)
                    }
                }
            }
            is JsonPrimitive -> {
                val nested = element.contentOrNull?.trim()
                if (!nested.isNullOrEmpty() && (nested.startsWith("{") || nested.startsWith("["))) {
                    val parsed = runCatching { json.parseToJsonElement(nested) }.getOrNull()
                    if (parsed != null) return parsePlaylistElement(parsed)
                }
            }
        }
        return out.distinctBy { Triple(it.voice, it.season, it.episode) }
    }

    private fun parseSeasonElement(
        seasonElement: JsonElement?,
        fallbackSeason: Int,
        out: MutableList<FilmixEpisodeLink>
    ) {
        when (seasonElement) {
            null, is JsonNull -> Unit
            is JsonObject -> {
                val wrapperVoice = seasonElement.containsKey("episodes") &&
                    (seasonElement.containsKey("translation") || seasonElement.containsKey("voice") || seasonElement.containsKey("name"))
                if (wrapperVoice) {
                    val voice = seasonElement.string("translation")
                        ?: seasonElement.string("voice")
                        ?: seasonElement.string("name")
                        ?: "Filmix"
                    parseVoiceElement(seasonElement["episodes"], voice, fallbackSeason, out)
                } else {
                    seasonElement.entries.forEachIndexed { index, (voiceKey, voiceValue) ->
                        val voice = voiceKey.trim().ifEmpty { "Озвучка ${index + 1}" }
                        parseVoiceElement(voiceValue, voice, fallbackSeason, out)
                    }
                }
            }
            is JsonArray -> {
                if (seasonElement.isEmpty()) return
                val voiceObjects = seasonElement.all { item ->
                    item is JsonObject && (item.containsKey("episodes") || item.containsKey("translation") || item.containsKey("voice"))
                }
                if (voiceObjects) {
                    seasonElement.forEachIndexed { index, item ->
                        val obj = item as JsonObject
                        val voice = obj.string("translation")
                            ?: obj.string("voice")
                            ?: obj.string("name")
                            ?: obj.string("title")
                            ?: "Озвучка ${index + 1}"
                        val episodes = obj["episodes"] ?: obj["playlist"] ?: obj["items"]
                        parseVoiceElement(episodes, voice, fallbackSeason, out)
                    }
                } else {
                    // Array of episodes without an outer voice map.
                    parseVoiceElement(seasonElement, "Filmix", fallbackSeason, out)
                }
            }
            is JsonPrimitive -> {
                val nested = elementText(seasonElement)
                if (!nested.isNullOrEmpty() && (nested.startsWith("{") || nested.startsWith("["))) {
                    val parsed = runCatching { json.parseToJsonElement(nested) }.getOrNull()
                    if (parsed != null) parseSeasonElement(parsed, fallbackSeason, out)
                }
            }
        }
    }

    private fun parseVoiceElement(
        episodesElement: JsonElement?,
        voice: String,
        fallbackSeason: Int,
        out: MutableList<FilmixEpisodeLink>
    ) {
        if (episodesElement == null || episodesElement is JsonNull) return
        when (episodesElement) {
            is JsonObject -> {
                if (episodesElement.containsKey("episodes") &&
                    (episodesElement.containsKey("translation") || episodesElement.containsKey("voice") || episodesElement.containsKey("name"))
                ) {
                    val nestedVoice = episodesElement.string("translation")
                        ?: episodesElement.string("voice")
                        ?: episodesElement.string("name")
                        ?: voice
                    parseVoiceElement(episodesElement["episodes"], nestedVoice, fallbackSeason, out)
                    return
                }
                episodesElement.entries.forEachIndexed { index, (_, episodeValue) ->
                    val seasonEp = parseEpisodeEntry(
                        element = episodeValue,
                        voice = voice,
                        fallbackSeason = fallbackSeason,
                        fallbackEpisode = index + 1
                    )
                    if (seasonEp != null) out += seasonEp
                }
            }
            is JsonArray -> episodesElement.forEachIndexed { index, episodeValue ->
                val seasonEp = parseEpisodeEntry(
                    element = episodeValue,
                    voice = voice,
                    fallbackSeason = fallbackSeason,
                    fallbackEpisode = index + 1
                )
                if (seasonEp != null) out += seasonEp
            }
            is JsonPrimitive -> {
                val nested = elementText(episodesElement)
                if (!nested.isNullOrEmpty() && (nested.startsWith("{") || nested.startsWith("["))) {
                    val parsed = runCatching { json.parseToJsonElement(nested) }.getOrNull()
                    if (parsed != null) parseVoiceElement(parsed, voice, fallbackSeason, out)
                }
            }
        }
    }

    private fun parseEpisodeEntry(
        element: JsonElement?,
        voice: String,
        fallbackSeason: Int,
        fallbackEpisode: Int
    ): FilmixEpisodeLink? {
        val obj = element as? JsonObject
        val rawLink = when (element) {
            is JsonPrimitive -> elementText(element)
            is JsonObject -> obj?.string("link") ?: obj?.string("file") ?: obj?.string("url") ?: obj?.string("src")
            else -> null
        }
        val link = normalizeStreamUrl(rawLink) ?: return null
        val qualities = parseQualities(obj?.get("qualities") ?: obj?.get("quality"))
        val (season, episode) = extractSeasonEpisode(link, fallbackSeason, fallbackEpisode)
        return FilmixEpisodeLink(
            voice = voice.trim().ifEmpty { "Filmix" },
            season = season,
            episode = episode,
            link = link,
            qualities = qualities
        )
    }

    private fun extractSeasonEpisode(
        link: String,
        fallbackSeason: Int,
        fallbackEpisode: Int
    ): Pair<Int, Int> {
        val probe = link.replace("%s", "0")
            .replace(Regex("""\[[^\]]*\d[^\]]*\]"""), "0")
        val strict = Regex("""(?i)s(\d{1,3})e(\d{1,4})_\d+\.mp4""").find(probe)
        if (strict != null) {
            val season = strict.groupValues[1].toIntOrNull()
            val episode = strict.groupValues[2].toIntOrNull()
            if (season != null && episode != null && season > 0 && episode > 0) {
                return season to episode
            }
        }
        val loose = Regex("""(?i)s(\d{1,3})e(\d{1,4})(?=[^0-9]|$)""")
            .find(probe.substringBefore('?'))
        if (loose != null) {
            val season = loose.groupValues[1].toIntOrNull()
            val episode = loose.groupValues[2].toIntOrNull()
            if (season != null && episode != null && season > 0 && episode > 0) {
                return season to episode
            }
        }
        return fallbackSeason to fallbackEpisode
    }

    // ---------------------------------------------------------------- ladders / SourceParse

    /**
     * Лестница фильма: плейсхолдер `[360,480,720,1080]` заменяется на конкретное
     * качество (как в Lampa `extractData`), либо `%s.mp4` → `<q>.mp4`, либо
     * `_<q>.mp4` в готовой ссылке. Без плейсхолдера ссылка остаётся `Auto`.
     */
    fun buildMovieLadder(
        linkTemplate: String,
        qualities: List<Int>,
        maxQuality: Int? = null
    ): Map<String, String> = buildLadder(linkTemplate, qualities, maxQuality)

    /** Лестница серии: `%s.mp4` → `<q>.mp4` (как Lampa getFile) с тем же fallback. */
    fun buildSeriesLadder(
        linkTemplate: String,
        qualities: List<Int>,
        maxQuality: Int? = null
    ): Map<String, String> = buildLadder(linkTemplate, qualities, maxQuality)

    private fun buildLadder(
        linkTemplate: String,
        rawQualities: List<Int>,
        maxQuality: Int?
    ): Map<String, String> {
        val template = normalizeStreamUrl(linkTemplate) ?: return emptyMap()
        val cap = maxQuality?.takeIf { it in MIN_QUALITY..MAX_QUALITY }
        val bracketRegex = Regex("""\[[^\]]*\d[^\]]*\]""")
        val hasBracket = bracketRegex.containsMatchIn(template)
        val hasPercent = template.contains("%s")
        val concreteRegex = Regex("""_(\d{3,4})\.mp4(?=$|\?)""")
        val hasConcrete = concreteRegex.containsMatchIn(template)

        val supplied = rawQualities
            .filter { it in MIN_QUALITY..MAX_QUALITY }
            .filter { cap == null || it <= cap }
            .distinct()
            .sorted()
        val effective = supplied.ifEmpty {
            if (hasBracket) {
                extractPlaceholderQualities(template)
                    .filter { it in MIN_QUALITY..MAX_QUALITY }
                    .filter { cap == null || it <= cap }
            } else emptyList()
        }

        val out = LinkedHashMap<String, String>()
        if (hasBracket) {
            for (q in effective) {
                val url = bracketRegex.replaceFirst(template, q.toString())
                if (isHttpUrl(url)) out["${q}p"] = url
            }
        }
        if (out.isEmpty() && hasPercent && effective.isNotEmpty()) {
            for (q in effective) {
                val url = if (template.contains("%s.mp4")) {
                    template.replace("%s.mp4", "$q.mp4")
                } else {
                    template.replace("%s", q.toString())
                }
                if (isHttpUrl(url)) out["${q}p"] = url
            }
        }
        if (out.isEmpty() && hasConcrete && effective.isNotEmpty()) {
            for (q in effective) {
                val url = concreteRegex.replaceFirst(template, "_${q}.mp4")
                if (isHttpUrl(url)) out["${q}p"] = url
            }
        }
        if (out.isEmpty() && !hasBracket && !hasPercent && !hasConcrete) {
            out["Auto"] = template
        }
        return out
    }

    /**
     * Сборка [DdbbStreamResolver.SourceParse] из разобранного `post`.
     * Фильм → voiceRows/ladders по озвучкам; сериал → DdbbEpisodeTrack с
     * dubId `filmix|<voice>` + voiceRows/ladders. Null, если играбельных ссылок нет.
     */
    fun buildSourceParse(
        post: FilmixPostData,
        isSeries: Boolean = post.episodes.isNotEmpty()
    ): DdbbStreamResolver.SourceParse? {
        if (isSeries && post.episodes.isNotEmpty()) return buildSeriesParse(post.episodes)
        if (post.movieLinks.isNotEmpty()) return buildMovieParse(post.movieLinks)
        if (post.episodes.isNotEmpty()) return buildSeriesParse(post.episodes)
        return null
    }

    private fun buildMovieParse(links: List<FilmixMovieLink>): DdbbStreamResolver.SourceParse? {
        if (links.isEmpty()) return null
        val voiceRows = LinkedHashMap<String, String>()
        val ladders = LinkedHashMap<String, Map<String, String>>()
        var defaultUrl: String? = null
        var defaultLadder: Map<String, String> = emptyMap()
        links.forEachIndexed { index, entry ->
            val ladder = buildMovieLadder(entry.link, entry.qualities)
            if (ladder.isEmpty()) return@forEachIndexed
            val best = bestRung(ladder) ?: return@forEachIndexed
            val translation = entry.translation.trim().ifBlank { "Озвучка ${index + 1}" }
            if (!voiceRows.containsKey(translation)) voiceRows[translation] = best.second
            ladders.putIfAbsent(best.second, ladder)
            if (defaultUrl == null) {
                defaultUrl = best.second
                defaultLadder = ladder
            }
        }
        val url = defaultUrl ?: return null
        return DdbbStreamResolver.SourceParse(
            sourceName = "Filmix",
            url = url,
            headers = streamHeaders,
            qualities = defaultLadder,
            voiceRows = voiceRows.map { it.key to it.value },
            ladders = ladders,
            headersByUrl = mapOf(url to streamHeaders)
        )
    }

    private fun buildSeriesParse(episodes: List<FilmixEpisodeLink>): DdbbStreamResolver.SourceParse? {
        if (episodes.isEmpty()) return null
        val byVoice = LinkedHashMap<String, MutableList<FilmixEpisodeLink>>()
        for (episode in episodes) {
            val voice = episode.voice.trim().ifBlank { "Filmix" }
            byVoice.getOrPut(voice) { ArrayList() } += episode
        }
        val tracks = ArrayList<DdbbEpisodeTrack>()
        val ladders = LinkedHashMap<String, Map<String, String>>()
        val voiceRows = LinkedHashMap<String, String>()
        for ((voice, rows) in byVoice) {
            val dubId = "filmix|$voice"
            val sorted = rows.sortedWith(compareBy({ it.season }, { it.episode }))
            for (episode in sorted) {
                val ladder = buildSeriesLadder(episode.link, episode.qualities)
                if (ladder.isEmpty()) continue
                val best = bestRung(ladder) ?: continue
                tracks += DdbbEpisodeTrack(
                    dubId = dubId,
                    dubTitle = voice,
                    seasonNumber = episode.season,
                    episodeNumber = episode.episode,
                    title = null,
                    playerUrl = best.second
                )
                ladders.putIfAbsent(best.second, ladder)
                voiceRows.putIfAbsent(voice, best.second)
            }
        }
        if (tracks.isEmpty()) return null
        val defaultUrl = tracks.first().playerUrl
        return DdbbStreamResolver.SourceParse(
            sourceName = "Filmix",
            url = defaultUrl,
            headers = streamHeaders,
            qualities = ladders[defaultUrl] ?: mapOf("Auto" to defaultUrl),
            voiceRows = voiceRows.map { it.key to it.value },
            tracks = tracks,
            ladders = ladders,
            headersByUrl = mapOf(defaultUrl to streamHeaders)
        )
    }

    private fun bestRung(ladder: Map<String, String>): Pair<String, String>? {
        if (ladder.isEmpty()) return null
        val bestKey = qualityPreference.firstOrNull { ladder.containsKey(it) }
            ?: ladder.keys.maxByOrNull { key ->
                Regex("""(\d+)""").find(key)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
        return bestKey?.let { it to ladder.getValue(it) }
    }

    // ---------------------------------------------------------------- resolve

    /**
     * Поиск по названиям из [request] (до 3 запросов), матчинг релиза и загрузка
     * `post/<id>`. Без токена сразу возвращает null (без сети).
     */
    suspend fun resolve(request: MoviePlaybackRequest, token: String): DdbbStreamResolver.SourceParse? =
        (resolveResult(request, token) as? FilmixResolveResult.Success)?.parse

    suspend fun resolveResult(
        request: MoviePlaybackRequest,
        token: String
    ): FilmixResolveResult {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) return FilmixResolveResult.Failure(FilmixResolveFailure.NOT_LINKED)
        val queries = request.titles.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(3)
        if (queries.isEmpty()) return FilmixResolveResult.Failure(FilmixResolveFailure.NO_MATCH)

        var matched: FilmixSearchItem? = null
        var lastSearchFailure: FilmixResolveResult.Failure? = null
        for (query in queries) {
            when (val result = searchResult(query, cleanToken)) {
                is FilmixFetchResult.Success -> {
                    val hit = matchRelease(result.value, request.titles, request.year, request.kind)
                    if (hit != null) {
                        matched = hit
                        break
                    }
                }
                is FilmixFetchResult.AuthInvalid -> return FilmixResolveResult.Failure(
                    FilmixResolveFailure.AUTH_INVALID,
                    result.httpStatus
                )
                is FilmixFetchResult.HttpError -> {
                    if (result.code == 401) {
                        return FilmixResolveResult.Failure(FilmixResolveFailure.AUTH_INVALID, result.code)
                    }
                    lastSearchFailure = FilmixResolveResult.Failure(FilmixResolveFailure.NETWORK, result.code)
                    break
                }
                is FilmixFetchResult.NetworkError -> {
                    lastSearchFailure = FilmixResolveResult.Failure(FilmixResolveFailure.NETWORK)
                    break
                }
                is FilmixFetchResult.ParseError -> {
                    lastSearchFailure = FilmixResolveResult.Failure(FilmixResolveFailure.PARSE_ERROR)
                    break
                }
            }
        }
        val hit = matched
        if (hit == null) {
            lastSearchFailure?.let { return it }
            KLog.i(TAG, "no release match (queries=${queries.size})")
            return FilmixResolveResult.Failure(FilmixResolveFailure.NO_MATCH)
        }

        return when (val postResult = fetchPostResult(hit.id, cleanToken)) {
            is FilmixFetchResult.Success -> {
                val parse = buildSourceParse(postResult.value)
                if (parse == null) {
                    KLog.w(TAG, "post ${hit.id} has no playable links")
                    FilmixResolveResult.Failure(FilmixResolveFailure.NO_LINKS)
                } else {
                    KLog.i(
                        TAG,
                        "resolved id=${hit.id}: voices=${parse.voiceRows.size} tracks=${parse.tracks.size} " +
                            "qualities=${parse.qualities.size}"
                    )
                    FilmixResolveResult.Success(parse)
                }
            }
            is FilmixFetchResult.AuthInvalid -> FilmixResolveResult.Failure(
                FilmixResolveFailure.AUTH_INVALID,
                postResult.httpStatus
            )
            is FilmixFetchResult.HttpError -> FilmixResolveResult.Failure(
                if (postResult.code == 401) FilmixResolveFailure.AUTH_INVALID else FilmixResolveFailure.NETWORK,
                postResult.code
            )
            is FilmixFetchResult.NetworkError -> FilmixResolveResult.Failure(FilmixResolveFailure.NETWORK)
            is FilmixFetchResult.ParseError -> FilmixResolveResult.Failure(FilmixResolveFailure.PARSE_ERROR)
        }
    }

    // ---------------------------------------------------------------- HTTP / URL helpers

    private sealed interface RawResponse {
        data class Ok(val code: Int, val body: String, val contentType: String?) : RawResponse
        data class HttpError(val code: Int, val retryAfter: String?) : RawResponse
        data class NetworkError(val error: Throwable) : RawResponse
    }

    private suspend fun get(url: String): RawResponse = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, text/plain, */*")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    RawResponse.Ok(
                        code = response.code,
                        body = response.body.string(),
                        contentType = response.header("Content-Type")
                    )
                } else {
                    KLog.w(TAG, "HTTP ${response.code} on api request")
                    RawResponse.HttpError(response.code, response.header("Retry-After"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            KLog.w(TAG, "request failed: ${e.javaClass.simpleName}")
            RawResponse.NetworkError(e)
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun contentQuery(token: String): String =
        "user_dev_apk=$CONTENT_APK&user_dev_id=&user_dev_name=$DEVICE_NAME&user_dev_os=$DEVICE_OS" +
            "&user_dev_token=${enc(token)}&user_dev_vendor=$DEVICE_VENDOR"

    private fun authQuery(deviceId: String, token: String): String =
        "user_dev_apk=$AUTH_APK&user_dev_id=${enc(deviceId)}&user_dev_name=$DEVICE_NAME&user_dev_os=$DEVICE_OS" +
            "&user_dev_vendor=$DEVICE_VENDOR&user_dev_token=${enc(token)}"

    private fun searchUrl(query: String, token: String): String =
        API_BASE + "search?story=" + enc(query) + "&" + contentQuery(token)

    private fun postUrl(id: String, token: String): String =
        API_BASE + "post/" + enc(id) + "?" + contentQuery(token)

    private fun tokenRequestUrl(deviceId: String): String =
        API_BASE + "token_request?" + authQuery(deviceId, "")

    private fun userProfileUrl(deviceId: String, token: String): String =
        API_BASE + "user_profile?" + authQuery(deviceId, token)

    // ---------------------------------------------------------------- parsing helpers

    private fun normalizeStreamUrl(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!value.startsWith("http://", ignoreCase = true) && !value.startsWith("https://", ignoreCase = true)) {
            return null
        }
        if (value.any { it.isWhitespace() }) return null
        return value
    }

    private fun isHttpUrl(value: String): Boolean = normalizeStreamUrl(value) != null

    private fun extractPlaceholderQualities(link: String): List<Int> {
        val match = Regex("""\[([^\]]*\d[^\]]*)\]""").find(link) ?: return emptyList()
        return Regex("""\d{3,4}""").findAll(match.groupValues[1])
            .mapNotNull { it.value.toIntOrNull() }
            .filter { it in MIN_QUALITY..MAX_QUALITY }
            .distinct()
            .sorted()
            .toList()
    }

    private fun parseQualities(element: JsonElement?): List<Int> = parseQualityNumbers(element).distinct().sorted()

    private fun parseQualityNumbers(element: JsonElement?): List<Int> {
        if (element == null || element is JsonNull) return emptyList()
        val numbers = ArrayList<Int>()
        fun addRaw(raw: String?) {
            if (raw.isNullOrBlank()) return
            Regex("""\d{3,4}""").findAll(raw).forEach { match ->
                val quality = match.value.toIntOrNull()
                if (quality != null && quality in MIN_QUALITY..MAX_QUALITY) numbers += quality
            }
        }
        fun walk(el: JsonElement?) {
            when (el) {
                null, is JsonNull -> Unit
                is JsonPrimitive -> addRaw(el.contentOrNull)
                is JsonArray -> el.forEach { item ->
                    when (item) {
                        is JsonObject -> {
                            val raw = item.string("quality") ?: item.string("name") ?: item.string("label")
                            if (raw != null) addRaw(raw) else walk(item)
                        }
                        else -> walk(item)
                    }
                }
                is JsonObject -> {
                    val fromKeys = el.keys.flatMap { key ->
                        Regex("""\d{3,4}""").findAll(key).mapNotNull { it.value.toIntOrNull() }
                            .filter { it in MIN_QUALITY..MAX_QUALITY }
                    }
                    if (fromKeys.isNotEmpty()) numbers += fromKeys
                    else el.values.forEach { walk(it) }
                }
            }
        }
        walk(element)
        return numbers
    }

    private fun elementText(element: JsonPrimitive): String? = element.contentOrNull

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.int(key: String): Int? {
        val element = get(key) as? JsonPrimitive ?: return null
        return element.intOrNull ?: element.contentOrNull?.trim()?.toIntOrNull()
    }

    private fun JsonObject.long(key: String): Long? {
        val element = get(key) as? JsonPrimitive ?: return null
        return element.longOrNull ?: element.contentOrNull?.trim()?.toLongOrNull()
    }

    private fun JsonObject.bool(key: String): Boolean {
        val element = get(key) as? JsonPrimitive ?: return false
        val raw = element.contentOrNull?.trim()?.lowercase() ?: return false
        return raw == "1" || raw == "true" || raw == "yes"
    }
}

/**
 * Тестовый шов для health-пробы Filmix: продакшн использует реальные запросы
 * [DefaultFilmixProbeApi], offline-тесты подменяют ответы, не выходя в сеть.
 */
interface FilmixProbeApi {
    suspend fun fetchProfile(deviceId: String, token: String): FilmixApi.FilmixFetchResult<FilmixApi.FilmixProfile>
    suspend fun search(query: String, token: String): FilmixApi.FilmixFetchResult<List<FilmixApi.FilmixSearchItem>>
    suspend fun fetchPost(id: String, token: String): FilmixApi.FilmixFetchResult<FilmixApi.FilmixPostData>
}

object DefaultFilmixProbeApi : FilmixProbeApi {
    override suspend fun fetchProfile(
        deviceId: String,
        token: String
    ): FilmixApi.FilmixFetchResult<FilmixApi.FilmixProfile> =
        FilmixApi.fetchProfileOutcome(deviceId, token)

    override suspend fun search(
        query: String,
        token: String
    ): FilmixApi.FilmixFetchResult<List<FilmixApi.FilmixSearchItem>> =
        FilmixApi.searchResult(query, token)

    override suspend fun fetchPost(
        id: String,
        token: String
    ): FilmixApi.FilmixFetchResult<FilmixApi.FilmixPostData> =
        FilmixApi.fetchPostResult(id, token)
}
