package hd.kinoshka.app.data.diagnostics

import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

class PlaybackAttemptTest {

    @Before
    fun setUp() {
        PlaybackAttemptStore.clear()
        PlaybackAttemptStore.setCapacity(PlaybackAttemptStore.DEFAULT_CAPACITY)
    }

    @After
    fun tearDown() {
        PlaybackAttemptStore.clear()
        PlaybackAttemptStore.setCapacity(PlaybackAttemptStore.DEFAULT_CAPACITY)
    }

    @Test
    fun `store keeps only last n attempts in chronological and recent order`() {
        PlaybackAttemptStore.setCapacity(3)
        val first = report("attempt-1")
        val second = report("attempt-2")
        val third = report("attempt-3")
        val fourth = report("attempt-4")
        PlaybackAttemptStore.record(first)
        PlaybackAttemptStore.record(second)
        PlaybackAttemptStore.record(third)
        PlaybackAttemptStore.record(fourth)

        assertEquals(3, PlaybackAttemptStore.capacity())
        assertEquals(listOf(second, third, fourth), PlaybackAttemptStore.all())
        assertEquals(fourth, PlaybackAttemptStore.last())
        assertEquals(listOf(fourth, third), PlaybackAttemptStore.recent(2))
        assertEquals(listOf(fourth, third, second), PlaybackAttemptStore.recent(10))
        assertEquals(emptyList<PlaybackAttemptReport>(), PlaybackAttemptStore.recent(0))
        assertEquals(emptyList<PlaybackAttemptReport>(), PlaybackAttemptStore.recent(-1))

        PlaybackAttemptStore.clear()
        assertTrue(PlaybackAttemptStore.all().isEmpty())
        assertNull(PlaybackAttemptStore.last())
        assertTrue(PlaybackAttemptStore.recent().isEmpty())
    }

