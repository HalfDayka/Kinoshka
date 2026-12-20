package hd.kinoshka.app.data.source

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SourceExecutionPolicyTest {

    @Before
    fun setUp() {
        SourceCircuitBreaker.resetAll()
    }

    @After
    fun tearDown() {
        SourceCircuitBreaker.resetAll()
    }

    @Test
    fun `default budget matches resilience plan`() {
        val budget = SourceExecutionPolicy.defaultBudget
        assertEquals(ResolutionBudget(), budget)
        assertEquals(12_000L, budget.totalSoftTimeoutMs)
        assertEquals(20_000L, budget.totalHardTimeoutMs)
        assertEquals(3, budget.maxAutoSourceAttempts)
        assertEquals(1, budget.maxNetworkRetries)
        assertEquals(2, budget.maxParallelSources)
        assertEquals(2, SourceExecutionPolicy.MAX_AUTO_FALLBACK_ATTEMPTS)
        assertEquals(1, SourceExecutionPolicy.maxAutoRetries())
        assertEquals(
            budget.maxAutoSourceAttempts - 1,
            SourceExecutionPolicy.MAX_AUTO_FALLBACK_ATTEMPTS
        )
    }

    @Test
    fun `shouldRetry only temporary network and server errors`() {
        val retryable = setOf(
            SourceErrorCode.NETWORK_UNAVAILABLE,
            SourceErrorCode.DNS_FAILURE,
            SourceErrorCode.CONNECTION_TIMEOUT,
            SourceErrorCode.READ_TIMEOUT,
            SourceErrorCode.HTTP_SERVER_ERROR
        )
        for (code in SourceErrorCode.values()) {
            assertEquals("shouldRetry($code)", code in retryable, SourceExecutionPolicy.shouldRetry(code))
        }
        assertFalse(SourceExecutionPolicy.shouldRetry(SourceErrorCode.HTTP_RATE_LIMIT))
        assertFalse(SourceExecutionPolicy.shouldRetry(SourceErrorCode.TITLE_NOT_FOUND))
        assertFalse(SourceExecutionPolicy.shouldRetry(SourceErrorCode.REGION_RESTRICTED))
        assertFalse(SourceExecutionPolicy.shouldRetry(SourceErrorCode.PLAYER_OPEN_FAILED))
        assertFalse(SourceExecutionPolicy.shouldRetry(SourceErrorCode.UNKNOWN))
    }

    @Test
    fun `isSystemic matches circuit breaker classification`() {
        for (code in SourceErrorCode.values()) {
            assertEquals(code.name, SourceCircuitBreaker.isSystemic(code), SourceExecutionPolicy.isSystemic(code))
        }
        assertTrue(SourceExecutionPolicy.isSystemic(SourceErrorCode.PARSE_FAILED))
        assertTrue(SourceExecutionPolicy.isSystemic(SourceErrorCode.HTTP_RATE_LIMIT))
        assertFalse(SourceExecutionPolicy.isSystemic(SourceErrorCode.TITLE_NOT_FOUND))
        assertFalse(SourceExecutionPolicy.isSystemic(SourceErrorCode.UNKNOWN))
    }

    @Test
    fun `canAutoFallback checks descriptor and open breaker`() {
        assertTrue(SourceExecutionPolicy.canAutoFallback(PlaybackSources.KODIK))
        assertTrue(SourceExecutionPolicy.canAutoFallback("rutube"))
        assertTrue(SourceExecutionPolicy.canAutoFallback(PlaybackSources.HENTAI_HENTFLIX))
        assertTrue(SourceExecutionPolicy.canAutoFallback("CUSTOM_MY_SOURCE"))
        assertFalse(SourceExecutionPolicy.canAutoFallback("SOMETHING_UNKNOWN"))
        assertFalse(SourceExecutionPolicy.canAutoFallback(""))

        repeat(SourceCircuitBreaker.FAILURE_THRESHOLD) {
            SourceCircuitBreaker.recordFailure(
                PlaybackSources.KODIK, CircuitScope.STREAM, SourceErrorCode.NETWORK_UNAVAILABLE
            )
        }
        assertFalse(SourceExecutionPolicy.canAutoFallback(PlaybackSources.KODIK))
        assertTrue(SourceExecutionPolicy.canAutoFallback(PlaybackSources.RUTUBE))

        // PLAYBACK-only failure does not block auto fallback.
        repeat(SourceCircuitBreaker.FAILURE_THRESHOLD) {
            SourceCircuitBreaker.recordFailure(
                PlaybackSources.RUTUBE, CircuitScope.PLAYBACK, SourceErrorCode.PLAYER_OPEN_FAILED
            )
        }
        assertTrue(SourceExecutionPolicy.canAutoFallback(PlaybackSources.RUTUBE))

        SourceCircuitBreaker.reset(PlaybackSources.KODIK)
        assertTrue(SourceExecutionPolicy.canAutoFallback(PlaybackSources.KODIK))
    }
}
