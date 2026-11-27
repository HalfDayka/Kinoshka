package hd.kinoshka.desktop

import hd.kinoshka.app.data.streamproxy.StreamProxy
import hd.kinoshka.app.data.streamproxy.StreamProxyNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Фолбэки stream-прокси: без провайдера, с падающим провайдером и с живым
 * делегатом. Проверяет, что direct-путь сохраняет исходные url/headers,
 * регистрация кешируется, а close делегата вызывается ровно один раз.
 */
class StreamProxyFallbackTest {

    private val master = "https://cdn.example/live/master.m3u8"
    private val headers = mapOf(
        "Referer" to "https://provider.example/watch/1",
        "User-Agent" to "KinoshkaTest/1.0",
    )

    private fun withProvider(provider: StreamProxyNative.Provider?, block: () -> Unit) {
        val original = StreamProxyNative.provider
        StreamProxy.resetForTests()
        StreamProxyNative.provider = provider
        try {
            block()
        } finally {
            StreamProxy.resetForTests()
            StreamProxyNative.provider = original
        }
    }

    @Test
    fun `missing provider returns original url and headers`() {
        withProvider(null) {
            val target = StreamProxy.prepare(master, headers)
            assertFalse(target.proxied)
            assertEquals(master, target.url)
            assertEquals(headers, target.headers)
        }
    }

