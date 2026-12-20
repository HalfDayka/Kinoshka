package hd.kinoshka.app.data.jellyfin

import hd.kinoshka.app.data.source.SourceErrorClassifier
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Транспорт HTTP для Jellyfin. Инжектируется в [JellyfinApi], чтобы тесты
 * работали без сети; транспорт может бросать `IOException`/`SocketTimeoutException`
 * (они классифицируются в [SourceErrorClassifier]).
 */
fun interface JellyfinTransport {
    suspend fun execute(request: JellyfinHttpRequest): JellyfinHttpResponse
}

private const val SOURCE_ID = "jellyfin"
private val JELLYFIN_STAGE = SourceStage.ENDPOINT
private const val MAX_RESPONSE_BYTES = 2L * 1024L * 1024L
private const val CONNECT_TIMEOUT_SECONDS = 6L
private const val READ_TIMEOUT_SECONDS = 10L
private const val JELLYFIN_TICKS_PER_MILLISECOND = 10_000L

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

private val okHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
}

/**
 * Транспорт по умолчанию на OkHttp: connect 6 c, read 10 c, обычные редиректы
 * (Jellyfin за reverse proxy может отдавать http→https), тело ответа читается
 * не больше 2 МБ. Заголовки и токены не логируются.
 */
private val okHttpDefaultTransport: JellyfinTransport = JellyfinTransport { request ->
    withContext(Dispatchers.IO) {
        val method = request.method.trim().uppercase(Locale.ROOT)
        val requestBody = if (method == "GET" || method == "HEAD") {
            null
        } else {
            (request.body ?: "").toRequestBody(JSON_MEDIA_TYPE)
        }
        val builder = Request.Builder()
            .url(request.url)
            .method(method, requestBody)
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        okHttpClient.newCall(builder.build()).execute().use { response ->
            val body = response.peekBody(MAX_RESPONSE_BYTES).string()
            JellyfinHttpResponse(code = response.code, body = body)
        }
    }
}

/** Транспорт Jellyfin по умолчанию (OkHttp); тот же экземпляр доступен как `JellyfinApi.defaultTransport`. */
val defaultTransport: JellyfinTransport
    get() = okHttpDefaultTransport

/**
 * Минимальный клиент Jellyfin MVP: вход по логину/паролю, каталог фильмов и
 * сериалов, сезоны/эпизоды, Direct Play URL и постеры.
 *
 * Токен сессии передаётся в заголовке `X-Emby-Token` (для обычных API-запросов
 * и для Direct Play). В URL он попадает только по явному запросу
 * (`includeApiKey`, `includeApiKeyInUrl`), потому что Jellyfin умеет принимать
 * `api_key` в query, а простой Coil/плеер не всегда умеет добавлять заголовки.
 * Ни URL, ни токен, ни пароль не попадают в сообщения ошибок и `toString()`
 * моделей.
 */
object JellyfinApi {
    private const val ITEM_FIELDS =
        "Overview,OriginalTitle,ProductionYear,RunTimeTicks,CommunityRating," +
            "PrimaryImageAspectRatio,SeriesId,SeasonId,IndexNumber,ParentIndexNumber,UserData"
    private const val SEASON_FIELDS =
        "Overview,ProductionYear,RunTimeTicks,PrimaryImageAspectRatio,IndexNumber,ParentIndexNumber,UserData"
    private const val EPISODE_FIELDS = "Overview,RunTimeTicks,IndexNumber,ParentIndexNumber,UserData"

    /** Тот же OkHttp-транспорт, что и топ-левел [defaultTransport]. */
    val defaultTransport: JellyfinTransport
        get() = okHttpDefaultTransport

    // --- Нормализация и заголовки -----------------------------------------------------