    @Test
    fun `store shrinking capacity drops oldest and rejects non positive capacity`() {
        val first = report("attempt-1")
        val second = report("attempt-2")
        val third = report("attempt-3")
        val fourth = report("attempt-4")
        PlaybackAttemptStore.record(first)
        PlaybackAttemptStore.record(second)
        PlaybackAttemptStore.record(third)
        PlaybackAttemptStore.record(fourth)
        assertEquals(listOf(first, second, third, fourth), PlaybackAttemptStore.all())

        PlaybackAttemptStore.setCapacity(2)
        assertEquals(2, PlaybackAttemptStore.capacity())
        assertEquals(listOf(third, fourth), PlaybackAttemptStore.all())
        assertEquals(fourth, PlaybackAttemptStore.last())

        assertThrows(IllegalArgumentException::class.java) {
            PlaybackAttemptStore.setCapacity(0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackAttemptStore.setCapacity(-5)
        }
        assertEquals(2, PlaybackAttemptStore.capacity())
    }

    @Test
    fun `finish computes duration and clamps negative delta to zero`() {
        val session = PlaybackAttemptRecorder.start(
            sourceId = "src",
            implementation = "impl",
            engine = "exo",
            appVersion = "1.0",
            platform = "android",
            startedAtMs = 1_000L
        )
        assertFalse(session.isFinished)
        assertEquals("src", session.sourceId)
        session.stage(SourceStageResult.passed(SourceStage.ENDPOINT, 50L))
        val finished = session.finish(PlaybackAttemptOutcome.FIRST_FRAME, endedAtMs = 1_500L)
        assertEquals(500L, finished.totalDurationMs)
        assertEquals(1_000L, finished.startedAtMs)
        assertEquals(PlaybackAttemptOutcome.FIRST_FRAME, finished.outcome)
        assertNull(finished.failure)
        assertTrue(session.isFinished)
        assertEquals(1, PlaybackAttemptStore.all().size)

        val negative = PlaybackAttemptRecorder.start(
            sourceId = "src",
            implementation = "impl",
            engine = "exo",
            appVersion = "1.0",
            platform = "android",
            startedAtMs = 2_000L
        )
        val clamped = negative.finish(PlaybackAttemptOutcome.CANCELLED, endedAtMs = 1_000L)
        assertEquals(0L, clamped.totalDurationMs)
        assertEquals(PlaybackAttemptOutcome.CANCELLED, clamped.outcome)
    }

    @Test
    fun `finish derives failure from last failed stage and records once`() {
        val session = PlaybackAttemptRecorder.start(
            sourceId = "src",
            implementation = "impl",
            engine = "exo",
            appVersion = "1.0",
            platform = "android",
            startedAtMs = 100L
        )
        val searchFailure = SourceFailure(
            sourceId = "src",
            stage = SourceStage.SEARCH,
            code = SourceErrorCode.TITLE_NOT_FOUND
        )
        val resolveFailure = SourceFailure(
            sourceId = "src",
            stage = SourceStage.STREAM_RESOLVE,
            code = SourceErrorCode.PARSE_FAILED,
            httpStatus = 502
        )
        session.stage(SourceStageResult.passed(SourceStage.ENDPOINT, 10L))
        session.stage(SourceStageResult.failed(SourceStage.SEARCH, 20L, searchFailure))
        session.stage(SourceStageResult.failed(SourceStage.STREAM_RESOLVE, 30L, resolveFailure))
        session.markFallback("old-src")

        val first = session.finish(PlaybackAttemptOutcome.FAILED, endedAtMs = 400L)
        assertEquals(resolveFailure, first.failure)
        assertTrue(first.fallbackAttempted)
        assertEquals("old-src", first.fallbackFromSourceId)
        assertEquals(3, first.stages.size)
        assertEquals(1, PlaybackAttemptStore.all().size)

        val second = session.finish(PlaybackAttemptOutcome.CANCELLED, endedAtMs = 9_999L)
        assertSame(first, second)
        assertEquals(PlaybackAttemptOutcome.FAILED, second.outcome)
        assertEquals(1, PlaybackAttemptStore.all().size)
        assertEquals(first, PlaybackAttemptStore.last())
    }

    @Test
    fun `finish rejects invalid failure combinations and stores nothing`() {
        val failedWithoutStage = PlaybackAttemptRecorder.start(
            sourceId = "src",
            implementation = "impl",
            engine = "exo",
            appVersion = "1.0",
            platform = "android",
            startedAtMs = 100L
        )
        assertThrows(IllegalArgumentException::class.java) {
            failedWithoutStage.finish(PlaybackAttemptOutcome.FAILED, endedAtMs = 200L)
        }
        assertFalse(failedWithoutStage.isFinished)
        assertTrue(PlaybackAttemptStore.all().isEmpty())

        val firstFrameWithFailure = PlaybackAttemptRecorder.start(
            sourceId = "src",
            implementation = "impl",
            engine = "exo",
            appVersion = "1.0",
            platform = "android",
            startedAtMs = 100L
        )
        val failure = SourceFailure("src", SourceStage.SEARCH, SourceErrorCode.UNKNOWN)
        assertThrows(IllegalArgumentException::class.java) {
            firstFrameWithFailure.finish(
                PlaybackAttemptOutcome.FIRST_FRAME,
                failure = failure,
                endedAtMs = 200L
            )
        }
        assertFalse(firstFrameWithFailure.isFinished)
        assertTrue(PlaybackAttemptStore.all().isEmpty())
    }

    @Test
    fun `session rejects stage and fallback after finish`() {
        val session = PlaybackAttemptRecorder.start(
            sourceId = "src",
            implementation = "impl",
            engine = "exo",
            appVersion = "1.0",
            platform = "android",
            startedAtMs = 100L
        )
        session.finish(PlaybackAttemptOutcome.CANCELLED, endedAtMs = 150L)
        assertTrue(session.isFinished)
        assertThrows(IllegalStateException::class.java) {
            session.stage(SourceStageResult.passed(SourceStage.ENDPOINT, 5L))
        }
        assertThrows(IllegalStateException::class.java) {
            session.markFallback("other")
        }
    }

    @Test
    fun `recorder generates unique attempt ids with prefix`() {
        val ids = (1..50).map {
            PlaybackAttemptRecorder.start(
                sourceId = "src",
                implementation = "impl",
                engine = "exo",
                appVersion = "1.0",
                platform = "android"
            ).attemptId
        }
        assertEquals(50, ids.toSet().size)
        assertTrue(ids.all { it.startsWith("attempt-") })
        val parts = ids.first().split("-")
        assertEquals(3, parts.size)
        assertTrue(parts[1].toLong() > 0L)
        assertTrue(parts[2].isNotEmpty())
    }

    @Test
    fun `stats empty store returns zeroes and null percentiles`() {
        val stats = PlaybackAttemptStore.stats()
        assertEquals(0, stats.total)
        assertEquals(0, stats.firstFrameCount)
        assertEquals(0, stats.failedCount)
        assertEquals(0, stats.cancelledCount)
        assertEquals(0.0, stats.successRate, 0.0)
        assertNull(stats.resolveP50Ms)
        assertNull(stats.resolveP95Ms)
        assertNull(stats.firstFrameP50Ms)
        assertNull(stats.firstFrameP95Ms)
        assertTrue(stats.failuresBySourceStageCode.isEmpty())
    }

    @Test
    fun `stats success rate ignores cancelled attempts`() {
        PlaybackAttemptStore.record(report("a1", outcome = PlaybackAttemptOutcome.FIRST_FRAME))
        PlaybackAttemptStore.record(report("a2", outcome = PlaybackAttemptOutcome.FIRST_FRAME))
        val failure = SourceFailure("src", SourceStage.SEARCH, SourceErrorCode.UNKNOWN)
        PlaybackAttemptStore.record(
            report("a3", outcome = PlaybackAttemptOutcome.FAILED, failure = failure)
        )
        PlaybackAttemptStore.record(report("a4", outcome = PlaybackAttemptOutcome.CANCELLED))

        val stats = PlaybackAttemptStore.stats()
        assertEquals(4, stats.total)
        assertEquals(2, stats.firstFrameCount)
        assertEquals(1, stats.failedCount)
        assertEquals(1, stats.cancelledCount)
        assertEquals(2.0 / 3.0, stats.successRate, 1e-9)
    }

    @Test
    fun `stats uses nearest rank percentiles and excludes player stages from resolve`() {
        val attempts = listOf(
            report(
                id = "a1",
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                totalDurationMs = 500L,
                stages = listOf(
                    SourceStageResult.passed(SourceStage.ENDPOINT, 40L),
                    SourceStageResult.passed(SourceStage.SEARCH, 60L),
                    SourceStageResult.passed(SourceStage.PLAYER_OPEN, 1_000L),
                    SourceStageResult.passed(SourceStage.FIRST_FRAME, 2_000L)
                )
            ),
            report(
                id = "a2",
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                totalDurationMs = 1_500L,
                stages = listOf(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, 200L))
            ),
            report(
                id = "a3",
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                totalDurationMs = 2_500L,
                stages = listOf(SourceStageResult.passed(SourceStage.MANIFEST, 300L))
            ),
            report(
                id = "a4",
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                totalDurationMs = 3_500L,
                stages = listOf(SourceStageResult.passed(SourceStage.TRANSLATIONS, 400L))
            )
        )
        val stats = PlaybackAttemptStats.from(attempts)
        // resolve: [100, 200, 300, 400] -> nearest-rank p50 = 2-й = 200, p95 = 4-й = 400
        assertEquals(200L, stats.resolveP50Ms)
        assertEquals(400L, stats.resolveP95Ms)
        // first-frame total: [500, 1500, 2500, 3500] -> p50 = 1500, p95 = 3500
        assertEquals(1_500L, stats.firstFrameP50Ms)
        assertEquals(3_500L, stats.firstFrameP95Ms)
        assertEquals(1.0, stats.successRate, 0.0)

        val three = PlaybackAttemptStats.from(
            listOf(
                report(
                    id = "b1",
                    totalDurationMs = 10L,
                    stages = listOf(SourceStageResult.passed(SourceStage.ENDPOINT, 10L))
                ),
                report(
                    id = "b2",
                    totalDurationMs = 20L,
                    stages = listOf(SourceStageResult.passed(SourceStage.ENDPOINT, 20L))
                ),
                report(
                    id = "b3",
                    totalDurationMs = 30L,
                    stages = listOf(SourceStageResult.passed(SourceStage.ENDPOINT, 30L))
                )
            )
        )
        // n=3: p50 rank = ceil(1.5) = 2 -> 20; p95 rank = ceil(2.85) = 3 -> 30
        assertEquals(20L, three.resolveP50Ms)
        assertEquals(30L, three.resolveP95Ms)
        assertEquals(20L, three.firstFrameP50Ms)
        assertEquals(30L, three.firstFrameP95Ms)
    }

