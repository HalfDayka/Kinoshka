package hd.kinoshka.app.data.diagnostics

import hd.kinoshka.app.data.source.SourceCircuitBreaker
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourcePassiveHealth
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import hd.kinoshka.app.data.source.SourceStageStatus
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

/** Итог одной попытки воспроизведения. */
enum class PlaybackAttemptOutcome {
    FIRST_FRAME,
    FAILED,
    CANCELLED
}

/**
 * Отчёт об одной попытке воспроизведения: тайминги этапов, итог и сбой.
 *
 * Не содержит URL, query, токенов и названий тайтлов/озвучек — только
 * метаданные. Свободные строковые поля ([sourceId], [implementation],
 * [engine], [appVersion], [platform], [fallbackFromSourceId]) всё равно
 * обезвреживаются форматтерами [PlaybackAttemptFormatter].
 *
 * Инварианты:
 * - [totalDurationMs] не может быть отрицательным;
 * - при [PlaybackAttemptOutcome.FAILED] обязателен [failure];
 * - при остальных исходах [failure] должен быть `null`.
 */
data class PlaybackAttemptReport(
    val attemptId: String,
    val startedAtMs: Long,
    val totalDurationMs: Long,
    val sourceId: String,
    val implementation: String,
    val engine: String,
    val appVersion: String,
    val platform: String,
    val stages: List<SourceStageResult>,
    val outcome: PlaybackAttemptOutcome,
    val failure: SourceFailure? = null,
    val fallbackAttempted: Boolean = false,
    val fallbackFromSourceId: String? = null,
    val adult: Boolean = false
) {
    init {
        require(totalDurationMs >= 0L) {
            "totalDurationMs must be >= 0: $totalDurationMs"
        }
        if (outcome == PlaybackAttemptOutcome.FAILED) {
            require(failure != null) { "FAILED attempt requires a failure" }
        } else {
            require(failure == null) { "$outcome attempt must not carry a failure" }
        }
    }
}

/**
 * Сессия одной попытки воспроизведения.
 *
 * Накапливает этапы и признак fallback, затем собирает [PlaybackAttemptReport].
 * Все методы потокобезопасны (синхронизация на приватном lock).
 *
 * Поведение [finish]:
 * - [PlaybackAttemptReport.totalDurationMs] = `endedAtMs - startedAtMs`,
 *   отрицательная разница клампится к `0`;
 * - если `outcome == FAILED` и `failure` не передан явно, сбой берётся из
 *   последнего этапа со статусом `FAILED`; если такого этапа нет, конструктор
 *   отчёта бросает [IllegalArgumentException];
 * - для не-FAILED исхода с переданным `failure` конструктор бросает
 *   [IllegalArgumentException];
 * - отчёт записывается в [PlaybackAttemptStore] ровно один раз;
 * - повторный вызов возвращает уже созданный отчёт как no-op и не пишет в
 *   store повторно и не меняет outcome.
 *
 * После завершения [stage] и [markFallback] бросают [IllegalStateException].
 */
