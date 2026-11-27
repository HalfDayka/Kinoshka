package app.marlboroadvance.mpvex.ui.player

/**
 * Перемотка не должна упираться ровно в конец файла: mpv уходит в EOF,
 * `time-pos`/`duration` становятся недоступны, и последующие seek молча
 * игнорируются — плеер «залипает» в конце. Оставляем секунду запаса.
 */
internal object SeekPolicy {
    const val END_GUARD_SEC = 1.0

    /**
     * @param position желаемая абсолютная позиция, сек
     * @param duration длительность файла, сек (0/NaN — ещё неизвестна)
     */
    fun clampTarget(position: Double, duration: Double): Double {
        val nonNegative = if (position.isFinite()) position.coerceAtLeast(0.0) else 0.0
        if (!duration.isFinite() || duration <= 0.0) return nonNegative
        val lastSafe = (duration - END_GUARD_SEC).coerceAtLeast(0.0)
        return nonNegative.coerceAtMost(lastSafe)
    }

    /** true, если относительный seek выйдет за безопасный конец. */
    fun isPastEnd(currentPosition: Int, offset: Int, duration: Double): Boolean {
        if (!duration.isFinite() || duration <= 0.0) return false
        return currentPosition + offset >= duration - END_GUARD_SEC
    }
}