    @Test
    fun `stats cancelled attempts join resolve only when they have resolve stages`() {
        val endpointFailure = SourceFailure("src", SourceStage.ENDPOINT, SourceErrorCode.UNKNOWN)
        val attempts = listOf(
            report(
                id = "f1",
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                totalDurationMs = 500L,
                stages = listOf(SourceStageResult.passed(SourceStage.ENDPOINT, 100L))
            ),
            report(
                id = "f2",
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                totalDurationMs = 600L,
                stages = listOf(SourceStageResult.passed(SourceStage.ENDPOINT, 200L))
            ),
            report(
                id = "f3",
                outcome = PlaybackAttemptOutcome.FAILED,
                totalDurationMs = 700L,
                stages = listOf(SourceStageResult.failed(SourceStage.ENDPOINT, 300L, endpointFailure)),
                failure = endpointFailure
            ),
            report(
                id = "c1",
                outcome = PlaybackAttemptOutcome.CANCELLED,
                totalDurationMs = 9_999L,
                stages = listOf(SourceStageResult.passed(SourceStage.PLAYER_OPEN, 50L))
            ),
            report(
                id = "c2",
                outcome = PlaybackAttemptOutcome.CANCELLED,
                totalDurationMs = 8_888L,
                stages = listOf(SourceStageResult.passed(SourceStage.SEARCH, 400L))
            )
        )
        val stats = PlaybackAttemptStats.from(attempts)
        assertEquals(5, stats.total)
        assertEquals(2, stats.firstFrameCount)
        assertEquals(1, stats.failedCount)
        assertEquals(2, stats.cancelledCount)
        assertEquals(2.0 / 3.0, stats.successRate, 1e-9)
        // resolve: [100, 200, 300, 400]; c1 без resolve-стадий не попал
        assertEquals(200L, stats.resolveP50Ms)
        assertEquals(400L, stats.resolveP95Ms)
        // first-frame только по FIRST_FRAME totalDurationMs: [500, 600]
        assertEquals(500L, stats.firstFrameP50Ms)
        assertEquals(600L, stats.firstFrameP95Ms)
    }

