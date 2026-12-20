package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptReport

/**
 * Область отказа источника. Отказ в одной области не блокирует остальные:
 * например, сломанный поиск ([SEARCH]) не мешает прямому резолву ([STREAM]).
 */
enum class CircuitScope {
    CATALOG,
    SEARCH,
    STREAM,
    PLAYBACK
}

enum class CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN
}

/** Снимок состояния circuit breaker для одного `(sourceId, scope)`. */
data class CircuitSnapshot(
    val sourceId: String,
    val scope: CircuitScope,
    val state: CircuitState,
    val consecutiveFailures: Int,
    val openedAtMs: Long?,
    val openedUntilMs: Long?,
    val cooldownMs: Long?,
    val lastFailureCode: SourceErrorCode?
)

/**
 * Предохранитель источника: после [FAILURE_THRESHOLD] подряд системных сбоев в
 * одной области `(sourceId, scope)` источник временно пропускается (OPEN) с
 * ступенчатым cooldown `2 мин → 5 мин → 15 мин` (дальше 15 мин).
 *
 * По истечении cooldown состояние переходит в HALF_OPEN и пропускает пробный
 * запрос: успех ([recordSuccess]) сбрасывает предохранитель в CLOSED, любая
 * засчитанная ошибка сразу снова открывает его со следующей ступенью cooldown.
 *
 * Не засчитываются сбои, не означающие поломку источника: отсутствие тайтла/
 * перевода/серии, гео-ограничение, истёкшая ссылка, ошибка плеера, неподдер-
 * живаемый формат и неклассифицированный [SourceErrorCode.UNKNOWN].
 *
 * Потокобезопасен (единый lock). [clock] можно подменить в тестах и вернуть
 * обратно после них.
 */
object SourceCircuitBreaker {
    const val FAILURE_THRESHOLD = 3

    /** Ступени cooldown: 2, 5 и 15 минут; последняя ступень повторяется. */
    val COOLDOWN_STEPS_MS: LongArray = longArrayOf(120_000L, 300_000L, 900_000L)

    /** Источник времени (epoch ms); public для юнит-тестов. */
    @Volatile
    var clock: () -> Long = { System.currentTimeMillis() }

    private data class Key(val sourceId: String, val scope: CircuitScope)

    private class Entry {
        var state: CircuitState = CircuitState.CLOSED
        var consecutiveFailures: Int = 0
        var openedAtMs: Long? = null
        var openedUntilMs: Long? = null
        var cooldownMs: Long? = null
        var lastFailureCode: SourceErrorCode? = null
        var cooldownStep: Int = 0
    }

    private val lock = Any()
    private val entries = HashMap<Key, Entry>()

    /**
     * Засчитывается ли код как поломка источника (системная ошибка).
     * `UNKNOWN` не засчитывается: причина неясна, чтобы не блокировать источник
     * из-за единичных неклассифицированных сбоев.
     */
    fun isSystemic(code: SourceErrorCode): Boolean = when (code) {
        SourceErrorCode.NETWORK_UNAVAILABLE,
        SourceErrorCode.DNS_FAILURE,
        SourceErrorCode.CONNECTION_TIMEOUT,
        SourceErrorCode.READ_TIMEOUT,
        SourceErrorCode.HTTP_RATE_LIMIT,
        SourceErrorCode.HTTP_SERVER_ERROR,
        SourceErrorCode.ACCESS_DENIED,
        SourceErrorCode.RESPONSE_FORMAT_CHANGED,
        SourceErrorCode.PARSE_FAILED,
        SourceErrorCode.INVALID_MANIFEST,
        SourceErrorCode.AUTH_REQUIRED,
        SourceErrorCode.STREAM_UNAVAILABLE -> true

        SourceErrorCode.TITLE_NOT_FOUND,
        SourceErrorCode.TRANSLATION_NOT_FOUND,
        SourceErrorCode.EPISODE_NOT_FOUND,
        SourceErrorCode.REGION_RESTRICTED,
        SourceErrorCode.STREAM_EXPIRED,
        SourceErrorCode.PLAYER_OPEN_FAILED,
        SourceErrorCode.UNSUPPORTED_FORMAT,
        SourceErrorCode.UNKNOWN -> false
    }

