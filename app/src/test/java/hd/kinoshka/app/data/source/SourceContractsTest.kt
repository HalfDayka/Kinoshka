package hd.kinoshka.app.data.source

import com.google.gson.JsonParseException
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant

class SourceContractsTest {

    @Test
    fun `http 401 maps to auth required`() {
        val failure = SourceErrorClassifier.fromHttp("src", SourceStage.SEARCH, 401)
        assertEquals("src", failure.sourceId)
        assertEquals(SourceStage.SEARCH, failure.stage)
        assertEquals(SourceErrorCode.AUTH_REQUIRED, failure.code)
        assertEquals(401, failure.httpStatus)
        assertNull(failure.retryAfterMs)
    }

    @Test
    fun `http 403 maps to access denied unless region context is explicit`() {
        val plain = SourceErrorClassifier.fromHttp("src", SourceStage.ENDPOINT, 403)
        assertEquals(SourceErrorCode.ACCESS_DENIED, plain.code)
        assertEquals(403, plain.httpStatus)

        val region = SourceErrorClassifier.fromHttp(
            "src",
            SourceStage.STREAM_RESOLVE,
            403,
            explicitCode = SourceErrorCode.REGION_RESTRICTED
        )
        assertEquals(SourceErrorCode.REGION_RESTRICTED, region.code)
        assertEquals(403, region.httpStatus)
        assertEquals(SourceStage.STREAM_RESOLVE, region.stage)
    }

    @Test
    fun `http 429 parses retry after seconds`() {
        val failure = SourceErrorClassifier.fromHttp(
            "src",
            SourceStage.SEARCH,
            429,
            retryAfterHeader = "120"
        )
        assertEquals(SourceErrorCode.HTTP_RATE_LIMIT, failure.code)
        assertEquals(429, failure.httpStatus)
        assertEquals(120_000L, failure.retryAfterMs)
    }

    @Test
    fun `http 429 ignores garbage retry after`() {
        val garbage = listOf(
            "soon",
            "-5",
            "+5",
            "1.5",
            "",
            "   ",
            "99999999999999999999999999"
        )
        for (value in garbage) {
            val failure = SourceErrorClassifier.fromHttp(
                "src",
                SourceStage.SEARCH,
                429,
                retryAfterHeader = value
            )
            assertEquals(SourceErrorCode.HTTP_RATE_LIMIT, failure.code)
            assertNull("retry-after '$value' must be ignored", failure.retryAfterMs)
        }
    }

    @Test
    fun `retry after supports http date and rejects invalid dates`() {
        val now = Instant.parse("2015-10-21T07:27:00Z")
        assertEquals(
            60_000L,
            SourceErrorClassifier.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT", now)
        )
        assertEquals(
            0L,
            SourceErrorClassifier.parseRetryAfterMs("Wed, 21 Oct 2015 07:00:00 GMT", now)
        )
        assertNull(SourceErrorClassifier.parseRetryAfterMs("Wed, 99 Oct 2015 07:28:00 GMT", now))
        assertNull(SourceErrorClassifier.parseRetryAfterMs(null, now))
        assertEquals(0L, SourceErrorClassifier.parseRetryAfterMs("0", now))
    }

    @Test
    fun `http 5xx maps to server error and 404 stays unknown with status`() {
        val server = SourceErrorClassifier.fromHttp("src", SourceStage.ENDPOINT, 503)
        assertEquals(SourceErrorCode.HTTP_SERVER_ERROR, server.code)
        assertEquals(503, server.httpStatus)

        val notFound = SourceErrorClassifier.fromHttp("src", SourceStage.SEARCH, 404)
        assertEquals(SourceErrorCode.UNKNOWN, notFound.code)
        assertEquals(404, notFound.httpStatus)

        val otherClientError = SourceErrorClassifier.fromHttp("src", SourceStage.SEARCH, 418)
        assertEquals(SourceErrorCode.UNKNOWN, otherClientError.code)
        assertEquals(418, otherClientError.httpStatus)
    }

    @Test
    fun `network exceptions map to specific codes`() {
        assertEquals(
            SourceErrorCode.DNS_FAILURE,
            classify(UnknownHostException("api.invalid")).code
        )
        assertEquals(
            SourceErrorCode.NETWORK_UNAVAILABLE,
            classify(ConnectException("refused")).code
        )
        assertEquals(
            SourceErrorCode.NETWORK_UNAVAILABLE,
            classify(NoRouteToHostException("no route")).code
        )
        assertEquals(
            SourceErrorCode.NETWORK_UNAVAILABLE,
            classify(IOException("broken pipe")).code
        )
    }

    @Test
    fun `socket timeouts split into read and connect`() {
        assertEquals(
            SourceErrorCode.READ_TIMEOUT,
            classify(SocketTimeoutException("Read timed out")).code
        )
        assertEquals(
            SourceErrorCode.READ_TIMEOUT,
            classify(SocketTimeoutException("timeout чтения")).code
        )
        assertEquals(
            SourceErrorCode.CONNECTION_TIMEOUT,
            classify(SocketTimeoutException("Connect timed out")).code
        )
        assertEquals(
            SourceErrorCode.CONNECTION_TIMEOUT,
            classify(SocketTimeoutException()).code
        )
    }

