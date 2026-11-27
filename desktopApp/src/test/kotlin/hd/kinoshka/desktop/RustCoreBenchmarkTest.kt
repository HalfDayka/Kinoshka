package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.DdbbTurboNative
import hd.kinoshka.app.data.source.DesktopRustCore
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Base64

/**
 * Сравнительный замер native vs Kotlin на одном и том же turbo-блобе.
 *
 * Это не microbenchmark JMH: цифры нужны, чтобы поймать регрессию на порядок
 * и показать, что нативный путь реально используется, а не только собран.
 * Вывод — в отчёте теста (`desktopApp/build/reports/tests/test`).
 */
class RustCoreBenchmarkTest {

    private fun obfuscate(json: String): String {
        val payload = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        return "TU7OIX3m1TZWcJbYJa2VBWKETvEJCLzkwvf6qPVMqnvvwzRcUhGajjnQPbCYWIBNlKeKWX1w" +
            payload.substring(0, 40) + "//dS91L3U=F" + payload.substring(40)
    }

    private fun syntheticConfig(episodes: Int, dubs: Int): String {
        val entries = buildList {
            for (dub in 0 until dubs) {
                for (episode in 1..episodes) {
                    add(
                        """{"title":"(RU) DUB $dub","t1":"S01E${"%02d".format(episode)} - Episode $episode",""" +
                            """"file":"[240p]https://cdn.example/d$dub/e$episode-240.mp4,""" +
                            """[720p]https://cdn.example/d$dub/e$episode-720.mp4,""" +
                            """[1080p]https://cdn.example/d$dub/e$episode-1080.mp4,""" +
                            """[Auto]https://cdn.example/d$dub/e$episode/index.m3u8"}"""
                    )
                }
            }
        }
        return """{"file":[${entries.joinToString(",")}]}"""
    }

    @Test
    fun `native vs kotlin turbo parse is measured`() {
        DesktopRustCore.install()
        val nativeProvider = DdbbTurboNative.entriesProvider
        if (nativeProvider == null) {
            assumeTrue(
                "Rust core не загружен — сначала соберите :desktopApp:cargoBuild",
                false,
            )
            return
        }

        val kotlinMethod = DdbbStreamResolver::class.java
            .getMethod("extractTurboEntries\$shared", String::class.java)

        fun measure(entries: Int) {
            val episodes = 20
            val dubs = entries / episodes
            val blob = obfuscate(syntheticConfig(episodes = episodes, dubs = dubs))
            fun nativeCount(): Int = nativeProvider.invoke(blob)!!.size
            fun kotlinCount(): Int =
                (kotlinMethod.invoke(DdbbStreamResolver, blob) as List<*>).size

            // Прогрев JIT/кэшей.
            repeat(3) { assertEquals(entries, nativeCount()) }

            val nativeStart = System.nanoTime()
            repeat(10) { nativeCount() }
            val nativeMs = (System.nanoTime() - nativeStart) / 1_000_000.0 / 10

            // Важно: без этого wrapper снова уйдёт в native-провайдер,
            // и «Kotlin» замер окажется вторым замером Rust.
            DdbbTurboNative.entriesProvider = null
            try {
                repeat(3) { assertEquals(entries, kotlinCount()) }
                val kotlinStart = System.nanoTime()
                repeat(10) { kotlinCount() }
                val kotlinMs = (System.nanoTime() - kotlinStart) / 1_000_000.0 / 10

                println(
                    "[KinoBench] entries=$entries: native=${"%.2f".format(nativeMs)} ms, " +
                        "kotlin=${"%.2f".format(kotlinMs)} ms, " +
                        "ratio=${"%.2f".format(kotlinMs / nativeMs)}x"
                )
            } finally {
                DdbbTurboNative.entriesProvider = nativeProvider
            }
        }

        // Малый embed (фильм/несколько озвучек) и крупный сериал: FFI и
        // бинарная передача имеют фиксированную цену, поэтому отношение
        // зависит от размера.
        measure(entries = 400)
        measure(entries = 4000)
    }
}
