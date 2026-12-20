package hd.kinoshka.app.data.jellyfin

import hd.kinoshka.app.data.source.SourceErrorCode

/**
 * Сессия Jellyfin, полученная после успешного `AuthenticateByName`.
 *
 * [accessToken] — секрет: он никогда не должен попадать в логи, сообщения
 * ошибок или URL по умолчанию. Поэтому [toString] маскирует токен, а сам
 * токен передаётся в запросах только через заголовок `X-Emby-Token`
 * (или `X-Emby-Authorization` там, где он предусмотрен протоколом).
 */
data class JellyfinSession(
    val baseUrl: String,
    val serverId: String,
    val serverName: String,
    val userId: String,
    val userName: String,
    val accessToken: String
) {
    override fun toString(): String =
        "JellyfinSession(baseUrl=$baseUrl, serverId=$serverId, serverName=$serverName, " +
            "userId=$userId, userName=$userName, accessToken=***)"
}

/** Тип элемента медиатеки Jellyfin, сведённый к типам, нужным каталогу Kino. */
enum class JellyfinItemType {
    MOVIE,
    SERIES,
    EPISODE,
    SEASON,
    OTHER
}

/**
 * Элемент каталога Jellyfin (фильм, сериал, сезон, эпизод или что-то иное).
 *
 * Числовые поля могут отсутствовать в ответе сервера, поэтому все они
 * nullable. Для эпизода [seasonNumber] дублирует `ParentIndexNumber`, а
 * [episodeNumber] — `IndexNumber`; исходные значения также сохранены в
 * [indexNumber] и [parentIndexNumber].
 */
data class JellyfinItem(
    val id: String,
    val name: String,
    val originalTitle: String?,
    val year: Int?,
    val type: JellyfinItemType,
    val overview: String?,
    val runtimeTicks: Long?,
    val rating: Double?,
    val primaryImageTag: String?,
    val seriesId: String?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val indexNumber: Int?,
    val parentIndexNumber: Int?
)

/** Эпизод сериала Jellyfin; [seasonNumber] и [episodeNumber] уже нормализованы. */
data class JellyfinEpisode(
    val id: String,
    val name: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val overview: String?,
    val runtimeTicks: Long?
)

/**
 * Параметры воспроизведения элемента Jellyfin (Direct Play).
 *
 * [headers] содержат `X-Emby-Token` и должны прикладываться к каждому
 * запросу потока (плеером/прокси), но не логироваться.
 */
data class JellyfinStream(
    val url: String,
    val headers: Map<String, String>,
    val qualities: Map<String, String> = mapOf("Auto" to url)
) {
    override fun toString(): String =
        "JellyfinStream(url=***, headerNames=${headers.keys}, qualityNames=${qualities.keys})"
}

/**
 * Результат операции Jellyfin.
 *
 * [Failure.message] — безопасное для логов и UI описание без URL, токенов и
 * паролей. [Failure.httpStatus] заполняется только для HTTP-ошибок.
 */
sealed class JellyfinOutcome<out T> {
    data class Success<out T>(val value: T) : JellyfinOutcome<T>()

    data class Failure(
        val code: SourceErrorCode,
        val httpStatus: Int? = null,
        val message: String
    ) : JellyfinOutcome<Nothing>()
}

/**
 * HTTP-запрос, который [JellyfinApi] передаёт в [JellyfinTransport].
 *
 * [toString] намеренно не печатает ни значения заголовков (там может быть
 * токен), ни тело запроса (там может быть пароль при авторизации).
 */
data class JellyfinHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String? = null
) {
    override fun toString(): String =
        "JellyfinHttpRequest(method=$method, headerNames=${headers.keys}, bodyLength=${body?.length ?: 0})"
}

/**
 * HTTP-ответ транспорта. [toString] не печатает тело: в ответе авторизации
 * может находиться `AccessToken`.
 */
data class JellyfinHttpResponse(
    val code: Int,
    val body: String
) {
    override fun toString(): String =
        "JellyfinHttpResponse(code=$code, bodyLength=${body.length})"
}