    @Test
    fun `wrapped causes are classified`() {
        val wrappedDns = IOException("request failed", UnknownHostException("api.invalid"))
        assertEquals(SourceErrorCode.DNS_FAILURE, classify(wrappedDns).code)

        val wrappedIo = RuntimeException("wrapper", IOException("reset"))
        assertEquals(SourceErrorCode.NETWORK_UNAVAILABLE, classify(wrappedIo).code)
    }

    @Test
    fun `json exceptions map to parse failed`() {
        assertEquals(
            SourceErrorCode.PARSE_FAILED,
            classify(JSONException("bad json")).code
        )
        assertEquals(
            SourceErrorCode.PARSE_FAILED,
            SourceErrorClassifier.fromThrowable(
                "src",
                SourceStage.MANIFEST,
                JsonParseException("bad json")
            ).code
        )
        assertEquals(
            SourceErrorCode.UNKNOWN,
            classify(IllegalStateException("boom")).code
        )
    }

    @Test
    fun `explicit code gives caller context`() {
        val titleMissing = SourceErrorClassifier.fromThrowable(
            "src",
            SourceStage.TITLE_MATCH,
            IllegalStateException("no match"),
            explicitCode = SourceErrorCode.TITLE_NOT_FOUND
        )
        assertEquals(SourceErrorCode.TITLE_NOT_FOUND, titleMissing.code)
        assertEquals(SourceStage.TITLE_MATCH, titleMissing.stage)

        val player = SourceErrorClassifier.fromThrowable(
            "src",
            SourceStage.PLAYER_OPEN,
            RuntimeException("codec"),
            explicitCode = SourceErrorCode.PLAYER_OPEN_FAILED
        )
        assertEquals(SourceErrorCode.PLAYER_OPEN_FAILED, player.code)

        val manifest = SourceErrorClassifier.fromHttp(
            "src",
            SourceStage.MANIFEST,
            200,
            explicitCode = SourceErrorCode.INVALID_MANIFEST
        )
        assertEquals(SourceErrorCode.INVALID_MANIFEST, manifest.code)
        assertEquals(200, manifest.httpStatus)
    }

    @Test
    fun `cancellation exception is never converted to source failure`() {
        val cancel = CancellationException("cancelled")
        val thrown = assertThrows(CancellationException::class.java) {
            SourceErrorClassifier.fromThrowable("src", SourceStage.SEARCH, cancel)
        }
        assertTrue(thrown === cancel)

        assertThrows(CancellationException::class.java) {
            SourceErrorClassifier.fromThrowable(
                "src",
                SourceStage.SEARCH,
                RuntimeException("wrapper", CancellationException("cancelled")),
                explicitCode = SourceErrorCode.UNKNOWN
            )
        }
    }

    @Test
    fun `stage result factories produce consistent statuses`() {
        val passed = SourceStageResult.passed(SourceStage.ENDPOINT, 42L)
        assertEquals(SourceStageStatus.PASSED, passed.status)
        assertEquals(42L, passed.durationMs)
        assertNull(passed.failure)

        val skipped = SourceStageResult.skipped(SourceStage.TRANSLATIONS)
        assertEquals(SourceStageStatus.SKIPPED, skipped.status)
        assertEquals(0L, skipped.durationMs)
        assertNull(skipped.failure)

        val failure = SourceFailure(
            sourceId = "src",
            stage = SourceStage.SEARCH,
            code = SourceErrorCode.HTTP_RATE_LIMIT,
            httpStatus = 429,
            retryAfterMs = 60_000L
        )
        val failed = SourceStageResult.failed(SourceStage.SEARCH, 150L, failure)
        assertEquals(SourceStageStatus.FAILED, failed.status)
        assertEquals(150L, failed.durationMs)
        assertEquals(failure, failed.failure)

        val inconclusive = SourceStageResult.inconclusive(SourceStage.TITLE_MATCH, 10L)
        assertEquals(SourceStageStatus.INCONCLUSIVE, inconclusive.status)
        assertNull(inconclusive.failure)

        val inconclusiveWithFailure = SourceStageResult.inconclusive(
            SourceStage.TITLE_MATCH,
            10L,
            SourceFailure("src", SourceStage.TITLE_MATCH, SourceErrorCode.UNKNOWN)
        )
        assertNotNull(inconclusiveWithFailure.failure)
    }

    @Test
    fun `stage result enforces invariants`() {
        assertThrows(IllegalArgumentException::class.java) {
            SourceStageResult(SourceStage.SEARCH, SourceStageStatus.FAILED, 10L)
        }
        val failure = SourceFailure("src", SourceStage.SEARCH, SourceErrorCode.UNKNOWN)
        assertThrows(IllegalArgumentException::class.java) {
            SourceStageResult(SourceStage.SEARCH, SourceStageStatus.PASSED, 10L, failure)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceStageResult(SourceStage.SEARCH, SourceStageStatus.SKIPPED, 10L, failure)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceStageResult(SourceStage.SEARCH, SourceStageStatus.PASSED, -1L)
        }
        val otherStageFailure = SourceFailure("src", SourceStage.ENDPOINT, SourceErrorCode.UNKNOWN)
        assertThrows(IllegalArgumentException::class.java) {
            SourceStageResult(SourceStage.SEARCH, SourceStageStatus.FAILED, 10L, otherStageFailure)
        }
    }

    private fun classify(error: Throwable): SourceFailure =
        SourceErrorClassifier.fromThrowable("src", SourceStage.ENDPOINT, error)
}