class PlaybackAttemptSession internal constructor(
    val attemptId: String,
    private val startedAtMs: Long,
    val sourceId: String,
    private val implementation: String,
    private val engine: String,
    private val appVersion: String,
    private val platform: String,
    private val adult: Boolean
) {
    private val lock = Any()
    private val stages = ArrayList<SourceStageResult>()
    private var fallbackAttempted = false
    private var fallbackFromSourceId: String? = null
    private var finishedReport: PlaybackAttemptReport? = null

    /** `true`, если попытка уже завершена через [finish]. */
    val isFinished: Boolean
        get() = synchronized(lock) { finishedReport != null }

    /** Добавляет результат этапа. После завершения попытки бросает [IllegalStateException]. */
    fun stage(result: SourceStageResult) {
        synchronized(lock) {
            check(finishedReport == null) { "Playback attempt $attemptId is already finished" }
            stages.add(result)
        }
    }

    /**
     * Помечает попытку как fallback с указанного источника.
     * После завершения попытки бросает [IllegalStateException].
     */
    fun markFallback(fromSourceId: String) {
        synchronized(lock) {
            check(finishedReport == null) { "Playback attempt $attemptId is already finished" }
            fallbackAttempted = true
            fallbackFromSourceId = fromSourceId
        }
    }

    /**
     * Завершает попытку и возвращает собранный отчёт.
     *
     * Пишет отчёт в [PlaybackAttemptStore] ровно один раз; повторный вызов
     * возвращает тот же отчёт без повторной записи и без изменения outcome.
     */
    fun finish(
        outcome: PlaybackAttemptOutcome,
        failure: SourceFailure? = null,
        endedAtMs: Long = System.currentTimeMillis()
    ): PlaybackAttemptReport {
        synchronized(lock) {
            finishedReport?.let { return it }
            val resolvedFailure = if (outcome == PlaybackAttemptOutcome.FAILED && failure == null) {
                stages.lastOrNull { it.status == SourceStageStatus.FAILED }?.failure
            } else {
                failure
            }
            val report = PlaybackAttemptReport(
                attemptId = attemptId,
                startedAtMs = startedAtMs,
                totalDurationMs = (endedAtMs - startedAtMs).coerceAtLeast(0L),
                sourceId = sourceId,
                implementation = implementation,
                engine = engine,
                appVersion = appVersion,
                platform = platform,
                stages = stages.toList(),
                outcome = outcome,
                failure = resolvedFailure,
                fallbackAttempted = fallbackAttempted,
                fallbackFromSourceId = fallbackFromSourceId,
                adult = adult
            )
            finishedReport = report
            PlaybackAttemptStore.record(report)
            return report
        }
    }
}

/** Фабрика сессий попыток воспроизведения с уникальными идентификаторами. */
object PlaybackAttemptRecorder {
    private val counter = AtomicLong(0L)

    /**
     * Стартует новую попытку.
     *
     * [attemptId] имеет вид `attempt-<counter>-<hex>`, где counter — сквозной
     * монотонный счётчик, hex — случайное hex-значение. Потокобезопасно.
     */
    fun start(
        sourceId: String,
        implementation: String,
        engine: String,
        appVersion: String,
        platform: String,
        adult: Boolean = false,
        startedAtMs: Long = System.currentTimeMillis()
    ): PlaybackAttemptSession {
        val sequence = counter.incrementAndGet()
        val hex = Integer.toHexString(ThreadLocalRandom.current().nextInt())
        return PlaybackAttemptSession(
            attemptId = "attempt-$sequence-$hex",
            startedAtMs = startedAtMs,
            sourceId = sourceId,
            implementation = implementation,
            engine = engine,
            appVersion = appVersion,
            platform = platform,
            adult = adult
        )
    }
}

/**
 * Потокобезопасный кольцевой буфер последних попыток воспроизведения.
 *
 * Внутри хранит попытки в хронологическом порядке (oldest first) и при
 * превышении ёмкости вытесняет самые старые. [recent] возвращает новые первыми.
 */
object PlaybackAttemptStore {
    const val DEFAULT_CAPACITY = 100

    private val lock = Any()
    private val buffer = ArrayDeque<PlaybackAttemptReport>()
    private var maxCapacity = DEFAULT_CAPACITY

    /** Меняет ёмкость буфера; при уменьшении обрезает самые старые записи. */
    fun setCapacity(capacity: Int) {
        require(capacity > 0) { "capacity must be > 0: $capacity" }
        synchronized(lock) {
            maxCapacity = capacity
            while (buffer.size > capacity) {
                buffer.removeFirst()
            }
        }
    }

    /** Текущая ёмкость буфера. */
    fun capacity(): Int = synchronized(lock) { maxCapacity }

    /**
     * Добавляет отчёт, вытесняя самые старые записи при превышении ёмкости,
     * и передаёт его в [SourceCircuitBreaker] и [SourcePassiveHealth] как
     * обратную связь о попытке.
     */
    fun record(report: PlaybackAttemptReport) {
        synchronized(lock) {
            buffer.addLast(report)
            while (buffer.size > maxCapacity) {
                buffer.removeFirst()
            }
        }
        SourceCircuitBreaker.recordAttempt(report)
        SourcePassiveHealth.recordAttempt(report)
    }