    @Test
    fun `provider that fails to start returns direct`() {
        withProvider(object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate? = null
        }) {
            val target = StreamProxy.prepare(master, headers)
            assertFalse(target.proxied)
            assertEquals(master, target.url)
            assertEquals(headers, target.headers)
        }
    }

    @Test
    fun `provider throwing unsatisfied link error falls back to direct`() {
        withProvider(object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate? =
                throw UnsatisfiedLinkError("kino_proxy_start is missing")
        }) {
            val target = StreamProxy.prepare(master, headers)
            assertFalse(target.proxied)
            assertEquals(master, target.url)
            assertEquals(headers, target.headers)
        }
    }

    @Test
    fun `fake delegate starts registers once and closes exactly once`() {
        val starts = AtomicInteger()
        val registerCalls = AtomicInteger()
        val closes = AtomicInteger()
        val delegate = FakeDelegate(registerCalls, closes)
        val provider = object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate {
                starts.incrementAndGet()
                assertEquals("127.0.0.1", host)
                assertEquals(0, port)
                return delegate
            }
        }

        withProvider(provider) {
            val first = StreamProxy.prepare(master, headers)
            assertTrue(first.proxied)
            assertEquals("http://127.0.0.1:1/s/fake-1", first.url)
            assertTrue("клиенту не нужны заголовки для proxied URL", first.headers.isEmpty())
            assertTrue(delegate.lastHeadersJson!!.contains("\"Referer\""))
            assertTrue(delegate.lastHeadersJson!!.contains("\"User-Agent\""))

            val second = StreamProxy.prepare(master, headers)
            assertEquals(first.url, second.url)
            assertEquals("повторный prepare берёт регистрацию из кеша", 1, registerCalls.get())
            assertEquals("прокси стартует один раз", 1, starts.get())

            StreamProxy.close()
            assertEquals("delegate закрывается ровно один раз", 1, closes.get())
            StreamProxy.close()
            assertEquals("повторный close ничего не делает", 1, closes.get())

            val afterClose = StreamProxy.prepare(master, headers)
            assertFalse("после close прокси не перезапускается", afterClose.proxied)
            assertEquals(master, afterClose.url)
            assertEquals(headers, afterClose.headers)
        }
    }

    @Test
    fun `native rejection of private upstream falls back to direct`() {
        val delegate = object : StreamProxyNative.Delegate {
            override val baseUrl: String = "http://127.0.0.1:1"

            override fun register(url: String, headersJson: String?): String? = null
        }
        withProvider(object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate = delegate
        }) {
            val privateUrl = "http://127.0.0.1:9/live/master.m3u8"
            val target = StreamProxy.prepare(privateUrl, headers)
            assertFalse("SSRF-отказ native должен дать direct-фолбэк", target.proxied)
            assertEquals(privateUrl, target.url)
            assertEquals(headers, target.headers)
        }
    }

    @Test
    fun `force hls proxies extensionless url`() {
        val registerCalls = AtomicInteger()
        val closes = AtomicInteger()
        val delegate = FakeDelegate(registerCalls, closes)
        withProvider(object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate = delegate
        }) {
            val target = StreamProxy.prepare(
                "https://cdn.example/live/playlist",
                headers,
                forceHls = true,
            )
            assertTrue(target.proxied)
            assertEquals("http://127.0.0.1:1/s/fake-1", target.url)
        }
    }

    @Test
    fun `direct for non hls non http and headerless streams`() {
        val starts = AtomicInteger()
        withProvider(object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate? {
                starts.incrementAndGet()
                return null
            }
        }) {
            val cases = listOf(
                "https://cdn.example/movie.mp4" to headers,
                "edl://stream" to headers,
                "file:///tmp/live.m3u8" to headers,
                "ftp://cdn.example/live.m3u8" to headers,
                "https://cdn.example/live/playlist" to headers,
                master to emptyMap(),
            )
            cases.forEach { (url, caseHeaders) ->
                val target = StreamProxy.prepare(url, caseHeaders)
                assertFalse("$url должен идти напрямую", target.proxied)
                assertEquals(url, target.url)
                assertEquals(caseHeaders, target.headers)
            }
            assertEquals("провайдер не должен стартовать для direct-целей", 0, starts.get())
        }
    }

    @Test
    fun `property kill switch forces direct`() {
        val starts = AtomicInteger()
        val provider = object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate? {
                starts.incrementAndGet()
                return null
            }
        }
        val previous = System.getProperty("kino.streamProxy")
        System.setProperty("kino.streamProxy", "0")
        try {
            withProvider(provider) {
                val target = StreamProxy.prepare(master, headers)
                assertFalse(target.proxied)
                assertEquals(master, target.url)
                assertEquals(headers, target.headers)
                assertEquals(0, starts.get())
            }
        } finally {
            if (previous == null) {
                System.clearProperty("kino.streamProxy")
            } else {
                System.setProperty("kino.streamProxy", previous)
            }
        }
    }

    @Test
    fun `lru eviction unregisters the oldest proxy url`() {
        val registerCalls = AtomicInteger()
        val closes = AtomicInteger()
        val unregistered = mutableListOf<String>()
        val delegate = FakeDelegate(registerCalls, closes, unregistered)
        withProvider(object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate = delegate
        }) {
            val urls = (0 until 128).map { "https://cdn.example/live/$it.m3u8" }
            urls.forEach { url ->
                assertTrue("$url должен проксироваться", StreamProxy.prepare(url, headers).proxied)
            }
            assertTrue("до переполнения unregister не нужен", unregistered.isEmpty())

            // access-order LRU: повторный prepare делает запись самой свежей.
            assertEquals(
                "http://127.0.0.1:1/s/fake-1",
                StreamProxy.prepare(urls[0], headers).url,
            )
            assertEquals(128, registerCalls.get())
            assertTrue(unregistered.isEmpty())

            val overflow = "https://cdn.example/live/overflow.m3u8"
            assertTrue(StreamProxy.prepare(overflow, headers).proxied)
            assertEquals("новая регистрация создаёт 129-й маршрут", 129, registerCalls.get())
            assertEquals(
                "вытесняется самая старая запись, а не только что прочитанная",
                listOf("http://127.0.0.1:1/s/fake-2"),
                unregistered,
            )
        }
    }

    @Test
    fun `delegate without unregister override survives lru eviction`() {
        val registerCalls = AtomicInteger()
        val delegate = object : StreamProxyNative.Delegate {
            override val baseUrl: String = "http://127.0.0.1:1"

            override fun register(url: String, headersJson: String?): String =
                "$baseUrl/s/minimal-${registerCalls.incrementAndGet()}"
        }
        withProvider(object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate = delegate
        }) {
            repeat(129) { index ->
                val target = StreamProxy.prepare("https://cdn.example/live/noop-$index.m3u8", headers)
                assertTrue("default unregister — no-op, вытеснение не бросает", target.proxied)
            }
            assertEquals(129, registerCalls.get())
        }
    }

    private class FakeDelegate(
        private val registerCalls: AtomicInteger,
        private val closes: AtomicInteger,
        private val unregistered: MutableList<String> = mutableListOf(),
    ) : StreamProxyNative.Delegate {
        @Volatile
        var lastHeadersJson: String? = null

        override val baseUrl: String = "http://127.0.0.1:1"

        override fun register(url: String, headersJson: String?): String {
            val number = registerCalls.incrementAndGet()
            lastHeadersJson = headersJson
            return "$baseUrl/s/fake-$number"
        }

        override fun unregister(idOrUrl: String) {
            unregistered.add(idOrUrl)
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }
}
