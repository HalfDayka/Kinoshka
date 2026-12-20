package hd.kinoshka.app.data.jellyfin

import hd.kinoshka.app.data.source.SourceErrorCode
import java.util.Locale
import kotlin.math.abs

private const val JELLYFIN_TICKS_PER_SECOND = 10_000_000L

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
 * [indexNumber] и [parentIndexNumber]. [played] и [playbackPositionTicks]
 * приходят из `UserData` (просмотрено/позиция просмотра пользователя).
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
    val parentIndexNumber: Int?,
    val played: Boolean = false,
    val playbackPositionTicks: Long? = null
)

/** Эпизод сериала Jellyfin; [seasonNumber] и [episodeNumber] уже нормализованы. */
data class JellyfinEpisode(
    val id: String,
    val name: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val overview: String?,
    val runtimeTicks: Long?,
    val played: Boolean = false,
    val playbackPositionTicks: Long? = null,
    val primaryImageTag: String? = null
)

/**
 * Страница каталога Jellyfin: [items] — элементы страницы, [totalCount] —
 * `TotalRecordCount` (null, если сервер его не прислал), [startIndex] —
 * `StartIndex` ответа (fallback — запрошенный индекс).
 */
data class JellyfinPage(
    val items: List<JellyfinItem>,
    val totalCount: Int?,
    val startIndex: Int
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

// --- Чистые помощники прогресса/просмотра ------------------------------------------------

/**
 * Доля просмотра элемента для UI (0f..1f) или null, если прогресса нет.
 *
 * - [JellyfinItem.played] = true → `1f` (даже если позиция отсутствует);
 * - позиция отсутствует/`<= 0` или длительность неизвестна/`<= 0` → `null`
 *   (нулевой прогресс не показываем);
 * - позиция `>=` длительности → `1f`;
 * - иначе `position / runtime`, ограниченное диапазоном `0f..1f`.
 */
fun progressFraction(item: JellyfinItem): Float? =
    computeProgressFraction(item.played, item.playbackPositionTicks, item.runtimeTicks)

/** Доля просмотра эпизода; семантика совпадает с [progressFraction] для элемента. */
fun progressFraction(episode: JellyfinEpisode): Float? =
    computeProgressFraction(episode.played, episode.playbackPositionTicks, episode.runtimeTicks)

private fun computeProgressFraction(
    played: Boolean,
    positionTicks: Long?,
    runtimeTicks: Long?
): Float? {
    if (played) return 1f
    val position = positionTicks?.takeIf { it > 0L } ?: return null
    val runtime = runtimeTicks?.takeIf { it > 0L } ?: return null
    if (position >= runtime) return 1f
    return (position.toDouble() / runtime.toDouble()).toFloat().coerceIn(0f, 1f)
}

/**
 * Форматирует позицию просмотра как `MM:SS` или `H:MM:SS`, а при известной
 * положительной длительности (и позиции меньше длительности) — как
 * `позиция / длительность`, например `"12:34 / 24:00"`.
 *
 * Возвращает null, если позиция отсутствует, отрицательна или равна нулю.
 */
fun formatPosition(positionTicks: Long?, runtimeTicks: Long?): String? {
    val position = positionTicks?.takeIf { it > 0L } ?: return null
    val positionText = formatClock(position / JELLYFIN_TICKS_PER_SECOND)
    val runtime = runtimeTicks?.takeIf { it > 0L }
    if (runtime != null && position < runtime) {
        return "$positionText / ${formatClock(runtime / JELLYFIN_TICKS_PER_SECOND)}"
    }
    return positionText
}

private fun formatClock(totalSeconds: Long): String {
    val seconds = totalSeconds % 60L
    val totalMinutes = totalSeconds / 60L
    val minutes = totalMinutes % 60L
    val hours = totalMinutes / 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", totalMinutes, seconds)
    }
}

/**
 * Чистый (без Android/сети) учёт того, какие отчёты о воспроизведении Jellyfin
 * имеет смысл отправить из жизненного цикла плеера.
 *
 * Плеер вызывает методы и с главного потока, и из IO-колбэка сохранения
 * прогресса, поэтому методы синхронизированы. Позиции — в миллисекундах.
 *
 * - [reset] задаёт активный `itemId` и сбрасывает прогресс/остановку прошлого
 *   тайтла (набор уже отмеченных `markPlayed` id сохраняется на сессию плеера).
 * - [shouldReportPausedProgress] — progress(isPaused=true) при уходе в фон:
 *   только для активного элемента, с позицией > 0 и не чаще изменения на
 *   [progressMinDeltaMs].
 * - [shouldReportStopped] — stopped при закрытии/остановке: только если
 *   воспроизведение реально начиналось (`FILE_LOADED` или позиция > 0) и такая
 *   позиция ещё не отправлялась (с точностью до [stoppedMinDeltaMs]).
 * - [shouldMarkPlayed] — `markPlayed(true)` не больше одного раза на `itemId`
 *   за сессию плеера.
 */
class JellyfinPlaybackReportTracker(
    private val progressMinDeltaMs: Long = 1_000L,
    private val stoppedMinDeltaMs: Long = 1_000L
) {
    private var itemId: String? = null
    private var playbackStarted: Boolean = false
    private var lastProgressPositionMs: Long = NO_POSITION
    private var lastStoppedPositionMs: Long = NO_POSITION
    private val markedPlayedItemIds = HashSet<String>()

    @Synchronized
    fun reset(itemId: String?) {
        this.itemId = normalizeItemId(itemId)
        playbackStarted = false
        lastProgressPositionMs = NO_POSITION
        lastStoppedPositionMs = NO_POSITION
    }

    @Synchronized
    fun activeItemId(): String? = itemId

    /** mpv реально открыл файл (FILE_LOADED): stopped можно слать и при time-pos = 0. */
    @Synchronized
    fun notePlaybackStarted() {
        if (itemId != null) playbackStarted = true
    }

    @Synchronized
    fun shouldReportPausedProgress(positionMs: Long): Boolean {
        if (itemId == null) return false
        if (positionMs <= 0L) return false
        playbackStarted = true
        val last = lastProgressPositionMs
        if (last != NO_POSITION && abs(positionMs - last) < progressMinDeltaMs) {
            return false
        }
        lastProgressPositionMs = positionMs
        return true
    }

    @Synchronized
    fun shouldReportStopped(positionMs: Long): Boolean {
        if (itemId == null) return false
        val position = positionMs.coerceAtLeast(0L)
        if (position > 0L) playbackStarted = true
        if (!playbackStarted) return false
        val last = lastStoppedPositionMs
        if (last != NO_POSITION && abs(position - last) < stoppedMinDeltaMs) {
            return false
        }
        lastStoppedPositionMs = position
        return true
    }

    @Synchronized
    fun shouldMarkPlayed(forItemId: String): Boolean {
        val id = normalizeItemId(forItemId) ?: return false
        return markedPlayedItemIds.add(id)
    }

    private fun normalizeItemId(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        const val NO_POSITION = -1L
    }
}
