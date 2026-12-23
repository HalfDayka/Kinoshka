package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Opt-in live probe for Filmix. Skipped by default; run with `KINO_FILMIX_LIVE=1`.
 *
 * Without a token it verifies the device-code endpoint (`token_request`) and anonymous
 * search. With `KINO_FILMIX_TOKEN` set it also verifies `user_profile`, resolve and a
 * ranged stream request. Tokens/full URLs are never printed.
 */
class FilmixLiveProbeTest {

    @Before
    fun requireOptIn() {
        assumeTrue(
            "Filmix live probe is opt-in: set KINO_FILMIX_LIVE=1 to run it",
            System.getenv("KINO_FILMIX_LIVE") == "1"
        )
    }

    private fun randomDeviceId(): String {
        val random = SecureRandom()
        val alphabet = "0123456789abcdef"
        return buildString(16) { repeat(16) { append(alphabet[random.nextInt(alphabet.length)]) } }
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull() ?: "?"

    @Test
    fun `live token request and anonymous search`() = runBlocking {
        val deviceId = System.getenv("KINO_FILMIX_DEVICE_ID")?.trim()?.takeIf { it.length == 16 }
            ?: randomDeviceId()

        var code = FilmixApi.requestLinkCode(deviceId)
        var retried = false
        if (code == null) {
            // The endpoint rate-limits bursts ("попробуйте через минутку"): retry once.
            retried = true
            delay(65_000L)
            code = FilmixApi.requestLinkCode(deviceId)
        }
        assertNotNull("token_request must return a link code", code)
        code!!
        assertTrue("token_request status must be ok", code.isOk)
        assertTrue("code length must be plausible: ${code.code.length}", code.code.length >= 16)
        assertTrue("user_code length must be plausible: ${code.userCode.length}", code.userCode.length in 3..8)
        assertNotNull("expire must be present", code.expireSec)
        assertNotNull("expire must decode to a timestamp", code.expiresAtMs())
        println(
            "FILMIX LIVE token_request: ok status=${code.status} codeLen=${code.code.length} " +
                "userCodeLen=${code.userCode.length} expirePresent=${code.expireSec != null} retried=$retried"
        )

        val searchStart = System.currentTimeMillis()
        val items = FilmixApi.search("Матрица", "")
        val searchMs = System.currentTimeMillis() - searchStart
        assertTrue("anonymous search must return results", items.isNotEmpty())
        val matched = FilmixApi.matchRelease(
            items,
            listOf("Матрица", "The Matrix"),
            1999,
            MovieContentKind.MOVIE
        )
        assertNotNull("search must include the Matrix (1999) movie", matched)
        matched!!
        assertEquals("Матрица", matched.title)
        assertEquals(1999, matched.year)
        assertFalse(matched.id.isBlank())
        println(
            "FILMIX LIVE search: items=${items.size} matched=true matchedId=${matched.id} " +
                "year=${matched.year} kind=${matched.kind} durationMs=$searchMs"
        )
    }

    @Test
    fun `live token profile resolve and stream range check when token env is set`() = runBlocking {
        val token = System.getenv("KINO_FILMIX_TOKEN")?.trim().orEmpty()
        assumeTrue("KINO_FILMIX_TOKEN is not set; skipping token live probe", token.isNotEmpty())
        val deviceId = System.getenv("KINO_FILMIX_DEVICE_ID")?.trim()?.takeIf { it.length == 16 }
            ?: randomDeviceId()

        val profileOutcome = FilmixApi.fetchProfileOutcome(deviceId, token)
        assertTrue(
            "user_profile must return user_data (${profileOutcome.javaClass.simpleName})",
            profileOutcome is FilmixApi.FilmixFetchResult.Success
        )
        val profile = (profileOutcome as FilmixApi.FilmixFetchResult.Success).value
        println(
            "FILMIX LIVE profile: loginPresent=${!profile.login.isNullOrBlank()} " +
                "isPro=${profile.isPro} isProPlus=${profile.isProPlus} proDatePresent=${!profile.proDate.isNullOrBlank()}"
        )

        val request = MoviePlaybackRequest(
            kinopoiskId = SourceHealthChecker.PROBE_KINOPOISK_ID,
            imdbId = null,
            titles = listOf("Матрица", "The Matrix"),
            year = 1999,
            kind = MovieContentKind.MOVIE
        )
        val resolved = FilmixApi.resolveResult(request, token)
        assertTrue(
            "resolveResult must succeed (${resolved.javaClass.simpleName})",
            resolved is FilmixApi.FilmixResolveResult.Success
        )
        val parse = (resolved as FilmixApi.FilmixResolveResult.Success).parse
        assertTrue("parse url must be http(s)", parse.url.startsWith("http"))
        println(
            "FILMIX LIVE resolve: source=${parse.sourceName} host=${hostOf(parse.url)} " +
                "voices=${parse.voiceRows.size} tracks=${parse.tracks.size} qualities=${parse.qualities.keys} " +
                "ladders=${parse.ladders.size}"
        )

        val client = OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
        val headers = parse.headersByUrl[parse.url] ?: parse.headers
        val requestBuilder = Request.Builder()
            .url(parse.url)
            .header("Range", "bytes=0-1023")
            .header("User-Agent", headers["User-Agent"] ?: "Mozilla/5.0")
        headers.forEach { (key, value) ->
            if (!key.equals("User-Agent", ignoreCase = true) && !key.equals("Range", ignoreCase = true)) {
                runCatching { requestBuilder.header(key, value) }
            }
        }
        client.newCall(requestBuilder.build()).execute().use { response ->
            val preview = runCatching { response.peekBody(1024).bytes() }.getOrDefault(ByteArray(0))
            println(
                "FILMIX LIVE stream range: host=${hostOf(parse.url)} status=${response.code} " +
                    "contentType=${response.header("Content-Type")?.substringBefore(';')} bytes=${preview.size}"
            )
            assertTrue("stream must answer 200/206, got ${response.code}", response.code == 200 || response.code == 206)
            assertTrue("stream range body must be non-empty", preview.isNotEmpty())
        }
    }
}
