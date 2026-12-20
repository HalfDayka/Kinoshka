package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRecorder
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptReport
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptStore
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SourcePassiveHealthTest {

    @Before
    fun setUp() {
        PlaybackAttemptStore.clear()
        PlaybackAttemptStore.setCapacity(PlaybackAttemptStore.DEFAULT_CAPACITY)
        SourceCircuitBreaker.resetAll()
        SourcePassiveHealth.resetForTests()
    }

    @After
    fun tearDown() {
        SourcePassiveHealth.resetForTests()
        SourceCircuitBreaker.resetAll()
        PlaybackAttemptStore.clear()
        PlaybackAttemptStore.setCapacity(PlaybackAttemptStore.DEFAULT_CAPACITY)
    }

    private fun report(
        outcome: PlaybackAttemptOutcome,
        sourceId: String = PlaybackSources.KODIK,
        failure: SourceFailure? = null,
        startedAtMs: Long = 1_000L,
        totalDurationMs: Long = 100L,
        adult: Boolean = false
    ): PlaybackAttemptReport = PlaybackAttemptReport(
        attemptId = "attempt-test",
        startedAtMs = startedAtMs,
        totalDurationMs = totalDurationMs,
        sourceId = sourceId,
        implementation = "Rust",
        engine = "MPV",
        appVersion = "1.0",
        platform = "test",
        stages = emptyList(),
        outcome = outcome,
        failure = failure,
        adult = adult
    )

    @Test
    fun `failure increments consecutive and keeps last success while success resets everything`() {
        val id = PlaybackSources.KODIK
        val failure = SourceFailure("kodik", SourceStage.STREAM_RESOLVE, SourceErrorCode.PARSE_FAILED)

        // Canonicalization: lower-case/whitespace sourceId lands in the same entry.
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FAILED,
                sourceId = " kodik ",
                failure = failure,
                startedAtMs = 2_000L,
                totalDurationMs = 300L
            )
        )
        var entry = SourcePassiveHealth.snapshot(id)
        assertNotNull(entry)
        entry = entry!!
        assertEquals(id, entry.sourceId)
        assertEquals(PassiveHealthOutcome.FAILURE, entry.lastOutcome)
        assertEquals(2_300L, entry.lastAttemptAtMs)
        assertNull(entry.lastSuccessAtMs)
        assertEquals(SourceStage.STREAM_RESOLVE, entry.lastFailureStage)
        assertEquals(SourceErrorCode.PARSE_FAILED, entry.lastFailureCode)
        assertEquals(1, entry.consecutiveFailures)

        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FAILED,
                failure = failure,
                startedAtMs = 3_000L,
                totalDurationMs = 50L
            )
        )
        entry = SourcePassiveHealth.snapshot(id)!!
        assertEquals(2, entry.consecutiveFailures)
        assertEquals(3_050L, entry.lastAttemptAtMs)

        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                sourceId = "kodik",
                startedAtMs = 4_000L,
                totalDurationMs = 250L
            )
        )
        entry = SourcePassiveHealth.snapshot(id)!!
        assertEquals(PassiveHealthOutcome.SUCCESS, entry.lastOutcome)
        assertEquals(4_250L, entry.lastAttemptAtMs)
        assertEquals(4_250L, entry.lastSuccessAtMs)
        assertNull(entry.lastFailureStage)
        assertNull(entry.lastFailureCode)
        assertEquals(0, entry.consecutiveFailures)
    }

    @Test
    fun `failure preserves last success and cancelled attempt changes nothing`() {
        val id = PlaybackSources.KODIK
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                startedAtMs = 1_000L,
                totalDurationMs = 100L
            )
        )
        val afterSuccess = SourcePassiveHealth.snapshot(id)!!
        assertEquals(1_100L, afterSuccess.lastSuccessAtMs)

        val timeout = SourceFailure(id, SourceStage.STREAM_RESOLVE, SourceErrorCode.READ_TIMEOUT)
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FAILED,
                failure = timeout,
                startedAtMs = 2_000L,
                totalDurationMs = 400L
            )
        )
        var entry = SourcePassiveHealth.snapshot(id)!!
        assertEquals(PassiveHealthOutcome.FAILURE, entry.lastOutcome)
        assertEquals(2_400L, entry.lastAttemptAtMs)
        assertEquals(1_100L, entry.lastSuccessAtMs)
        assertEquals(SourceStage.STREAM_RESOLVE, entry.lastFailureStage)
        assertEquals(SourceErrorCode.READ_TIMEOUT, entry.lastFailureCode)
        assertEquals(1, entry.consecutiveFailures)

        val manifest = SourceFailure(id, SourceStage.MANIFEST, SourceErrorCode.INVALID_MANIFEST)
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FAILED,
                failure = manifest,
                startedAtMs = 3_000L,
                totalDurationMs = 500L
            )
        )
        entry = SourcePassiveHealth.snapshot(id)!!
        assertEquals(2, entry.consecutiveFailures)
        assertEquals(3_500L, entry.lastAttemptAtMs)
        assertEquals(1_100L, entry.lastSuccessAtMs)
        assertEquals(SourceStage.MANIFEST, entry.lastFailureStage)
        assertEquals(SourceErrorCode.INVALID_MANIFEST, entry.lastFailureCode)

        // CANCELLED does not touch an existing entry...
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.CANCELLED,
                startedAtMs = 9_000L,
                totalDurationMs = 1_000L
            )
        )
        assertEquals(entry, SourcePassiveHealth.snapshot(id))
        // ...and does not create an entry for an unseen source.
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.CANCELLED,
                sourceId = PlaybackSources.TURBO,
                startedAtMs = 9_000L,
                totalDurationMs = 1_000L
            )
        )
        assertNull(SourcePassiveHealth.snapshot(PlaybackSources.TURBO))
    }

    @Test
    fun `playback attempt store record updates passive health`() {
        val failure = SourceFailure("kodik", SourceStage.STREAM_RESOLVE, SourceErrorCode.PARSE_FAILED)
        val failedSession = PlaybackAttemptRecorder.start(
            sourceId = "kodik",
            implementation = "Rust",
            engine = "MPV",
            appVersion = "1.0",
            platform = "test",
            startedAtMs = 10_000L
        )
        failedSession.stage(SourceStageResult.failed(SourceStage.STREAM_RESOLVE, 100L, failure))
        failedSession.finish(PlaybackAttemptOutcome.FAILED, endedAtMs = 10_400L)

        var entry = SourcePassiveHealth.snapshot(PlaybackSources.KODIK)!!
        assertEquals(PassiveHealthOutcome.FAILURE, entry.lastOutcome)
        assertEquals(10_400L, entry.lastAttemptAtMs)
        assertNull(entry.lastSuccessAtMs)
        assertEquals(SourceStage.STREAM_RESOLVE, entry.lastFailureStage)
        assertEquals(SourceErrorCode.PARSE_FAILED, entry.lastFailureCode)
        assertEquals(1, entry.consecutiveFailures)

        val successSession = PlaybackAttemptRecorder.start(
            sourceId = PlaybackSources.KODIK,
            implementation = "Rust",
            engine = "MPV",
            appVersion = "1.0",
            platform = "test",
            startedAtMs = 20_000L
        )
        successSession.finish(PlaybackAttemptOutcome.FIRST_FRAME, endedAtMs = 20_800L)

        entry = SourcePassiveHealth.snapshot(PlaybackSources.KODIK)!!
        assertEquals(PassiveHealthOutcome.SUCCESS, entry.lastOutcome)
        assertEquals(20_800L, entry.lastAttemptAtMs)
        assertEquals(20_800L, entry.lastSuccessAtMs)
        assertNull(entry.lastFailureStage)
        assertNull(entry.lastFailureCode)
        assertEquals(0, entry.consecutiveFailures)

        PlaybackAttemptStore.record(
            report(
                outcome = PlaybackAttemptOutcome.CANCELLED,
                sourceId = PlaybackSources.KODIK,
                startedAtMs = 30_000L
            )
        )
        assertEquals(entry, SourcePassiveHealth.snapshot(PlaybackSources.KODIK))
    }

    @Test
    fun `all snapshot canonicalization reset and capacity eviction`() {
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                sourceId = PlaybackSources.RUTUBE,
                startedAtMs = 100L,
                totalDurationMs = 10L
            )
        )
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                sourceId = "kodik",
                startedAtMs = 200L,
                totalDurationMs = 10L
            )
        )
        assertEquals(
            listOf(PlaybackSources.KODIK, PlaybackSources.RUTUBE),
            SourcePassiveHealth.all().map { it.sourceId }
        )
        assertNotNull(SourcePassiveHealth.snapshot(" KODIK "))
        assertNull(SourcePassiveHealth.snapshot("UNKNOWN"))
        assertNull(SourcePassiveHealth.snapshot("   "))

        SourcePassiveHealth.resetForTests()
        assertTrue(SourcePassiveHealth.all().isEmpty())
        assertNull(SourcePassiveHealth.snapshot(PlaybackSources.KODIK))

        for (i in 0 until SourcePassiveHealth.MAX_ENTRIES) {
            SourcePassiveHealth.recordAttempt(
                report(
                    outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                    sourceId = "SRC_$i",
                    startedAtMs = 1_000L + i * 10L,
                    totalDurationMs = 0L
                )
            )
        }
        assertEquals(SourcePassiveHealth.MAX_ENTRIES, SourcePassiveHealth.all().size)
        assertNotNull(SourcePassiveHealth.snapshot("SRC_0"))

        // Adding one more source evicts the oldest entry by lastAttemptAtMs.
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                sourceId = "SRC_EXTRA",
                startedAtMs = 9_000L,
                totalDurationMs = 0L
            )
        )
        assertEquals(SourcePassiveHealth.MAX_ENTRIES, SourcePassiveHealth.all().size)
        assertNull(SourcePassiveHealth.snapshot("SRC_0"))
        assertNotNull(SourcePassiveHealth.snapshot("SRC_EXTRA"))
        assertNotNull(SourcePassiveHealth.snapshot("SRC_1"))
    }

    @Test
    fun `formatLastAttempt renders relative time and failure series without source ids`() {
        val now = 10_000_000L
        val success = PassiveSourceHealth(
            sourceId = PlaybackSources.KODIK,
            lastOutcome = PassiveHealthOutcome.SUCCESS,
            lastAttemptAtMs = now - 2 * 60_000L,
            lastSuccessAtMs = now - 2 * 60_000L
        )
        assertEquals(
            "реальная попытка: OK 2 мин назад",
            SourcePassiveHealth.formatLastAttempt(success, now)
        )
        assertEquals(
            "реальная попытка: OK только что",
            SourcePassiveHealth.formatLastAttempt(success.copy(lastAttemptAtMs = now - 59_999L), now)
        )
        assertEquals(
            "реальная попытка: OK 1 мин назад",
            SourcePassiveHealth.formatLastAttempt(success.copy(lastAttemptAtMs = now - 60_000L), now)
        )
        assertEquals(
            "реальная попытка: OK 3 ч назад",
            SourcePassiveHealth.formatLastAttempt(success.copy(lastAttemptAtMs = now - 3 * 3_600_000L), now)
        )
        assertEquals(
            "реальная попытка: OK 2 дн назад",
            SourcePassiveHealth.formatLastAttempt(success.copy(lastAttemptAtMs = now - 2 * 86_400_000L), now)
        )

        val failure = PassiveSourceHealth(
            sourceId = PlaybackSources.KODIK,
            lastOutcome = PassiveHealthOutcome.FAILURE,
            lastAttemptAtMs = now - 5 * 60_000L,
            lastFailureStage = SourceStage.STREAM_RESOLVE,
            lastFailureCode = SourceErrorCode.PARSE_FAILED,
            consecutiveFailures = 2
        )
        assertEquals(
            "реальная попытка: ошибка STREAM_RESOLVE/PARSE_FAILED 5 мин назад (серия 2)",
            SourcePassiveHealth.formatLastAttempt(failure, now)
        )
        assertEquals(
            "реальная попытка: ошибка STREAM_RESOLVE/PARSE_FAILED 5 мин назад",
            SourcePassiveHealth.formatLastAttempt(failure.copy(consecutiveFailures = 1), now)
        )
        assertEquals(
            "реальная попытка: ошибка UNKNOWN 1 мин назад",
            SourcePassiveHealth.formatLastAttempt(
                failure.copy(
                    lastAttemptAtMs = now - 60_000L,
                    lastFailureStage = null,
                    lastFailureCode = null,
                    consecutiveFailures = 1
                ),
                now
            )
        )

        val adult = failure.copy(sourceId = PlaybackSources.HENTAI_HENTFLIX)
        val adultLine = SourcePassiveHealth.formatLastAttempt(adult, now)
        assertFalse(adultLine.contains(PlaybackSources.HENTAI_HENTFLIX))
        assertFalse(adultLine.contains("HENTAI"))
        assertFalse(adultLine.contains("http://"))
        assertFalse(adultLine.contains("https://"))
        assertFalse(adultLine.contains("token"))

        val weirdSource = success.copy(sourceId = "https://evil.example/x?token=SECRET")
        val weirdLine = SourcePassiveHealth.formatLastAttempt(weirdSource, now)
        assertFalse(weirdLine.contains("http"))
        assertFalse(weirdLine.contains("evil.example"))
        assertFalse(weirdLine.contains("SECRET"))
        assertFalse(weirdLine.contains("token"))
    }

    @Test
    fun `mergeIntoHealth takes newer passive success without changing status or message`() {
        val base = SourceHealth(
            id = PlaybackSources.KODIK,
            ok = true,
            latencyMs = 120L,
            message = "Каталог отвечает",
            status = SourceHealthStatus.HEALTHY,
            lastCheckedAtMs = 1_000L,
            lastSuccessAtMs = null,
            deep = true
        )
        val passiveSuccess = PassiveSourceHealth(
            sourceId = PlaybackSources.KODIK,
            lastOutcome = PassiveHealthOutcome.SUCCESS,
            lastAttemptAtMs = 5_000L,
            lastSuccessAtMs = 5_000L
        )

        val merged = SourcePassiveHealth.mergeIntoHealth(base, passiveSuccess)
        assertEquals(5_000L, merged.lastSuccessAtMs)
        assertEquals(base.copy(lastSuccessAtMs = 5_000L), merged)
        assertEquals(base.status, merged.status)
        assertEquals(base.ok, merged.ok)
        assertEquals(base.message, merged.message)
        assertEquals(base.lastCheckedAtMs, merged.lastCheckedAtMs)
        assertEquals(base.deep, merged.deep)

        assertSame(base, SourcePassiveHealth.mergeIntoHealth(base, null))
        assertSame(
            base,
            SourcePassiveHealth.mergeIntoHealth(base, passiveSuccess.copy(lastSuccessAtMs = null))
        )

        val newer = base.copy(lastSuccessAtMs = 8_000L)
        assertSame(newer, SourcePassiveHealth.mergeIntoHealth(newer, passiveSuccess))

        val older = base.copy(lastSuccessAtMs = 3_000L)
        assertEquals(5_000L, SourcePassiveHealth.mergeIntoHealth(older, passiveSuccess).lastSuccessAtMs)
    }

    @Test
    fun `json array masks adult source ids and redacts urls`() {
        assertEquals("[]", SourcePassiveHealth.toJsonArray(emptyList()))

        val entries = listOf(
            PassiveSourceHealth(
                sourceId = PlaybackSources.HENTAI_HENTFLIX,
                lastOutcome = PassiveHealthOutcome.FAILURE,
                lastAttemptAtMs = 5_000L,
                lastFailureStage = SourceStage.STREAM_RESOLVE,
                lastFailureCode = SourceErrorCode.PARSE_FAILED,
                consecutiveFailures = 3
            ),
            PassiveSourceHealth(
                sourceId = PlaybackSources.KODIK,
                lastOutcome = PassiveHealthOutcome.SUCCESS,
                lastAttemptAtMs = 7_000L,
                lastSuccessAtMs = 7_000L
            )
        )
        val raw = SourcePassiveHealth.toJsonArray(entries)
        assertFalse(raw.contains("HENTAI"))
        assertFalse(raw.contains(PlaybackSources.HENTAI_HENTFLIX))
        val array = JSONArray(raw)
        assertEquals(2, array.length())

        // Sorted by real sourceId: HENTAI_HENTFLIX goes before KODIK, but is masked.
        val adultJson = array.getJSONObject(0)
        assertEquals("18+", adultJson.getString("sourceId"))
        assertEquals("FAILURE", adultJson.getString("lastOutcome"))
        assertEquals(5_000L, adultJson.getLong("lastAttemptAtMs"))
        assertTrue(adultJson.isNull("lastSuccessAtMs"))
        assertEquals("STREAM_RESOLVE", adultJson.getString("lastFailureStage"))
        assertEquals("PARSE_FAILED", adultJson.getString("lastFailureCode"))
        assertEquals(3, adultJson.getInt("consecutiveFailures"))

        val normalJson = array.getJSONObject(1)
        assertEquals(PlaybackSources.KODIK, normalJson.getString("sourceId"))
        assertEquals("SUCCESS", normalJson.getString("lastOutcome"))
        assertEquals(7_000L, normalJson.getLong("lastAttemptAtMs"))
        assertEquals(7_000L, normalJson.getLong("lastSuccessAtMs"))
        assertTrue(normalJson.isNull("lastFailureStage"))
        assertTrue(normalJson.isNull("lastFailureCode"))
        assertEquals(0, normalJson.getInt("consecutiveFailures"))

        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FAILED,
                sourceId = PlaybackSources.HENTAI_HENTFLIX,
                failure = SourceFailure(
                    PlaybackSources.HENTAI_HENTFLIX,
                    SourceStage.STREAM_RESOLVE,
                    SourceErrorCode.PARSE_FAILED
                ),
                startedAtMs = 1_000L,
                totalDurationMs = 100L
            )
        )
        val fromRegistry = JSONArray(SourcePassiveHealth.toJsonArray())
        assertEquals(1, fromRegistry.length())
        assertEquals("18+", fromRegistry.getJSONObject(0).getString("sourceId"))

        SourcePassiveHealth.resetForTests()
        SourcePassiveHealth.recordAttempt(
            report(
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                sourceId = "https://evil.example/x?token=SECRET",
                startedAtMs = 100L,
                totalDurationMs = 50L
            )
        )
        val sanitizedRaw = SourcePassiveHealth.toJsonArray()
        assertFalse(sanitizedRaw.contains("https://"))
        assertFalse(sanitizedRaw.contains("evil.example"))
        assertFalse(sanitizedRaw.contains("SECRET"))
        assertFalse(sanitizedRaw.contains("token"))
        assertEquals(
            "<url>",
            JSONArray(sanitizedRaw).getJSONObject(0).getString("sourceId")
        )
    }
}