    /**
     * Нормализует введённый пользователем адрес сервера в базовый URL без
     * завершающего `/`.
     *
     * Разрешены только `http`/`https`, без userinfo, query, fragment,
     * placeholder-символов `{}` и сегментов `.`/`..`; пробелы запрещены.
     * LAN IP, `localhost` и путь reverse proxy (`/jellyfin`) сохраняются.
     * Возвращает null для невалидного или неподдерживаемого адреса.
     */
    fun normalizeServerUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it == '{' || it == '}' }) return null

        val uri = try {
            URI(trimmed)
        } catch (e: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.isOpaque) return null
        if (uri.rawUserInfo != null) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null

        val hostRaw = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port
        if (port == 0 || port > 65535 || port < -1) return null

        val rawAuthority = uri.rawAuthority.orEmpty()
        if (rawAuthority.contains('@')) return null
        if (port == -1 && !rawAuthority.equals(hostRaw, ignoreCase = true)) return null

        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.split('/').any { it == "." || it == ".." }) return null

        val host = hostRaw.lowercase(Locale.ROOT)
        val path = rawPath.trimEnd('/')
        val portPart = if (port != -1) ":$port" else ""
        return "$scheme://$host$portPart$path"
    }

    /**
     * Значение заголовка `X-Emby-Authorization`/`Authorization` в формате
     * Emby/Jellyfin:
     * `MediaBrowser Client="Kinoshka", Device="...", DeviceId="...", Version="...", Token="..."`.
     *
     * `Token` добавляется только если передан непустой токен. Кавычки и
     * обратные слэши экранируются, CR/LF и управляющие символы вырезаются,
     * чтобы значение нельзя было использовать для инъекции заголовка.
     */
    fun authHeader(
        deviceId: String,
        clientVersion: String,
        deviceName: String = "Kinoshka",
        token: String? = null
    ): String {
        val parts = ArrayList<String>(5)
        parts += "Client=\"Kinoshka\""
        parts += "Device=\"${escapeAuthValue(deviceName)}\""
        parts += "DeviceId=\"${escapeAuthValue(deviceId)}\""
        parts += "Version=\"${escapeAuthValue(clientVersion)}\""
        val safeToken = token?.takeIf { it.isNotBlank() }
        if (safeToken != null) {
            parts += "Token=\"${escapeAuthValue(safeToken)}\""
        }
        return "MediaBrowser " + parts.joinToString(", ")
    }

    private fun escapeAuthValue(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when {
                ch == '\r' || ch == '\n' -> Unit
                ch == '\\' -> append("\\\\")
                ch == '"' -> append("\\\"")
                ch.code < 0x20 || ch.code == 0x7F -> Unit
                else -> append(ch)
            }
        }
    }

    // --- Авторизация -----------------------------------------------------------------

    /**
     * `POST /Users/AuthenticateByName`: логин по паролю Jellyfin.
     *
     * Токен в заголовке авторизации не передаётся (его ещё нет). Ответ с
     * 401/403/429/5xx классифицируется через [SourceErrorClassifier.fromHttp];
     * сетевые исключения — через [SourceErrorClassifier.fromThrowable].
     * Сообщения ошибок не содержат URL, логина и пароля.
     */
    suspend fun authenticate(
        baseUrl: String,
        username: String,
        password: String,
        deviceId: String,
        clientVersion: String,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<JellyfinSession> {
        val base = normalizeServerUrl(baseUrl)
            ?: return JellyfinOutcome.Failure(SourceErrorCode.UNKNOWN, null, "Invalid server URL")
        val body = JSONObject()
            .put("Username", username)
            .put("Pw", password)
            .toString()
        val request = JellyfinHttpRequest(
            method = "POST",
            url = "$base/Users/AuthenticateByName",
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "X-Emby-Authorization" to authHeader(deviceId = deviceId, clientVersion = clientVersion)
            ),
            body = body
        )
        val response = send(transport, request)
        return when (response) {
            is JellyfinOutcome.Failure -> response
            is JellyfinOutcome.Success -> parseAuthResponse(response.value.body, base)
        }
    }

    // --- Каталог, сезоны, эпизоды -----------------------------------------------------

    /**
     * `GET /Users/{userId}/Items` с фильтрами и постраничностью.
     *
     * Возвращает только список элементов страницы (совместимая обёртка над
     * [fetchItemsPage]); токен передаётся только заголовком `X-Emby-Token`, не в URL.
     */
    suspend fun fetchItems(
        session: JellyfinSession,
        parentId: String? = null,
        includeItemTypes: List<JellyfinItemType> = listOf(JellyfinItemType.MOVIE, JellyfinItemType.SERIES),
        searchTerm: String? = null,
        recursive: Boolean = true,
        startIndex: Int = 0,
        limit: Int = 60,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<List<JellyfinItem>> =
        when (
            val page = fetchItemsPage(
                session = session,
                parentId = parentId,
                includeItemTypes = includeItemTypes,
                searchTerm = searchTerm,
                recursive = recursive,
                startIndex = startIndex,
                limit = limit,
                transport = transport
            )
        ) {
            is JellyfinOutcome.Success -> JellyfinOutcome.Success(page.value.items)
            is JellyfinOutcome.Failure -> page
        }

    /**
     * `GET /Users/{userId}/Items` с постраничностью: возвращает элементы страницы
     * вместе с `TotalRecordCount` (null, если сервер его не прислал) и `StartIndex`.
     */
    suspend fun fetchItemsPage(
        session: JellyfinSession,
        parentId: String? = null,
        includeItemTypes: List<JellyfinItemType> = listOf(JellyfinItemType.MOVIE, JellyfinItemType.SERIES),
        searchTerm: String? = null,
        recursive: Boolean = true,
        startIndex: Int = 0,
        limit: Int = 60,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<JellyfinPage> {
        val requestedStartIndex = startIndex.coerceAtLeast(0)
        val types = includeItemTypes
            .mapNotNull { it.jellyfinQueryName() }
            .distinct()
            .joinToString(",")
        val params = ArrayList<String>(10)
        if (types.isNotEmpty()) params += "IncludeItemTypes=$types"
        params += "Recursive=${if (recursive) "true" else "false"}"
        params += "Fields=$ITEM_FIELDS"
        params += "ImageTypeLimit=1"
        params += "EnableImageTypes=Primary"
        val term = searchTerm?.trim().orEmpty()
        if (term.isNotEmpty()) params += "SearchTerm=${urlEncode(term)}"
        val parent = parentId?.trim().orEmpty()
        if (parent.isNotEmpty()) params += "ParentId=${urlEncode(parent)}"
        params += "StartIndex=$requestedStartIndex"
        params += "Limit=${limit.coerceAtLeast(0)}"
        val url = "${sessionBase(session)}/Users/${urlEncode(session.userId)}/Items?" +
            params.joinToString("&")
        val request = JellyfinHttpRequest(
            method = "GET",
            url = url,
            headers = apiHeaders(session)
        )
        val response = send(transport, request)
        return when (response) {
            is JellyfinOutcome.Failure -> response
            is JellyfinOutcome.Success ->
                parseItemsPageJson(response.value.body, fallbackStartIndex = requestedStartIndex)
        }
    }

    /**
     * `GET /Shows/{seriesId}/Seasons?UserId={userId}&Fields=...`: сезоны сериала.
     * Возвращает элементы типа [JellyfinItemType.SEASON] в порядке ответа сервера.
     */
    suspend fun fetchSeasons(
        session: JellyfinSession,
        seriesId: String,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<List<JellyfinItem>> {
        val url = "${sessionBase(session)}/Shows/${urlEncode(seriesId.trim())}/Seasons" +
            "?UserId=${urlEncode(session.userId)}&Fields=$SEASON_FIELDS"
        val request = JellyfinHttpRequest(
            method = "GET",
            url = url,
            headers = apiHeaders(session)
        )
        val response = send(transport, request)
        return when (response) {
            is JellyfinOutcome.Failure -> response
            is JellyfinOutcome.Success -> parseItemsJson(response.value.body)
        }
    }

    /**
     * `GET /Shows/{seriesId}/Episodes?UserId={userId}&Fields=...` (+ `Season={n}`).
     * Эпизоды сортируются по номеру сезона и серии.
     */
    suspend fun fetchEpisodes(
        session: JellyfinSession,
        seriesId: String,
        seasonNumber: Int? = null,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<List<JellyfinEpisode>> {
        val query = buildString {
            append("UserId=").append(urlEncode(session.userId))
            append("&Fields=").append(EPISODE_FIELDS)
            if (seasonNumber != null) append("&Season=").append(seasonNumber)
        }
        val url = "${sessionBase(session)}/Shows/${urlEncode(seriesId.trim())}/Episodes?$query"
        val request = JellyfinHttpRequest(
            method = "GET",
            url = url,
            headers = apiHeaders(session)
        )
        val response = send(transport, request)
        return when (response) {
            is JellyfinOutcome.Failure -> response
            is JellyfinOutcome.Success -> parseEpisodesJson(response.value.body)
        }
    }

    /**
     * Отметить элемент просмотренным/непросмотренным:
     * `POST /Users/{userId}/PlayedItems/{itemId}` (played = true) или `DELETE` (false).
     *
     * Любой 2xx (200/204) — успех; тело ответа игнорируется. Ошибки 401/403/5xx и
     * сетевые исключения классифицируются так же, как остальные запросы [JellyfinApi].
     */
    suspend fun markPlayed(
        session: JellyfinSession,
        itemId: String,
        played: Boolean = true,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<Unit> {
        val id = itemId.trim()
        if (id.isEmpty()) {
            return JellyfinOutcome.Failure(SourceErrorCode.UNKNOWN, null, "Invalid item id")
        }
        val url = "${sessionBase(session)}/Users/${urlEncode(session.userId)}/PlayedItems/${urlEncode(id)}"
        val request = JellyfinHttpRequest(
            method = if (played) "POST" else "DELETE",
            url = url,
            headers = apiHeaders(session)
        )
        val response = send(transport, request)
        return when (response) {
            is JellyfinOutcome.Failure -> response
            is JellyfinOutcome.Success -> JellyfinOutcome.Success(Unit)
        }
    }

    /**
     * Отчёт о текущей позиции воспроизведения:
     * `POST /Sessions/Playing/Progress` (`ItemId`, `PositionTicks`, `IsPaused`,
     * `PlayMethod = DirectPlay`).
     *
     * Любой 2xx (200/204) — успех; тело ответа игнорируется. Ошибки 401/403/5xx и
     * сетевые исключения классифицируются так же, как остальные запросы [JellyfinApi].
     * [positionMs] отрицательный/переполняющий безопасно ограничивается (0..MAX/10000).
     * Токен передаётся только заголовком `X-Emby-Token` и не попадает в URL/сообщения.
     */
    suspend fun reportPlaybackProgress(
        session: JellyfinSession,
        itemId: String,
        positionMs: Long,
        isPaused: Boolean = false,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<Unit> {
        val id = itemId.trim()
        if (id.isEmpty()) {
            return JellyfinOutcome.Failure(SourceErrorCode.UNKNOWN, null, "Invalid item id")
        }
        val body = JSONObject()
            .put("ItemId", id)
            .put("PositionTicks", positionMsToTicks(positionMs))
            .put("IsPaused", isPaused)
            .put("PlayMethod", "DirectPlay")
            .toString()
        return postPlaybackReport(transport, session, "/Sessions/Playing/Progress", body)
    }

    /**
     * Отчёт об остановке воспроизведения:
     * `POST /Sessions/Playing/Stopped` (`ItemId`, `PositionTicks`,
     * `PlayMethod = DirectPlay`).
     *
     * Любой 2xx (200/204) — успех; ошибки и ограничение позиции — как у
     * [reportPlaybackProgress]. Токен не попадает в URL/тело/сообщения.
     */
    suspend fun reportPlaybackStopped(
        session: JellyfinSession,
        itemId: String,
        positionMs: Long,
        transport: JellyfinTransport = defaultTransport
    ): JellyfinOutcome<Unit> {
        val id = itemId.trim()
        if (id.isEmpty()) {
            return JellyfinOutcome.Failure(SourceErrorCode.UNKNOWN, null, "Invalid item id")
        }
        val body = JSONObject()
            .put("ItemId", id)
            .put("PositionTicks", positionMsToTicks(positionMs))
            .put("PlayMethod", "DirectPlay")
            .toString()
        return postPlaybackReport(transport, session, "/Sessions/Playing/Stopped", body)
    }

    private fun positionMsToTicks(positionMs: Long): Long {
        val safeMs = positionMs.coerceIn(0L, Long.MAX_VALUE / JELLYFIN_TICKS_PER_MILLISECOND)
        return safeMs * JELLYFIN_TICKS_PER_MILLISECOND
    }

    private suspend fun postPlaybackReport(
        transport: JellyfinTransport,
        session: JellyfinSession,
        path: String,
        body: String
    ): JellyfinOutcome<Unit> {
        val request = JellyfinHttpRequest(
            method = "POST",
            url = "${sessionBase(session)}$path",
            headers = apiHeaders(session) + mapOf("Content-Type" to "application/json"),
            body = body
        )
        val response = send(transport, request)
        return when (response) {
            is JellyfinOutcome.Failure -> response
            is JellyfinOutcome.Success -> JellyfinOutcome.Success(Unit)
        }
    }

    // --- Воспроизведение и изображения ------------------------------------------------

    /**
     * URL Direct Play: `$base/Videos/{itemId}/stream?static=true`.
     *
     * Токен добавляется в `api_key` только при [includeApiKey] = true; по
     * умолчанию он должен идти заголовком [streamHeaders] и не попадать в URL
     * (URL часто оседает в логах/истории).
     */
    fun streamUrl(
        session: JellyfinSession,
        itemId: String,
        mediaSourceId: String? = null,
        includeApiKey: Boolean = false
    ): String {
        val url = StringBuilder()
            .append(sessionBase(session))
            .append("/Videos/")
            .append(urlEncode(itemId.trim()))
            .append("/stream?static=true")
        val source = mediaSourceId?.trim().orEmpty()
        if (source.isNotEmpty()) {
            url.append("&mediaSourceId=").append(urlEncode(source))
        }
        if (includeApiKey) {
            url.append("&api_key=").append(urlEncode(session.accessToken))
        }
        return url.toString()
    }

    /** Заголовки Direct Play: только `X-Emby-Token` (без лишнего). */
    fun streamHeaders(session: JellyfinSession): Map<String, String> =
        mapOf("X-Emby-Token" to session.accessToken)

    /** Готовые параметры Direct Play для плеера: URL, заголовки и одна «Auto»-опция. */
    fun stream(
        session: JellyfinSession,
        itemId: String,
        mediaSourceId: String? = null,
        includeApiKeyInUrl: Boolean = false
    ): JellyfinStream {
        val url = streamUrl(
            session = session,
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            includeApiKey = includeApiKeyInUrl
        )
        return JellyfinStream(
            url = url,
            headers = streamHeaders(session),
            qualities = mapOf("Auto" to url)
        )
    }

    /**
     * URL постера `$base/Items/{itemId}/Images/Primary?maxHeight=...&quality=90`
     * (+ `tag`, + `api_key`).
     *
     * В Jellyfin картинки защищены тем же `X-Emby-Token`. Простой Coil
     * (`AsyncImage(model = url)` / строковая модель) не умеет добавлять
     * произвольные заголовки к запросу картинки без сборки `ImageRequest` с
     * `addHeader`/интерцептором, поэтому по умолчанию (`includeApiKey = true`)
     * токен кладётся в `api_key`. Если UI грузит постеры через
     * header-aware `ImageRequest`, можно передать `includeApiKey = false` и
     * не светить токен в URL. Такой URL нельзя логировать.
     */
    fun imageUrl(
        session: JellyfinSession,
        itemId: String,
        tag: String? = null,
        maxHeight: Int = 480,
        includeApiKey: Boolean = true
    ): String {
        val url = StringBuilder()
            .append(sessionBase(session))
            .append("/Items/")
            .append(urlEncode(itemId.trim()))
            .append("/Images/Primary?maxHeight=")
            .append(maxHeight.coerceAtLeast(1))
            .append("&quality=90")
        val imageTag = tag?.trim().orEmpty()
        if (imageTag.isNotEmpty()) {
            url.append("&tag=").append(urlEncode(imageTag))
        }
        if (includeApiKey) {
            url.append("&api_key=").append(urlEncode(session.accessToken))
        }
        return url.toString()
    }

    // --- Чистые парсеры (public для тестов) -------------------------------------------

    /**
     * Разбирает ответ `AuthenticateByName`. Пустой/битый JSON, отсутствующий
     * `AccessToken` или `User.Id` → [SourceErrorCode.PARSE_FAILED].
     */
    fun parseAuthResponse(json: String, baseUrl: String): JellyfinOutcome<JellyfinSession> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return JellyfinOutcome.Failure(SourceErrorCode.PARSE_FAILED, null, "Malformed auth response")
        }
        val accessToken = root.optString("AccessToken").trim()
        val user = root.optJSONObject("User")
        val userId = user?.optString("Id").orEmpty().trim()
        val userName = user?.optString("Name").orEmpty().trim()
        val serverId = root.optString("ServerId").trim()
            .ifEmpty { user?.optString("ServerId").orEmpty().trim() }
        val serverName = root.optString("ServerName").trim()
        if (accessToken.isEmpty()) {
            return JellyfinOutcome.Failure(SourceErrorCode.PARSE_FAILED, null, "Missing access token")
        }
        if (userId.isEmpty()) {
            return JellyfinOutcome.Failure(SourceErrorCode.PARSE_FAILED, null, "Missing user id")
        }
        return JellyfinOutcome.Success(
            JellyfinSession(
                baseUrl = baseUrl.trim().trimEnd('/'),
                serverId = serverId,
                serverName = serverName,
                userId = userId,
                userName = userName,
                accessToken = accessToken
            )
        )
    }

    /**
     * Разбирает `Items[]` каталога/сезонов. Отсутствующий или null `Items` —
     * пустой список; битый JSON — [SourceErrorCode.PARSE_FAILED]. Отсутствующие
     * и необязательные поля элементов дают null, числовые поля принимаются
     * как number или string.
     */
    fun parseItemsJson(json: String): JellyfinOutcome<List<JellyfinItem>> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return JellyfinOutcome.Failure(SourceErrorCode.PARSE_FAILED, null, "Malformed items response")
        }
        return JellyfinOutcome.Success(parseItemsArray(root))
    }

    /**
     * Разбирает страницу `Items[]` вместе с `TotalRecordCount` и `StartIndex`.
     * Отсутствующий/null `TotalRecordCount` → null, битый JSON —
     * [SourceErrorCode.PARSE_FAILED]. Отрицательный `TotalRecordCount` считается
     * мусором и даёт null; `StartIndex` при отсутствии/мусоре — [fallbackStartIndex].
     */
    fun parseItemsPageJson(
        json: String,
        fallbackStartIndex: Int = 0
    ): JellyfinOutcome<JellyfinPage> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return JellyfinOutcome.Failure(SourceErrorCode.PARSE_FAILED, null, "Malformed items response")
        }
        val items = parseItemsArray(root)
        val totalCount = root.optIntLoose("TotalRecordCount")?.takeIf { it >= 0 }
        val startIndex = root.optIntLoose("StartIndex")?.takeIf { it >= 0 }
            ?: fallbackStartIndex.coerceAtLeast(0)
        return JellyfinOutcome.Success(
            JellyfinPage(items = items, totalCount = totalCount, startIndex = startIndex)
        )
    }

    private fun parseItemsArray(root: JSONObject): List<JellyfinItem> {
        val array = root.optJSONArray("Items") ?: return emptyList()
        val items = ArrayList<JellyfinItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val item = parseItem(obj) ?: continue
            items += item
        }
        return items
    }

    /**
     * Разбирает `Items[]` эпизодов. Сезон берётся из `ParentIndexNumber`
     * (fallback `SeasonNumber`), серия — из `IndexNumber` (fallback
     * `EpisodeNumber`); результат отсортирован по сезону и серии.
     */
    fun parseEpisodesJson(json: String): JellyfinOutcome<List<JellyfinEpisode>> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return JellyfinOutcome.Failure(SourceErrorCode.PARSE_FAILED, null, "Malformed episodes response")
        }
        val array = root.optJSONArray("Items") ?: return JellyfinOutcome.Success(emptyList())
        val episodes = ArrayList<JellyfinEpisode>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("Id").trim()
            if (id.isEmpty()) continue
            val seasonNumber = obj.optIntLoose("ParentIndexNumber")
                ?: obj.optIntLoose("SeasonNumber")
                ?: 0
            val episodeNumber = obj.optIntLoose("IndexNumber")
                ?: obj.optIntLoose("EpisodeNumber")
                ?: 0
            val userData = parseUserData(obj)
            episodes += JellyfinEpisode(
                id = id,
                name = obj.optString("Name").trim(),
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                overview = obj.optStringNonBlank("Overview"),
                runtimeTicks = obj.optLongLoose("RunTimeTicks"),
                played = userData.played,
                playbackPositionTicks = userData.playbackPositionTicks,
                primaryImageTag = parsePrimaryImageTag(obj)
            )
        }
        episodes.sortWith(compareBy<JellyfinEpisode> { it.seasonNumber }.thenBy { it.episodeNumber })
        return JellyfinOutcome.Success(episodes)
    }

    private fun parseItem(obj: JSONObject): JellyfinItem? {
        val id = obj.optString("Id").trim()
        if (id.isEmpty()) return null
        val type = parseItemType(obj.optString("Type"))
        val indexNumber = obj.optIntLoose("IndexNumber")
        val parentIndexNumber = obj.optIntLoose("ParentIndexNumber")
        val explicitSeason = obj.optIntLoose("SeasonNumber")
        val seasonNumber = when (type) {
            JellyfinItemType.EPISODE -> parentIndexNumber ?: explicitSeason
            JellyfinItemType.SEASON -> indexNumber ?: explicitSeason
            else -> explicitSeason
        }
        val episodeNumber = when (type) {
            JellyfinItemType.EPISODE -> indexNumber ?: obj.optIntLoose("EpisodeNumber")
            else -> null
        }
        val primaryImageTag = parsePrimaryImageTag(obj)
        val userData = parseUserData(obj)
        return JellyfinItem(
            id = id,
            name = obj.optString("Name").trim(),
            originalTitle = obj.optStringNonBlank("OriginalTitle"),
            year = obj.optIntLoose("ProductionYear")?.takeIf { it > 0 },
            type = type,
            overview = obj.optStringNonBlank("Overview"),
            runtimeTicks = obj.optLongLoose("RunTimeTicks"),
            rating = obj.optDoubleLoose("CommunityRating"),
            primaryImageTag = primaryImageTag,
            seriesId = obj.optStringNonBlank("SeriesId"),
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            indexNumber = indexNumber,
            parentIndexNumber = parentIndexNumber,
            played = userData.played,
            playbackPositionTicks = userData.playbackPositionTicks
        )
    }

    private fun parsePrimaryImageTag(obj: JSONObject): String? {
        val imageTags = obj.optJSONObject("ImageTags")
        val fromTags = if (imageTags != null && !imageTags.isNull("Primary")) {
            imageTags.optString("Primary").trim()
        } else {
            ""
        }
        if (fromTags.isNotEmpty()) return fromTags
        if (!obj.has("PrimaryImageTag") || obj.isNull("PrimaryImageTag")) return null
        return obj.optString("PrimaryImageTag").trim().ifEmpty { null }
    }

    private data class ParsedUserData(
        val played: Boolean,
        val playbackPositionTicks: Long?
    )

    private fun parseUserData(obj: JSONObject): ParsedUserData {
        val userData = obj.optJSONObject("UserData") ?: return ParsedUserData(false, null)
        val rawPlayed = userData.opt("Played")
        val played = when (rawPlayed) {
            is Boolean -> rawPlayed
            is Number -> rawPlayed.toInt() != 0
            is String -> {
                val text = rawPlayed.trim().lowercase(Locale.ROOT)
                text == "true" || text == "1"
            }
            else -> false
        }
        val position = userData.optLongLoose("PlaybackPositionTicks")?.takeIf { it >= 0L }
        return ParsedUserData(played = played, playbackPositionTicks = position)
    }

    private fun parseItemType(raw: String?): JellyfinItemType =
        when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "movie" -> JellyfinItemType.MOVIE
            "series" -> JellyfinItemType.SERIES
            "episode" -> JellyfinItemType.EPISODE
            "season" -> JellyfinItemType.SEASON
            else -> JellyfinItemType.OTHER
        }

    // --- Внутренние помощники ---------------------------------------------------------

    private suspend fun send(
        transport: JellyfinTransport,
        request: JellyfinHttpRequest
    ): JellyfinOutcome<JellyfinHttpResponse> {
        val response = try {
            transport.execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = SourceErrorClassifier.fromThrowable(SOURCE_ID, JELLYFIN_STAGE, e)
            return JellyfinOutcome.Failure(
                code = failure.code,
                httpStatus = failure.httpStatus,
                message = "Request failed: ${failure.code.name}"
            )
        }
        if (response.code in 200..299) return JellyfinOutcome.Success(response)
        val failure = SourceErrorClassifier.fromHttp(SOURCE_ID, JELLYFIN_STAGE, response.code)
        return JellyfinOutcome.Failure(
            code = failure.code,
            httpStatus = response.code,
            message = "HTTP ${response.code}"
        )
    }

    private fun apiHeaders(session: JellyfinSession): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "X-Emby-Token" to session.accessToken
    )

    private fun sessionBase(session: JellyfinSession): String =
        session.baseUrl.trim().trimEnd('/')

    private fun JellyfinItemType.jellyfinQueryName(): String? = when (this) {
        JellyfinItemType.MOVIE -> "Movie"
        JellyfinItemType.SERIES -> "Series"
        JellyfinItemType.EPISODE -> "Episode"
        JellyfinItemType.SEASON -> "Season"
        JellyfinItemType.OTHER -> null
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun JSONObject.optStringNonBlank(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) ?: return null
        val text = raw as? String ?: raw.toString()
        return text.trim().takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.optIntLoose(key: String): Int? {
        val value = opt(key) ?: return null
        if (value === JSONObject.NULL) return null
        return when (value) {
            is Number -> value.toInt()
            is String -> {
                val text = value.trim()
                text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt()
            }
            else -> null
        }
    }

    private fun JSONObject.optLongLoose(key: String): Long? {
        val value = opt(key) ?: return null
        if (value === JSONObject.NULL) return null
        return when (value) {
            is Number -> value.toLong()
            is String -> {
                val text = value.trim()
                text.toLongOrNull() ?: text.toDoubleOrNull()?.toLong()
            }
            else -> null
        }
    }

    private fun JSONObject.optDoubleLoose(key: String): Double? {
        val value = opt(key) ?: return null
        if (value === JSONObject.NULL) return null
        val result = when (value) {
            is Number -> value.toDouble()
            is String -> value.trim().toDoubleOrNull()
            else -> null
        }
        return result?.takeIf { it.isFinite() }
    }
}
