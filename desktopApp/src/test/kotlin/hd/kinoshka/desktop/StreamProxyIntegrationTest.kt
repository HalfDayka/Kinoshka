package hd.kinoshka.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.streamproxy.StreamProxy
import hd.kinoshka.app.data.streamproxy.StreamProxyNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Сквозной тест desktop-прокси: локальный upstream требует Referer/UA, отдаёт
 * master/child HLS и сегмент с Range; прокси подставляет заголовки, переписывает
 * URI (включая EXT-X-KEY/MAP/MEDIA) и сохраняет 206/ENDLIST/CORS.
 *
 * Если Rust-ядро не собрано или в DLL нет proxy-символов, тест пропускается.
 */
class StreamProxyIntegrationTest {

    private val client: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    private fun get(url: String, vararg headers: Pair<String, String>): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .GET()
        headers.forEach { (name, value) -> builder.header(name, value) }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun uriLines(body: String): List<String> = body.lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .toList()

    private fun withUpstream(block: (Upstream) -> Unit) {
        val upstream = Upstream()
        try {
            block(upstream)
        } finally {
            upstream.close()
        }
    }

    @Test
    fun `native delegate closes twice and ignores register after close`() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded,
        )
        val provider = StreamProxyNative.provider
        assumeTrue("native stream proxy provider не установлен", provider != null)
        val delegate = provider!!.start("127.0.0.1", 0)
        assumeTrue("native stream proxy не стартовал", delegate != null)
        val active = delegate ?: return

        try {
            assertNotNull(
                active.register(
                    "https://cdn.example/live/master.m3u8",
                    """{"Referer":"https://provider.example/"}""",
                ),
            )
        } finally {
            active.close()
            active.close()
        }
        assertNull(
            "register после close не должен трогать освобождённый handle",
            active.register("https://cdn.example/live/master.m3u8", null),
        )
    }

    @Test
    fun `upstream rejects requests without provider headers`() {
        withUpstream { upstream ->
            val response = get(upstream.masterUrl)
            assertEquals("upstream обязан требовать Referer/UA", 403, response.statusCode())
        }
    }

    @Test
    fun `proxies master child and range segment through native proxy`() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded,
        )
        StreamProxy.resetForTests()

        withUpstream { upstream ->
            try {
                val headers = mapOf(
                    "Referer" to "https://provider.example/watch/1",
                    "User-Agent" to "KinoshkaTest/1.0",
                )
                val target = StreamProxy.prepare(upstream.masterUrl, headers)
                assumeTrue(
                    "native stream proxy недоступен (нет kino_proxy_* или сервер не стартовал)",
                    target.proxied,
                )

                assertTrue(target.url, target.url.startsWith("http://127.0.0.1:"))
                assertTrue(target.url, target.url.contains("/s/"))
                assertTrue(
                    "заголовки провайдера остаются в Rust, клиенту они не нужны",
                    target.headers.isEmpty(),
                )

                val master = get(target.url)
                assertEquals(200, master.statusCode())
                assertEquals(
                    "application/vnd.apple.mpegurl",
                    master.headers().firstValue("Content-Type").orElse(""),
                )
                val masterBody = String(master.body(), Charsets.UTF_8)

                assertEquals(
                    "EXT-X-KEY/MAP/MEDIA/I-FRAME URI должны переписаться",
                    4,
                    Regex("""URI="http://127\.0\.0\.1:""").findAll(masterBody).count(),
                )
                assertFalse(
                    "относительный key URI не должен остаться",
                    masterBody.contains("URI=\"keys/k1.bin\""),
                )
                assertFalse(
                    "EXT-X-ENDLIST не добавляется в live-плейлист",
                    masterBody.contains("#EXT-X-ENDLIST"),
                )
                assertFalse(
                    "вариант v720.m3u8 должен идти через прокси",
                    uriLines(masterBody).any { it == "v720.m3u8" },
                )

                val childUrl = uriLines(masterBody).first()
                assertTrue(childUrl, childUrl.startsWith("http://127.0.0.1:"))
                assertTrue(childUrl, childUrl.contains("/s/"))
                // Nested children use short route ids too (signed provider URLs can exceed
    // the HTTP request-line limit when embedded as ?u=).

                val child = get(childUrl)
                assertEquals(200, child.statusCode())
                val childBody = String(child.body(), Charsets.UTF_8)
                assertTrue(
                    "ENDLIST upstream VOD должен сохраниться",
                    childBody.contains("#EXT-X-ENDLIST"),
                )
                val segmentUrl = uriLines(childBody).first()
                assertTrue(segmentUrl, segmentUrl.startsWith("http://127.0.0.1:"))

                val segment = get(segmentUrl, "Range" to "bytes=10-19")
                assertEquals(206, segment.statusCode())
                assertEquals(10, segment.body().size)
                assertEquals(10, segment.body()[0].toInt())
                assertEquals(
                    "bytes 10-19/256",
                    segment.headers().firstValue("Content-Range").orElse(""),
                )
                assertEquals("bytes", segment.headers().firstValue("Accept-Ranges").orElse(""))

                val options = client.send(
                    HttpRequest.newBuilder(URI.create(target.url))
                        .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                        .build(),
                    HttpResponse.BodyHandlers.ofByteArray(),
                )
                assertEquals(204, options.statusCode())
                assertEquals(
                    "*",
                    options.headers().firstValue("Access-Control-Allow-Origin").orElse(""),
                )
            } finally {
                StreamProxy.resetForTests()
            }
        }
    }

    /** Локальный CDN-заменитель: 403 без Referer/UA, HLS с вложенными URI и Range. */
    private class Upstream {
        private val segment = ByteArray(256) { it.toByte() }
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        val masterUrl: String
            get() = "http://127.0.0.1:${server.address.port}/live/master.m3u8"

        init {
            server.createContext("/live/") { exchange -> handle(exchange) }
            server.start()
        }

        fun close() {
            server.stop(0)
        }

        private fun handle(exchange: HttpExchange) {
            if (!authorized(exchange)) return
            when (exchange.requestURI.path) {
                "/live/master.m3u8" -> sendPlaylist(exchange, MASTER)
                "/live/v720.m3u8", "/live/audio/a.m3u8" -> sendPlaylist(exchange, CHILD)
                "/live/seg0.ts" -> sendSegment(exchange)
                "/live/keys/k1.bin", "/live/init.mp4", "/live/iframe.m3u8" ->
                    sendBytes(exchange, "application/octet-stream", byteArrayOf(1, 2, 3, 4))
                else -> {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                }
            }
        }

        private fun authorized(exchange: HttpExchange): Boolean {
            val referer = exchange.requestHeaders.getFirst("Referer")
            val userAgent = exchange.requestHeaders.getFirst("User-Agent")
            if (referer == null || userAgent == null || !referer.contains("provider.example")) {
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
                return false
            }
            return true
        }

        private fun sendPlaylist(exchange: HttpExchange, body: String) {
            sendBytes(exchange, "application/vnd.apple.mpegurl", body.toByteArray(Charsets.UTF_8))
        }

        private fun sendBytes(exchange: HttpExchange, contentType: String, bytes: ByteArray) {
            exchange.responseHeaders.add("Content-Type", contentType)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        private fun sendSegment(exchange: HttpExchange) {
            val range = exchange.requestHeaders.getFirst("Range")
            var start = 0
            var end = segment.size - 1
            if (range != null) {
                val spec = range.removePrefix("bytes=").substringBefore(',')
                start = spec.substringBefore('-').toIntOrNull() ?: 0
                end = spec.substringAfter('-', "").toIntOrNull() ?: end
            }
            val last = end.coerceIn(start, segment.size - 1)
            val length = last - start + 1

            exchange.responseHeaders.add("Content-Type", "video/mp2t")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            if (range != null) {
                exchange.responseHeaders.add("Content-Range", "bytes $start-$last/${segment.size}")
                exchange.sendResponseHeaders(206, length.toLong())
            } else {
                exchange.sendResponseHeaders(200, segment.size.toLong())
            }
            exchange.responseBody.use { body ->
                if (range != null) body.write(segment, start, length) else body.write(segment)
            }
        }
    }

    private companion object {
        val MASTER = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="en",URI="audio/a.m3u8"
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k1.bin"
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720,AUDIO="aud"
            v720.m3u8
            #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100000,URI="iframe.m3u8"
        """.trimIndent()

        val CHILD = """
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
