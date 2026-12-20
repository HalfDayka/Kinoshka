package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHealthSummaryTest {

    private fun health(id: String, status: SourceHealthStatus) = SourceHealth(
        id = id,
        ok = status.isOk,
        latencyMs = 0,
        message = "",
        status = status
    )

    @Test
    fun `empty map gives zero counts and basic line`() {
        val summary = SourceHealthSummary.from(emptyMap(), enabledCount = 22)

        assertEquals(0, summary.checked)
        assertEquals(22, summary.enabled)
        assertEquals(0, summary.healthy)
        assertEquals(0, summary.degraded)
        assertEquals(0, summary.unavailable)
        assertEquals(0, summary.regionRestricted)
        assertEquals(0, summary.authRequired)
        assertEquals(0, summary.incompatible)
        assertEquals(0, summary.unknown)
        assertEquals(0, summary.disabled)
        assertEquals(0, summary.unhealthy)
        assertEquals(0, summary.responding)
        assertEquals("Проверено 0 из 22", summary.summaryLine())
    }

    @Test
    fun `all statuses are counted separately`() {
        val map = mapOf(
            "A" to health("A", SourceHealthStatus.HEALTHY),
            "B" to health("B", SourceHealthStatus.DEGRADED),
            "C" to health("C", SourceHealthStatus.UNAVAILABLE),
            "D" to health("D", SourceHealthStatus.REGION_RESTRICTED),
            "E" to health("E", SourceHealthStatus.AUTH_REQUIRED),
            "F" to health("F", SourceHealthStatus.INCOMPATIBLE),
            "G" to health("G", SourceHealthStatus.UNKNOWN),
            "H" to health("H", SourceHealthStatus.DISABLED)
        )

        val summary = SourceHealthSummary.from(map, enabledCount = 10)

        assertEquals(8, summary.checked)
        assertEquals(10, summary.enabled)
        assertEquals(1, summary.healthy)
        assertEquals(1, summary.degraded)
        assertEquals(1, summary.unavailable)
        assertEquals(1, summary.regionRestricted)
        assertEquals(1, summary.authRequired)
        assertEquals(1, summary.incompatible)
        assertEquals(1, summary.unknown)
        assertEquals(1, summary.disabled)
        assertEquals(4, summary.unhealthy)
        assertEquals(2, summary.responding)
        assertEquals(
            "Проверено 8 из 10 · OK: 1 · частично: 1 · проблемы: 4 · неизвестно: 1 · отключено: 1",
            summary.summaryLine()
        )
    }

    @Test
    fun `degraded source is not counted as healthy`() {
        val summary = SourceHealthSummary.from(
            mapOf("A" to health("A", SourceHealthStatus.DEGRADED)),
            enabledCount = 1
        )

        assertEquals(1, summary.checked)
        assertEquals(0, summary.healthy)
        assertEquals(1, summary.degraded)
        assertEquals(0, summary.unhealthy)
        assertEquals(1, summary.responding)
        assertEquals("Проверено 1 из 1 · OK: 0 · частично: 1", summary.summaryLine())
    }

    @Test
    fun `enabled can be greater than checked and problems are grouped`() {
        val summary = SourceHealthSummary.from(
            mapOf(
                "A" to health("A", SourceHealthStatus.UNAVAILABLE),
                "B" to health("B", SourceHealthStatus.REGION_RESTRICTED),
                "C" to health("C", SourceHealthStatus.AUTH_REQUIRED),
                "D" to health("D", SourceHealthStatus.INCOMPATIBLE)
            ),
            enabledCount = 22
        )

        assertEquals(4, summary.checked)
        assertEquals(22, summary.enabled)
        assertEquals(4, summary.unhealthy)
        assertEquals("Проверено 4 из 22 · OK: 0 · проблемы: 4", summary.summaryLine())
    }

    @Test
    fun `disabled is not treated as a problem`() {
        val summary = SourceHealthSummary.from(
            mapOf(
                "A" to health("A", SourceHealthStatus.HEALTHY),
                "B" to health("B", SourceHealthStatus.DISABLED),
                "C" to health("C", SourceHealthStatus.DISABLED)
            ),
            enabledCount = 5
        )

        assertEquals(2, summary.disabled)
        assertEquals(0, summary.unhealthy)
        assertFalse(summary.summaryLine().contains("проблемы"))
        assertEquals("Проверено 3 из 5 · OK: 1 · отключено: 2", summary.summaryLine())
    }

    @Test
    fun `unknown is shown separately when present`() {
        val summary = SourceHealthSummary.from(
            mapOf(
                "A" to health("A", SourceHealthStatus.HEALTHY),
                "B" to health("B", SourceHealthStatus.UNKNOWN),
                "C" to health("C", SourceHealthStatus.UNKNOWN)
            ),
            enabledCount = 5
        )

        assertEquals(2, summary.unknown)
        assertTrue(summary.summaryLine().contains("неизвестно: 2"))
        assertEquals("Проверено 3 из 5 · OK: 1 · неизвестно: 2", summary.summaryLine())
    }
}
