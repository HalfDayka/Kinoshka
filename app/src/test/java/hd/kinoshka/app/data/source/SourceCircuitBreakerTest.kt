package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SourceCircuitBreakerTest {

    private var now = 1_000_000L
    private lateinit var previousClock: () -> Long

    @Before
    fun setUp() {
        previousClock = SourceCircuitBreaker.clock
        now = 1_000_000L
        SourceCircuitBreaker.clock = { now }
        SourceCircuitBreaker.resetAll()
    }

    @After
    fun tearDown() {
        SourceCircuitBreaker.resetAll()
        SourceCircuitBreaker.clock = previousClock
    }

    private fun open(sourceId: String, scope: CircuitScope, code: SourceErrorCode = SourceErrorCode.NETWORK_UNAVAILABLE) {
        repeat(SourceCircuitBreaker.FAILURE_THRESHOLD) {
            assertTrue(SourceCircuitBreaker.recordFailure(sourceId, scope, code))
        }
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(sourceId, scope))
    }

    private fun report(
        outcome: PlaybackAttemptOutcome,
        sourceId: String = PlaybackSources.KODIK,
        failure: SourceFailure? = null
    ): PlaybackAttemptReport = PlaybackAttemptReport(
        attemptId = "attempt-test",
        startedAtMs = 0L,
        totalDurationMs = 10L,
        sourceId = sourceId,
        implementation = "Rust",
        engine = "MPV",
        appVersion = "1.0",
        platform = "test",
        stages = emptyList(),
        outcome = outcome,
        failure = failure
    )

    @Test
    fun `three consecutive systemic failures open circuit and skip source`() {
        val id = PlaybackSources.KODIK
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.STREAM))
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, CircuitScope.STREAM))

        assertTrue(SourceCircuitBreaker.recordFailure(id, CircuitScope.STREAM, SourceErrorCode.NETWORK_UNAVAILABLE))
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.STREAM))

        assertTrue(SourceCircuitBreaker.recordFailure(id, CircuitScope.STREAM, SourceErrorCode.READ_TIMEOUT))
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.STREAM))

        assertTrue(SourceCircuitBreaker.recordFailure(id, CircuitScope.STREAM, SourceErrorCode.PARSE_FAILED))
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        assertTrue(SourceCircuitBreaker.shouldSkip(id, CircuitScope.STREAM))

        val snap = SourceCircuitBreaker.snapshot().single()
        assertEquals(id, snap.sourceId)
        assertEquals(CircuitScope.STREAM, snap.scope)
        assertEquals(CircuitState.OPEN, snap.state)
        assertEquals(3, snap.consecutiveFailures)
        assertEquals(now, snap.openedAtMs)
        assertEquals(now + 120_000L, snap.openedUntilMs)
        assertEquals(120_000L, snap.cooldownMs)
        assertEquals(SourceErrorCode.PARSE_FAILED, snap.lastFailureCode)
    }

    @Test
    fun `non systemic codes are not counted and never open circuit`() {
        val ignored = listOf(
            SourceErrorCode.TITLE_NOT_FOUND,
            SourceErrorCode.TRANSLATION_NOT_FOUND,
            SourceErrorCode.EPISODE_NOT_FOUND,
            SourceErrorCode.REGION_RESTRICTED,
            SourceErrorCode.STREAM_EXPIRED,
            SourceErrorCode.PLAYER_OPEN_FAILED,
            SourceErrorCode.UNSUPPORTED_FORMAT,
            SourceErrorCode.UNKNOWN
        )
        for (code in ignored) {
            repeat(5) {
                assertFalse("$code must not be counted", SourceCircuitBreaker.recordFailure(
                    PlaybackSources.KODIK, CircuitScope.STREAM, code
                ))
            }
            assertEquals("$code", CircuitState.CLOSED, SourceCircuitBreaker.state(PlaybackSources.KODIK, CircuitScope.STREAM))
            assertFalse(SourceCircuitBreaker.shouldSkip(PlaybackSources.KODIK, CircuitScope.STREAM))
        }
        assertTrue(SourceCircuitBreaker.snapshot().isEmpty())
    }

    @Test
    fun `systemic codes are counted`() {
        val counted = listOf(
            SourceErrorCode.NETWORK_UNAVAILABLE,
            SourceErrorCode.DNS_FAILURE,
            SourceErrorCode.CONNECTION_TIMEOUT,
            SourceErrorCode.READ_TIMEOUT,
            SourceErrorCode.HTTP_RATE_LIMIT,
            SourceErrorCode.HTTP_SERVER_ERROR,
            SourceErrorCode.ACCESS_DENIED,
            SourceErrorCode.RESPONSE_FORMAT_CHANGED,
            SourceErrorCode.PARSE_FAILED,
            SourceErrorCode.INVALID_MANIFEST,
            SourceErrorCode.AUTH_REQUIRED,
            SourceErrorCode.STREAM_UNAVAILABLE
        )
        for (code in counted) {
            SourceCircuitBreaker.resetAll()
            repeat(SourceCircuitBreaker.FAILURE_THRESHOLD) {
                assertTrue("$code must be counted", SourceCircuitBreaker.recordFailure(
                    PlaybackSources.KODIK, CircuitScope.CATALOG, code
                ))
            }
            assertEquals("$code", CircuitState.OPEN, SourceCircuitBreaker.state(PlaybackSources.KODIK, CircuitScope.CATALOG))
        }
    }

    @Test
    fun `cooldown escalates 2 to 5 to 15 minutes and caps at 15`() {
        val id = PlaybackSources.KODIK
        val scope = CircuitScope.STREAM
        open(id, scope)

        now += 119_999L
        assertTrue(SourceCircuitBreaker.shouldSkip(id, scope))
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, scope))

        now += 1L // exactly 2 minutes after opening
        assertFalse(SourceCircuitBreaker.shouldSkip(id, scope))
        assertEquals(CircuitState.HALF_OPEN, SourceCircuitBreaker.state(id, scope))

        assertTrue(SourceCircuitBreaker.recordFailure(id, scope, SourceErrorCode.PARSE_FAILED))
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, scope))
        assertTrue(SourceCircuitBreaker.shouldSkip(id, scope))
        var snap = SourceCircuitBreaker.snapshot().single()
        assertEquals(300_000L, snap.cooldownMs)
        assertEquals(now, snap.openedAtMs)
        assertEquals(now + 300_000L, snap.openedUntilMs)
        assertEquals(4, snap.consecutiveFailures)

        now += 300_000L
        assertFalse(SourceCircuitBreaker.shouldSkip(id, scope))
        assertEquals(CircuitState.HALF_OPEN, SourceCircuitBreaker.state(id, scope))
        assertTrue(SourceCircuitBreaker.recordFailure(id, scope, SourceErrorCode.PARSE_FAILED))
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, scope))
        snap = SourceCircuitBreaker.snapshot().single()
        assertEquals(900_000L, snap.cooldownMs)
        assertEquals(now + 900_000L, snap.openedUntilMs)

        now += 900_000L
        assertFalse(SourceCircuitBreaker.shouldSkip(id, scope))
        assertTrue(SourceCircuitBreaker.recordFailure(id, scope, SourceErrorCode.PARSE_FAILED))
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, scope))
        snap = SourceCircuitBreaker.snapshot().single()
        assertEquals(900_000L, snap.cooldownMs)
        assertEquals(now + 900_000L, snap.openedUntilMs)
    }

    @Test
    fun `success in half open or closed resets circuit and cooldown step`() {
        val id = PlaybackSources.KODIK
        val scope = CircuitScope.STREAM
        open(id, scope)
        now += 120_000L
        assertFalse(SourceCircuitBreaker.shouldSkip(id, scope))
        assertEquals(CircuitState.HALF_OPEN, SourceCircuitBreaker.state(id, scope))

        SourceCircuitBreaker.recordSuccess(id, scope)
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, scope))
        assertFalse(SourceCircuitBreaker.shouldSkip(id, scope))
        assertTrue(SourceCircuitBreaker.snapshot().isEmpty())

        // Fresh failures start from the first cooldown step again.
        open(id, scope)
        val snap = SourceCircuitBreaker.snapshot().single()
        assertEquals(120_000L, snap.cooldownMs)
        assertEquals(3, snap.consecutiveFailures)
    }

    @Test
    fun `failures during open cooldown are ignored`() {
        val id = PlaybackSources.KODIK
        val scope = CircuitScope.STREAM
        open(id, scope)
        val openedUntil = SourceCircuitBreaker.snapshot().single().openedUntilMs
        now += 30_000L
        assertFalse(SourceCircuitBreaker.recordFailure(id, scope, SourceErrorCode.PARSE_FAILED))
        val snap = SourceCircuitBreaker.snapshot().single()
        assertEquals(CircuitState.OPEN, snap.state)
        assertEquals(3, snap.consecutiveFailures)
        assertEquals(openedUntil, snap.openedUntilMs)
        assertEquals(SourceErrorCode.NETWORK_UNAVAILABLE, snap.lastFailureCode)
    }

    @Test
    fun `scopes are independent and canonical ids share state`() {
        val id = PlaybackSources.KODIK
        open("kodik", CircuitScope.STREAM)

        assertTrue(SourceCircuitBreaker.shouldSkip(id, CircuitScope.STREAM))
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.CATALOG))
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.SEARCH))
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.PLAYBACK))
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, CircuitScope.CATALOG))

        assertTrue(SourceCircuitBreaker.shouldSkipForPlayback("KODIK"))
        SourceCircuitBreaker.reset("kodik", CircuitScope.STREAM)
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.STREAM))
        assertFalse(SourceCircuitBreaker.shouldSkipForPlayback(id))

        open(id, CircuitScope.CATALOG)
        assertTrue(SourceCircuitBreaker.shouldSkipForPlayback(id))
        SourceCircuitBreaker.reset(id, CircuitScope.CATALOG)
        assertFalse(SourceCircuitBreaker.shouldSkipForPlayback(id))

        open(id, CircuitScope.SEARCH)
        assertTrue(SourceCircuitBreaker.shouldSkipForPlayback(id))
        SourceCircuitBreaker.reset(id, CircuitScope.SEARCH)
        assertFalse(SourceCircuitBreaker.shouldSkipForPlayback(id))

        // PLAYBACK-only open does not block auto fallback.
        open(id, CircuitScope.PLAYBACK)
        assertFalse(SourceCircuitBreaker.shouldSkipForPlayback(id))
        assertTrue(SourceCircuitBreaker.shouldSkip(id, CircuitScope.PLAYBACK))

        open(PlaybackSources.RUTUBE, CircuitScope.STREAM)
        SourceCircuitBreaker.reset(id)
        assertFalse(SourceCircuitBreaker.shouldSkip(id, CircuitScope.PLAYBACK))
        assertTrue(SourceCircuitBreaker.shouldSkip(PlaybackSources.RUTUBE, CircuitScope.STREAM))

        SourceCircuitBreaker.resetAll()
        assertTrue(SourceCircuitBreaker.snapshot().isEmpty())
        assertFalse(SourceCircuitBreaker.shouldSkip(PlaybackSources.RUTUBE, CircuitScope.STREAM))
    }

    @Test
    fun `snapshot is sorted deterministically`() {
        open(PlaybackSources.RUTUBE, CircuitScope.STREAM)
        open(PlaybackSources.KODIK, CircuitScope.STREAM)
        open(PlaybackSources.KODIK, CircuitScope.CATALOG)
        val keys = SourceCircuitBreaker.snapshot().map { it.sourceId to it.scope }
        assertEquals(
            listOf(
                PlaybackSources.KODIK to CircuitScope.CATALOG,
                PlaybackSources.KODIK to CircuitScope.STREAM,
                PlaybackSources.RUTUBE to CircuitScope.STREAM
            ),
            keys
        )
    }

    @Test
    fun `scopeForStage maps every stage`() {
        assertEquals(CircuitScope.SEARCH, SourceCircuitBreaker.scopeForStage(SourceStage.SEARCH))
        for (stage in listOf(
            SourceStage.ENDPOINT, SourceStage.TITLE_MATCH, SourceStage.TRANSLATIONS, SourceStage.EPISODES
        )) {
            assertEquals(stage.name, CircuitScope.CATALOG, SourceCircuitBreaker.scopeForStage(stage))
        }
        for (stage in listOf(SourceStage.STREAM_RESOLVE, SourceStage.MANIFEST, SourceStage.MEDIA_DATA)) {
            assertEquals(stage.name, CircuitScope.STREAM, SourceCircuitBreaker.scopeForStage(stage))
        }
        for (stage in listOf(SourceStage.PLAYER_OPEN, SourceStage.FIRST_FRAME)) {
            assertEquals(stage.name, CircuitScope.PLAYBACK, SourceCircuitBreaker.scopeForStage(stage))
        }
    }

    @Test
    fun `recordAttempt handles first frame failed and cancelled`() {
        val id = PlaybackSources.KODIK

        // FIRST_FRAME resets PLAYBACK scope.
        open(id, CircuitScope.PLAYBACK)
        SourceCircuitBreaker.recordAttempt(report(PlaybackAttemptOutcome.FIRST_FRAME))
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, CircuitScope.PLAYBACK))

        // FAILED records failure in scope derived from failure.stage.
        val streamFailure = SourceFailure(id, SourceStage.STREAM_RESOLVE, SourceErrorCode.PARSE_FAILED)
        repeat(3) {
            SourceCircuitBreaker.recordAttempt(
                report(PlaybackAttemptOutcome.FAILED, sourceId = "kodik", failure = streamFailure)
            )
        }
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, CircuitScope.CATALOG))

        // Non-systemic failure code does not open a circuit.
        val titleFailure = SourceFailure(PlaybackSources.RUTUBE, SourceStage.SEARCH, SourceErrorCode.TITLE_NOT_FOUND)
        repeat(5) {
            SourceCircuitBreaker.recordAttempt(
                report(PlaybackAttemptOutcome.FAILED, sourceId = PlaybackSources.RUTUBE, failure = titleFailure)
            )
        }
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(PlaybackSources.RUTUBE, CircuitScope.SEARCH))

        // CANCELLED is ignored and leaves state untouched.
        SourceCircuitBreaker.recordAttempt(report(PlaybackAttemptOutcome.CANCELLED, sourceId = PlaybackSources.TURBO))
        assertTrue(SourceCircuitBreaker.snapshot().none { it.sourceId == PlaybackSources.TURBO })
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        SourceCircuitBreaker.recordAttempt(report(PlaybackAttemptOutcome.CANCELLED, sourceId = id))
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
    }
}
