package hd.kinoshka.app.data.source

/**
 * Агрегированная сводка статусов проверенных источников для страницы «Источники».
 *
 * Не хранит имён источников и URL — только счётчики по [SourceHealthStatus],
 * поэтому строку можно безопасно показывать в общем UI настроек.
 *
 * [healthy] — полностью рабочие источники; [degraded] — отвечают частично
 * (например, каталог есть, а поток нет), поэтому в «OK» не входят.
 */
data class SourceHealthSummary(
    val checked: Int,
    val enabled: Int,
    val healthy: Int,
    val degraded: Int,
    val unavailable: Int,
    val regionRestricted: Int,
    val authRequired: Int,
    val incompatible: Int,
    val unknown: Int,
    val disabled: Int
) {
    /** Источники с реальной проблемой (не считая частично рабочих и неизвестных). */
    val unhealthy: Int
        get() = unavailable + regionRestricted + authRequired + incompatible

    /** Источники, которые вообще ответили (полностью или частично). */
    val responding: Int
        get() = healthy + degraded

    /** Строка для UI: «Проверено 5 из 22 · OK: 3 · частично: 1 · проблемы: 1». */
    fun summaryLine(): String = buildString {
        append("Проверено ").append(checked).append(" из ").append(enabled)
        if (checked == 0) return@buildString
        append(" · OK: ").append(healthy)
        if (degraded > 0) append(" · частично: ").append(degraded)
        if (unhealthy > 0) append(" · проблемы: ").append(unhealthy)
        if (unknown > 0) append(" · неизвестно: ").append(unknown)
        if (disabled > 0) append(" · отключено: ").append(disabled)
    }

    companion object {
        /** Считает сводку по карте health; [enabledCount] — сколько источников включено. */
        fun from(health: Map<String, SourceHealth>, enabledCount: Int): SourceHealthSummary {
            var healthy = 0
            var degraded = 0
            var unavailable = 0
            var regionRestricted = 0
            var authRequired = 0
            var incompatible = 0
            var unknown = 0
            var disabled = 0
            for (item in health.values) {
                when (item.status) {
                    SourceHealthStatus.HEALTHY -> healthy++
                    SourceHealthStatus.DEGRADED -> degraded++
                    SourceHealthStatus.UNAVAILABLE -> unavailable++
                    SourceHealthStatus.REGION_RESTRICTED -> regionRestricted++
                    SourceHealthStatus.AUTH_REQUIRED -> authRequired++
                    SourceHealthStatus.INCOMPATIBLE -> incompatible++
                    SourceHealthStatus.UNKNOWN -> unknown++
                    SourceHealthStatus.DISABLED -> disabled++
                }
            }
            return SourceHealthSummary(
                checked = health.size,
                enabled = enabledCount,
                healthy = healthy,
                degraded = degraded,
                unavailable = unavailable,
                regionRestricted = regionRestricted,
                authRequired = authRequired,
                incompatible = incompatible,
                unknown = unknown,
                disabled = disabled
            )
        }
    }
}
