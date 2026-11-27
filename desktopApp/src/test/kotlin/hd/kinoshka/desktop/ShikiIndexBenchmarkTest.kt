package hd.kinoshka.desktop

import com.google.gson.JsonParser
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.ShikiOfflineIndex
import hd.kinoshka.app.data.source.TitleMatching
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Замер и parity-проверка офлайн-индекса Shikimori: Rust-handle против
 * Kotlin-фолбэка на реальном бандле.
 */
class ShikiIndexBenchmarkTest {

    private fun loadBundle(): ByteArray {
        val asset = File("../app/src/main/assets/shiki_index.json.gz")
        check(asset.isFile) { "Нет ассета: ${asset.absolutePath}" }
        return GZIPInputStream(asset.readBytes().inputStream()).use { it.readBytes() }
    }

    private fun query(title: String): Triple<String, String, String> {
        val norm = TitleMatching.normalizeTitle(title)
        return Triple(norm, norm.replace(" ", ""), TitleMatching.stripDecorativeMarkers(norm))
    }

    @Test
    fun `native and kotlin indexes agree`() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded,
        )
        val json = loadBundle()

        val nativeStart = System.nanoTime()
        val native = requireNotNull(ShikiOfflineIndex.parse(json)) { "native index не собрался" }
        val nativeParseMs = (System.nanoTime() - nativeStart) / 1_000_000.0

        native.use { nativeIndex ->
            val kotlinStart = System.nanoTime()
            val kotlin = requireNotNull(ShikiOfflineIndex.parseKotlin(json)) {
                "kotlin index не собрался"
            }
            val kotlinParseMs = (System.nanoTime() - kotlinStart) / 1_000_000.0

            kotlin.use { kotlinIndex ->
                val titles = listOf(
                    "Steins;Gate",
                    "Врата Штейна",
                    "Наруто",
                    "Атака титанов",
                    "One Piece",
                    "Клинок, рассекающий демонов",
                    "Магическая битва",
                    "Неведомое",
                )
                var compared = 0
                var matched = 0
                for (title in titles) {
                    val (norm, solid, core) = query(title)
                    val queryNorms = listOf(norm)
                    val querySolids = setOf(solid)
                    val queryCores = setOf(core)
                    val nativeHit = nativeIndex.match(queryNorms, querySolids, queryCores)
                    val kotlinHit = kotlinIndex.match(queryNorms, querySolids, queryCores)
                    assertEquals("parity mismatch for '$title'", kotlinHit, nativeHit)
                    compared++
                    if (nativeHit != null) matched++
                }

                // Расширенный parity: первые 300 записей индекса, оба названия.
                val rows = JsonParser.parseString(json.toString(Charsets.UTF_8))
                    .asJsonObject.getAsJsonArray("entries")
                var sampled = 0
                for (i in 0 until minOf(300, rows.size())) {
                    val row = rows[i].asJsonArray
                    for (column in intArrayOf(4, 5)) {
                        val title = row[column].asString
                        val (norm, solid, core) = query(title)
                        val n = nativeIndex.match(listOf(norm), setOf(solid), setOf(core))
                        val k = kotlinIndex.match(listOf(norm), setOf(solid), setOf(core))
                        assertEquals("parity mismatch for '$title'", k, n)
                        sampled++
                    }
                }
                println("[ShikiBench] extended parity=$sampled/$sampled")

                val nativeMatchStart = System.nanoTime()
                repeat(100) {
                    for (title in titles) {
                        val (norm, solid, core) = query(title)
                        nativeIndex.match(listOf(norm), setOf(solid), setOf(core))
                    }
                }
                val nativeMatchMs = (System.nanoTime() - nativeMatchStart) / 1_000_000.0 / 100

                val kotlinMatchStart = System.nanoTime()
                repeat(100) {
                    for (title in titles) {
                        val (norm, solid, core) = query(title)
                        kotlinIndex.match(listOf(norm), setOf(solid), setOf(core))
                    }
                }
                val kotlinMatchMs = (System.nanoTime() - kotlinMatchStart) / 1_000_000.0 / 100

                println(
                    "[ShikiBench] parse native=${"%.1f".format(nativeParseMs)} ms, " +
                        "kotlin=${"%.1f".format(kotlinParseMs)} ms; " +
                        "match/query native=${"%.3f".format(nativeMatchMs)} ms, " +
                        "kotlin=${"%.3f".format(kotlinMatchMs)} ms; " +
                        "parity=$compared/$compared, matched=$matched"
                )
            }
        }
    }
}
