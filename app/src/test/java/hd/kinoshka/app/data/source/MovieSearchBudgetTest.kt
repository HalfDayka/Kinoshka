package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.MoviePlaybackFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MovieSearchBudgetTest {

    @Test
    fun `budget counts down remaining time and caps per stage`() {
        var now = 1_000L
        val budget = MovieSearchBudget(10_000L) { now }

        assertEquals(10_000L, budget.remainingMs())
        assertEquals(0L, budget.elapsedMs())
        assertEquals(5_000L, budget.capRemaining(5_000L))

        now += 2_500L
        assertEquals(7_500L, budget.remainingMs())
        assertEquals(2_500L, budget.elapsedMs())
        assertEquals(5_000L, budget.capRemaining(5_000L))

        now += 4_000L
        assertEquals(3_500L, budget.remainingMs())
        assertEquals(3_500L, budget.capRemaining(5_000L))
        assertEquals(2_000L, budget.capRemaining(2_000L))
    }

    @Test
    fun `fallback gate requires enough remaining budget and never goes negative`() {
        var now = 0L
        val budget = MovieSearchBudget(10_000L) { now }

        assertTrue(budget.canStartFallback(1_500L))
        assertTrue(budget.canStartFallback(0L))

        now = 8_500L
        assertTrue(budget.canStartFallback(1_500L))
        assertFalse(budget.canStartFallback(1_501L))

        now = 10_000L
        assertEquals(0L, budget.remainingMs())
        assertFalse(budget.canStartFallback(0L))
        assertEquals(0L, budget.capRemaining(4_000L))

        now = 15_000L
        assertEquals(0L, budget.remainingMs())
        assertEquals(0L, budget.capRemaining(4_000L))
    }

    @Test
    fun `kodik deep health is healthy when anime and movie catalogs pass`() {
        val stages = kodikStages(episodesPassed = true)
        assertEquals(SourceHealthStatus.HEALTHY, SourceHealthEvaluator.evaluate(stages))

        val message = SourceHealthChecker.kodikMovieHealthMessage(
            movieAvailable = true,
            movieTimedOut = false,
            movieFailure = null,
            animeOk = true
        )
        assertNull(message)

        val health = SourceHealthEvaluator.fromStages(
            id = "KODIK",
            stages = stages,
            latencyMs = 11_000L,
            deep = true,
            messageOverride = message
        )
        assertTrue(health.ok)
        assertEquals(SourceHealthStatus.HEALTHY, health.status)
        assertEquals("OK: каталог и поток", health.message)
    }

    @Test
    fun `kodik deep health degrades when anime ok but movie catalog errors or times out`() {
        val timeoutStages = kodikStages(
            movieFailure = SourceFailure("KODIK", SourceStage.EPISODES, SourceErrorCode.CONNECTION_TIMEOUT)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(timeoutStages))

        val message = SourceHealthChecker.kodikMovieHealthMessage(
            movieAvailable = false,
            movieTimedOut = true,
            movieFailure = MoviePlaybackFailure.NETWORK_ERROR,
            animeOk = true
        )!!
        assertTrue(message.contains("аниме-каталог"))
        assertTrue(message.contains("кино-каталог"))
        assertTrue(message.contains("10 с"))

        val health = SourceHealthEvaluator.fromStages(
            id = "KODIK",
            stages = timeoutStages,
            latencyMs = 12_000L,
            deep = true,
            messageOverride = message
        )
        assertTrue(health.ok)
        assertEquals(SourceHealthStatus.DEGRADED, health.status)
        assertTrue(health.isProblem)
        assertEquals(message, health.message)
        assertSafeKodikMessage(health.message)

        val networkStages = kodikStages(
            movieFailure = SourceFailure("KODIK", SourceStage.EPISODES, SourceErrorCode.NETWORK_UNAVAILABLE)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(networkStages))
        val networkMessage = SourceHealthChecker.kodikMovieHealthMessage(
            movieAvailable = false,
            movieTimedOut = false,
            movieFailure = MoviePlaybackFailure.NETWORK_ERROR,
            animeOk = true
        )!!
        assertTrue(networkMessage.contains("не ответил"))
        assertSafeKodikMessage(networkMessage)

        val providerStages = kodikStages(
            movieFailure = SourceFailure("KODIK", SourceStage.EPISODES, SourceErrorCode.HTTP_SERVER_ERROR)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(providerStages))
        val providerMessage = SourceHealthChecker.kodikMovieHealthMessage(
            movieAvailable = false,
            movieTimedOut = false,
            movieFailure = MoviePlaybackFailure.PROVIDER_ERROR,
            animeOk = true
        )!!
        assertTrue(providerMessage.contains("ошибку провайдера"))
        assertSafeKodikMessage(providerMessage)
    }

    @Test
    fun `kodik deep health stays healthy when movie catalog answers but probe film is missing`() {
        val cases = listOf(
            MoviePlaybackFailure.NO_MATCHING_RESULTS to "проверочный фильм не найден",
            MoviePlaybackFailure.NO_PLAYABLE_REFERENCES to "проверочный фильм без доступных плееров"
        )
        for ((failure, expectedTail) in cases) {
            val stages = kodikStages(episodesPassed = true)
            assertEquals(SourceHealthStatus.HEALTHY, SourceHealthEvaluator.evaluate(stages))

            val message = SourceHealthChecker.kodikMovieHealthMessage(
                movieAvailable = false,
                movieTimedOut = false,
                movieFailure = failure,
                animeOk = true
            )!!
            assertEquals(
                "OK: аниме-каталог; кино-каталог отвечает ($expectedTail)",
                message
            )

            val health = SourceHealthEvaluator.fromStages(
                id = "KODIK",
                stages = stages,
                latencyMs = 900L,
                deep = true,
                messageOverride = message
            )
            assertTrue(health.ok)
            assertEquals(SourceHealthStatus.HEALTHY, health.status)
            assertFalse(health.isProblem)
            assertEquals(message, health.message)
            assertSafeKodikMessage(health.message)
        }
    }

    @Test
    fun `no movie override when anime part itself failed`() {
        assertNull(
            SourceHealthChecker.kodikMovieHealthMessage(
                movieAvailable = false,
                movieTimedOut = true,
                movieFailure = MoviePlaybackFailure.NETWORK_ERROR,
                animeOk = false
            )
        )
        val stages = listOf(
            passed(SourceStage.ENDPOINT),
            passed(SourceStage.SEARCH),
            skipped(SourceStage.TITLE_MATCH),
            skipped(SourceStage.TRANSLATIONS),
            failed(SourceStage.EPISODES, SourceErrorCode.STREAM_UNAVAILABLE),
            failed(SourceStage.STREAM_RESOLVE, SourceErrorCode.STREAM_UNAVAILABLE),
            skipped(SourceStage.MANIFEST),
            skipped(SourceStage.MEDIA_DATA)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(stages))
    }

    @Test
    fun `kodik fallback path without cdnlibs stays unavailable on search failure`() {
        val stages = listOf(
            passed(SourceStage.ENDPOINT),
            failed(SourceStage.SEARCH, SourceErrorCode.HTTP_SERVER_ERROR)
        )
        assertEquals(SourceHealthStatus.UNAVAILABLE, SourceHealthEvaluator.evaluate(stages))
    }

    private fun assertSafeKodikMessage(message: String) {
        assertFalse(message.contains("http", ignoreCase = true))
        assertFalse(message.contains("token", ignoreCase = true))
    }

    private fun passed(stage: SourceStage) = SourceStageResult.passed(stage, 10L)
    private fun skipped(stage: SourceStage) = SourceStageResult.skipped(stage)

    private fun failed(stage: SourceStage, code: SourceErrorCode) = SourceStageResult.failed(
        stage,
        10L,
        SourceFailure("KODIK", stage, code)
    )

    private fun kodikStages(
        episodesPassed: Boolean = false,
        movieFailure: SourceFailure? = null
    ): List<SourceStageResult> = buildList {
        add(passed(SourceStage.ENDPOINT))
        add(passed(SourceStage.SEARCH))
        add(skipped(SourceStage.TITLE_MATCH))
        add(skipped(SourceStage.TRANSLATIONS))
        if (movieFailure != null) {
            add(SourceStageResult.failed(SourceStage.EPISODES, 2_000L, movieFailure))
        } else if (episodesPassed) {
            add(passed(SourceStage.EPISODES))
        } else {
            add(skipped(SourceStage.EPISODES))
        }
        add(passed(SourceStage.STREAM_RESOLVE))
        add(passed(SourceStage.MANIFEST))
        add(skipped(SourceStage.MEDIA_DATA))
    }
}
