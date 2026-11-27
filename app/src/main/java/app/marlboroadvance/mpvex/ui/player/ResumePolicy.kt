package app.marlboroadvance.mpvex.ui.player

/**
 * Безопасное возобновление: сохранённая позиция не должна ставить плеер в конец.
 *
 * Позиция может устареть после смены источника/озвучки/длительности или при
 * переключении серии. Если живая длительность известна, она главнее
 * сохранённого `timeRemaining`.
 */
internal object ResumePolicy {
    const val MIN_REMAINING_SEC = 15

    /**
     * @return позиция для seek или null, если возобновление небезопасно.
     */
    fun safeResumePosition(
        lastPosition: Int,
        storedTimeRemaining: Int,
        liveDurationSec: Double,
        minRemainingSec: Int = MIN_REMAINING_SEC
    ): Int? {
        if (lastPosition < minRemainingSec) return null

        // Без живой длительности нельзя отличить валидную позицию от устаревшей:
        // сохранённый timeRemaining мог быть посчитан для другого cut/источника.
        // Лучше не возобновлять автоматически, чем прыгнуть в конец.
        val duration = liveDurationSec.takeIf { it.isFinite() && it > 1.0 } ?: return null
        if (duration - lastPosition < minRemainingSec) return null
        if (lastPosition >= duration - 1.0) return null
        return lastPosition
    }
}
