package hd.kinoshka.app.data.diagnostics

import hd.kinoshka.app.data.source.PlaybackSources
import hd.kinoshka.app.data.source.SourceErrorClassifier
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceImplementation
import hd.kinoshka.app.data.source.SourceRegistry
import hd.kinoshka.app.data.source.SourceStage

/**
 * Мост между пикерами/резолвом (shared) и плеером (app) для записи
 * [PlaybackAttemptReport] о реальных попытках воспроизведения.
 *
 * Конфигурация приложения ([configure]) задаётся из `KinoApplication`:
 * shared-модуль не знает `BuildConfig`, поэтому значения по умолчанию —
 * `"unknown"`.
 *
 * Жизненный цикл попытки:
 * 1. Пикер/резолвер вызывает [start], добавляет этап `STREAM_RESOLVE`.
 * 2. При успехе резолва сессия передаётся в [handoff] (in-process, без Intent).
 * 3. Плеер забирает её через [consumeHandoff] в `onCreate`/`onNewIntent` и
 *    делает активной через [setActive].
 * 4. `FILE_LOADED` добавляет `PLAYER_OPEN`/`FIRST_FRAME` и вызывает
 *    [finishActive] с [PlaybackAttemptOutcome.FIRST_FRAME]; ошибка показа
 *    карточки — [finishActive] с `FAILED`; отмена/выход — [cancelActive].
 *
 * Все операции с pending/active потокобезопасны (единый lock).
 */
object PlaybackAttemptRuntime {
    const val DEFAULT_ENGINE = "MPV"

    private const val UNKNOWN_CONFIG = "unknown"

    /** Максимальный возраст handoff по умолчанию: player должен открыться быстро. */
    const val HANDOFF_MAX_AGE_MS = 30_000L

    @Volatile
    private var appVersion: String = UNKNOWN_CONFIG

    @Volatile
    private var platform: String = UNKNOWN_CONFIG

    private val lock = Any()
    private var activeSession: PlaybackAttemptSession? = null
    private var pendingHandoff: PendingHandoff? = null

    private class PendingHandoff(
        val session: PlaybackAttemptSession,
        val handedOffAtMs: Long
    )

    /**
     * Задаёт версию приложения и платформу для будущих попыток.
     * Пустые значения заменяются на `"unknown"`.
     */
    fun configure(appVersion: String, platform: String) {
        this.appVersion = normalizeConfig(appVersion)
        this.platform = normalizeConfig(platform)
    }

    /** Канонический (верхний регистр, trim) id источника. */
    fun canonicalSource(sourceId: String): String = PlaybackSources.canonical(sourceId)

    /**
     * Основная реализация источника по `docs/source-ownership.md` (через
     * [SourceRegistry]): `"Rust"` для мигрированных с Rust-парсингом, `"Custom"`
     * для своих источников, `"Kotlin"` для остальных встроенных и неизвестных id.
     */
    fun implementationFor(sourceId: String): String =
        SourceRegistry.implementationFor(sourceId)?.label ?: SourceImplementation.KOTLIN.label

    /**
     * `true`, если источник относится к 18+: встроенные из
     * [PlaybackSources.ADULT_IDS], `HENTAI_*`, запись реестра с категорией
     * ADULT или свой источник с категорией ADULT. Неизвестные id безопасно
     * дают `false`.
     */
    fun isAdultSource(sourceId: String): Boolean = SourceRegistry.isAdult(sourceId)

    /**
     * Стартует новую попытку с текущими [appVersion]/[platform].
     *
     * [sourceId] нормализуется ([canonicalSource]); [implementation] и
     * [adult] по умолчанию выводятся из исходного id.
     */
    fun start(
        sourceId: String,
        implementation: String = implementationFor(sourceId),
        engine: String = DEFAULT_ENGINE,
        adult: Boolean = isAdultSource(sourceId),
        startedAtMs: Long = System.currentTimeMillis()
    ): PlaybackAttemptSession =
        PlaybackAttemptRecorder.start(
            sourceId = canonicalSource(sourceId),
            implementation = implementation,
            engine = engine,
            appVersion = appVersion,
            platform = platform,
            adult = adult,
            startedAtMs = startedAtMs
        )

    /**
     * Сохраняет сессию для передачи из пикера в плеер (in-process).
     *
     * Хранится один pending-слот: повторный вызов перезаписывает предыдущий
     * (незавершённая старая сессия в store не попадает — она просто
     * отбрасывается). Уже завершённая сессия не сохраняется.
     */
    fun handoff(session: PlaybackAttemptSession) {
        synchronized(lock) {
            if (session.isFinished) return
            pendingHandoff = PendingHandoff(session, System.currentTimeMillis())
        }
    }

