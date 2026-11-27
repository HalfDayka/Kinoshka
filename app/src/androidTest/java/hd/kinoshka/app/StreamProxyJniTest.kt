package hd.kinoshka.app

import android.system.Os
import androidx.test.runner.AndroidJUnit4
import fi.iki.elonen.NanoHTTPD
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.streamproxy.StreamProxyNative
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Сквозной тест Android JNI-прокси: локальный upstream требует Referer/UA,
 * отдаёт HLS master → вариант → сегмент; прокси подставляет заголовки,
 * переписывает URI на `/s/`, сохраняет Range/206 и CORS.
 *
 * Если libkino_core.so не попала в APK или в ней нет proxy-символов, тест
 * пропускается: приложение в этом случае штатно работает напрямую.
 */
@RunWith(AndroidJUnit4::class)
class StreamProxyJniTest {

    private lateinit var upstream: FakeUpstream

    @Before
    fun setUp() {
        // Instrumentation uses a loopback NanoHTTPD as the "CDN". The native
        // proxy blocks loopback/private upstreams by default; this is the
        // explicit test-only hook for that process.
        Os.setenv("KINO_STREAM_PROXY_ALLOW_LOOPBACK", "1", true)
        upstream = FakeUpstream().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { upstream.stop() }
    }

    @Test
    fun proxiesHeadersPlaylistSegmentAndRangeThroughJni() {
        // Апстрим действительно закрыт без провайдерских заголовков: без
        // Referer и без ожидаемого UA — 403.
        assertEquals("upstream обязан требовать Referer", 403, get(upstream.masterUrl).code)
        assertEquals(
            "upstream обязан требовать провайдерский User-Agent",
            403,
            get(upstream.masterUrl, headers = mapOf("Referer" to PROVIDER_REFERER)).code
        )

        KinoSourceNative.install()
        val provider = StreamProxyNative.provider
        assumeTrue("native stream proxy provider не установлен", provider != null)
        val delegate = runCatching {
            provider!!.start("127.0.0.1", 0)
        }.getOrNull()
        assumeTrue(
            "native stream proxy не стартовал (нет JNI-символов или сервер не поднялся)",
            delegate != null
        )
        val proxy = requireNotNull(delegate)
        assertTrue("baseUrl пустой", proxy.baseUrl.startsWith("http://127.0.0.1:"))

        try {
            val headersJson =
                """{"Referer":"$PROVIDER_REFERER","User-Agent":"$PROVIDER_USER_AGENT"}"""
            val masterUrl = proxy.register(upstream.masterUrl, headersJson)
            assertNotNull("register master вернул null", masterUrl)
            requireNotNull(masterUrl)
            assertTrue(masterUrl, masterUrl.startsWith(proxy.baseUrl))
            assertTrue("master URL должен идти через /s/", masterUrl.contains("/s/"))

            val master = get(masterUrl)
            assertEquals("master через прокси", 200, master.code)
            assertTrue(
                "Content-Type master'а",
                master.header("Content-Type").orEmpty().contains("mpegurl", ignoreCase = true)
            )
            val masterText = String(master.body, Charsets.UTF_8)
            assertFalse(
                "относительный URI варианта не должен остаться",
                masterText.contains("v0/prog.m3u8")
            )
            val variantUrl = uriLines(masterText).single()
            assertTrue("вариант должен идти через прокси: $variantUrl", variantUrl.contains("/s/"))
            assertTrue(variantUrl, variantUrl.startsWith(proxy.baseUrl))

            val variant = get(variantUrl)
            assertEquals("вариант через прокси", 200, variant.code)
            val variantText = String(variant.body, Charsets.UTF_8)
            assertFalse(
                "относительный URI сегмента не должен остаться",
                variantText.contains("\nseg0.ts")
            )
            val segmentUrl = uriLines(variantText).single()
            assertTrue("сегмент должен идти через /s/: $segmentUrl", segmentUrl.contains("/s/"))
            assertFalse(
                "сегменты используют короткие route-id, без ?u=: $segmentUrl",
                segmentUrl.contains("?u=")
            )
            assertTrue(segmentUrl, segmentUrl.startsWith(proxy.baseUrl))

            val segment = get(segmentUrl)
            assertEquals("сегмент через прокси", 200, segment.code)
            assertArrayEquals(upstream.segmentBytes, segment.body)
            assertEquals("bytes", segment.header("Accept-Ranges"))

            val ranged = get(segmentUrl, range = "bytes=10-19")
            assertEquals("Range должен пройти как 206", 206, ranged.code)
            assertArrayEquals(
                upstream.segmentBytes.copyOfRange(10, 20),
                ranged.body
            )
            assertEquals("bytes 10-19/256", ranged.header("Content-Range"))

            val options = request(masterUrl, method = "OPTIONS")
            assertEquals("CORS preflight", 204, options.code)
            assertEquals("*", options.header("Access-Control-Allow-Origin"))
            assertTrue(
                "preflight должен разрешать Range",
                options.header("Access-Control-Allow-Headers").orEmpty().contains("Range")
            )

            // Rust видел только полный набор провайдерских заголовков.
            assertTrue("upstream не получил ни одного авторизованного запроса", upstream.seenHeaders.isNotEmpty())
            upstream.seenHeaders.forEach { (referer, userAgent) ->
                assertEquals(PROVIDER_REFERER, referer)
                assertEquals(PROVIDER_USER_AGENT, userAgent)
            }

            // Сбой регистрации не ломает делегат: не-http upstream → null,
            // существующий маршрут продолжает работать.
            assertNull(
                "не-http upstream должен дать null",
                proxy.register("file:///tmp/not-a-stream.m3u8", null)
            )
            assertEquals("делегат жив после ошибки register", 200, get(masterUrl).code)

            proxy.unregister(masterUrl)
            assertEquals("после unregister маршрут должен исчезнуть", 404, get(masterUrl).code)

            // close идемпотентен; после него handle не используется.
            proxy.close()
            proxy.close()
            assertNull(
                "register после close не должен трогать освобождённый handle",
                proxy.register(upstream.masterUrl, headersJson)
            )

            // Провайдер не сломан закрытием делегата: можно поднять новый.
            assertSame(provider, StreamProxyNative.provider)
            val replacement = provider!!.start("127.0.0.1", 0)
            assertNotNull("провайдер должен запускать новый прокси после close", replacement)
            replacement!!.close()
        } finally {
            runCatching { proxy.close() }
        }
    }

