package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.diagnostics.PlaybackAttemptFormatter
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptReport
import org.json.JSONArray
import org.json.JSONObject

/** Итог последней реальной попытки воспроизведения для пассивного health источника. */
enum class PassiveHealthOutcome {
    SUCCESS,
    FAILURE
}

/**
 * Пассивный health источника по реальным попыткам воспроизведения.
 *
 * В отличие от активных проб [SourceHealthChecker], запись обновляется только
 * из [PlaybackAttemptReport]. Не содержит URL, названий тайтлов/озвучек и
 * заголовков — только канонический [sourceId], исход, время, стадию/код
 * последнего сбоя и счётчик подряд идущих ошибок.
 *
 * @property lastAttemptAtMs время завершения последней реальной попытки (epoch ms).
 * @property lastSuccessAtMs время последнего успешного первого кадра (epoch ms), если он был.
 * @property lastFailureStage стадия последнего сбоя; `null`, если последняя попытка успешна.
 * @property lastFailureCode код последнего сбоя; `null`, если последняя попытка успешна.
 * @property consecutiveFailures число подряд идущих сбоев (сбрасывается успехом).
 */
data class PassiveSourceHealth(
    val sourceId: String,
    val lastOutcome: PassiveHealthOutcome,
    val lastAttemptAtMs: Long,
    val lastSuccessAtMs: Long? = null,
    val lastFailureStage: SourceStage? = null,
    val lastFailureCode: SourceErrorCode? = null,
    val consecutiveFailures: Int = 0
)

/**
 * Потокобезопасный (единый lock) реестр пассивного health источников.
 *
 * Наполняется из [PlaybackAttemptStore.record] после [SourceCircuitBreaker]:
 * - `FIRST_FRAME` → `SUCCESS`: серия сбоев сбрасывается, `lastSuccessAtMs`
 *   обновляется, поля последнего сбоя очищаются;
 * - `FAILED` → `FAILURE`: инкремент `consecutiveFailures`, сохраняются
 *   `lastFailureStage`/`lastFailureCode` и прежний `lastSuccessAtMs`;
 * - `CANCELLED` — no-op (запись не создаётся и не меняется).
 *
 * Ключ — канонический id из [PlaybackSources.canonical]. Хранится не более
 * [MAX_ENTRIES] источников: при добавлении нового сверх лимита вытесняется
 * запись с самым старым `lastAttemptAtMs` (при равенстве — по `sourceId`).
 */
object SourcePassiveHealth {
    /** Максимум одновременно хранимых источников. */
    const val MAX_ENTRIES = 128

    private const val ADULT_MASK = "18+"

    private val lock = Any()
    private val entries = HashMap<String, PassiveSourceHealth>()

    /** Регистрирует реальную попытку воспроизведения. */
    fun recordAttempt(report: PlaybackAttemptReport) {
        val outcome = when (report.outcome) {
            PlaybackAttemptOutcome.CANCELLED -> return
            PlaybackAttemptOutcome.FIRST_FRAME -> PassiveHealthOutcome.SUCCESS
            PlaybackAttemptOutcome.FAILED -> PassiveHealthOutcome.FAILURE
        }
        val failure = report.failure
        if (outcome == PassiveHealthOutcome.FAILURE && failure == null) return
        val sourceId = PlaybackSources.canonical(report.sourceId)
        if (sourceId.isEmpty()) return
        val attemptAtMs = report.startedAtMs + report.totalDurationMs
        synchronized(lock) {
            val previous = entries[sourceId]
            val updated = when (outcome) {
                PassiveHealthOutcome.SUCCESS -> PassiveSourceHealth(
                    sourceId = sourceId,
                    lastOutcome = PassiveHealthOutcome.SUCCESS,
                    lastAttemptAtMs = attemptAtMs,
                    lastSuccessAtMs = attemptAtMs,
                    lastFailureStage = null,
                    lastFailureCode = null,
                    consecutiveFailures = 0
                )

                PassiveHealthOutcome.FAILURE -> {
                    val failed = failure ?: return
                    PassiveSourceHealth(
                        sourceId = sourceId,
                        lastOutcome = PassiveHealthOutcome.FAILURE,
                        lastAttemptAtMs = attemptAtMs,
                        lastSuccessAtMs = previous?.lastSuccessAtMs,
                        lastFailureStage = failed.stage,
                        lastFailureCode = failed.code,
                        consecutiveFailures = (previous?.consecutiveFailures ?: 0) + 1
                    )
                }
            }
            if (previous == null && entries.size >= MAX_ENTRIES) {
                evictOldestLocked()
            }
            entries[sourceId] = updated
        }
    }

