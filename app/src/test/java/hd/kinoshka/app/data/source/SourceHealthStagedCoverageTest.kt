package hd.kinoshka.app.data.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Покрытие стадийных проб: все активные встроенные источники из [PlaybackSources.ALL]
 * должны идти через L0–L2, legacy остаётся только для своих/неизвестных, а VEOVEO
 * отключён без сетевых запросов. Тесты не ходят в сеть.
 */
class SourceHealthStagedCoverageTest {

    @Test
    fun `all active built in sources are covered by staged probes`() {
        val builtInIds = PlaybackSources.ALL.map { it.id }.toSet()
        val staged = SourceHealthChecker.stagedSourceIds()

        assertEquals(builtInIds, staged)
        for (id in builtInIds) {
            assertTrue("$id must use staged probe", SourceHealthChecker.usesStagedProbe(id))
            assertTrue(
                "$id lowercase must canonicalize to staged",
                SourceHealthChecker.usesStagedProbe(id.lowercase())
            )
        }
    }

    @Test
    fun `legacy probe set is empty for built ins`() {
        // Все built-in активные источники стадийные; legacy не получает ни один из них.
        val legacyBuiltIns = PlaybackSources.ALL.filter { !SourceHealthChecker.usesStagedProbe(it.id) }
        assertTrue("unexpected legacy built-ins: $legacyBuiltIns", legacyBuiltIns.isEmpty())

        assertFalse(SourceHealthChecker.usesStagedProbe(PlaybackSources.VEOVEO))
        assertFalse(SourceHealthChecker.usesStagedProbe("CUSTOM_FILMS"))
        assertFalse(SourceHealthChecker.usesStagedProbe("SOMETHING_UNKNOWN"))
    }

    @Test
    fun `the 14 new sources are explicit in staged set`() {
        val newSources = setOf(
            PlaybackSources.SHIKIMORI,
            PlaybackSources.ANILIB,
            PlaybackSources.SMARTHARD,
            PlaybackSources.TURBO,
            PlaybackSources.VIDEOCDN,
            PlaybackSources.VOIDBOOST,
            PlaybackSources.HDREZKA,
            PlaybackSources.FILMIX,
            PlaybackSources.VIDEOHUB,
            PlaybackSources.HENTAI_ALLHENTAI,
            PlaybackSources.HENTAI_HENTAIDREAM,
            PlaybackSources.HENTAI_HENTAIZ,
            PlaybackSources.HENTAI_HANIME1,
            PlaybackSources.HENTAI_OPPAI,
            PlaybackSources.HENTAI_BESTHENTAI
        )
        assertTrue(SourceHealthChecker.stagedSourceIds().containsAll(newSources))
    }

    @Test
    fun `veoveo check returns disabled without network`() = runBlocking {
        val health = SourceHealthChecker.check(PlaybackSources.VEOVEO, timeoutMs = 1_000L)

        assertFalse(health.ok)
        assertEquals(SourceHealthStatus.DISABLED, health.status)
        assertEquals("Источник отключён", health.message)
        assertFalse(health.isProblem)
        assertNull(health.lastSuccessAtMs)
        assertTrue(health.stages.isEmpty() || health.stages.all { it.status == SourceStageStatus.SKIPPED })
        assertTrue(health.latencyMs >= 0L)
    }

    @Test
    fun `veoveo canonicalization works for lowercase id`() = runBlocking {
        val health = SourceHealthChecker.check("veoveo", timeoutMs = 1_000L, deep = true)

        assertEquals(PlaybackSources.VEOVEO, health.id)
        assertEquals(SourceHealthStatus.DISABLED, health.status)
        assertFalse(health.ok)
        assertTrue(health.deep)
        assertEquals("Источник отключён", health.message)
    }

    @Test
    fun `disabled factory builds safe disabled health`() {
        val health = SourceHealth.disabled(
            id = "LEGACY_OFF",
            latencyMs = 7L,
            nowMs = 123_456L,
            lastSuccessAtMs = 1_000L
        )

        assertEquals("LEGACY_OFF", health.id)
        assertFalse(health.ok)
        assertEquals(SourceHealthStatus.DISABLED, health.status)
        assertEquals("Источник отключён", health.message)
        assertEquals(7L, health.latencyMs)
        assertEquals(123_456L, health.lastCheckedAtMs)
        assertEquals(1_000L, health.lastSuccessAtMs)
        assertEquals(listOf(SourceStage.ENDPOINT), health.stages.map { it.stage })
        assertEquals(SourceStageStatus.SKIPPED, health.stages.single().status)
        assertFalse(health.isProblem)
    }

    @Test
    fun `disabled factory sanitizes message and clamps latency`() {
        val health = SourceHealth.disabled(
            id = "OFF",
            latencyMs = -5L,
            message = "Источник отключён https://example.invalid/x?token=secret"
        )

        assertEquals(0L, health.latencyMs)
        assertFalse(health.message.contains("http://", ignoreCase = true))
        assertFalse(health.message.contains("https://", ignoreCase = true))
        assertFalse(health.message.contains("token", ignoreCase = true))
    }
}
