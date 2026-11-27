package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.DdbbTurboNative
import hd.kinoshka.app.data.source.DesktopRustCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Base64

/**
 * Проверяет, что desktop реально загружает Rust-ядро и что C ABI
 * возвращает те же turbo-записи, что ожидает Kotlin-разбор.
 *
 * Тест запускается только вместе с `:desktopApp:test`, где Gradle уже
 * собрал библиотеку и передал `-Dkino.core.lib=...`.
 */
class RustCoreTest {

    private fun obfuscate(json: String): String {
        val payload = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        return "TU7OIX3m1TZWcJbYJa2VBWKETvEJCLzkwvf6qPVMqnvvwzRcUhGajjnQPbCYWIBNlKeKWX1w" +
            payload.substring(0, 40) + "//dS91L3U=F" + payload.substring(40)
    }

    private fun sampleConfig(): String = """
        {"lang":"en","id":"player","file":[
            {"title":"(RU) DUB","t1":"","file":"[240p]https://cdn.example/a240.mp4,[720p]https://cdn.example/a720.mp4,[Auto]https://cdn.example/a/index.m3u8"},
            {"title":"(RU) MVO","t1":"","file":"[720p]https://cdn.example/b720.mp4,[Auto]https://cdn.example/b/index.m3u8"}
        ]}
    """.trimIndent()

    /** Без собранной библиотеки native-тесты пропускаются, а не падают. */
    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DdbbTurboNative.windowProvider != null &&
                DdbbTurboNative.entriesProvider != null &&
                DdbbTurboNative.qualitiesProvider != null,
        )
    }

    @Test
    fun `rust core is loaded`() {
        requireNative()
        assertNotNull("window provider должен быть подключён", DdbbTurboNative.windowProvider)
        assertNotNull("entries provider должен быть подключён", DdbbTurboNative.entriesProvider)
        assertNotNull("qualities provider должен быть подключён", DdbbTurboNative.qualitiesProvider)
    }

    @Test
    fun `decodes and parses turbo config through native library`() {
        requireNative()
        val blob = obfuscate(sampleConfig())

        val decoded = DdbbTurboNative.windowProvider?.invoke(blob)
        assertNotNull(decoded)
        assertTrue(decoded!!.contains("\"file\""))

        val entries = DdbbTurboNative.entriesProvider?.invoke(blob)
        assertNotNull(entries)
        assertEquals(2, entries!!.size)
        assertEquals("(RU) DUB", entries[0].rawTitle.trim('"'))
        assertEquals(3, entries[0].ladder.size)

        val qualities = DdbbTurboNative.qualitiesProvider?.invoke(blob)
        assertNotNull(qualities)
        val byLabel = qualities!!.toMap()
        assertEquals("https://cdn.example/a240.mp4", byLabel["240p"])
        assertEquals("https://cdn.example/a720.mp4", byLabel["720p"])
        assertEquals("https://cdn.example/a/index.m3u8", byLabel["Auto"])
        // Порядок важен для выпадающего списка качеств.
        assertEquals("240p", qualities.first().first)
    }

    @Test
    fun `garbage blob is an empty authoritative result`() {
        requireNative()
        val entries = DdbbTurboNative.entriesProvider?.invoke("not-a-valid-blob")
        assertNotNull(entries)
        assertTrue(entries!!.isEmpty())
    }
}