    /**
     * Нужно ли пропустить источник в области [scope].
     *
     * - CLOSED → `false`;
     * - OPEN и время ещё не вышло → `true`;
     * - OPEN и время вышло → переводит в HALF_OPEN и возвращает `false` (пробный запрос);
     * - HALF_OPEN → `false`.
     */
    fun shouldSkip(sourceId: String, scope: CircuitScope): Boolean {
        val key = keyOf(sourceId, scope) ?: return false
        synchronized(lock) {
            val entry = entries[key] ?: return false
            refresh(entry, clock())
            return entry.state == CircuitState.OPEN
        }
    }

    /**
     * Успех в области [scope]: сбрасывает счётчик, cooldown и снимает
     * OPEN/HALF_OPEN (запись удаляется, состояние становится CLOSED).
     */
    fun recordSuccess(sourceId: String, scope: CircuitScope) {
        val key = keyOf(sourceId, scope) ?: return
        synchronized(lock) {
            entries.remove(key)
        }
    }

    /**
     * Регистрирует сбой. Возвращает `true`, если ошибка засчитана предохранителем.
     *
     * - несистемные коды ([isSystemic] == false) игнорируются → `false`;
     * - CLOSED: инкремент счётчика; при достижении [FAILURE_THRESHOLD] → OPEN
     *   с первой ступенью cooldown (2 мин);
     * - HALF_OPEN: любая засчитанная ошибка сразу снова OPEN со следующей
     *   ступенью cooldown (5 → 15 → 15 мин);
     * - OPEN (cooldown ещё идёт): ошибка игнорируется → `false`, окно не меняется.
     */
    fun recordFailure(sourceId: String, scope: CircuitScope, code: SourceErrorCode): Boolean {
        if (!isSystemic(code)) return false
        val key = keyOf(sourceId, scope) ?: return false
        synchronized(lock) {
            val now = clock()
            val entry = entries.getOrPut(key) { Entry() }
            refresh(entry, now)
            return when (entry.state) {
                CircuitState.CLOSED -> {
                    entry.consecutiveFailures += 1
                    entry.lastFailureCode = code
                    if (entry.consecutiveFailures >= FAILURE_THRESHOLD) {
                        open(entry, now, step = 0, code = code)
                    }
                    true
                }

                CircuitState.HALF_OPEN -> {
                    entry.consecutiveFailures += 1
                    val nextStep = (entry.cooldownStep + 1).coerceAtMost(COOLDOWN_STEPS_MS.lastIndex)
                    open(entry, now, step = nextStep, code = code)
                    true
                }

                CircuitState.OPEN -> false
            }
        }
    }

    /** Сбрасывает состояние источника (все области или только [scope]). */
    fun reset(sourceId: String, scope: CircuitScope? = null) {
        val id = PlaybackSources.canonical(sourceId)
        if (id.isEmpty()) return
        synchronized(lock) {
            if (scope == null) {
                entries.keys.removeIf { it.sourceId == id }
            } else {
                entries.remove(Key(id, scope))
            }
        }
    }

    /** Сбрасывает все предохранители (например, при смене сети/VPN). */
    fun resetAll() {
        synchronized(lock) {
            entries.clear()
        }
    }

