package hd.kinoshka.app

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.DdbbTurboNative
import hd.kinoshka.app.data.source.ShikiOfflineIndex
import hd.kinoshka.app.data.source.TitleMatching
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

/**
 * Проверяет JNI-путь на реальном Android: библиотека из APK, а не desktop JNA.
 * Запуск: `:app:connectedDebugAndroidTest --tests "*AndroidRustCoreTest*"`.
 */
@RunWith(AndroidJUnit4::class)
class AndroidRustCoreTest {

    private fun obfuscate(json: String): String {
        val payload = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        return "TU7OIX3m1TZWcJbYJa2VBWKETvEJCLzkwvf6qPVMqnvvwzRcUhGajjnQPbCYWIBNlKeKWX1w" +
            payload.substring(0, 40) + "//dS91L3U=F" + payload.substring(40)
    }

    private fun sampleConfig(): String = """
        {"lang":"en","id":"player","file":[
            {"title":"(RU) DUB","t1":"","file":"[240p]https://cdn.example/a240.mp4,[720p]https://cdn.example/a720.mp4,[Auto]https://cdn.example/a/index.m3u8"},
            {"title":"(RU) MVO","t1":"","file":"[720p]https://cdn.example/b720.mp4"}
        ]}
    """.trimIndent()

    @Test
    fun turboEntriesAndQualitiesGoThroughJni() {
        KinoSourceNative.install()
        val windowProvider = DdbbTurboNative.windowProvider
        val entriesProvider = DdbbTurboNative.entriesProvider
        val qualitiesProvider = DdbbTurboNative.qualitiesProvider
        assertNotNull("JNI window provider не установлен", windowProvider)
        assertNotNull("JNI entries provider не установлен", entriesProvider)
        assertNotNull("JNI qualities provider не установлен", qualitiesProvider)

        val blob = obfuscate(sampleConfig())
        val decoded = windowProvider!!.invoke(blob)
        assertNotNull(decoded)
        assertTrue(decoded!!.contains("\"file\""))
        val entries = entriesProvider!!.invoke(blob)
        assertNotNull(entries)
        assertEquals(2, entries!!.size)
        assertEquals("(RU) DUB", entries[0].rawTitle.trim('"'))
        assertEquals(3, entries[0].ladder.size)

        val qualities = qualitiesProvider!!.invoke(blob)!!.toMap()
        assertEquals("https://cdn.example/a240.mp4", qualities["240p"])
        assertEquals("https://cdn.example/a720.mp4", qualities["720p"])
        assertEquals("https://cdn.example/a/index.m3u8", qualities["Auto"])
    }

    @Test
    fun shikiIndexIsParsedByJni() {
        KinoSourceNative.install()
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val json = assets.open("shiki_index.json").use { it.readBytes() }
        val started = System.nanoTime()
        val index = ShikiOfflineIndex.parse(json)
        val parseMs = (System.nanoTime() - started) / 1_000_000.0
        assertNotNull("Shiki index не собрался", index)

        val kotlinStarted = System.nanoTime()
        val kotlinIndex = ShikiOfflineIndex.parseKotlin(json)
        val kotlinParseMs = (System.nanoTime() - kotlinStarted) / 1_000_000.0
        assertNotNull("Kotlin Shiki index не собрался", kotlinIndex)

        val norm = TitleMatching.normalizeTitle("Steins;Gate")
        val hit = index!!.match(
            norms = listOf(norm),
            solids = setOf(norm.replace(" ", "")),
            cores = setOf(TitleMatching.stripDecorativeMarkers(norm))
        )
        assertEquals(9253, hit?.entryIds?.firstOrNull())
        assertEquals("full", hit?.level)

        // JNI-строка с кириллицей: проверяем, что modified UTF-8 не теряет
        // русское название (в Rust оно нормализуется в "bpata шteйha").
        val ruNorm = TitleMatching.normalizeTitle("Врата Штейна")
        val ruHit = index.match(
            norms = listOf(ruNorm),
            solids = setOf(ruNorm.replace(" ", "")),
            cores = setOf(TitleMatching.stripDecorativeMarkers(ruNorm))
        )
        assertEquals(9253, ruHit?.entryIds?.firstOrNull())
        assertEquals(
            kotlinIndex!!.match(
                norms = listOf(ruNorm),
                solids = setOf(ruNorm.replace(" ", "")),
                cores = setOf(TitleMatching.stripDecorativeMarkers(ruNorm))
            ),
            ruHit
        )

        // Жизненный цикл: close идемпотентен, после него handle не используется.
        index.close()
        index.close()
        assertNull(
            "match после close должен возвращать null",
            index.match(
                norms = listOf(norm),
                solids = setOf(norm.replace(" ", "")),
                cores = setOf(TitleMatching.stripDecorativeMarkers(norm))
            )
        )

        // Пересоздание после close: новый handle жив и отвечает как эталон.
        val recreated = requireNotNull(ShikiOfflineIndex.parse(json)) {
            "Shiki index не пересоздался"
        }
        try {
            assertEquals(
                9253,
                recreated.match(
                    norms = listOf(norm),
                    solids = setOf(norm.replace(" ", "")),
                    cores = setOf(TitleMatching.stripDecorativeMarkers(norm))
                )?.entryIds?.firstOrNull()
            )
        } finally {
            recreated.close()
        }
        kotlinIndex.close()

        println(
            "[KinoBench] Android Shiki parse native=${"%.0f".format(parseMs)} ms, " +
                "kotlin=${"%.0f".format(kotlinParseMs)} ms"
        )
    }
}