    @Test
    fun `stats groups failures deterministically and masks adult source as ADULT`() {
        fun failed(
            id: String,
            sourceId: String,
            stage: SourceStage,
            code: SourceErrorCode,
            adult: Boolean = false
        ): PlaybackAttemptReport {
            val failure = SourceFailure(sourceId, stage, code)
            return report(
                id = id,
                outcome = PlaybackAttemptOutcome.FAILED,
                sourceId = sourceId,
                failure = failure,
                stages = listOf(SourceStageResult.failed(stage, 10L, failure)),
                adult = adult
            )
        }

        val attempts = listOf(
            failed("1", "adult-raw-one", SourceStage.SEARCH, SourceErrorCode.HTTP_RATE_LIMIT, adult = true),
            failed("2", "adult-raw-two", SourceStage.SEARCH, SourceErrorCode.HTTP_RATE_LIMIT, adult = true),
            failed("3", "src-a", SourceStage.MANIFEST, SourceErrorCode.PARSE_FAILED),
            failed("4", "src-b", SourceStage.SEARCH, SourceErrorCode.UNKNOWN),
            failed("5", "src-a", SourceStage.SEARCH, SourceErrorCode.UNKNOWN),
            failed("6", "src-a", SourceStage.ENDPOINT, SourceErrorCode.UNKNOWN),
            failed("7", "src-a", SourceStage.ENDPOINT, SourceErrorCode.AUTH_REQUIRED)
        )
        val stats = PlaybackAttemptStats.from(attempts)
        val expectedKeys = listOf(
            Triple("ADULT", SourceStage.SEARCH, SourceErrorCode.HTTP_RATE_LIMIT),
            Triple("src-a", SourceStage.ENDPOINT, SourceErrorCode.AUTH_REQUIRED),
            Triple("src-a", SourceStage.ENDPOINT, SourceErrorCode.UNKNOWN),
            Triple("src-a", SourceStage.SEARCH, SourceErrorCode.UNKNOWN),
            Triple("src-a", SourceStage.MANIFEST, SourceErrorCode.PARSE_FAILED),
            Triple("src-b", SourceStage.SEARCH, SourceErrorCode.UNKNOWN)
        )
        assertEquals(expectedKeys, stats.failuresBySourceStageCode.keys.toList())
        assertEquals(2, stats.failuresBySourceStageCode[expectedKeys.first()])
        assertTrue(stats.failuresBySourceStageCode.values.drop(1).all { it == 1 })
        assertTrue(stats.failuresBySourceStageCode.keys.none { it.first == "18+" })
        assertTrue(stats.failuresBySourceStageCode.keys.none { it.first.startsWith("adult-raw") })
    }

    @Test
    fun `safeText trims redacts urls queries and truncates`() {
        assertEquals("-", PlaybackAttemptFormatter.safeText("   "))
        assertEquals("hello", PlaybackAttemptFormatter.safeText("  hello  "))
        assertEquals(
            "<url>",
            PlaybackAttemptFormatter.safeText("https://evil.example/x?token=secret")
        )
        assertEquals(
            "<url>",
            PlaybackAttemptFormatter.safeText("HTTP://evil.example/x?token=secret")
        )
        assertEquals("/path?<redacted>", PlaybackAttemptFormatter.safeText("/path?token=secret"))
        assertEquals(
            "prefix <url> suffix",
            PlaybackAttemptFormatter.safeText("prefix https://a.example/x?token=1 suffix")
        )
        assertEquals(96, PlaybackAttemptFormatter.safeText("x".repeat(200)).length)
        assertEquals(10, PlaybackAttemptFormatter.safeText("x".repeat(200), maxLen = 10).length)
    }

