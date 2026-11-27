package hd.kinoshka.app.data.feed

import hd.kinoshka.app.data.local.DubUsage
import hd.kinoshka.app.data.local.PlaybackUsageStats
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedDubOrderTest {

    private fun translation(id: String, title: String, url: String = "u:$id") =
        FlatTranslation(
            source = AnimeSourceType.KODIK,
            translationId = id,
            title = title,
            type = "voice",
            episodes = listOf(AnimeEpisode(number = 1, title = title, link = url))
        )

    private val film = FeedItem(
        kinopoiskId = 100,
        title = "Тест",
        originalTitle = null,
        posterUrl = null,
        year = 2024,
        rating = 7.0,
        genres = emptyList(),
        shortDescription = null,
        isAnime = false,
        isAdultContent = false
    )

    @Test
    fun `per-title favorite wins and is followed by global favorites`() {
        val rows = listOf(
            translation("a", "AniDUB"),
            translation("b", "MiraiDUB"),
            translation("c", "Subs")
        )
        val usage = PlaybackUsageStats(
            dubs = mapOf(
                "anidub" to DubUsage(count = 3, lastUsedAt = 1_000),
                "miraidub" to DubUsage(count = 1, lastUsedAt = 500)
            ),
            titleDubs = mapOf("kp:100|miraidub" to DubUsage(count = 2, lastUsedAt = 2_000))
        )

        val ordered = FeedDubOrder.order(film, rows, currentUrl = null, usage = usage)

        assertEquals(listOf("b", "a"), ordered.map { it.translationId })
    }

    @Test
    fun `current dub is kept even when it is not a favorite`() {
        val rows = listOf(
            translation("a", "AniDUB"),
            translation("b", "MiraiDUB"),
            translation("c", "Subs", url = "u:current")
        )
        val usage = PlaybackUsageStats(
            dubs = mapOf("anidub" to DubUsage(count = 1, lastUsedAt = 1_000))
        )

        val ordered = FeedDubOrder.order(film, rows, currentUrl = "u:current", usage = usage)

        assertEquals("c", ordered.first().translationId)
        assertTrue(ordered.any { it.translationId == "a" })
    }

    @Test
    fun `current favorite is not duplicated`() {
        val rows = listOf(
            translation("a", "AniDUB", url = "u:a"),
            translation("b", "MiraiDUB")
        )
        val usage = PlaybackUsageStats(
            dubs = mapOf("anidub" to DubUsage(count = 1, lastUsedAt = 1_000))
        )

        val ordered = FeedDubOrder.order(film, rows, currentUrl = "u:a", usage = usage)

        assertEquals(1, ordered.count { it.translationId == "a" })
    }

    @Test
    fun `no memory falls back to a short list`() {
        val rows = (1..8).map { translation("$it", "Dub $it") }

        val ordered = FeedDubOrder.order(film, rows, currentUrl = null, usage = PlaybackUsageStats())

        assertEquals(4, ordered.size)
        assertEquals(listOf("1", "2", "3", "4"), ordered.map { it.translationId })
    }

    @Test
    fun `single translation is returned as-is`() {
        val only = listOf(translation("a", "AniDUB"))
        assertEquals(only, FeedDubOrder.order(film, only, null, PlaybackUsageStats()))
    }
}