    /** Последние [limit] попыток в порядке новых первыми; `limit <= 0` → пустой список. */
    fun recent(limit: Int = 20): List<PlaybackAttemptReport> {
        if (limit <= 0) return emptyList()
        synchronized(lock) {
            val result = ArrayList<PlaybackAttemptReport>(minOf(limit, buffer.size))
            val iterator = buffer.descendingIterator()
            while (iterator.hasNext() && result.size < limit) {
                result.add(iterator.next())
            }
            return result
        }
    }

    /** Последняя записанная попытка или `null`. */
    fun last(): PlaybackAttemptReport? = synchronized(lock) { buffer.peekLast() }

    /** Копия всех попыток в хронологическом порядке (oldest first). */
    fun all(): List<PlaybackAttemptReport> = synchronized(lock) { buffer.toList() }

    /** Очищает буфер. */
    fun clear() {
        synchronized(lock) { buffer.clear() }
    }

    /** Считает статистику по снимку текущего содержимого буфера. */
    fun stats(): PlaybackAttemptStats {
        val snapshot = synchronized(lock) { buffer.toList() }
        return PlaybackAttemptStats.from(snapshot)
    }
}

/**
 * Сводная статистика по списку попыток воспроизведения.
 *
 * - [successRate] = `firstFrameCount / (firstFrameCount + failedCount)`,
 *   при нулевом знаменателе `0.0`; отменённые попытки не входят в знаменатель.
 * - Resolve-время попытки — сумма `durationMs` стадий с
 *   `stage.ordinal < SourceStage.PLAYER_OPEN.ordinal`; учитываются только
 *   попытки, где есть хотя бы одна такая стадия.
 * - First-frame перцентили считаются по `totalDurationMs` только попыток с
 *   исходом [PlaybackAttemptOutcome.FIRST_FRAME].
 * - Перцентили — nearest-rank: значения сортируются по возрастанию,
 *   `rank = ceil(p / 100 * n)`, берётся элемент с индексом `rank - 1`;
 *   пустой список даёт `null`.
 * - [failuresBySourceStageCode] группирует сбои FAILED-попыток по
 *   `(sourceId, stage, code)`, где для 18+ (`adult == true`) sourceId
 *   заменяется на строку `"ADULT"`. Порядок детерминирован: count desc,
 *   затем sourceId, stage.ordinal, code.ordinal.
 */
