package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

/**
 * Offline-проверка точности классификации health-проб:
 * - HDREZKA: 403/404 потокового CDN классифицируются как REGION_RESTRICTED только
 *   в её пробе; без явного классификатора поведение SourceErrorClassifier прежнее;
 * - итоговый статус REGION_RESTRICTED не ok/problem и даёт понятное сообщение.
 */
class SourceHealthProbeAccuracyTest {

    private fun passed(stage: SourceStage) = SourceStageResult.passed(stage, 10L)
    private fun skipped(stage: SourceStage) = SourceStageResult.skipped(stage)

    private fun failed(stage: SourceStage, failure: SourceFailure) =
        SourceStageResult.failed(stage, 10L, failure)

    private fun hdrezkaCatalogStages(): List<SourceStageResult> = listOf(
        passed(SourceStage.ENDPOINT),
        passed(SourceStage.SEARCH),
        passed(SourceStage.TITLE_MATCH),
        skipped(SourceStage.TRANSLATIONS),
        skipped(SourceStage.EPISODES)
    )

    @Test
    fun `hdrezka stream 403 and 404 map to region restricted`() {
        assertEquals(SourceErrorCode.REGION_RESTRICTED, SourceHealthChecker.hdrezkaStreamErrorCode(403))
        assertEquals(SourceErrorCode.REGION_RESTRICTED, SourceHealthChecker.hdrezkaStreamErrorCode(404))

        assertNull(SourceHealthChecker.hdrezkaStreamErrorCode(200))
        assertNull(SourceHealthChecker.hdrezkaStreamErrorCode(401))
        assertNull(SourceHealthChecker.hdrezkaStreamErrorCode(429))
        assertNull(SourceHealthChecker.hdrezkaStreamErrorCode(500))
    }

    @Test
    fun `hdrezka explicit region restricted stream failure is reported as region restricted`() {
        val cases = listOf(
            SourceStage.MANIFEST to 403,
            SourceStage.MEDIA_DATA to 404
        )
        for ((failedStage, httpStatus) in cases) {
            val failure = SourceErrorClassifier.fromHttp(
                sourceId = PlaybackSources.HDREZKA,
                stage = failedStage,
                httpStatus = httpStatus,
                explicitCode = SourceHealthChecker.hdrezkaStreamErrorCode(httpStatus)
            )
            assertEquals(SourceErrorCode.REGION_RESTRICTED, failure.code)
            assertEquals(httpStatus, failure.httpStatus)

            val stages = hdrezkaCatalogStages() + listOf(
                passed(SourceStage.STREAM_RESOLVE),
                if (failedStage == SourceStage.MANIFEST) failed(SourceStage.MANIFEST, failure)
                else skipped(SourceStage.MANIFEST),
                if (failedStage == SourceStage.MEDIA_DATA) failed(SourceStage.MEDIA_DATA, failure)
                else skipped(SourceStage.MEDIA_DATA)
            )
            assertEquals(SourceHealthStatus.REGION_RESTRICTED, SourceHealthEvaluator.evaluate(stages))

            val health = SourceHealthEvaluator.fromStages(
                id = PlaybackSources.HDREZKA,
                stages = stages,
                latencyMs = 500L,
                deep = true,
                nowMs = 1_000L
            )
            assertFalse(health.ok)
            assertEquals(SourceHealthStatus.REGION_RESTRICTED, health.status)
            assertTrue(health.isProblem)
            assertNull(health.lastSuccessAtMs)
            assertEquals("Регион ограничен: нужен VPN или прокси", health.message)
        }
    }

    @Test
    fun `without hdrezka classifier 403 stays access denied and 404 stays unknown`() {
        val failure403 = SourceErrorClassifier.fromHttp(
            sourceId = PlaybackSources.HDREZKA,
            stage = SourceStage.MEDIA_DATA,
            httpStatus = 403
        )
        assertEquals(SourceErrorCode.ACCESS_DENIED, failure403.code)
        assertEquals(403, failure403.httpStatus)

        val failure404 = SourceErrorClassifier.fromHttp(
            sourceId = PlaybackSources.HDREZKA,
            stage = SourceStage.MEDIA_DATA,
            httpStatus = 404
        )
        assertEquals(SourceErrorCode.UNKNOWN, failure404.code)
        assertEquals(404, failure404.httpStatus)

        val stages403 = hdrezkaCatalogStages() + listOf(
            passed(SourceStage.STREAM_RESOLVE),
            skipped(SourceStage.MANIFEST),
            failed(SourceStage.MEDIA_DATA, failure403)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(stages403))

        val stages404 = hdrezkaCatalogStages() + listOf(
            passed(SourceStage.STREAM_RESOLVE),
            skipped(SourceStage.MANIFEST),
            failed(SourceStage.MEDIA_DATA, failure404)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(stages404))
    }