    // ---- helpers ----

    private data class HttpResult(
        val code: Int,
        val body: ByteArray,
        val headers: Map<String, List<String>>,
    ) {
        fun header(name: String): String? = headers.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()
    }

    private fun uriLines(body: String): List<String> = body.lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .toList()

    private fun get(
        url: String,
        range: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = request(url, range = range, headers = headers)

    // HttpURLConnection, а не OkHttp: проверяем именно клиентский путь mpv/Media3.
    private fun request(
        url: String,
        method: String = "GET",
        range: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Connection", "close")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (range != null) connection.setRequestProperty("Range", range)

            val code = connection.responseCode
            val stream = if (code >= 400) {
                connection.errorStream
            } else {
                runCatching { connection.inputStream }.getOrNull()
            }
            val body = stream?.use { it.readBytes() } ?: ByteArray(0)
            val responseHeaders = connection.headerFields
                .filterKeys { it != null }
                .mapKeys { (name, _) -> name!! }
            return HttpResult(code, body, responseHeaders)
        } finally {
            connection.disconnect()
        }
    }

    /** Локальный CDN-заменитель: 403 без Referer/UA, HLS и Range-сегмент. */
    private class FakeUpstream : NanoHTTPD("127.0.0.1", 0) {
        val segmentBytes: ByteArray = ByteArray(256) { it.toByte() }
        val seenHeaders = CopyOnWriteArrayList<Pair<String, String>>()

        val masterUrl: String
            get() = "http://127.0.0.1:$listeningPort/master.m3u8"

        override fun serve(session: IHTTPSession): Response {
            val referer = session.headers["referer"]
            val userAgent = session.headers["user-agent"]
            if (referer == null || !referer.contains("provider.example") ||
                userAgent == null || !userAgent.contains("KinoshkaTest")
            ) {
                return newFixedLengthResponse(
                    Response.Status.FORBIDDEN,
                    MIME_PLAINTEXT,
                    "forbidden"
                )
            }
            seenHeaders.add(referer to userAgent)

            return when (session.uri) {
                "/master.m3u8" -> text(MASTER)
                "/v0/prog.m3u8" -> text(MEDIA)
                "/v0/seg0.ts" -> segment(session.headers["range"])
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "nope")
            }
        }

        private fun text(body: String): Response =
            newFixedLengthResponse(
                Response.Status.OK,
                "application/vnd.apple.mpegurl",
                body
            )

        private fun segment(range: String?): Response {
            val spec = range?.takeIf { it.startsWith("bytes=") }
            if (spec == null) {
                return newFixedLengthResponse(
                    Response.Status.OK,
                    "video/MP2T",
                    ByteArrayInputStream(segmentBytes),
                    segmentBytes.size.toLong()
                ).apply { addHeader("Accept-Ranges", "bytes") }
            }

            val from = spec.substringAfter("bytes=").substringBefore('-').toLong().toInt()
            val to = spec.substringAfter('-', "")
                .takeIf { it.isNotEmpty() }
                ?.toLong()
                ?.toInt()
                ?: (segmentBytes.size - 1)
            val last = to.coerceIn(from, segmentBytes.size - 1)
            val slice = segmentBytes.copyOfRange(from, last + 1)
            return newFixedLengthResponse(
                Response.Status.PARTIAL_CONTENT,
                "video/MP2T",
                ByteArrayInputStream(slice),
                slice.size.toLong()
            ).apply {
                addHeader("Content-Range", "bytes $from-$last/${segmentBytes.size}")
                addHeader("Accept-Ranges", "bytes")
            }
        }
    }

    private companion object {
        const val PROVIDER_REFERER = "https://provider.example/watch/1"
        const val PROVIDER_USER_AGENT = "KinoshkaTest/1.0"

        val MASTER = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            v0/prog.m3u8
        """.trimIndent()

        val MEDIA = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:4.0,
            seg0.ts
            #EXT-X-ENDLIST
        """.trimIndent()
    }
}
