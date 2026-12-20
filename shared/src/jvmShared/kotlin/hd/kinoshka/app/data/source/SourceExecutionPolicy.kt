package hd.kinoshka.app.data.source

/**
 * Бюджет разрешения одного тайтла (мягкий/жёсткий дедлайн, число попыток и
 * параллельных источников). Используется оркестрацией выбора источника.
 */
data class ResolutionBudget(
    val totalSoftTimeoutMs: Long = 12_000,
    val totalHardTimeoutMs: Long = 20_000,
    val maxAutoSourceAttempts: Int = 3,
    val maxNetworkRetries: Int = 1,
    val maxParallelSources: Int = 2
)

/**
 * Политика автоматических повторов и фолбэка между источниками.
 *
 * Повторяется только временный сетевой/серверный сбой. [SourceErrorCode.HTTP_RATE_LIMIT]
 * не повторяется автоматически сразу (нужен учёт Retry-After/пауза), как и
 * детерминированные ошибки (нет тайтла/перевода/серии, гео, парсинг, формат,
 * плеер и т.п.).
 */
object SourceExecutionPolicy {
    /** Бюджет по умолчанию: 2 параллельных источника, до 3 попыток, 1 сетевой retry. */
    val defaultBudget: ResolutionBudget = ResolutionBudget()

    /** Сколько автоматических фолбэков после основной попытки (итого ≤ 3 источников). */
    const val MAX_AUTO_FALLBACK_ATTEMPTS: Int = 2

    /** Максимум автоматических сетевых повторов для одного шага. */
    const val MAX_AUTO_RETRIES: Int = 1

    /** Имеет ли смысл немедленный автоматический повтор при коде [code]. */
    fun shouldRetry(code: SourceErrorCode): Boolean = when (code) {
        SourceErrorCode.NETWORK_UNAVAILABLE,
        SourceErrorCode.DNS_FAILURE,
        SourceErrorCode.CONNECTION_TIMEOUT,
        SourceErrorCode.READ_TIMEOUT,
        SourceErrorCode.HTTP_SERVER_ERROR -> true

        SourceErrorCode.HTTP_RATE_LIMIT,
        SourceErrorCode.REGION_RESTRICTED,
        SourceErrorCode.AUTH_REQUIRED,
        SourceErrorCode.ACCESS_DENIED,
        SourceErrorCode.TITLE_NOT_FOUND,
        SourceErrorCode.TRANSLATION_NOT_FOUND,
        SourceErrorCode.EPISODE_NOT_FOUND,
        SourceErrorCode.RESPONSE_FORMAT_CHANGED,
        SourceErrorCode.PARSE_FAILED,
        SourceErrorCode.STREAM_UNAVAILABLE,
        SourceErrorCode.STREAM_EXPIRED,
        SourceErrorCode.INVALID_MANIFEST,
        SourceErrorCode.UNSUPPORTED_FORMAT,
        SourceErrorCode.PLAYER_OPEN_FAILED,
        SourceErrorCode.UNKNOWN -> false
    }

    /** Максимум автоматических повторов (см. [ResolutionBudget.maxNetworkRetries]). */
    fun maxAutoRetries(): Int = MAX_AUTO_RETRIES

    /** Системная ли ошибка (та же классификация, что у [SourceCircuitBreaker]). */
    fun isSystemic(code: SourceErrorCode): Boolean = SourceCircuitBreaker.isSystemic(code)

    /**
     * Можно ли автоматически переключиться на [sourceId]: источник известен
     * реестру (включая custom) и его предохранитель не открыт для каталога/
     * поиска/резолва потока.
     */
    fun canAutoFallback(sourceId: String): Boolean {
        val descriptor = SourceRegistry.descriptor(sourceId) ?: return false
        return !SourceCircuitBreaker.shouldSkipForPlayback(descriptor.id)
    }
}