    @Test
    fun `format renders stages outcome failure and redacts urls and tokens`() {
        val secretFailure = SourceFailure(
            sourceId = "https://evil.example/x?token=SUPERSECRET1",
            stage = SourceStage.STREAM_RESOLVE,
            code = SourceErrorCode.PARSE_FAILED,
            httpStatus = 502,
            retryAfterMs = 5_000L
        )
        val attempt = report(
            id = "attempt-7-deadbeef",
            outcome = PlaybackAttemptOutcome.FAILED,
            totalDurationMs = 1_070L,
            sourceId = "https://evil.example/x?token=SUPERSECRET1",
            implementation = "http://impl.example/a?token=SUPERSECRET2",
            engine = "engine?token=SUPERSECRET3",
            appVersion = "1.2.3",
            platform = "https://platform.example/p?token=SUPERSECRET4",
            stages = listOf(
                SourceStageResult.passed(SourceStage.ENDPOINT, 50L),
                SourceStageResult.skipped(SourceStage.TITLE_MATCH, 0L),
                SourceStageResult.inconclusive(SourceStage.TRANSLATIONS, 10L),
                SourceStageResult.failed(SourceStage.STREAM_RESOLVE, 900L, secretFailure)
            ),
            failure = secretFailure,
            fallbackAttempted = true,
            fallbackFromSourceId = "http://fallback.example/y?token=SUPERSECRET5"
        )

        val text = PlaybackAttemptFormatter.format(attempt)
        assertTrue(text.contains("attempt-7-deadbeef"))
        assertTrue(text.contains("ENDPOINT OK 50ms"))
        assertTrue(text.contains("TITLE_MATCH SKIP 0ms"))
        assertTrue(text.contains("TRANSLATIONS INCONCLUSIVE 10ms"))
        assertTrue(text.contains("STREAM_RESOLVE FAIL 900ms PARSE_FAILED/HTTP 502/retry 5000ms"))
        assertTrue(text.contains("outcome: FAILED"))
        assertTrue(text.contains("total: 1070 ms"))
        assertTrue(text.contains("failure: STREAM_RESOLVE/PARSE_FAILED HTTP 502 retryAfterMs=5000"))
        assertTrue(text.contains("fallback: yes (from <url>)"))
        assertTrue(text.contains("app: 1.2.3 / <url>"))
        assertTrue(text.contains("engine: engine?<redacted>"))
        assertFalse(text.endsWith("\n"))
        assertFalse(text.contains("http://"))
        assertFalse(text.contains("https://"))
        assertFalse(text.contains("?token="))
        assertFalse(text.contains("SUPERSECRET"))
        assertFalse(text.contains("evil.example"))
        assertFalse(text.contains("impl.example"))
        assertFalse(text.contains("fallback.example"))
        assertFalse(text.contains("platform.example"))

        val empty = report("attempt-8-empty")
        val emptyText = PlaybackAttemptFormatter.format(empty)
        assertTrue(emptyText.contains("stages:\n  (нет)"))
        assertTrue(emptyText.contains("fallback: no"))
        assertFalse(emptyText.contains("failure:"))

        val plain = report(
            id = "attempt-9-plain",
            sourceId = "plain-src",
            fallbackAttempted = true,
            fallbackFromSourceId = "plain-fb"
        )
        val plainText = PlaybackAttemptFormatter.format(plain)
        assertTrue(plainText.contains("source: plain-src"))
        assertTrue(plainText.contains("fallback: yes (from plain-fb)"))
    }

    @Test
    fun `adult source and fallback are masked in format and formatRecent`() {
        val adultReport = report(
            id = "attempt-10-feed",
            outcome = PlaybackAttemptOutcome.FIRST_FRAME,
            totalDurationMs = 500L,
            sourceId = "adult-raw-source-XYZ",
            fallbackAttempted = true,
            fallbackFromSourceId = "adult-raw-fallback-QWE",
            stages = listOf(SourceStageResult.passed(SourceStage.ENDPOINT, 30L)),
            adult = true
        )
        val formatted = PlaybackAttemptFormatter.format(adultReport)
        assertTrue(formatted.contains("18+"))
        assertTrue(formatted.contains("source: 18+"))
        assertTrue(formatted.contains("fallback: yes (from 18+)"))
        assertFalse(formatted.contains("adult-raw-source-XYZ"))
        assertFalse(formatted.contains("adult-raw-fallback-QWE"))

        val recentAdult = PlaybackAttemptFormatter.formatRecent(listOf(adultReport))
        assertTrue(recentAdult.contains("18+"))
        assertTrue(recentAdult.contains("source=18+"))
        assertTrue(recentAdult.contains("fallback=yes(from=18+)"))
        assertFalse(recentAdult.contains("adult-raw-source-XYZ"))
        assertFalse(recentAdult.contains("adult-raw-fallback-QWE"))

        val failure = SourceFailure(
            sourceId = "src-normal",
            stage = SourceStage.SEARCH,
            code = SourceErrorCode.HTTP_RATE_LIMIT,
            httpStatus = 429
        )
        val normalReport = report(
            id = "attempt-11-cafe",
            outcome = PlaybackAttemptOutcome.FAILED,
            totalDurationMs = 300L,
            sourceId = "src-normal",
            implementation = "implA",
            engine = "exo",
            stages = listOf(SourceStageResult.failed(SourceStage.SEARCH, 300L, failure)),
            failure = failure,
            fallbackAttempted = true,
            fallbackFromSourceId = "src-fallback",
            startedAtMs = 1_700_000_000_000L
        )
        val recentNormal = PlaybackAttemptFormatter.formatRecent(listOf(normalReport))
        assertTrue(recentNormal.contains("src-normal"))
        assertTrue(recentNormal.contains("src-fallback"))
        assertTrue(recentNormal.contains("implA/exo"))
        assertTrue(recentNormal.contains("result=FAILED"))
        assertTrue(recentNormal.contains("total=300ms"))
        assertTrue(recentNormal.contains("stages=1"))
        assertTrue(recentNormal.contains("failure=SEARCH/HTTP_RATE_LIMIT/HTTP 429"))
        assertTrue(recentNormal.contains("fallback=yes(from=src-fallback)"))
        assertTrue(recentNormal.contains("attempt-11-cafe"))
        assertTrue(recentNormal.contains(Instant.ofEpochMilli(1_700_000_000_000L).toString()))
    }