    @Test
    fun `videocdn closed probe failures map to unavailable and never auth required`() {
        val rawFailures = listOf(
            SourceErrorClassifier.fromHttp(
                PlaybackSources.VIDEOCDN,
                SourceStage.ENDPOINT,
                401
            ),
            SourceErrorClassifier.fromHttp(
                PlaybackSources.VIDEOCDN,
                SourceStage.ENDPOINT,
                403
            ),
            SourceErrorClassifier.fromThrowable(
                PlaybackSources.VIDEOCDN,
                SourceStage.ENDPOINT,
                UnknownHostException("cdn.svetacdn.in")
            ),
            SourceErrorClassifier.fromThrowable(
                PlaybackSources.VIDEOCDN,
                SourceStage.ENDPOINT,
                IOException("network")
            ),
            SourceFailure(
                PlaybackSources.VIDEOCDN,
                SourceStage.ENDPOINT,
                SourceErrorCode.STREAM_UNAVAILABLE
            )
        )
        assertEquals(SourceErrorCode.AUTH_REQUIRED, rawFailures.first().code)

        for (raw in rawFailures) {
            val mapped = raw.copy(code = SourceHealthChecker.videoCdnClosedFailureCode(raw.code))
            assertTrue(
                "VIDEOCDN failure ${raw.code} must not stay AUTH_REQUIRED",
                mapped.code != SourceErrorCode.AUTH_REQUIRED
            )
            val stages = listOf(failed(SourceStage.ENDPOINT, mapped))
            assertEquals(
                "VIDEOCDN failure ${raw.code} must be UNAVAILABLE",
                SourceHealthStatus.UNAVAILABLE,
                SourceHealthEvaluator.evaluate(stages)
            )
            val health = SourceHealthEvaluator.fromStages(
                id = PlaybackSources.VIDEOCDN,
                stages = stages,
                latencyMs = 500L,
                deep = true,
                nowMs = 1_000L,
                messageOverride = SourceHealthChecker.VIDEOCDN_UNAVAILABLE_MESSAGE
            )
            assertFalse(health.ok)
            assertTrue(health.isProblem)
            assertEquals(SourceHealthStatus.UNAVAILABLE, health.status)
            assertEquals(
                "Недоступен: публичный API VideoCDN больше не работает",
                health.message
            )
            assertFalse(health.message.contains("http://", ignoreCase = true))
            assertFalse(health.message.contains("https://", ignoreCase = true))
            assertFalse(health.message.contains("token", ignoreCase = true))
        }
    }

    @Test
    fun `videocdn closed failure code keeps every error code unavailable`() {
        for (code in SourceErrorCode.values()) {
            val mapped = SourceHealthChecker.videoCdnClosedFailureCode(code)
            assertTrue(
                "VIDEOCDN $code must not map to AUTH_REQUIRED",
                mapped != SourceErrorCode.AUTH_REQUIRED
            )
            assertTrue(
                "VIDEOCDN $code must not map to REGION_RESTRICTED",
                mapped != SourceErrorCode.REGION_RESTRICTED
            )
            val stages = listOf(
                failed(
                    SourceStage.ENDPOINT,
                    SourceFailure(PlaybackSources.VIDEOCDN, SourceStage.ENDPOINT, mapped)
                )
            )
            assertEquals(
                "VIDEOCDN $code -> $mapped must be UNAVAILABLE",
                SourceHealthStatus.UNAVAILABLE,
                SourceHealthEvaluator.evaluate(stages)
            )
        }
    }

    @Test
    fun `other sources keep auth required classification for 401`() {
        for (id in listOf(
            PlaybackSources.COLLAPS,
            PlaybackSources.VOIDBOOST,
            PlaybackSources.KODIK
        )) {
            val failure = SourceErrorClassifier.fromHttp(id, SourceStage.ENDPOINT, 401)
            assertEquals(SourceErrorCode.AUTH_REQUIRED, failure.code)
            val stages = listOf(failed(SourceStage.ENDPOINT, failure))
            assertEquals(SourceHealthStatus.AUTH_REQUIRED, SourceHealthEvaluator.evaluate(stages))
        }
    }

    @Test
    fun `anime probe pair is matched to shikimori id 1 and does not use naruto`() {
        assertEquals(1, SourceHealthChecker.PROBE_SHIKIMORI_ID)
        assertEquals("Ковбой Бибоп", SourceHealthChecker.PROBE_ANIME_TITLE)
        assertTrue(
            SourceHealthChecker.PROBE_ANIME_TITLE_ALIASES.any {
                it.equals("Cowboy Bebop", ignoreCase = true)
            }
        )
        assertFalse(SourceHealthChecker.PROBE_ANIME_TITLE.contains("naruto", ignoreCase = true))
        SourceHealthChecker.PROBE_ANIME_TITLE_ALIASES.forEach { alias ->
            assertFalse(alias.contains("naruto", ignoreCase = true))
        }
        assertTrue(
            AnimeStreamResolver.buildAnimeSearchQueries(SourceHealthChecker.PROBE_ANIME_TITLE)
                .any { it.equals("Ковбой Бибоп", ignoreCase = true) }
        )
    }
}
