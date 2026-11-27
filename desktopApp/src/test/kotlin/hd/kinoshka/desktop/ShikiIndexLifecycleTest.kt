package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.ShikiIndexNative
import hd.kinoshka.app.data.source.ShikiOfflineIndex
import hd.kinoshka.app.data.source.TitleMatching
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

/**
 * Жизненный цикл офлайн-индекса Shikimori: close идемпотентен, native handle
 * освобождается ровно один раз, после close match возвращает null, а
 * пересоздание индекса не оставляет висящих handle.
 */
class ShikiIndexLifecycleTest {

    private fun loadBundle(): ByteArray {
        val asset = File("../app/src/main/assets/shiki_index.json.gz")
        check(asset.isFile) { "Нет ассета: ${asset.absolutePath}" }
        return GZIPInputStream(asset.readBytes().inputStream()).use { it.readBytes() }
    }

    private fun query(title: String): Triple<String, String, String> {
        val norm = TitleMatching.normalizeTitle(title)
        return Triple(norm, norm.replace(" ", ""), TitleMatching.stripDecorativeMarkers(norm))
    }

    private fun ShikiOfflineIndex.matchTitle(title: String): ShikiOfflineIndex.Match? {
        val (norm, solid, core) = query(title)
        return match(listOf(norm), setOf(solid), setOf(core))
    }

    @Test
    fun `kotlin index survives double close and matches nothing afterwards`() {
        val index = requireNotNull(ShikiOfflineIndex.parseKotlin(loadBundle())) {
            "kotlin index не собрался"
        }
        assertEquals(9253, index.matchTitle("Steins;Gate")?.entryIds?.firstOrNull())

        index.close()
        index.close()

        assertNull(
            "match после close должен возвращать null (Kotlin)",
            index.matchTitle("Steins;Gate")
        )
    }

    @Test
    fun `native index survives double close and matches nothing afterwards`() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded,
        )
        assumeTrue("native Shiki provider не установлен", ShikiIndexNative.provider != null)

        val index = requireNotNull(ShikiOfflineIndex.parse(loadBundle())) {
            "native index не собрался"
        }
        assertEquals(9253, index.matchTitle("Steins;Gate")?.entryIds?.firstOrNull())

        index.close()
        index.close()

        assertNull(
            "match после close должен возвращать null (native)",
            index.matchTitle("Steins;Gate")
        )
    }

    @Test
    fun `native index can be recreated many times`() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded,
        )
        assumeTrue("native Shiki provider не установлен", ShikiIndexNative.provider != null)

        val json = loadBundle()
        val baseline = requireNotNull(ShikiOfflineIndex.parse(json)) {
            "эталонный native index не собрался"
        }
        val expected = try {
            baseline.matchTitle("Врата Штейна")
        } finally {
            baseline.close()
        }
        assertNotNull("эталонный матч не найден", expected)

        // 10 циклов create/match/close: если free не освобождает или двойной
        // close бьёт по одному handle, падение/crash проявится здесь.
        repeat(10) { cycle ->
            val index = requireNotNull(ShikiOfflineIndex.parse(json)) {
                "native index не собрался на цикле $cycle"
            }
            try {
                assertEquals(
                    "mismatch on cycle $cycle",
                    expected,
                    index.matchTitle("Врата Штейна")
                )
            } finally {
                index.close()
            }
        }
    }

    @Test
    fun `double close frees fake delegate exactly once`() {
        val closes = AtomicInteger(0)
        val original = ShikiIndexNative.provider
        try {
            ShikiIndexNative.provider = object : ShikiIndexNative.Provider {
                override fun parse(jsonBytes: ByteArray): ShikiIndexNative.Delegate? =
                    object : ShikiIndexNative.Delegate {
                        override fun match(
                            norms: List<String>,
                            solids: Set<String>,
                            cores: Set<String>
                        ): ShikiOfflineIndex.Match =
                            ShikiOfflineIndex.Match(listOf(9253), "full")

                        override fun close() {
                            closes.incrementAndGet()
                        }
                    }
            }

            val index = requireNotNull(ShikiOfflineIndex.parse(ByteArray(0))) {
                "fake provider не отдал delegate"
            }
            assertEquals(9253, index.matchTitle("Steins;Gate")?.entryIds?.firstOrNull())

            index.close()
            assertEquals("delegate должен закрыться ровно один раз", 1, closes.get())

            index.close()
            assertEquals("повторный close не должен трогать delegate", 1, closes.get())

            assertNull(index.matchTitle("Steins;Gate"))
        } finally {
            // Глобальный провайдер общий с остальными тестами — вернуть как было.
            ShikiIndexNative.provider = original
        }
    }
}