    @Test
    fun `formatRecent handles empty list limit and redacts raw urls`() {
        assertEquals("Попыток пока нет", PlaybackAttemptFormatter.formatRecent(emptyList()))
        val first = report("attempt-1")
        val second = report("attempt-2")
        val third = report(
            id = "attempt-3",
            sourceId = "https://evil.example/watch?token=SECRET",
            implementation = "http://impl.example/a?token=SECRET2"
        )
        val two = PlaybackAttemptFormatter.formatRecent(listOf(first, second, third), max = 2)
        assertEquals(2, two.lines().size)
        assertTrue(two.contains("attempt-1"))
        assertTrue(two.contains("attempt-2"))
        assertFalse(two.contains("attempt-3"))
        assertEquals("Попыток пока нет", PlaybackAttemptFormatter.formatRecent(listOf(first), max = 0))
        assertEquals("Попыток пока нет", PlaybackAttemptFormatter.formatRecent(listOf(first), max = -1))

        val redacted = PlaybackAttemptFormatter.formatRecent(listOf(third), max = 5)
        assertTrue(redacted.contains("source=<url>"))
        assertTrue(redacted.contains("impl=<url>/engine"))
        assertFalse(redacted.contains("http://"))
        assertFalse(redacted.contains("https://"))
        assertFalse(redacted.contains("?token="))
        assertFalse(redacted.contains("SECRET"))
        assertFalse(redacted.contains("evil.example"))
    }

    @Test
    fun `formatStats prints counts percent and percentiles`() {
        val failure = SourceFailure("src", SourceStage.STREAM_RESOLVE, SourceErrorCode.UNKNOWN)
        val stats = PlaybackAttemptStats.from(
            listOf(
                report(
                    id = "1",
                    outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                    totalDurationMs = 500L,
                    stages = listOf(SourceStageResult.passed(SourceStage.PLAYER_OPEN, 10L))
                ),
                report(
                    id = "2",
                    outcome = PlaybackAttemptOutcome.FAILED,
                    totalDurationMs = 200L,
                    stages = listOf(
                        SourceStageResult.passed(SourceStage.ENDPOINT, 100L),
                        SourceStageResult.passed(SourceStage.SEARCH, 10L),
                        SourceStageResult.failed(SourceStage.STREAM_RESOLVE, 10L, failure)
                    ),
                    failure = failure
                ),
                report(
                    id = "3",
                    outcome = PlaybackAttemptOutcome.CANCELLED,
                    totalDurationMs = 50L
                )
            )
        )
        val line = PlaybackAttemptFormatter.formatStats(stats)
        assertEquals(
            "статистика: попыток=3 (first-frame=1, fail=1, отмена=1), успех=50.0%, " +
                "resolve p50=120 мс / p95=120 мс, first-frame p50=500 мс / p95=500 мс",
            line
        )

        val emptyLine = PlaybackAttemptFormatter.formatStats(PlaybackAttemptStore.stats())
        assertEquals(
            "статистика: попыток=0 (first-frame=0, fail=0, отмена=0), успех=0.0%, " +
                "resolve p50=— / p95=—, first-frame p50=— / p95=—",
            emptyLine
        )
    }

