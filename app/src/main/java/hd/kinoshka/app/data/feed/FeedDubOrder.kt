package hd.kinoshka.app.data.feed

import hd.kinoshka.app.data.local.PlaybackUsageStats
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.data.model.FlatTranslation

/**
 * Pure ordering/filtering of feed voiceover rows.
 *
 * The theater must show the user's own dubs (the same memory the full player uses),
 * not every provider that won the resolution race. Keeping this as a pure function
 * makes the preference rules unit-testable and keeps [FeedViewModel] free of list
 * surgery.
 */
object FeedDubOrder {

    /**
     * @param currentUrl link of the currently playing episode; its translation is
     *   always kept even when it is not in the favorite list.
     * @param fallbackLimit how many rows to show when no usage history exists.
     */
    fun order(
        item: FeedItem,
        translations: List<FlatTranslation>,
        currentUrl: String?,
        usage: PlaybackUsageStats,
        fallbackLimit: Int = 4
    ): List<FlatTranslation> {
        if (translations.size <= 1) return translations

        val mediaKeys = buildList {
            add("kp:${item.kinopoiskId}")
            if (item.isAnime) add("sh:${item.kinopoiskId - ANIME_ID_OFFSET}")
        }
        val titleFavorite = mediaKeys.firstNotNullOfOrNull { usage.favoriteTitleDubKey(it) }

        fun score(translation: FlatTranslation): Int {
            val key = translation.title.trim().lowercase()
            if (titleFavorite != null && key == titleFavorite) {
                return 10_000 + (usage.dubs[key]?.count ?: 0)
            }
            val mark = usage.dubs[key] ?: return 0
            return if (mark.lastUsedAt > 0L) 1_000 + mark.count else 0
        }

        val current = currentUrl?.let { url ->
            translations.firstOrNull { tr -> tr.episodes.any { it.link == url } }
        }
        val favorites = translations
            .filter { score(it) > 0 }
            .sortedByDescending(::score)
        val result = if (favorites.isNotEmpty()) favorites else translations.take(fallbackLimit)

        return if (current != null && result.none { it.translationId == current.translationId }) {
            listOf(current) + result
        } else {
            result
        }
    }
}