    /**
     * Атомарно забирает pending-сессию, если она не старше [maxAgeMs].
     *
     * - Просроченный handoff очищается и возвращается `null`.
     * - Если [expectedSourceId] задан и не эквивалентен `session.sourceId`
     *   (см. [sourcesEquivalent]), возвращается `null`; pending при этом НЕ
     *   забирается — он будет очищен таймаутом или следующей записью. Так
     *   плеер, открытый не из этого пикера, не подхватывает чужую попытку.
     * - Успешный consume очищает pending: повторный вызов вернёт `null`.
     */
    fun consumeHandoff(
        expectedSourceId: String? = null,
        maxAgeMs: Long = HANDOFF_MAX_AGE_MS
    ): PlaybackAttemptSession? = synchronized(lock) {
        val pending = pendingHandoff ?: return@synchronized null
        val ageMs = System.currentTimeMillis() - pending.handedOffAtMs
        if (maxAgeMs < 0L || ageMs > maxAgeMs) {
            pendingHandoff = null
            return@synchronized null
        }
        if (expectedSourceId != null && !sourcesEquivalent(pending.session.sourceId, expectedSourceId)) {
            return@synchronized null
        }
        pendingHandoff = null
        pending.session
    }

    /** Текущая активная (ещё не завершённая плеером) попытка или `null`. */
    fun active(): PlaybackAttemptSession? = synchronized(lock) { activeSession }

    /**
     * Назначает активную попытку.
     *
     * Если активной была другая незавершённая сессия, она завершается как
     * [PlaybackAttemptOutcome.CANCELLED] и попадает в store. Повторная
     * установка той же самой сессии — no-op. `null` просто очищает активную
     * сессию без записи в store.
     */
    fun setActive(session: PlaybackAttemptSession?) {
        var previous: PlaybackAttemptSession? = null
        synchronized(lock) {
            if (session != null && activeSession === session) return
            previous = activeSession
            activeSession = session
        }
        val replaced = previous
        if (replaced != null && replaced !== session && !replaced.isFinished) {
            runCatching { replaced.finish(PlaybackAttemptOutcome.CANCELLED) }
        }
    }

    /** Очищает активную сессию без её завершения. */
    fun clearActive() {
        synchronized(lock) { activeSession = null }
    }

    /**
     * Завершает активную попытку (если есть), очищает active и возвращает
     * отчёт либо `null`, если активной попытки не было. Повторный вызов
     * безопасен (вернёт `null`).
     */
    fun finishActive(
        outcome: PlaybackAttemptOutcome,
        failure: SourceFailure? = null
    ): PlaybackAttemptReport? {
        val session = synchronized(lock) {
            val current = activeSession
            activeSession = null
            current
        } ?: return null
        return session.finish(outcome, failure)
    }

    /** Отменяет активную попытку (`finishActive(CANCELLED)`); no-op без активной. */
    fun cancelActive() {
        finishActive(PlaybackAttemptOutcome.CANCELLED)
    }

    /**
     * Классифицирует исключение в [SourceFailure] для указанного источника и
     * этапа. [kotlinx.coroutines.CancellationException] (в том числе в цепочке
     * причин) пробрасывается классификатором и не превращается в сбой.
     */
    fun failureFor(sourceId: String, stage: SourceStage, error: Throwable): SourceFailure =
        SourceErrorClassifier.fromThrowable(canonicalSource(sourceId), stage, error)

    /** Собирает [SourceFailure] с явным кодом ошибки. */
    fun failureForCode(
        sourceId: String,
        stage: SourceStage,
        code: SourceErrorCode,
        httpStatus: Int? = null,
        retryAfterMs: Long? = null
    ): SourceFailure = SourceFailure(
        sourceId = canonicalSource(sourceId),
        stage = stage,
        code = code,
        httpStatus = httpStatus,
        retryAfterMs = retryAfterMs
    )

    /**
     * Сбрасывает конфигурацию и pending/active без записи в store.
     * Только для тестов; в рантайме не вызывается.
     */
    fun resetForTests() {
        synchronized(lock) {
            pendingHandoff = null
            activeSession = null
        }
        appVersion = UNKNOWN_CONFIG
        platform = UNKNOWN_CONFIG
    }

    private fun normalizeConfig(value: String): String =
        value.trim().ifEmpty { UNKNOWN_CONFIG }

    /**
     * Эквивалентность id источника без учёта регистра/пробелов; для своих
     * источников дополнительно допускает совпадение id и отображаемого имени.
     */
    private fun sourcesEquivalent(first: String, second: String): Boolean {
        val a = canonicalSource(first)
        val b = canonicalSource(second)
        if (a == b) return true
        if (a.isEmpty() || b.isEmpty()) return false
        val customA = findCustomInfo(a)
        val customB = findCustomInfo(b)
        if (customA == null && customB == null) return false
        if (customA != null && customB != null) {
            return customA.id.equals(customB.id, ignoreCase = true)
        }
        if (customA != null && customA.displayName.equals(second.trim(), ignoreCase = true)) return true
        if (customB != null && customB.displayName.equals(first.trim(), ignoreCase = true)) return true
        return false
    }

    private fun findCustomInfo(canonicalId: String) =
        PlaybackSources.customSourceInfos.firstOrNull { it.id.equals(canonicalId, ignoreCase = true) }
}
