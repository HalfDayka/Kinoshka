package hd.kinoshka.app.data.local

/**
 * Player progress is a high-water mark, not the last opened episode.
 *
 * Rewatching episode 5 of a title already watched through episode 10 must keep
 * the picker, library counter and Shikimori sync at 10. Only a genuinely later
 * episode may raise the mark.
 */
object WatchedProgressPolicy {
  fun effectiveEpisodes(currentEpisode: Int, storedEpisodes: Int?): Int =
    maxOf(currentEpisode, storedEpisodes ?: 0)

  fun effectiveSeasons(currentSeason: Int, storedSeasons: Int?): Int =
    maxOf(currentSeason, storedSeasons ?: 0)
}
