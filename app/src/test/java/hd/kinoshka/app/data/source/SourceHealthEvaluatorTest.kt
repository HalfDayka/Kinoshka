package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHealthEvaluatorTest {

    private fun passed(stage: SourceStage, durationMs: Long = 10L) =
        SourceStageResult.passed(stage, durationMs)

    private fun failed(
        sourceId: String,
        stage: SourceStage,
        code: SourceErrorCode,
        durationMs: Long = 10L,
        httpStatus: Int? = null
    ) = SourceStageResult.failed(
        stage,
        durationMs,
        SourceFailure(sourceId, stage, code, httpStatus)
    )

    private fun skipped(stage: SourceStage) = SourceStageResult.skipped(stage)

    private fun inconclusive(
        sourceId: String,
        stage: SourceStage,
        code: SourceErrorCode? = null,
        durationMs: Long = 10L
    ) = SourceStageResult.inconclusive(
        stage,
        durationMs,
        code?.let { SourceFailure(sourceId, stage, it) }
    )

    private fun catalogPassed(id: String = "TEST"): List<SourceStageResult> = listOf(
        passed(SourceStage.ENDPOINT),
        passed(SourceStage.SEARCH),
        passed(SourceStage.TITLE_MATCH),
        passed(SourceStage.TRANSLATIONS),
        passed(SourceStage.EPISODES)
    )

    @Test
    fun `all applicable stages passed is healthy`() {
        val stages = catalogPassed()
        assertEquals(SourceHealthStatus.HEALTHY, SourceHealthEvaluator.evaluate(stages))

        val health = SourceHealthEvaluator.fromStages(
            id = "TEST",
            stages = stages,
            latencyMs = 120,
            nowMs = 1_000L
        )
        assertTrue(health.ok)
        assertEquals(SourceHealthStatus.HEALTHY, health.status)
        assertEquals("OK: каталог и озвучки", health.message)
        assertEquals(1_000L, health.lastCheckedAtMs)
        assertEquals(1_000L, health.lastSuccessAtMs)
        assertFalse(health.deep)
        assertFalse(health.isProblem)
    }

    @Test
    fun `skipped stages are allowed for healthy`() {
        val stages = listOf(
            passed(SourceStage.ENDPOINT),
            passed(SourceStage.SEARCH),
            skipped(SourceStage.TITLE_MATCH),
            skipped(SourceStage.TRANSLATIONS),
            skipped(SourceStage.EPISODES),
            skipped(SourceStage.STREAM_RESOLVE),
            skipped(SourceStage.MANIFEST)
        )
        assertEquals(SourceHealthStatus.HEALTHY, SourceHealthEvaluator.evaluate(stages))
    }

    @Test
    fun `catalog ok but stream failed is degraded`() {
        val stages = catalogPassed() + failed(
            "TEST",
            SourceStage.STREAM_RESOLVE,
            SourceErrorCode.STREAM_UNAVAILABLE
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(stages))

        val health = SourceHealthEvaluator.fromStages("TEST", stages, latencyMs = 50, deep = true)
        assertTrue(health.ok)
        assertEquals(SourceHealthStatus.DEGRADED, health.status)
        assertTrue(health.isProblem)
        assertTrue(health.message.startsWith("Частично: поиск OK, получение потока"))
        assertTrue(health.message.contains("поток недоступен"))
    }

    @Test
    fun `parse failed on late stream stage is degraded`() {
        val stages = catalogPassed() + failed(
            "TEST",
            SourceStage.MANIFEST,
            SourceErrorCode.PARSE_FAILED
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(stages))
    }

    @Test
    fun `endpoint network failures are unavailable`() {
        val cases = mapOf(
            SourceErrorCode.CONNECTION_TIMEOUT to "Недоступен: таймаут сети",
            SourceErrorCode.READ_TIMEOUT to "Недоступен: таймаут сети",
            SourceErrorCode.NETWORK_UNAVAILABLE to "Недоступен: сеть недоступна",
            SourceErrorCode.DNS_FAILURE to "Недоступен: DNS не отвечает"
        )
        for ((code, expectedMessage) in cases) {
            val stages = listOf(failed("TEST", SourceStage.ENDPOINT, code))
            assertEquals(SourceHealthStatus.UNAVAILABLE, SourceHealthEvaluator.evaluate(stages))
            val health = SourceHealthEvaluator.fromStages("TEST", stages, latencyMs = 10)
            assertFalse(health.ok)
            assertEquals(SourceHealthStatus.UNAVAILABLE, health.status)
            assertEquals(expectedMessage, health.message)
        }
    }

    @Test
    fun `endpoint http server error and search failure are unavailable`() {
        val endpoint500 = listOf(
            failed("TEST", SourceStage.ENDPOINT, SourceErrorCode.HTTP_SERVER_ERROR, httpStatus = 500)
        )
        assertEquals(SourceHealthStatus.UNAVAILABLE, SourceHealthEvaluator.evaluate(endpoint500))
        assertEquals(
            "Недоступен: ошибка сервера",
            SourceHealthEvaluator.messageFor(SourceHealthStatus.UNAVAILABLE, endpoint500)
        )

        val searchFailed = listOf(
            passed(SourceStage.ENDPOINT),
            failed("TEST", SourceStage.SEARCH, SourceErrorCode.HTTP_SERVER_ERROR, httpStatus = 503)
        )
        assertEquals(SourceHealthStatus.UNAVAILABLE, SourceHealthEvaluator.evaluate(searchFailed))
    }

    @Test
    fun `auth required wins over other failures`() {
        val stages = listOf(
            failed("TEST", SourceStage.ENDPOINT, SourceErrorCode.CONNECTION_TIMEOUT),
            failed("TEST", SourceStage.SEARCH, SourceErrorCode.AUTH_REQUIRED, httpStatus = 401)
        )
        assertEquals(SourceHealthStatus.AUTH_REQUIRED, SourceHealthEvaluator.evaluate(stages))
        assertEquals(
            "Требуется авторизация",
            SourceHealthEvaluator.messageFor(SourceHealthStatus.AUTH_REQUIRED, stages)
        )
    }

    @Test
    fun `explicit region restriction is region restricted`() {
        val stages = catalogPassed() + failed(
            "TEST",
            SourceStage.STREAM_RESOLVE,
            SourceErrorCode.REGION_RESTRICTED,
            httpStatus = 403
        )
        assertEquals(SourceHealthStatus.REGION_RESTRICTED, SourceHealthEvaluator.evaluate(stages))
        val message = SourceHealthEvaluator.messageFor(SourceHealthStatus.REGION_RESTRICTED, stages)
        assertTrue(message.contains("Регион"))
    }

    @Test
    fun `format change and invalid manifest are incompatible`() {
        val formatChanged = listOf(
            passed(SourceStage.ENDPOINT),
            failed("TEST", SourceStage.SEARCH, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
        )
        assertEquals(SourceHealthStatus.INCOMPATIBLE, SourceHealthEvaluator.evaluate(formatChanged))
        val formatMessage = SourceHealthEvaluator.messageFor(
            SourceHealthStatus.INCOMPATIBLE,
            formatChanged
        )
        assertTrue(formatMessage.contains("Требуется обновление"))

        val invalidManifest = catalogPassed() + failed(
            "TEST",
            SourceStage.MANIFEST,
            SourceErrorCode.INVALID_MANIFEST
        )
        assertEquals(SourceHealthStatus.INCOMPATIBLE, SourceHealthEvaluator.evaluate(invalidManifest))
        val manifestMessage = SourceHealthEvaluator.messageFor(
            SourceHealthStatus.INCOMPATIBLE,
            invalidManifest
        )
        assertTrue(manifestMessage.contains("Требуется обновление"))

        val parseFailedCatalog = listOf(
            passed(SourceStage.ENDPOINT),
            failed("TEST", SourceStage.SEARCH, SourceErrorCode.PARSE_FAILED)
        )
        assertEquals(SourceHealthStatus.INCOMPATIBLE, SourceHealthEvaluator.evaluate(parseFailedCatalog))
    }

    @Test
    fun `only inconclusive data is unknown not red`() {
        val onlyInconclusive = listOf(
            passed(SourceStage.ENDPOINT),
            inconclusive("TEST", SourceStage.SEARCH)
        )
        assertEquals(SourceHealthStatus.UNKNOWN, SourceHealthEvaluator.evaluate(onlyInconclusive))
        val health = SourceHealthEvaluator.fromStages("TEST", onlyInconclusive, latencyMs = 5)
        assertFalse(health.ok)
        assertEquals(SourceHealthStatus.UNKNOWN, health.status)
        assertFalse(health.isProblem)
        assertEquals("Не проверено: недостаточно данных", health.message)
    }

    @Test
    fun `missing probe title is unknown with clear message`() {
        val stages = listOf(
            passed(SourceStage.ENDPOINT),
            passed(SourceStage.SEARCH),
            inconclusive(
                "TEST",
                SourceStage.TITLE_MATCH,
                SourceErrorCode.TITLE_NOT_FOUND
            ),
            skipped(SourceStage.TRANSLATIONS),
            skipped(SourceStage.EPISODES)
        )
        assertEquals(SourceHealthStatus.UNKNOWN, SourceHealthEvaluator.evaluate(stages))
        val message = SourceHealthEvaluator.messageFor(SourceHealthStatus.UNKNOWN, stages)
        assertEquals("Не проверено: проверочный тайтл не найден", message)
    }

    @Test
    fun `empty stages and only skipped are unknown`() {
        assertEquals(SourceHealthStatus.UNKNOWN, SourceHealthEvaluator.evaluate(emptyList()))
        assertEquals(
            "Не проверено: нет данных",
            SourceHealthEvaluator.messageFor(SourceHealthStatus.UNKNOWN, emptyList())
        )
        val onlySkipped = listOf(
            skipped(SourceStage.ENDPOINT),
            skipped(SourceStage.SEARCH)
        )
        assertEquals(SourceHealthStatus.UNKNOWN, SourceHealthEvaluator.evaluate(onlySkipped))
    }

    @Test
    fun `http 200 empty or changed response is never healthy`() {
        val emptyResponse = listOf(
            passed(SourceStage.ENDPOINT),
            inconclusive("TEST", SourceStage.SEARCH)
        )
        val changedResponse = listOf(
            passed(SourceStage.ENDPOINT),
            failed("TEST", SourceStage.SEARCH, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
        )
        assertEquals(SourceHealthStatus.UNKNOWN, SourceHealthEvaluator.evaluate(emptyResponse))
        assertEquals(SourceHealthStatus.INCOMPATIBLE, SourceHealthEvaluator.evaluate(changedResponse))
        assertTrue(SourceHealthEvaluator.evaluate(emptyResponse) != SourceHealthStatus.HEALTHY)
        assertTrue(SourceHealthEvaluator.evaluate(changedResponse) != SourceHealthStatus.HEALTHY)
    }

    @Test
    fun `legacy probe maps ok to healthy and fail to unavailable`() {
        val ok = SourceHealthEvaluator.legacy(
            id = "LEGACY",
            ok = true,
            latencyMs = 42,
            message = "OK: API отвечает",
            nowMs = 2_000L
        )
        assertEquals(SourceHealthStatus.HEALTHY, ok.status)
        assertTrue(ok.ok)
        assertEquals(1, ok.stages.size)
        assertEquals(SourceStage.ENDPOINT, ok.stages.single().stage)
        assertEquals(SourceStageStatus.PASSED, ok.stages.single().status)
        assertEquals(2_000L, ok.lastCheckedAtMs)
        assertEquals(2_000L, ok.lastSuccessAtMs)
        assertNull(ok.stages.single().failure)

        val fail = SourceHealthEvaluator.legacy(
            id = "LEGACY",
            ok = false,
            latencyMs = 43,
            message = "Хост не отвечает",
            nowMs = 2_100L,
            lastSuccessAtMs = 1_000L,
            errorCode = SourceErrorCode.CONNECTION_TIMEOUT
        )
        assertEquals(SourceHealthStatus.UNAVAILABLE, fail.status)
        assertFalse(fail.ok)
        assertEquals(1, fail.stages.size)
        assertEquals(SourceStage.ENDPOINT, fail.stages.single().stage)
        assertEquals(SourceStageStatus.FAILED, fail.stages.single().status)
        assertEquals(SourceErrorCode.CONNECTION_TIMEOUT, fail.stages.single().failure?.code)
        assertEquals(2_100L, fail.lastCheckedAtMs)
        assertEquals(1_000L, fail.lastSuccessAtMs)
    }

    @Test
    fun `legacy constructor defaults stay consistent`() {
        val ok = SourceHealth(id = "A", ok = true, latencyMs = 1, message = "OK")
        assertEquals(SourceHealthStatus.HEALTHY, ok.status)
        assertTrue(ok.ok)
        assertTrue(ok.stages.isEmpty())
        assertEquals(0L, ok.lastCheckedAtMs)
        assertNull(ok.lastSuccessAtMs)
        assertFalse(ok.deep)

        val fail = SourceHealth(id = "B", ok = false, latencyMs = 1, message = "Fail")
        assertEquals(SourceHealthStatus.UNAVAILABLE, fail.status)
        assertFalse(fail.ok)
        assertTrue(fail.isProblem)
    }

    @Test
    fun `messages never contain urls or tokens`() {
        val representative = listOf(
            SourceHealthStatus.HEALTHY to catalogPassed(),
            SourceHealthStatus.DEGRADED to (catalogPassed() + failed(
                "TEST",
                SourceStage.STREAM_RESOLVE,
                SourceErrorCode.STREAM_UNAVAILABLE
            )),
            SourceHealthStatus.UNAVAILABLE to listOf(
                failed("TEST", SourceStage.ENDPOINT, SourceErrorCode.CONNECTION_TIMEOUT)
            ),
            SourceHealthStatus.REGION_RESTRICTED to listOf(
                failed("TEST", SourceStage.ENDPOINT, SourceErrorCode.REGION_RESTRICTED)
            ),
            SourceHealthStatus.AUTH_REQUIRED to listOf(
                failed("TEST", SourceStage.SEARCH, SourceErrorCode.AUTH_REQUIRED)
            ),
            SourceHealthStatus.INCOMPATIBLE to listOf(
                failed("TEST", SourceStage.SEARCH, SourceErrorCode.RESPONSE_FORMAT_CHANGED)
            ),
            SourceHealthStatus.UNKNOWN to emptyList(),
            SourceHealthStatus.DISABLED to emptyList()
        )
        for ((status, stages) in representative) {
            val message = SourceHealthEvaluator.messageFor(status, stages)
            assertSafeMessage(message)
            assertTrue(message.isNotBlank())
        }

        val raw = "Ошибка https://api.example.com/v1?token=secret и http://host/path?token=abc"
        val sanitized = SourceHealthEvaluator.sanitizeMessage(raw)
        assertSafeMessage(sanitized)

        val override = SourceHealthEvaluator.fromStages(
            id = "TEST",
            stages = catalogPassed(),
            latencyMs = 10,
            messageOverride = "OK https://cdn.example.com/stream?token=abc"
        )
        assertSafeMessage(override.message)

        val legacy = SourceHealth.legacy(
            id = "TEST",
            ok = false,
            latencyMs = 10,
            message = "Сбой https://host/x?token=xyz"
        )
        assertSafeMessage(legacy.message)
    }

    @Test
    fun `deep healthy message mentions stream and success timestamp updates`() {
        val stages = catalogPassed() + passed(SourceStage.STREAM_RESOLVE) +
            passed(SourceStage.MANIFEST) + skipped(SourceStage.MEDIA_DATA)
        val health = SourceHealthEvaluator.fromStages(
            id = "TEST",
            stages = stages,
            latencyMs = 300,
            deep = true,
            nowMs = 5_000L,
            lastSuccessAtMs = 1_000L
        )
        assertEquals(SourceHealthStatus.HEALTHY, health.status)
        assertTrue(health.ok)
        assertTrue(health.deep)
        assertEquals("OK: каталог и поток", health.message)
        assertEquals(5_000L, health.lastSuccessAtMs)

        val failedLater = SourceHealthEvaluator.fromStages(
            id = "TEST",
            stages = listOf(failed("TEST", SourceStage.ENDPOINT, SourceErrorCode.NETWORK_UNAVAILABLE)),
            latencyMs = 10,
            nowMs = 6_000L,
            lastSuccessAtMs = 5_000L
        )
        assertEquals(SourceHealthStatus.UNAVAILABLE, failedLater.status)
        assertFalse(failedLater.ok)
        assertNotNull(failedLater.lastSuccessAtMs)
        assertEquals(5_000L, failedLater.lastSuccessAtMs)
    }

    private fun assertSafeMessage(message: String) {
        assertFalse("URL leaked in: $message", message.contains("http://", ignoreCase = true))
        assertFalse("URL leaked in: $message", message.contains("https://", ignoreCase = true))
        assertFalse("token leaked in: $message", message.contains("token", ignoreCase = true))
    }
}