data class PlaybackAttemptStats(
    val total: Int,
    val firstFrameCount: Int,
    val failedCount: Int,
    val cancelledCount: Int,
    val successRate: Double,
    val resolveP50Ms: Long?,
    val resolveP95Ms: Long?,
    val firstFrameP50Ms: Long?,
    val firstFrameP95Ms: Long?,
    val failuresBySourceStageCode: Map<Triple<String, SourceStage, SourceErrorCode>, Int>
) {
    companion object {
        private const val ADULT_SOURCE_KEY = "ADULT"

        /** Строит статистику по произвольному списку попыток (порядок не важен). */
        fun from(attempts: List<PlaybackAttemptReport>): PlaybackAttemptStats {
            val firstFrameCount = attempts.count { it.outcome == PlaybackAttemptOutcome.FIRST_FRAME }
            val failedCount = attempts.count { it.outcome == PlaybackAttemptOutcome.FAILED }
            val cancelledCount = attempts.count { it.outcome == PlaybackAttemptOutcome.CANCELLED }
            val denominator = firstFrameCount + failedCount
            val successRate = if (denominator == 0) {
                0.0
            } else {
                firstFrameCount.toDouble() / denominator
            }

            val resolveDurations = ArrayList<Long>()
            val firstFrameDurations = ArrayList<Long>()
            val failureCounts = HashMap<Triple<String, SourceStage, SourceErrorCode>, Int>()
            for (attempt in attempts) {
                val resolveStages = attempt.stages.filter {
                    it.stage.ordinal < SourceStage.PLAYER_OPEN.ordinal
                }
                if (resolveStages.isNotEmpty()) {
                    resolveDurations.add(resolveStages.sumOf { it.durationMs })
                }
                if (attempt.outcome == PlaybackAttemptOutcome.FIRST_FRAME) {
                    firstFrameDurations.add(attempt.totalDurationMs)
                }
                if (attempt.outcome == PlaybackAttemptOutcome.FAILED) {
                    val failure = attempt.failure ?: continue
                    val sourceKey = if (attempt.adult) ADULT_SOURCE_KEY else attempt.sourceId
                    val key = Triple(sourceKey, failure.stage, failure.code)
                    failureCounts[key] = (failureCounts[key] ?: 0) + 1
                }
            }

            val sortedEntries = failureCounts.entries.sortedWith(
                compareByDescending<Map.Entry<Triple<String, SourceStage, SourceErrorCode>, Int>> {
                    it.value
                }
                    .thenBy { it.key.first }
                    .thenBy { it.key.second.ordinal }
                    .thenBy { it.key.third.ordinal }
            )
            val failures = LinkedHashMap<Triple<String, SourceStage, SourceErrorCode>, Int>()
            for (entry in sortedEntries) {
                failures[entry.key] = entry.value
            }

            return PlaybackAttemptStats(
                total = attempts.size,
                firstFrameCount = firstFrameCount,
                failedCount = failedCount,
                cancelledCount = cancelledCount,
                successRate = successRate,
                resolveP50Ms = percentileNearestRank(resolveDurations, 50),
                resolveP95Ms = percentileNearestRank(resolveDurations, 95),
                firstFrameP50Ms = percentileNearestRank(firstFrameDurations, 50),
                firstFrameP95Ms = percentileNearestRank(firstFrameDurations, 95),
                failuresBySourceStageCode = failures
            )
        }

        private fun percentileNearestRank(values: List<Long>, percentile: Int): Long? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val size = sorted.size
            val rank = ((percentile.toLong() * size + 99L) / 100L).toInt().coerceAtLeast(1)
            val index = (rank - 1).coerceAtMost(size - 1)
            return sorted[index]
        }
    }
}

/**
 * Форматтеры отчётов попыток воспроизведения для логов и диагностики.
 *
 * Правила безопасности: любые свободные строки проходят через [safeText] —
 * URL заменяются на `<url>`, query-хвосты на `?<redacted>`, строки
 * обрезаются до лимита. Для 18+ (`adult == true`) sourceId и
 * fallbackFromSourceId (включая sourceId внутри failure и этапов в JSON)
 * маскируются строкой `"18+"`, чтобы исходные идентификаторы не попали в вывод.
 */
object PlaybackAttemptFormatter {
    private const val ADULT_MASK = "18+"
    private const val EMPTY_TEXT = "-"
    private const val DEFAULT_MAX_TEXT_LENGTH = 96

    private val URL_PATTERN = Regex("(?i)https?://\\S+")
    private val QUERY_PATTERN = Regex("\\?[^\\s]*")

