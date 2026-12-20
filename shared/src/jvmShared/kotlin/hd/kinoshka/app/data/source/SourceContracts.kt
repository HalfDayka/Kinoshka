package hd.kinoshka.app.data.source

import com.google.gson.JsonParseException
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Этап проверки источника — от первого сетевого запроса до первого кадра.
 *
 * Порядок объявления соответствует типичному прохождению цепочки; отдельные
 * стадии могут быть пропущены (например, TRANSLATIONS у фильма).
 */
enum class SourceStage {
    ENDPOINT,
    SEARCH,
    TITLE_MATCH,
    TRANSLATIONS,
    EPISODES,
    STREAM_RESOLVE,
    MANIFEST,
    MEDIA_DATA,
    PLAYER_OPEN,
    FIRST_FRAME
}

/** Итог прохождения этапа. */
enum class SourceStageStatus {
    PASSED,
    FAILED,
    SKIPPED,
    INCONCLUSIVE
}

/** Машинный код причины сбоя источника. */
enum class SourceErrorCode {
    NETWORK_UNAVAILABLE,
    DNS_FAILURE,
    CONNECTION_TIMEOUT,
    READ_TIMEOUT,
    HTTP_RATE_LIMIT,
    HTTP_SERVER_ERROR,
    REGION_RESTRICTED,
    AUTH_REQUIRED,
    ACCESS_DENIED,
    TITLE_NOT_FOUND,
    TRANSLATION_NOT_FOUND,
    EPISODE_NOT_FOUND,
    RESPONSE_FORMAT_CHANGED,
    PARSE_FAILED,
    STREAM_UNAVAILABLE,
    STREAM_EXPIRED,
    INVALID_MANIFEST,
    UNSUPPORTED_FORMAT,
    PLAYER_OPEN_FAILED,
    UNKNOWN
}

/**
 * Нормализованное описание сбоя этапа источника.
 *
 * Не содержит сырых URL, токенов, заголовков и тел ответов — только
 * безопасные для логов и телеметрии метаданные.
 */
data class SourceFailure(
    val sourceId: String,
    val stage: SourceStage,
    val code: SourceErrorCode,
    val httpStatus: Int? = null,
    val retryAfterMs: Long? = null
)

/**
 * Результат одного этапа проверки источника.
 *
 * Инварианты:
 * - [durationMs] не может быть отрицательным;
 * - [SourceStageStatus.FAILED] обязан ссылаться на [failure];
 * - [SourceStageStatus.PASSED] и [SourceStageStatus.SKIPPED] не несут [failure];
 * - [failure], если присутствует, относится к тому же [stage].
 *
 * Для удобной сборки используйте фабрики [passed], [failed], [skipped],
 * [inconclusive].
 */
data class SourceStageResult(
    val stage: SourceStage,
    val status: SourceStageStatus,
    val durationMs: Long,
    val failure: SourceFailure? = null
) {
    init {
        require(durationMs >= 0L) { "durationMs must be >= 0: $durationMs" }
        when (status) {
            SourceStageStatus.FAILED -> require(failure != null) {
                "FAILED stage $stage requires a failure"
            }
            SourceStageStatus.PASSED,
            SourceStageStatus.SKIPPED -> require(failure == null) {
                "$status stage $stage must not carry a failure"
            }
            SourceStageStatus.INCONCLUSIVE -> Unit
        }
        if (failure != null) {
            require(failure.stage == stage) {
                "failure stage ${failure.stage} does not match result stage $stage"
            }
        }
    }

    companion object {
        fun passed(stage: SourceStage, durationMs: Long): SourceStageResult =
            SourceStageResult(stage, SourceStageStatus.PASSED, durationMs)

        fun failed(stage: SourceStage, durationMs: Long, failure: SourceFailure): SourceStageResult =
            SourceStageResult(stage, SourceStageStatus.FAILED, durationMs, failure)

        fun skipped(stage: SourceStage, durationMs: Long = 0L): SourceStageResult =
            SourceStageResult(stage, SourceStageStatus.SKIPPED, durationMs)

        fun inconclusive(
            stage: SourceStage,
            durationMs: Long,
            failure: SourceFailure? = null
        ): SourceStageResult =
            SourceStageResult(stage, SourceStageStatus.INCONCLUSIVE, durationMs, failure)
    }
}

/**
 * Классификатор сбоев источника.
 *
 * Сводит HTTP-статусы и исключения к [SourceErrorCode], не сохраняя сырые
 * детали ответа. [CancellationException] корутин никогда не превращается в
 * ошибку источника: [fromThrowable] пробрасывает её вызывающему коду.
 *
 * Контекст, который нельзя вывести из статуса или исключения (гео-блок,
 * отсутствие тайтла/озвучки/серии, смена формата и т.п.), передаётся через
 * `explicitCode`.
 */
object SourceErrorClassifier {
    private const val MAX_CAUSE_DEPTH = 32

    private val READ_TIMEOUT_MARKER = Regex("\\bread\\b|чтени")
    private val WHITESPACE = Regex("\\s+")

