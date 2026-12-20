package hd.kinoshka.app.data.source

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SourceCacheInvalidatorTest {

    private val testHooks = mutableListOf<String>()

    @Before
    fun setUp() {
        SourceCircuitBreaker.resetAll()
        HostCooldown.reset()
    }

    @After
    fun tearDown() {
        for (name in testHooks) SourceCacheInvalidator.unregister(name)
        testHooks.clear()
        SourceCircuitBreaker.resetAll()
        HostCooldown.reset()
    }

    private fun registerTestHook(name: String, hook: () -> Unit) {
        testHooks += name
        SourceCacheInvalidator.register(name, hook)
    }

    @Test
    fun `built in hooks are registered and invalidate does not throw`() {
        val names = SourceCacheInvalidator.registeredNames()
        assertTrue(names.containsAll(listOf(
            "anime_stream_resolver",
            "shikimori_video",
            "ddbb_stream_resolver",
            "alloha_api",
            "hentai_stream_resolver",
            "linkpp_api"
        )))
        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
    }

    @Test
    fun `registered hook is called on invalidation`() {
        var calls = 0
        registerTestHook("test_called") { calls++ }
        assertTrue(SourceCacheInvalidator.registeredNames().contains("test_called"))

        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
        assertEquals(1, calls)
        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
        assertEquals(2, calls)
    }

    @Test
    fun `duplicate hook name is registered once`() {
        var calls = 0
        registerTestHook("test_duplicate") { calls++ }
        SourceCacheInvalidator.register("test_duplicate") { calls += 100 }
        assertEquals(1, SourceCacheInvalidator.registeredNames().count { it == "test_duplicate" })

        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
        assertEquals(1, calls)
    }

    @Test
    fun `failing hook does not block other hooks`() {
        val order = mutableListOf<String>()
        registerTestHook("test_before") { order += "before" }
        registerTestHook("test_boom") { throw IllegalStateException("boom") }
        registerTestHook("test_after") { order += "after" }

        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
        assertEquals(listOf("before", "after"), order)
    }

    @Test
    fun `host cooldown is reset`() {
        val host = "example.invalid"
        HostCooldown.recordFailure(host)
        assertTrue(HostCooldown.shouldSkip(host))

        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
        assertFalse(HostCooldown.shouldSkip(host))
    }

    @Test
    fun `circuit breaker is reset`() {
        val id = PlaybackSources.KODIK
        repeat(SourceCircuitBreaker.FAILURE_THRESHOLD) {
            SourceCircuitBreaker.recordFailure(id, CircuitScope.STREAM, SourceErrorCode.NETWORK_UNAVAILABLE)
        }
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        assertTrue(SourceCircuitBreaker.shouldSkipForPlayback(id))

        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
        assertEquals(CircuitState.CLOSED, SourceCircuitBreaker.state(id, CircuitScope.STREAM))
        assertFalse(SourceCircuitBreaker.shouldSkipForPlayback(id))
        assertTrue(SourceCircuitBreaker.snapshot().isEmpty())
    }

    @Test
    fun `unregister removes hook`() {
        var calls = 0
        SourceCacheInvalidator.register("test_unregister") { calls++ }
        assertTrue(SourceCacheInvalidator.unregister("test_unregister"))
        assertFalse(SourceCacheInvalidator.unregister("test_unregister"))
        assertFalse(SourceCacheInvalidator.registeredNames().contains("test_unregister"))

        SourceCacheInvalidator.invalidateNetworkSensitiveCaches()
        assertEquals(0, calls)
    }
}
