package hd.kinoshka.app.data.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SourceFixtureSmokeTest {

    @Test
    fun `reads basic HLS master manifest`() {
        val text = SourceFixtureLoader.text("manifests/master_basic.m3u8")
        assertTrue("Ожидался заголовок #EXTM3U", text.lineSequence().first().trim() == "#EXTM3U")
        assertTrue("Нет BANDWIDTH=", text.contains("BANDWIDTH="))
        assertTrue("Нет варианта 720p", text.contains("RESOLUTION=1280x720"))
        assertTrue("Нет варианта 1080p", text.contains("RESOLUTION=1920x1080"))
        assertTrue("Нет URI на *.invalid", text.contains("https://cdn.fixture.invalid/"))
    }

    @Test
    fun `reads multi-audio manifest`() {
        val text = SourceFixtureLoader.text("manifests/master_multi_audio.m3u8")
        assertTrue(text.contains("#EXTM3U"))
        assertTrue(text.contains("#EXT-X-MEDIA:TYPE=AUDIO"))
        assertTrue(text.contains("GROUP-ID=\"audio\""))
        assertTrue(text.contains("LANGUAGE=\"ru\""))
        assertTrue(text.contains("LANGUAGE=\"en\""))
        assertTrue(text.contains("NAME=\"Russian\""))
        assertTrue(text.contains("URI=\"https://cdn.fixture.invalid/"))
        assertTrue(text.contains("RESOLUTION=1920x1080"))
        assertTrue(text.contains("AUDIO=\"audio\""))
    }

    @Test
    fun `reads multi-audio subtitles manifest`() {
        val text = SourceFixtureLoader.text("manifests/master_multi_audio_subtitles.m3u8")
        assertTrue(text.contains("#EXTM3U"))
        assertTrue(text.contains("#EXT-X-MEDIA:TYPE=AUDIO"))
        assertTrue(text.contains("#EXT-X-MEDIA:TYPE=SUBTITLES"))
        assertTrue(text.contains("SUBTITLES=\"subs\""))
    }

    @Test
    fun `reads intentionally invalid manifest`() {
        val text = SourceFixtureLoader.text("manifests/master_invalid.m3u8")
        assertTrue("Фикстура не должна быть пустой", text.isNotBlank())
        assertFalse("Битый плейлист не должен содержать #EXTM3U", text.contains("#EXTM3U"))
    }

    @Test
    fun `all fixture urls use reserved invalid domains`() {
        val files = buildList {
            addAll(SourceFixtureLoader.list("manifests"))
            if (SourceFixtureLoader.path("sources").isDirectory) {
                addAll(SourceFixtureLoader.list("sources"))
            }
        }
        assertTrue("В test-fixtures/manifests должен быть хотя бы один файл", files.isNotEmpty())

        // Шаблоны ссылок содержат плейсхолдеры качеств ([...], %s), которые не парсит
        // java.net.URI; хост берём из префикса, а разделители списков (запятая/скобки)
        // не даём склеивать соседние URL в один.
        val urlRegex = Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s"'<>,\[\]{}]+""")
        val hostRegex = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://([^/?#:\s]+)""")
        val violations = mutableListOf<String>()
        for (relativePath in files) {
            val content = SourceFixtureLoader.text(relativePath)
            for (match in urlRegex.findAll(content)) {
                val raw = match.value.trimEnd(';', ')', ']', '}')
                val host = hostRegex.find(raw)?.groupValues?.get(1)?.lowercase()
                if (host == null || !host.endsWith(".invalid")) {
                    violations += "$relativePath: ${match.value} (host=$host)"
                }
            }
        }
        if (violations.isNotEmpty()) {
            fail(
                "URL-хосты в test-fixtures должны быть только на *.invalid:\n" +
                    violations.joinToString("\n")
            )
        }
    }
}
