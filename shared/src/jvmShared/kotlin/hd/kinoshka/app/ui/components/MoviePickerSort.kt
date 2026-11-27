package hd.kinoshka.app.ui.components

/**
 * Pure sort keys for the movie picker's "По качеству" mode.
 *
 * The UI stores a human-readable badge ("FHD", "HD", "4К") for display. Sorting must
 * use the raw ladder rank (1080, 720, 2160), otherwise every badge parses as a
 * non-number and the comparator becomes a no-op. Public so app unit tests can cover it.
 */
object MoviePickerSort {
    data class Key(
        val qualityRank: Int,
        val hasQuality: Boolean,
        val episodeCount: Int
    )

    val byQuality: Comparator<Key> =
        compareByDescending<Key> { it.qualityRank }
            .thenByDescending { it.hasQuality }
            .thenByDescending { it.episodeCount }

    fun key(qualityRank: Int, hasQuality: Boolean, episodeCount: Int): Key =
        Key(qualityRank, hasQuality, episodeCount)
}