    /**
     * Обезвреживает свободную строку для вывода.
     *
     * Trim; пустая строка → `"-"`; URL (`http://`/`https://`) → `<url>`;
     * query-хвост (`?...`) → `?<redacted>`; обрезка до [maxLen].
     */
    fun safeText(raw: String, maxLen: Int = DEFAULT_MAX_TEXT_LENGTH): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return EMPTY_TEXT
        val withoutUrls = URL_PATTERN.replace(trimmed, "<url>")
        val withoutQuery = QUERY_PATTERN.replace(withoutUrls, "?<redacted>")
        val limit = maxLen.coerceAtLeast(0)
        return if (withoutQuery.length <= limit) withoutQuery else withoutQuery.take(limit)
    }

    /** Многострочный отчёт по одной попытке (без хвостового перевода строки). */
    fun format(report: PlaybackAttemptReport): String {
        val lines = ArrayList<String>()
        lines.add("attemptId: ${safeText(report.attemptId)}")
        lines.add("source: ${maskedSourceId(report.sourceId, report.adult)}")
        lines.add("implementation: ${safeText(report.implementation)}")
        lines.add("engine: ${safeText(report.engine)}")
        lines.add("app: ${safeText(report.appVersion)} / ${safeText(report.platform)}")
        lines.add("outcome: ${report.outcome.name}")
        lines.add("total: ${report.totalDurationMs} ms")
        if (report.adult) {
            lines.add("adult: true")
        }
        lines.add("stages:")
        if (report.stages.isEmpty()) {
            lines.add("  (нет)")
        } else {
            for (stage in report.stages) {
                lines.add(formatStageLine(stage))
            }
        }
        lines.add(formatFallbackLine(report))
        report.failure?.let { failure ->
            val line = StringBuilder("failure: ${failure.stage.name}/${failure.code.name}")
            failure.httpStatus?.let { line.append(" HTTP ").append(it) }
            failure.retryAfterMs?.let { line.append(" retryAfterMs=").append(it) }
            lines.add(line.toString())
        }
        return lines.joinToString("\n")
    }

    /**
     * Безопасная сводка по последним попыткам (список приходит новыми первыми).
     *
     * Берёт первые [max] элементов; при пустом списке или `max <= 0` возвращает
     * ровно `"Попыток пока нет"`. Каждая попытка — одна строка с ISO UTC
     * временем старта, идентификатором, источником, исходом и итогом.
     */
    fun formatRecent(attempts: List<PlaybackAttemptReport>, max: Int = 5): String {
        if (attempts.isEmpty() || max <= 0) return "Попыток пока нет"
        return attempts.take(max).joinToString("\n") { formatRecentLine(it) }
    }

    /**
     * Короткая строка статистики: количество попыток, исходы, успех в
     * процентах (1 знак, [Locale.US]) и перцентили в мс (или `—`).
     */
    fun formatStats(stats: PlaybackAttemptStats): String {
        val successPercent = String.format(Locale.US, "%.1f", stats.successRate * 100.0)
        return "статистика: попыток=${stats.total} " +
            "(first-frame=${stats.firstFrameCount}, fail=${stats.failedCount}, " +
            "отмена=${stats.cancelledCount}), успех=$successPercent%, " +
            "resolve p50=${formatMillis(stats.resolveP50Ms)} / " +
            "p95=${formatMillis(stats.resolveP95Ms)}, " +
            "first-frame p50=${formatMillis(stats.firstFrameP50Ms)} / " +
            "p95=${formatMillis(stats.firstFrameP95Ms)}"
    }

    /** Сериализует отчёт в JSON (2 пробела отступа); все строки обезврежены. */
    fun toJson(report: PlaybackAttemptReport): String = reportToJson(report).toString(2)

    /** Сериализует список отчётов в JSON-массив; пустой список → ровно `"[]"`. */
    fun toJsonArray(reports: List<PlaybackAttemptReport>): String {
        if (reports.isEmpty()) return "[]"
        val array = JSONArray()
        for (report in reports) {
            array.put(reportToJson(report))
        }
        return array.toString(2)
    }

    private fun maskedSourceId(sourceId: String, adult: Boolean): String =
        if (adult) ADULT_MASK else safeText(sourceId)

    private fun maskedFallbackFromSourceId(fallbackFromSourceId: String?, adult: Boolean): String? =
        when {
            fallbackFromSourceId == null -> null
            adult -> ADULT_MASK
            else -> safeText(fallbackFromSourceId)
        }

    private fun statusLabel(status: SourceStageStatus): String = when (status) {
        SourceStageStatus.PASSED -> "OK"
        SourceStageStatus.FAILED -> "FAIL"
        SourceStageStatus.SKIPPED -> "SKIP"
        SourceStageStatus.INCONCLUSIVE -> "INCONCLUSIVE"
    }

    private fun formatStageLine(result: SourceStageResult): String {
        val line = StringBuilder()
        line.append("  ")
            .append(result.stage.name)
            .append(' ')
            .append(statusLabel(result.status))
            .append(' ')
            .append(result.durationMs)
            .append("ms")
        result.failure?.let { failure ->
            line.append(' ').append(failure.code.name)
            failure.httpStatus?.let { line.append("/HTTP ").append(it) }
            failure.retryAfterMs?.let { line.append("/retry ").append(it).append("ms") }
        }
        return line.toString()
    }

    private fun formatFallbackLine(report: PlaybackAttemptReport): String {
        if (!report.fallbackAttempted) return "fallback: no"
        val from = maskedFallbackFromSourceId(report.fallbackFromSourceId, report.adult) ?: EMPTY_TEXT
        return "fallback: yes (from $from)"
    }

    private fun formatRecentLine(report: PlaybackAttemptReport): String {
        val timestamp = Instant.ofEpochMilli(report.startedAtMs).toString()
        val source = maskedSourceId(report.sourceId, report.adult)
        val fallback = if (report.fallbackAttempted) {
            val from = maskedFallbackFromSourceId(report.fallbackFromSourceId, report.adult)
                ?: EMPTY_TEXT
            "fallback=yes(from=$from)"
        } else {
            "fallback=no"
        }
        val line = StringBuilder()
        line.append(timestamp)
            .append(" attemptId=").append(safeText(report.attemptId))
            .append(" source=").append(source)
            .append(" impl=").append(safeText(report.implementation))
            .append('/').append(safeText(report.engine))
            .append(" result=").append(report.outcome.name)
            .append(" total=").append(report.totalDurationMs).append("ms")
            .append(" stages=").append(report.stages.size)
            .append(' ').append(fallback)
        report.failure?.let { failure ->
            line.append(" failure=").append(failure.stage.name).append('/').append(failure.code.name)
            failure.httpStatus?.let { line.append("/HTTP ").append(it) }
        }
        return line.toString()
    }

    private fun formatMillis(value: Long?): String =
        if (value == null) "—" else "$value мс"

    private fun reportToJson(report: PlaybackAttemptReport): JSONObject {
        val json = JSONObject()
        json.put("attemptId", safeText(report.attemptId))
        json.put("startedAtMs", report.startedAtMs)
        json.put("totalDurationMs", report.totalDurationMs)
        json.put("sourceId", maskedSourceId(report.sourceId, report.adult))
        json.put("implementation", safeText(report.implementation))
        json.put("engine", safeText(report.engine))
        json.put("appVersion", safeText(report.appVersion))
        json.put("platform", safeText(report.platform))
        json.put("adult", report.adult)
        json.put("outcome", report.outcome.name)
        json.put("fallbackAttempted", report.fallbackAttempted)
        val fallback = maskedFallbackFromSourceId(report.fallbackFromSourceId, report.adult)
        json.put("fallbackFromSourceId", fallback ?: JSONObject.NULL)
        json.put("failure", report.failure?.let { failureToJson(it, report.adult) } ?: JSONObject.NULL)
        val stagesArray = JSONArray()
        for (stage in report.stages) {
            val stageJson = JSONObject()
            stageJson.put("stage", stage.stage.name)
            stageJson.put("status", stage.status.name)
            stageJson.put("durationMs", stage.durationMs)
            stageJson.put(
                "failure",
                stage.failure?.let { failureToJson(it, report.adult) } ?: JSONObject.NULL
            )
            stagesArray.put(stageJson)
        }
        json.put("stages", stagesArray)
        return json
    }

    private fun failureToJson(failure: SourceFailure, adult: Boolean): JSONObject {
        val json = JSONObject()
        json.put("sourceId", maskedSourceId(failure.sourceId, adult))
        json.put("stage", failure.stage.name)
        json.put("code", failure.code.name)
        json.put("httpStatus", failure.httpStatus ?: JSONObject.NULL)
        json.put("retryAfterMs", failure.retryAfterMs ?: JSONObject.NULL)
        return json
    }
}
