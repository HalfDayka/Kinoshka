package hd.kinoshka.app.data.diagnostics

import hd.kinoshka.app.data.source.CustomSource
import hd.kinoshka.app.data.source.PlaybackSources
import hd.kinoshka.app.data.source.SourceCategory
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.UnknownHostException

class PlaybackAttemptRuntimeTest {

    private var previousCustomInfos: List<hd.kinoshka.app.data.source.PlaybackSourceInfo> = emptyList()

    @Before
    fun setUp() {
        previousCustomInfos = PlaybackSources.customSourceInfos
        PlaybackSources.setCustomSourceInfos(emptyList())
        PlaybackAttemptRuntime.resetForTests()
        PlaybackAttemptRuntime.configure("1.2.1-beta.31", "Android 14 (SDK 34)")
        PlaybackAttemptStore.clear()
        PlaybackAttemptStore.setCapacity(PlaybackAttemptStore.DEFAULT_CAPACITY)
    }

    @After
    fun tearDown() {
        PlaybackAttemptRuntime.resetForTests()
        PlaybackAttemptStore.clear()
        PlaybackAttemptStore.setCapacity(PlaybackAttemptStore.DEFAULT_CAPACITY)
        PlaybackSources.setCustomSourceInfos(previousCustomInfos)
    }

    @Test
    fun `configure and start fill app version platform implementation and adult`() {
        val movie = PlaybackAttemptRuntime.start("kodik").finish(PlaybackAttemptOutcome.FIRST_FRAME)
        assertEquals("KODIK", movie.sourceId)
        assertEquals("Rust", movie.implementation)
        assertEquals("MPV", movie.engine)
        assertEquals("1.2.1-beta.31", movie.appVersion)
        assertEquals("Android 14 (SDK 34)", movie.platform)
        assertFalse(movie.adult)

        val adult = PlaybackAttemptRuntime.start("hentai_hentflix").finish(PlaybackAttemptOutcome.FIRST_FRAME)
        assertEquals("HENTAI_HENTFLIX", adult.sourceId)
        assertEquals("Kotlin", adult.implementation)
        assertTrue(adult.adult)

        PlaybackAttemptRuntime.resetForTests()
        val defaults = PlaybackAttemptRuntime.start("RUTUBE").finish(PlaybackAttemptOutcome.FIRST_FRAME)
        assertEquals("unknown", defaults.appVersion)
        assertEquals("unknown", defaults.platform)
        assertEquals("Kotlin", defaults.implementation)
    }

    @Test
    fun `implementationFor maps built-in and custom sources`() {
        assertEquals("Rust", PlaybackAttemptRuntime.implementationFor("KODIK"))
        assertEquals("Rust", PlaybackAttemptRuntime.implementationFor("hdrezka"))
        assertEquals("Kotlin", PlaybackAttemptRuntime.implementationFor("RUTUBE"))
        assertEquals("Kotlin", PlaybackAttemptRuntime.implementationFor("ANILIB"))
        assertEquals("Kotlin", PlaybackAttemptRuntime.implementationFor("HENTAI_HENTFLIX"))
        assertEquals("Custom", PlaybackAttemptRuntime.implementationFor("CUSTOM_MY_SOURCE"))
        assertEquals("Custom", PlaybackAttemptRuntime.implementationFor("CUSTOM"))
        assertEquals("Kotlin", PlaybackAttemptRuntime.implementationFor("SOMETHING_UNKNOWN"))
    }

    @Test
    fun `isAdultSource handles adult hentai custom and unknown sources`() {
        assertTrue(PlaybackAttemptRuntime.isAdultSource("HENTAI_HENTFLIX"))
        assertTrue(PlaybackAttemptRuntime.isAdultSource("hentai_hentflix"))
        assertTrue(PlaybackAttemptRuntime.isAdultSource("SMARTHARD"))
        assertFalse(PlaybackAttemptRuntime.isAdultSource("KODIK"))
        assertFalse(PlaybackAttemptRuntime.isAdultSource(""))
        assertFalse(PlaybackAttemptRuntime.isAdultSource("SOMETHING_UNKNOWN"))

        PlaybackSources.setCustomSourceInfos(
            listOf(
                PlaybackSources.customInfo(
                    CustomSource(
                        id = "CUSTOM_ADULT",
                        name = "Adult custom",
                        urlTemplate = "https://example.invalid/embed/{kp}",
                        categories = setOf(SourceCategory.ADULT)
                    )
                ),
                PlaybackSources.customInfo(
                    CustomSource(
                        id = "CUSTOM_FILMS",
                        name = "Films custom",
                        urlTemplate = "https://example.invalid/embed/{kp}",
                        categories = setOf(SourceCategory.FILMS)
                    )
                )
            )
        )
        assertTrue(PlaybackAttemptRuntime.isAdultSource("custom_adult"))
        assertFalse(PlaybackAttemptRuntime.isAdultSource("custom_films"))
        assertEquals("Custom", PlaybackAttemptRuntime.implementationFor("CUSTOM_ADULT"))
    }