    /** Снимок всех отслеживаемых состояний (детерминированный порядок). */
    fun snapshot(): List<CircuitSnapshot> {
        synchronized(lock) {
            val now = clock()
            return entries.entries
                .map { (key, entry) ->
                    refresh(entry, now)
                    CircuitSnapshot(
                        sourceId = key.sourceId,
                        scope = key.scope,
                        state = entry.state,
                        consecutiveFailures = entry.consecutiveFailures,
                        openedAtMs = entry.openedAtMs,
                        openedUntilMs = entry.openedUntilMs,
                        cooldownMs = entry.cooldownMs,
                        lastFailureCode = entry.lastFailureCode
                    )
                }
                .sortedWith(compareBy<CircuitSnapshot> { it.sourceId }.thenBy { it.scope.ordinal })
        }
    }

    /** Текущее состояние с учётом истечения cooldown (OPEN → HALF_OPEN). */
    fun state(sourceId: String, scope: CircuitScope): CircuitState {
        val key = keyOf(sourceId, scope) ?: return CircuitState.CLOSED
        synchronized(lock) {
            val entry = entries[key] ?: return CircuitState.CLOSED
            refresh(entry, clock())
            return entry.state
        }
    }

    /** Сопоставляет этап проверки/попытки с областью предохранителя. */
    fun scopeForStage(stage: SourceStage): CircuitScope = when (stage) {
        SourceStage.SEARCH -> CircuitScope.SEARCH
        SourceStage.ENDPOINT,
        SourceStage.TITLE_MATCH,
        SourceStage.TRANSLATIONS,
        SourceStage.EPISODES -> CircuitScope.CATALOG
        SourceStage.STREAM_RESOLVE,
        SourceStage.MANIFEST,
        SourceStage.MEDIA_DATA -> CircuitScope.STREAM
        SourceStage.PLAYER_OPEN,
        SourceStage.FIRST_FRAME -> CircuitScope.PLAYBACK
    }

    /**
     * Автоматический выбор/фолбэк не должен брать источник, у которого открыт
     * каталог, поиск или резолв потока. Открытая только область воспроизведения
     * ([CircuitScope.PLAYBACK]) фолбэк не блокирует.
     */
    fun shouldSkipForPlayback(sourceId: String): Boolean =
        shouldSkip(sourceId, CircuitScope.STREAM) ||
            shouldSkip(sourceId, CircuitScope.CATALOG) ||
            shouldSkip(sourceId, CircuitScope.SEARCH)

    /**
     * Обратная связь от завершённой попытки воспроизведения:
     * - [PlaybackAttemptOutcome.FIRST_FRAME] → успех в области PLAYBACK;
     * - [PlaybackAttemptOutcome.FAILED] → сбой в области по этапу failure;
     * - [PlaybackAttemptOutcome.CANCELLED] → игнорируется.
     */
    fun recordAttempt(report: PlaybackAttemptReport) {
        when (report.outcome) {
            PlaybackAttemptOutcome.FIRST_FRAME -> {
                recordSuccess(report.sourceId, CircuitScope.PLAYBACK)
            }

            PlaybackAttemptOutcome.FAILED -> {
                val failure = report.failure ?: return
                recordFailure(report.sourceId, scopeForStage(failure.stage), failure.code)
            }

            PlaybackAttemptOutcome.CANCELLED -> Unit
        }
    }

    private fun keyOf(sourceId: String, scope: CircuitScope): Key? {
        val id = PlaybackSources.canonical(sourceId)
        if (id.isEmpty()) return null
        return Key(id, scope)
    }

    /** Переводит OPEN с истёкшим окном в HALF_OPEN (пробный запрос). */
    private fun refresh(entry: Entry, now: Long) {
        if (entry.state != CircuitState.OPEN) return
        val until = entry.openedUntilMs ?: return
        if (now >= until) {
            entry.state = CircuitState.HALF_OPEN
        }
    }

    private fun open(entry: Entry, now: Long, step: Int, code: SourceErrorCode) {
        val cooldown = COOLDOWN_STEPS_MS[step]
        entry.state = CircuitState.OPEN
        entry.cooldownStep = step
        entry.cooldownMs = cooldown
        entry.openedAtMs = now
        entry.openedUntilMs = now + cooldown
        entry.lastFailureCode = code
    }
}