    private val RFC_1123_DATE: DateTimeFormatter =
        DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US)

    private val RFC_850_DATE: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz", Locale.US)

    private val ASCTIME_DATE: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.US)

    /**
     * Классифицирует HTTP-ответ.
     *
     * 401 → AUTH_REQUIRED, 403 → ACCESS_DENIED (без контекста не считается
     * REGION_RESTRICTED), 429 → HTTP_RATE_LIMIT с разбором Retry-After,
     * 5xx → HTTP_SERVER_ERROR, остальные статусы (включая 404) → UNKNOWN
     * с сохранением [SourceFailure.httpStatus].
     */
    fun fromHttp(
        sourceId: String,
        stage: SourceStage,
        httpStatus: Int,
        retryAfterHeader: String? = null,
        explicitCode: SourceErrorCode? = null
    ): SourceFailure {
        val code = explicitCode ?: when {
            httpStatus == 401 -> SourceErrorCode.AUTH_REQUIRED
            httpStatus == 403 -> SourceErrorCode.ACCESS_DENIED
            httpStatus == 429 -> SourceErrorCode.HTTP_RATE_LIMIT
            httpStatus in 500..599 -> SourceErrorCode.HTTP_SERVER_ERROR
            else -> SourceErrorCode.UNKNOWN
        }
        return SourceFailure(
            sourceId = sourceId,
            stage = stage,
            code = code,
            httpStatus = httpStatus,
            retryAfterMs = parseRetryAfterMs(retryAfterHeader)
        )
    }

    /**
     * Классифицирует исключение (включая цепочку `cause`).
     *
     * [CancellationException] всегда пробрасывается как есть, даже если
     * передан `explicitCode`. Явный код имеет приоритет над эвристиками,
     * кроме отмены корутины.
     */
    fun fromThrowable(
        sourceId: String,
        stage: SourceStage,
        error: Throwable,
        explicitCode: SourceErrorCode? = null
    ): SourceFailure {
        val chain = causeChain(error)
        val cancellation = chain.firstOrNull { it is CancellationException }
        if (cancellation != null) throw cancellation

        if (explicitCode != null) {
            return SourceFailure(sourceId = sourceId, stage = stage, code = explicitCode)
        }

        var genericIo = false
        for (cause in chain) {
            when (cause) {
                is UnknownHostException ->
                    return SourceFailure(sourceId, stage, SourceErrorCode.DNS_FAILURE)
                is SocketTimeoutException -> {
                    val code = if (isReadTimeout(cause)) SourceErrorCode.READ_TIMEOUT
                    else SourceErrorCode.CONNECTION_TIMEOUT
                    return SourceFailure(sourceId, stage, code)
                }
                is ConnectException, is NoRouteToHostException ->
                    return SourceFailure(sourceId, stage, SourceErrorCode.NETWORK_UNAVAILABLE)
                is JSONException, is JsonParseException ->
                    return SourceFailure(sourceId, stage, SourceErrorCode.PARSE_FAILED)
                is IOException -> genericIo = true
            }
        }
        val code = if (genericIo) SourceErrorCode.NETWORK_UNAVAILABLE
        else SourceErrorCode.UNKNOWN
        return SourceFailure(sourceId, stage, code)
    }

    /**
     * Разбирает значение заголовка `Retry-After` в миллисекунды.
     *
     * Поддерживает delta-seconds и HTTP-date (IMF-fixdate, RFC 850, asctime).
     * Дата в прошлом даёт 0; пустое значение или мусор — `null`.
     */
    fun parseRetryAfterMs(headerValue: String?, now: Instant = Instant.now()): Long? {
        val raw = headerValue?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (raw.all { it in '0'..'9' }) {
            val seconds = raw.toLongOrNull() ?: return null
            if (seconds > Long.MAX_VALUE / 1000L) return null
            return seconds * 1000L
        }
        return runCatching { parseHttpDateMillis(raw, now) }.getOrNull()
    }

    private fun parseHttpDateMillis(raw: String, now: Instant): Long? {
        val zoned = parseZonedDate(raw, RFC_1123_DATE)
            ?: parseZonedDate(raw, RFC_850_DATE)
        if (zoned != null) {
            return Duration.between(now, zoned.toInstant()).toMillis().coerceAtLeast(0L)
        }
        val normalized = raw.replace(WHITESPACE, " ")
        val local = runCatching { LocalDateTime.parse(normalized, ASCTIME_DATE) }.getOrNull()
            ?: return null
        return Duration.between(now, local.toInstant(ZoneOffset.UTC)).toMillis()
            .coerceAtLeast(0L)
    }

    private fun parseZonedDate(raw: String, formatter: DateTimeFormatter): ZonedDateTime? =
        runCatching { ZonedDateTime.parse(raw, formatter) }.getOrNull()

    private fun isReadTimeout(error: SocketTimeoutException): Boolean {
        val message = error.message?.lowercase(Locale.ROOT) ?: return false
        return message.contains(READ_TIMEOUT_MARKER)
    }

    private fun causeChain(error: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>()
        var current: Throwable? = error
        while (current != null && chain.size < MAX_CAUSE_DEPTH) {
            val item = current
            if (chain.any { it === item }) break
            chain += item
            current = item.cause
        }
        return chain
    }
}