    @Test
    fun `handoff consume returns fresh matching session once`() {
        val session = PlaybackAttemptRuntime.start("KODIK")
        PlaybackAttemptRuntime.handoff(session)

        assertSame(session, PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "kodik"))
        assertNull(PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "KODIK"))
    }

    @Test
    fun `handoff consume rejects expired session and clears pending`() {
        val session = PlaybackAttemptRuntime.start("KODIK")
        PlaybackAttemptRuntime.handoff(session)

        assertNull(PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "KODIK", maxAgeMs = -1L))
        assertNull(PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "KODIK"))
        assertTrue(PlaybackAttemptStore.all().isEmpty())
    }

    @Test
    fun `handoff consume mismatch returns null and leaves pending for matching launch`() {
        val session = PlaybackAttemptRuntime.start("KODIK")
        PlaybackAttemptRuntime.handoff(session)

        assertNull(PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "TURBO"))
        assertSame(session, PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "KODIK"))
        assertNull(PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "KODIK"))
    }

    @Test
    fun `handoff consume allows custom id and display name equivalence`() {
        PlaybackSources.setCustomSourceInfos(
            listOf(
                PlaybackSources.customInfo(
                    CustomSource(
                        id = "CUSTOM_MY_SOURCE",
                        name = "My Source",
                        urlTemplate = "https://example.invalid/embed/{kp}"
                    )
                )
            )
        )
        val session = PlaybackAttemptRuntime.start("CUSTOM_MY_SOURCE")
        PlaybackAttemptRuntime.handoff(session)

        assertSame(session, PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "My Source"))
    }

    @Test
    fun `handoff overwrites previous pending session without recording it`() {
        val first = PlaybackAttemptRuntime.start("KODIK")
        val second = PlaybackAttemptRuntime.start("TURBO")
        PlaybackAttemptRuntime.handoff(first)
        PlaybackAttemptRuntime.handoff(second)

        assertSame(second, PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "TURBO"))
        assertNull(PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "KODIK"))
        assertTrue(PlaybackAttemptStore.all().isEmpty())
    }

    @Test
    fun `handoff ignores already finished session`() {
        val finished = PlaybackAttemptRuntime.start("KODIK")
        finished.finish(PlaybackAttemptOutcome.FIRST_FRAME)
        PlaybackAttemptRuntime.handoff(finished)

        assertNull(PlaybackAttemptRuntime.consumeHandoff(expectedSourceId = "KODIK"))
    }

    @Test
    fun `finishActive records once and is idempotent`() {
        val session = PlaybackAttemptRuntime.start("KODIK")
        PlaybackAttemptRuntime.setActive(session)
        assertSame(session, PlaybackAttemptRuntime.active())

        val report = PlaybackAttemptRuntime.finishActive(PlaybackAttemptOutcome.FIRST_FRAME)
        assertNotNull(report)
        assertEquals(PlaybackAttemptOutcome.FIRST_FRAME, report!!.outcome)
        assertNull(PlaybackAttemptRuntime.active())
        assertNull(PlaybackAttemptRuntime.finishActive(PlaybackAttemptOutcome.FIRST_FRAME))

        val duplicate = session.finish(
            PlaybackAttemptOutcome.FAILED,
            SourceFailure("KODIK", SourceStage.PLAYER_OPEN, SourceErrorCode.PLAYER_OPEN_FAILED)
        )
        assertSame(report, duplicate)
        assertEquals(PlaybackAttemptOutcome.FIRST_FRAME, duplicate.outcome)
        assertEquals(1, PlaybackAttemptStore.all().size)
    }

    @Test
    fun `finishActive failed can pick failure from last failed stage`() {
        val session = PlaybackAttemptRuntime.start("KODIK")
        session.stage(
            SourceStageResult.failed(
                SourceStage.STREAM_RESOLVE,
                15L,
                SourceFailure("KODIK", SourceStage.STREAM_RESOLVE, SourceErrorCode.STREAM_UNAVAILABLE)
            )
        )
        PlaybackAttemptRuntime.setActive(session)

        val report = PlaybackAttemptRuntime.finishActive(PlaybackAttemptOutcome.FAILED)
        assertNotNull(report)
        assertEquals(PlaybackAttemptOutcome.FAILED, report!!.outcome)
        assertEquals(SourceErrorCode.STREAM_UNAVAILABLE, report.failure?.code)
        assertNull(PlaybackAttemptRuntime.active())
    }

    @Test
    fun `cancelActive records cancelled once and is safe when empty or finished`() {
        PlaybackAttemptRuntime.cancelActive()
        assertTrue(PlaybackAttemptStore.all().isEmpty())

        val session = PlaybackAttemptRuntime.start("KODIK")
        PlaybackAttemptRuntime.setActive(session)
        PlaybackAttemptRuntime.cancelActive()
        PlaybackAttemptRuntime.cancelActive()
        assertNull(PlaybackAttemptRuntime.active())
        assertEquals(1, PlaybackAttemptStore.all().size)
        assertEquals(PlaybackAttemptOutcome.CANCELLED, PlaybackAttemptStore.last()?.outcome)

        val finished = PlaybackAttemptRuntime.start("TURBO")
        PlaybackAttemptRuntime.setActive(finished)
        val direct = finished.finish(PlaybackAttemptOutcome.FIRST_FRAME)
        PlaybackAttemptRuntime.cancelActive()
        assertNull(PlaybackAttemptRuntime.active())
        assertEquals(2, PlaybackAttemptStore.all().size)
        assertEquals(PlaybackAttemptOutcome.FIRST_FRAME, PlaybackAttemptStore.last()?.outcome)
        assertSame(direct, finished.finish(PlaybackAttemptOutcome.CANCELLED))
    }

    @Test
    fun `setActive replaces previous unfinished session as cancelled`() {
        val old = PlaybackAttemptRuntime.start("KODIK")
        PlaybackAttemptRuntime.setActive(old)
        val replacement = PlaybackAttemptRuntime.start("TURBO")
        PlaybackAttemptRuntime.setActive(replacement)

        assertTrue(old.isFinished)
        assertSame(replacement, PlaybackAttemptRuntime.active())
        val reports = PlaybackAttemptStore.all()
        assertEquals(1, reports.size)
        assertEquals(old.attemptId, reports.single().attemptId)
        assertEquals(PlaybackAttemptOutcome.CANCELLED, reports.single().outcome)

        PlaybackAttemptRuntime.finishActive(PlaybackAttemptOutcome.FIRST_FRAME)
        val afterFinish = PlaybackAttemptStore.all()
        assertEquals(2, afterFinish.size)
        assertEquals(replacement.attemptId, afterFinish[1].attemptId)
        assertEquals(PlaybackAttemptOutcome.FIRST_FRAME, afterFinish[1].outcome)
    }

    @Test
    fun `setActive same session is no-op and clearActive does not record`() {
        val session = PlaybackAttemptRuntime.start("KODIK")
        PlaybackAttemptRuntime.setActive(session)
        PlaybackAttemptRuntime.setActive(session)
        assertFalse(session.isFinished)
        assertSame(session, PlaybackAttemptRuntime.active())

        PlaybackAttemptRuntime.clearActive()
        assertNull(PlaybackAttemptRuntime.active())
        assertFalse(session.isFinished)
        assertTrue(PlaybackAttemptStore.all().isEmpty())
    }

    @Test
    fun `failureFor classifies throwables and propagates cancellation`() {
        val failure = PlaybackAttemptRuntime.failureFor(
            "kodik",
            SourceStage.STREAM_RESOLVE,
            UnknownHostException("no dns")
        )
        assertEquals("KODIK", failure.sourceId)
        assertEquals(SourceStage.STREAM_RESOLVE, failure.stage)
        assertEquals(SourceErrorCode.DNS_FAILURE, failure.code)

        assertThrows(CancellationException::class.java) {
            PlaybackAttemptRuntime.failureFor(
                "KODIK",
                SourceStage.STREAM_RESOLVE,
                CancellationException("cancelled")
            )
        }
    }

    @Test
    fun `failureForCode canonicalizes source and preserves metadata`() {
        val failure = PlaybackAttemptRuntime.failureForCode(
            sourceId = "hentai_hentflix",
            stage = SourceStage.PLAYER_OPEN,
            code = SourceErrorCode.PLAYER_OPEN_FAILED,
            httpStatus = 403,
            retryAfterMs = 1500L
        )
        assertEquals("HENTAI_HENTFLIX", failure.sourceId)
        assertEquals(SourceStage.PLAYER_OPEN, failure.stage)
        assertEquals(SourceErrorCode.PLAYER_OPEN_FAILED, failure.code)
        assertEquals(403, failure.httpStatus)
        assertEquals(1500L, failure.retryAfterMs)
        assertTrue(PlaybackAttemptRuntime.isAdultSource(failure.sourceId))
    }
}
