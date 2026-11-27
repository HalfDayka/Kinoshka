package hd.kinoshka.app.ui.screens

import hd.kinoshka.app.data.local.UserFilmStatus
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистые расчёты профиля: «Продолжить просмотр», средняя оценка и дни активности.
 * UI только рисует результат, поэтому все правила проверяются здесь.
 */
class ProfileStatsUtilsTest {

    private fun item(
        id: Int,
        status: UserFilmStatus? = null,
        watchedEpisodes: Int? = null,
        totalEpisodes: Int? = null,
        viewedAtMillis: Long? = null,
        userRating: Int? = null
    ) = LibraryUiItem(
        kinopoiskId = id,
        title = "Тайтл $id",
        subtitle = null,
        posterUrl = null,
        ratingText = null,
        type = null,
        isRussian = false,
        viewedAtMillis = viewedAtMillis,
        viewedAtLabel = null,
        status = status,
        userRating = userRating,
        note = null,
        watchedSeasons = null,
        watchedEpisodes = watchedEpisodes,
        totalEpisodesInSeason = null,
        totalSeasons = null,
        totalEpisodes = totalEpisodes,
        updatedAt = 0L
    )

    @Test
    fun `continue watching keeps open series and sorts by last view`() {
        val library = listOf(
            item(1, UserFilmStatus.WATCHING, watchedEpisodes = 2, totalEpisodes = 12, viewedAtMillis = 100L),
            item(2, UserFilmStatus.REWATCHING, watchedEpisodes = 5, totalEpisodes = 10, viewedAtMillis = 300L),
            item(3, UserFilmStatus.WATCHING, watchedEpisodes = 12, totalEpisodes = 12, viewedAtMillis = 500L),
            item(4, UserFilmStatus.PLANNED, watchedEpisodes = 0, totalEpisodes = 8, viewedAtMillis = 900L),
            item(5, UserFilmStatus.WATCHING, totalEpisodes = null, viewedAtMillis = 200L)
        )

        val result = library.continueWatching(limit = 8)

        assertEquals(listOf(2, 5, 1), result.map { it.kinopoiskId })
    }

    @Test
    fun `continue watching respects limit`() {
        val library = (1..5).map {
            item(it, UserFilmStatus.WATCHING, watchedEpisodes = 1, totalEpisodes = 10, viewedAtMillis = it.toLong())
        }

        assertEquals(2, library.continueWatching(limit = 2).size)
    }

    @Test
    fun `rating summary ignores missing values`() {
        val summary = listOf(
            item(1, userRating = 8),
            item(2, userRating = 6),
            item(3, userRating = null)
        ).calcRatingSummary()

        assertEquals(2, summary.count)
        assertEquals(7.0, summary.average, 0.001)
    }

    @Test
    fun `rating summary is empty without ratings`() {
        val summary = listOf(item(1), item(2)).calcRatingSummary()

        assertEquals(0, summary.count)
        assertEquals(0.0, summary.average, 0.001)
    }

    @Test
    fun `activity days count views per day`() {
        val calendar = Calendar.getInstance().apply {
            set(2026, Calendar.MAY, 20, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val today = calendar.timeInMillis
        val yesterday = (calendar.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, -1)
        }.timeInMillis
        val library = listOf(
            item(1, viewedAtMillis = today),
            item(2, viewedAtMillis = today),
            item(3, viewedAtMillis = yesterday)
        )

        val days = library.buildActivityDays(days = 3, nowMillis = today)

        assertEquals(3, days.size)
        assertEquals(2, days[2].count)
        assertEquals(1, days[1].count)
        assertEquals(0, days[0].count)
    }

    @Test
    fun `activity days empty for non-positive range`() {
        assertTrue(emptyList<LibraryUiItem>().buildActivityDays(days = 0).isEmpty())
    }
}
