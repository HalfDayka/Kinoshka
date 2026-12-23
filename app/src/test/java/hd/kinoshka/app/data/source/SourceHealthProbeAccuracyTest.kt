package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.local.FilmixAuthProvider
import hd.kinoshka.app.data.local.FilmixAuthRuntime
import hd.kinoshka.app.data.local.FilmixAuthState
import kotlinx.coroutines.runBlocking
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

    @Test
    fun `hentaiz working parser with unreachable video host is degraded not incompatible`() {
        val catalogStages = listOf(
            passed(SourceStage.ENDPOINT),
            passed(SourceStage.SEARCH),
            passed(SourceStage.TITLE_MATCH),
            passed(SourceStage.TRANSLATIONS),
            passed(SourceStage.EPISODES)
        )
        val networkFailure = SourceErrorClassifier.fromThrowable(
            PlaybackSources.HENTAI_HENTAIZ,
            SourceStage.MEDIA_DATA,
            java.net.SocketTimeoutException("Connect timed out")
        )
        assertEquals(SourceErrorCode.CONNECTION_TIMEOUT, networkFailure.code)

        val stages = catalogStages + listOf(
            passed(SourceStage.STREAM_RESOLVE),
            skipped(SourceStage.MANIFEST),
            failed(SourceStage.MEDIA_DATA, networkFailure)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(stages))
        val health = SourceHealthEvaluator.fromStages(
            id = PlaybackSources.HENTAI_HENTAIZ,
            stages = stages,
            latencyMs = 500L,
            deep = true,
            nowMs = 1_000L
        )
        assertTrue(health.ok)
        assertEquals(SourceHealthStatus.DEGRADED, health.status)
        assertTrue(health.message.contains("таймаут", ignoreCase = true))
        assertFalse(health.message.contains("обновление", ignoreCase = true))
        assertFalse(health.message.contains("http", ignoreCase = true))
    }

    @Test
    fun `hentaiz catalog stage failures keep their classification`() {
        val networkFailure = SourceErrorClassifier.fromThrowable(
            PlaybackSources.HENTAI_HENTAIZ,
            SourceStage.TRANSLATIONS,
            IOException("connect timed out")
        )
        val degraded = listOf(
            passed(SourceStage.ENDPOINT),
            passed(SourceStage.SEARCH),
            passed(SourceStage.TITLE_MATCH),
            failed(SourceStage.TRANSLATIONS, networkFailure),
            skipped(SourceStage.EPISODES),
            skipped(SourceStage.STREAM_RESOLVE),
            skipped(SourceStage.MANIFEST),
            skipped(SourceStage.MEDIA_DATA)
        )
        assertEquals(SourceHealthStatus.DEGRADED, SourceHealthEvaluator.evaluate(degraded))

        val brokenCatalog = listOf(
            passed(SourceStage.ENDPOINT),
            passed(SourceStage.SEARCH),
            passed(SourceStage.TITLE_MATCH),
            failed(
                SourceStage.EPISODES,
                SourceFailure(
                    PlaybackSources.HENTAI_HENTAIZ,
                    SourceStage.EPISODES,
                    SourceErrorCode.UNSUPPORTED_FORMAT
                )
            ),
            skipped(SourceStage.STREAM_RESOLVE),
            skipped(SourceStage.MANIFEST),
            skipped(SourceStage.MEDIA_DATA)
        )
        assertEquals(SourceHealthStatus.INCOMPATIBLE, SourceHealthEvaluator.evaluate(brokenCatalog))
    }

    // ------------------------------------------------------------ Filmix health classification

    private class FakeFilmixAuthProvider(
        var state: FilmixAuthState = FilmixAuthState(),
        var deviceId: String = "0123456789abcdef"
    ) : FilmixAuthProvider {
        override fun getAuthState(): FilmixAuthState = state
        override fun deviceId(): String = deviceId
        override fun saveSession(
            token: String,
            login: String?,
            isPro: Boolean,
            isProPlus: Boolean,
            proDate: String?
        ) {
            state = FilmixAuthState(true, token, login, isPro, isProPlus, proDate)
        }
        override fun clearSession() {
            state = FilmixAuthState()
        }
    }

    private class FakeFilmixProbeApi(
        val profile: FilmixApi.FilmixFetchResult<FilmixApi.FilmixProfile>,
        val searchResult: FilmixApi.FilmixFetchResult<List<FilmixApi.FilmixSearchItem>> =
            FilmixApi.FilmixFetchResult.Success(emptyList()),
        val postResult: FilmixApi.FilmixFetchResult<FilmixApi.FilmixPostData> =
            FilmixApi.FilmixFetchResult.Success(FilmixApi.FilmixPostData())
    ) : FilmixProbeApi {
        var profileCalls = 0
        var searchCalls = 0
        var postCalls = 0

        override suspend fun fetchProfile(
            deviceId: String,
            token: String
        ): FilmixApi.FilmixFetchResult<FilmixApi.FilmixProfile> {
            profileCalls++
            return profile
        }

        override suspend fun search(
            query: String,
            token: String
        ): FilmixApi.FilmixFetchResult<List<FilmixApi.FilmixSearchItem>> {
            searchCalls++
            return searchResult
        }

        override suspend fun fetchPost(
            id: String,
            token: String
        ): FilmixApi.FilmixFetchResult<FilmixApi.FilmixPostData> {
            postCalls++
            return postResult
        }
    }

    private fun withFilmixHealthEnv(
        auth: FilmixAuthProvider?,
        api: FilmixProbeApi,
        block: suspend () -> Unit
    ) = runBlocking {
        val previousProvider = FilmixAuthRuntime.provider
        val previousApi = SourceHealthChecker.filmixProbeApi
        FilmixAuthRuntime.provider = auth
        SourceHealthChecker.filmixProbeApi = api
        try {
            block()
        } finally {
            FilmixAuthRuntime.provider = previousProvider
            SourceHealthChecker.filmixProbeApi = previousApi
        }
    }

    @Test
    fun `filmix health without linked account is auth required with clear message`() {
        val api = FakeFilmixProbeApi(FilmixApi.FilmixFetchResult.AuthInvalid())
        // Provider not installed at all.
        withFilmixHealthEnv(auth = null, api = api) {
            val health = SourceHealthChecker.check(PlaybackSources.FILMIX, timeoutMs = 2_000L)
            assertFalse(health.ok)
            assertEquals(SourceHealthStatus.AUTH_REQUIRED, health.status)
            assertEquals("Требуется привязать аккаунт Filmix", health.message)
            assertTrue(health.isProblem)
            val failure = health.stages.first().failure
            assertEquals(SourceErrorCode.AUTH_REQUIRED, failure?.code)
            assertEquals(0, api.profileCalls)
        }
        // Provider installed, but no token.
        val provider = FakeFilmixAuthProvider(FilmixAuthState())
        withFilmixHealthEnv(auth = provider, api = api) {
            val health = SourceHealthChecker.check(PlaybackSources.FILMIX, timeoutMs = 2_000L)
            assertEquals(SourceHealthStatus.AUTH_REQUIRED, health.status)
            assertEquals("Требуется привязать аккаунт Filmix", health.message)
            assertEquals(0, api.profileCalls)
        }
    }

    @Test
    fun `filmix health token plus 401 or empty profile is auth required`() {
        val provider = FakeFilmixAuthProvider(
            FilmixAuthState(isLoggedIn = true, token = "fixture-token")
        )
        val invalidProfileApi = FakeFilmixProbeApi(FilmixApi.FilmixFetchResult.AuthInvalid(401))
        withFilmixHealthEnv(provider, invalidProfileApi) {
            val health = SourceHealthChecker.check(PlaybackSources.FILMIX, timeoutMs = 2_000L)
            assertFalse(health.ok)
            assertEquals(SourceHealthStatus.AUTH_REQUIRED, health.status)
            assertEquals(
                "Привязка Filmix недействительна — привяжите аккаунт заново",
                health.message
            )
            val endpoint = health.stages.first()
            assertEquals(SourceStage.ENDPOINT, endpoint.stage)
            assertEquals(SourceErrorCode.AUTH_REQUIRED, endpoint.failure?.code)
            assertEquals(401, endpoint.failure?.httpStatus)
            assertEquals(1, invalidProfileApi.profileCalls)
            assertEquals(0, invalidProfileApi.searchCalls)
            assertEquals(0, invalidProfileApi.postCalls)
            assertFalse(health.message.contains("fixture-token"))
        }

        // 200 with empty user_data (unactivated/revoked token) is the same verdict.
        val emptyProfileApi = FakeFilmixProbeApi(FilmixApi.FilmixFetchResult.AuthInvalid(null))
        withFilmixHealthEnv(provider, emptyProfileApi) {
            val health = SourceHealthChecker.check(PlaybackSources.FILMIX, timeoutMs = 2_000L)
            assertEquals(SourceHealthStatus.AUTH_REQUIRED, health.status)
            assertEquals(
                "Привязка Filmix недействительна — привяжите аккаунт заново",
                health.message
            )
            assertNull(health.stages.first().failure?.httpStatus)
        }
    }

    @Test
    fun `filmix health network error is not misclassified as auth required`() {
        val provider = FakeFilmixAuthProvider(
            FilmixAuthState(isLoggedIn = true, token = "fixture-token")
        )
        val api = FakeFilmixProbeApi(
            FilmixApi.FilmixFetchResult.NetworkError(UnknownHostException("filmixapp.cyou"))
        )
        withFilmixHealthEnv(provider, api) {
            val health = SourceHealthChecker.check(PlaybackSources.FILMIX, timeoutMs = 2_000L)
            assertFalse(health.ok)
            assertEquals(SourceHealthStatus.UNAVAILABLE, health.status)
            assertEquals(SourceErrorCode.DNS_FAILURE, health.stages.first().failure?.code)
            assertFalse(health.message.contains("http", ignoreCase = true))
            assertFalse(health.message.contains("fixture-token"))
        }
    }

    @Test
    fun `filmix health valid profile plus matched movie and links is healthy`() {
        val provider = FakeFilmixAuthProvider(
            FilmixAuthState(isLoggedIn = true, token = "fixture-token")
        )
        val api = FakeFilmixProbeApi(
            profile = FilmixApi.FilmixFetchResult.Success(
                FilmixApi.FilmixProfile("fixture_login", isPro = true, proDate = "2027-01-01")
            ),
            searchResult = FilmixApi.FilmixFetchResult.Success(
                listOf(
                    FilmixApi.FilmixSearchItem(
                        id = "1113",
                        title = "Матрица",
                        originalTitle = "The Matrix",
                        year = 1999
                    )
                )
            ),
            postResult = FilmixApi.FilmixFetchResult.Success(
                FilmixApi.FilmixPostData(
                    movieLinks = listOf(
                        FilmixApi.FilmixMovieLink(
                            translation = "Дубляж",
                            link = "http://cdn.filmix.invalid/movie/matrix_[360,720,1080].mp4",
                            qualities = listOf(360, 720, 1080)
                        )
                    )
                )
            )
        )
        withFilmixHealthEnv(provider, api) {
            val health = SourceHealthChecker.check(PlaybackSources.FILMIX, timeoutMs = 2_000L)
            assertTrue(health.ok)
            assertEquals(SourceHealthStatus.HEALTHY, health.status)
            assertTrue(health.stages.any { it.stage == SourceStage.SEARCH && it.status == SourceStageStatus.PASSED })
            assertTrue(health.stages.any { it.stage == SourceStage.TITLE_MATCH && it.status == SourceStageStatus.PASSED })
            assertTrue(health.stages.any { it.stage == SourceStage.TRANSLATIONS && it.status == SourceStageStatus.PASSED })
            assertEquals(1, api.profileCalls)
            assertEquals(1, api.searchCalls)
            assertEquals(1, api.postCalls)
        }
    }

    @Test
    fun `filmix health empty search is unknown not a red problem`() {
        val provider = FakeFilmixAuthProvider(
            FilmixAuthState(isLoggedIn = true, token = "fixture-token")
        )
        val api = FakeFilmixProbeApi(
            profile = FilmixApi.FilmixFetchResult.Success(FilmixApi.FilmixProfile("fixture_login")),
            searchResult = FilmixApi.FilmixFetchResult.Success(emptyList())
        )
        withFilmixHealthEnv(provider, api) {
            val health = SourceHealthChecker.check(PlaybackSources.FILMIX, timeoutMs = 2_000L)
            assertFalse(health.ok)
            assertEquals(SourceHealthStatus.UNKNOWN, health.status)
            assertEquals(0, api.postCalls)
        }
    }
}