    @Test
    fun `toJson serializes full report and parses back`() {
        val failure = SourceFailure(
            sourceId = "src",
            stage = SourceStage.STREAM_RESOLVE,
            code = SourceErrorCode.PARSE_FAILED,
            httpStatus = 502,
            retryAfterMs = 5_000L
        )
        val attempt = report(
            id = "attempt-20-json",
            outcome = PlaybackAttemptOutcome.FAILED,
            totalDurationMs = 1_070L,
            sourceId = "src",
            implementation = "impl",
            engine = "exo",
            appVersion = "1.2.3",
            platform = "android",
            stages = listOf(
                SourceStageResult.passed(SourceStage.ENDPOINT, 50L),
                SourceStageResult.failed(SourceStage.STREAM_RESOLVE, 900L, failure)
            ),
            failure = failure,
            fallbackAttempted = true,
            fallbackFromSourceId = "fallback-src",
            startedAtMs = 1_700_000_000_000L
        )
        val json = JSONObject(PlaybackAttemptFormatter.toJson(attempt))
        assertEquals("attempt-20-json", json.getString("attemptId"))
        assertEquals(1_700_000_000_000L, json.getLong("startedAtMs"))
        assertEquals(1_070L, json.getLong("totalDurationMs"))
        assertEquals("src", json.getString("sourceId"))
        assertEquals("impl", json.getString("implementation"))
        assertEquals("exo", json.getString("engine"))
        assertEquals("1.2.3", json.getString("appVersion"))
        assertEquals("android", json.getString("platform"))
        assertEquals("FAILED", json.getString("outcome"))
        assertTrue(json.getBoolean("fallbackAttempted"))
        assertEquals("fallback-src", json.getString("fallbackFromSourceId"))
        assertFalse(json.getBoolean("adult"))

        val failureJson = json.getJSONObject("failure")
        assertEquals("src", failureJson.getString("sourceId"))
        assertEquals("STREAM_RESOLVE", failureJson.getString("stage"))
        assertEquals("PARSE_FAILED", failureJson.getString("code"))
        assertEquals(502, failureJson.getInt("httpStatus"))
        assertEquals(5_000L, failureJson.getLong("retryAfterMs"))

        val stages = json.getJSONArray("stages")
        assertEquals(2, stages.length())
        val passed = stages.getJSONObject(0)
        assertEquals("ENDPOINT", passed.getString("stage"))
        assertEquals("PASSED", passed.getString("status"))
        assertEquals(50L, passed.getLong("durationMs"))
        assertTrue(passed.isNull("failure"))
        val failed = stages.getJSONObject(1)
        assertEquals("STREAM_RESOLVE", failed.getString("stage"))
        assertEquals("FAILED", failed.getString("status"))
        assertEquals(900L, failed.getLong("durationMs"))
        val stageFailure = failed.getJSONObject("failure")
        assertEquals("src", stageFailure.getString("sourceId"))
        assertEquals("PARSE_FAILED", stageFailure.getString("code"))
        assertEquals(502, stageFailure.getInt("httpStatus"))
        assertEquals(5_000L, stageFailure.getLong("retryAfterMs"))

        val noFailure = report(
            id = "attempt-21-json",
            outcome = PlaybackAttemptOutcome.FIRST_FRAME,
            fallbackAttempted = false,
            fallbackFromSourceId = null
        )
        val noFailureJson = JSONObject(PlaybackAttemptFormatter.toJson(noFailure))
        assertTrue(noFailureJson.isNull("failure"))
        assertTrue(noFailureJson.isNull("fallbackFromSourceId"))
        assertFalse(noFailureJson.getBoolean("fallbackAttempted"))
    }

    @Test
    fun `toJson masks adult source ids everywhere`() {
        val adultSource = "adult-secret-source"
        val adultFallback = "adult-secret-fallback"
        val failure = SourceFailure(
            sourceId = adultSource,
            stage = SourceStage.SEARCH,
            code = SourceErrorCode.AUTH_REQUIRED,
            httpStatus = 401
        )
        val attempt = report(
            id = "attempt-30-adult",
            outcome = PlaybackAttemptOutcome.FAILED,
            sourceId = adultSource,
            stages = listOf(SourceStageResult.failed(SourceStage.SEARCH, 100L, failure)),
            failure = failure,
            fallbackAttempted = true,
            fallbackFromSourceId = adultFallback,
            adult = true
        )
        val raw = PlaybackAttemptFormatter.toJson(attempt)
        assertFalse(raw.contains(adultSource))
        assertFalse(raw.contains(adultFallback))
        val json = JSONObject(raw)
        assertTrue(json.getBoolean("adult"))
        assertEquals("18+", json.getString("sourceId"))
        assertEquals("18+", json.getString("fallbackFromSourceId"))
        val failureJson = json.getJSONObject("failure")
        assertEquals("18+", failureJson.getString("sourceId"))
        assertEquals(401, failureJson.getInt("httpStatus"))
        assertTrue(failureJson.isNull("retryAfterMs"))
        assertEquals(
            "18+",
            json.getJSONArray("stages").getJSONObject(0).getJSONObject("failure").getString("sourceId")
        )
    }

