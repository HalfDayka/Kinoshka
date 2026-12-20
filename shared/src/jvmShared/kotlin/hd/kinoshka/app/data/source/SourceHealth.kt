package hd.kinoshka.app.data.source

/**
 * Итоговое состояние источника после проверки.
 *
 * [HEALTHY] и [DEGRADED] считаются «источник отвечает» ([SourceHealth.ok] == true):
 * деградировавший источник может отдать каталог, но, например, не отдаёт поток.
 * Для UI и телеметрии различайте статусы явно через [SourceHealth.status].
 */
enum class SourceHealthStatus {
    UNKNOWN,
    HEALTHY,
    DEGRADED,
    UNAVAILABLE,
    REGION_RESTRICTED,
    AUTH_REQUIRED,
    INCOMPATIBLE,
    DISABLED;

    /** Совместимое с legacy поле `ok`: источник в целом работает (целиком или частично). */
    val isOk: Boolean
        get() = this == HEALTHY || this == DEGRADED

    /**
     * Есть ли реальная проблема, которую стоит показать пользователю при пустой выдаче
     * (в отличие от UNKNOWN — «не проверено» — и HEALTHY).
     */
    val isProblem: Boolean
        get() = this == DEGRADED ||
            this == UNAVAILABLE ||
            this == REGION_RESTRICTED ||
            this == AUTH_REQUIRED ||
            this == INCOMPATIBLE
}

/**
 * Результат проверки источника.
 *
 * Первые четыре поля сохранены для совместимости с существующими вызовами и чтением
 * (`health.ok`, `health.message` в пикере и debug-мосте). Новые поля необязательны:
 * legacy-вызовы `SourceHealth(id, ok, latencyMs, message)` получают осмысленные
 * значения по умолчанию (HEALTHY/UNAVAILABLE, пустые stages).
 *
 * @property status итоговый статус (см. [SourceHealthEvaluator]).
 * @property stages пройденные этапы проверки; для legacy-проб — минимальный ENDPOINT.
 * @property lastCheckedAtMs время последней проверки (epoch ms), 0 у незаполненных legacy-объектов.
 * @property lastSuccessAtMs время последнего успешного ответа источника (epoch ms), если известно.
 * @property deep была ли проверка глубокой (L2: поток/манифест).
 */
data class SourceHealth(
    val id: String,
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val status: SourceHealthStatus = if (ok) SourceHealthStatus.HEALTHY else SourceHealthStatus.UNAVAILABLE,
    val stages: List<SourceStageResult> = emptyList(),
    val lastCheckedAtMs: Long = 0L,
    val lastSuccessAtMs: Long? = null,
    val deep: Boolean = false
) {
    /** Есть ли проблема, при которой пустую выдачу стоит показывать как ошибку, а не «пусто». */
    val isProblem: Boolean
        get() = status.isProblem

    companion object {
        /**
         * Legacy-проверка (без стадий): ok → HEALTHY, fail → UNAVAILABLE.
         * В stages кладётся один этап ENDPOINT, чтобы UI мог показать причину.
         * Сообщение очищается от URL и токенов.
         */
        fun legacy(
            id: String,
            ok: Boolean,
            latencyMs: Long,
            message: String,
            nowMs: Long = System.currentTimeMillis(),
            lastSuccessAtMs: Long? = null,
            errorCode: SourceErrorCode = SourceErrorCode.UNKNOWN
        ): SourceHealth = SourceHealthEvaluator.legacy(
            id = id,
            ok = ok,
            latencyMs = latencyMs,
            message = message,
            nowMs = nowMs,
            lastSuccessAtMs = lastSuccessAtMs,
            errorCode = errorCode
        )

        /**
         * Отключённый источник (например, legacy VEOVEO вне [PlaybackSources.ALL]):
         * проба не выполняется, `ok = false`, статус [SourceHealthStatus.DISABLED].
         * [SourceHealthEvaluator] статус DISABLED из этапов не выводит, поэтому
         * результат собирается здесь напрямую; в stages кладётся пропущенный ENDPOINT.
         */
        fun disabled(
            id: String,
            latencyMs: Long = 0L,
            message: String = "Источник отключён",
            nowMs: Long = System.currentTimeMillis(),
            lastSuccessAtMs: Long? = null,
            deep: Boolean = false
        ): SourceHealth = SourceHealth(
            id = id,
            ok = false,
            latencyMs = latencyMs.coerceAtLeast(0L),
            message = SourceHealthEvaluator.sanitizeMessage(message),
            status = SourceHealthStatus.DISABLED,
            stages = listOf(SourceStageResult.skipped(SourceStage.ENDPOINT)),
            lastCheckedAtMs = nowMs,
            lastSuccessAtMs = lastSuccessAtMs,
            deep = deep
        )
    }
}