    /** Запись по id (канонизируется) или `null`, если реальных попыток ещё не было. */
    fun snapshot(sourceId: String): PassiveSourceHealth? {
        val id = PlaybackSources.canonical(sourceId)
        if (id.isEmpty()) return null
        return synchronized(lock) { entries[id] }
    }

    /** Все записи в детерминированном порядке по `sourceId`. */
    fun all(): List<PassiveSourceHealth> = synchronized(lock) {
        entries.values.sortedBy { it.sourceId }
    }

    /** Очищает реестр (для юнит-тестов). */
    fun resetForTests() {
        synchronized(lock) {
            entries.clear()
        }
    }

    /**
     * Компактная строка для UI: «реальная попытка: OK 2 мин назад» или
     * «реальная попытка: ошибка STREAM_RESOLVE/PARSE_FAILED 5 мин назад (серия 2)».
     *
     * Никогда не включает `sourceId` (в том числе для 18+), URL или токены:
     * в записи только enum-имена стадий/кодов, время и счётчик.
     */
    fun formatLastAttempt(
        entry: PassiveSourceHealth,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val relative = formatRelativeTime(entry.lastAttemptAtMs, nowMs)
        return when (entry.lastOutcome) {
            PassiveHealthOutcome.SUCCESS -> "реальная попытка: OK $relative"
            PassiveHealthOutcome.FAILURE -> {
                val stage = entry.lastFailureStage?.name
                val code = entry.lastFailureCode?.name
                val reason = when {
                    stage != null && code != null -> "$stage/$code"
                    stage != null -> stage
                    code != null -> code
                    else -> "UNKNOWN"
                }
                val series = if (entry.consecutiveFailures > 1) {
                    " (серия ${entry.consecutiveFailures})"
                } else {
                    ""
                }
                "реальная попытка: ошибка $reason $relative$series"
            }
        }
    }

    /**
     * Подтягивает время последнего успешного первого кадра из пассивного health
     * в [SourceHealth], не меняя `status`/`ok`/`message`. Если пассивного успеха
     * нет или он не новее уже известного — возвращает [health] как есть.
     */
    fun mergeIntoHealth(health: SourceHealth, passive: PassiveSourceHealth?): SourceHealth {
        val successAt = passive?.lastSuccessAtMs ?: return health
        val current = health.lastSuccessAtMs
        if (current != null && successAt <= current) return health
        return health.copy(lastSuccessAtMs = successAt)
    }

    /**
     * Сериализует пассивный health в JSON-массив (2 пробела отступа, сортировка
     * по `sourceId`); пустой список → ровно `"[]"`. Для 18+ `sourceId`
     * маскируется как `"18+"`, остальные строки проходят через
     * [PlaybackAttemptFormatter.safeText] (URL/query редактируются).
     */
    fun toJsonArray(entries: List<PassiveSourceHealth> = all()): String {
        if (entries.isEmpty()) return "[]"
        val array = JSONArray()
        for (entry in entries.sortedBy { it.sourceId }) {
            val maskedId = if (SourceRegistry.isAdult(entry.sourceId)) {
                ADULT_MASK
            } else {
                PlaybackAttemptFormatter.safeText(entry.sourceId)
            }
            array.put(JSONObject().apply {
                put("sourceId", maskedId)
                put("lastOutcome", entry.lastOutcome.name)
                put("lastAttemptAtMs", entry.lastAttemptAtMs)
                put("lastSuccessAtMs", entry.lastSuccessAtMs ?: JSONObject.NULL)
                put("lastFailureStage", entry.lastFailureStage?.name ?: JSONObject.NULL)
                put("lastFailureCode", entry.lastFailureCode?.name ?: JSONObject.NULL)
                put("consecutiveFailures", entry.consecutiveFailures)
            })
        }
        return array.toString(2)
    }

    private fun formatRelativeTime(atMs: Long, nowMs: Long): String {
        val diff = (nowMs - atMs).coerceAtLeast(0L)
        return when {
            diff < 60_000L -> "только что"
            diff < 3_600_000L -> "${diff / 60_000L} мин назад"
            diff < 86_400_000L -> "${diff / 3_600_000L} ч назад"
            else -> "${diff / 86_400_000L} дн назад"
        }
    }

    private fun evictOldestLocked() {
        val oldest = entries.entries.minWithOrNull(
            compareBy<Map.Entry<String, PassiveSourceHealth>> { it.value.lastAttemptAtMs }
                .thenBy { it.key }
        ) ?: return
        entries.remove(oldest.key)
    }
}