    @Test
    fun `toJson and toJsonArray redact urls and handle arrays`() {
        assertEquals("[]", PlaybackAttemptFormatter.toJsonArray(emptyList()))

        val first = report(
            id = "attempt-40-url",
            sourceId = "https://evil.example/x?token=SECRET_JSON",
            implementation = "http://impl.example/a?token=SECRET_IMPL",
            fallbackAttempted = true,
            fallbackFromSourceId = "https://fallback.example/z?token=SECRET_FB"
        )
        val second = report("attempt-41-plain", outcome = PlaybackAttemptOutcome.CANCELLED)
        val singleRaw = PlaybackAttemptFormatter.toJson(first)
        assertFalse(singleRaw.contains("http://"))
        assertFalse(singleRaw.contains("https://"))
        assertFalse(singleRaw.contains("?token="))
        assertFalse(singleRaw.contains("SECRET_JSON"))
        assertFalse(singleRaw.contains("SECRET_IMPL"))
        assertFalse(singleRaw.contains("SECRET_FB"))
        assertFalse(singleRaw.contains("evil.example"))
        val single = JSONObject(singleRaw)
        assertEquals("<url>", single.getString("sourceId"))
        assertEquals("<url>", single.getString("implementation"))
        assertEquals("<url>", single.getString("fallbackFromSourceId"))

        val arrayRaw = PlaybackAttemptFormatter.toJsonArray(listOf(first, second))
        val array = JSONArray(arrayRaw)
        assertEquals(2, array.length())
        assertEquals("attempt-40-url", array.getJSONObject(0).getString("attemptId"))
        assertEquals("attempt-41-plain", array.getJSONObject(1).getString("attemptId"))
        assertEquals("CANCELLED", array.getJSONObject(1).getString("outcome"))
        assertTrue(array.getJSONObject(1).isNull("failure"))
    }

    @Test
    fun `report enforces invariants`() {
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackAttemptReport(
                attemptId = "a",
                startedAtMs = 0L,
                totalDurationMs = -1L,
                sourceId = "src",
                implementation = "impl",
                engine = "exo",
                appVersion = "1.0",
                platform = "android",
                stages = emptyList(),
                outcome = PlaybackAttemptOutcome.FIRST_FRAME
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackAttemptReport(
                attemptId = "a",
                startedAtMs = 0L,
                totalDurationMs = 10L,
                sourceId = "src",
                implementation = "impl",
                engine = "exo",
                appVersion = "1.0",
                platform = "android",
                stages = emptyList(),
                outcome = PlaybackAttemptOutcome.FAILED,
                failure = null
            )
        }
        val failure = SourceFailure("src", SourceStage.SEARCH, SourceErrorCode.UNKNOWN)
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackAttemptReport(
                attemptId = "a",
                startedAtMs = 0L,
                totalDurationMs = 10L,
                sourceId = "src",
                implementation = "impl",
                engine = "exo",
                appVersion = "1.0",
                platform = "android",
                stages = emptyList(),
                outcome = PlaybackAttemptOutcome.FIRST_FRAME,
                failure = failure
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlaybackAttemptReport(
                attemptId = "a",
                startedAtMs = 0L,
                totalDurationMs = 10L,
                sourceId = "src",
                implementation = "impl",
                engine = "exo",
                appVersion = "1.0",
                platform = "android",
                stages = emptyList(),
                outcome = PlaybackAttemptOutcome.CANCELLED,
                failure = failure
            )
        }
        val valid = report(
            id = "a",
            outcome = PlaybackAttemptOutcome.FAILED,
            failure = failure
        )
        assertEquals(failure, valid.failure)
    }

    private fun report(
        id: String,
        outcome: PlaybackAttemptOutcome = PlaybackAttemptOutcome.FIRST_FRAME,
        totalDurationMs: Long = 100L,
        sourceId: String = "src",
        implementation: String = "impl",
        engine: String = "engine",
        appVersion: String = "1.0.0",
        platform: String = "android",
        stages: List<SourceStageResult> = emptyList(),
        failure: SourceFailure? = null,
        fallbackAttempted: Boolean = false,
        fallbackFromSourceId: String? = null,
        adult: Boolean = false,
        startedAtMs: Long = 1_700_000_000_000L
    ): PlaybackAttemptReport = PlaybackAttemptReport(
        attemptId = id,
        startedAtMs = startedAtMs,
        totalDurationMs = totalDurationMs,
        sourceId = sourceId,
        implementation = implementation,
        engine = engine,
        appVersion = appVersion,
        platform = platform,
        stages = stages,
        outcome = outcome,
        failure = failure,
        fallbackAttempted = fallbackAttempted,
        fallbackFromSourceId = fallbackFromSourceId,
        adult = adult
    )
}
