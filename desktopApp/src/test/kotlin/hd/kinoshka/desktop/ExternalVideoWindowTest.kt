package hd.kinoshka.desktop

import hd.kinoshka.app.player.desktop.KinoMpvNative
import hd.kinoshka.app.player.desktop.MpvSessions
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Проверка fallback-пути для macOS/Linux: mpv открывает собственное окно
 * (`wid=0`), а Rust-сессия загружает локальный файл. На CI/headless skip,
 * запускается вручную: `KINO_TEST_EXTERNAL_VIDEO=1`.
 */
class ExternalVideoWindowTest {

    @Test
    fun externalWindowLoadsLocalClip() = runBlocking {
        assumeTrue(
            "set KINO_TEST_EXTERNAL_VIDEO=1 for the windowed smoke test",
            System.getenv("KINO_TEST_EXTERNAL_VIDEO") == "1"
        )
        assumeTrue("kino_core не собран", KinoMpvNative.load() != null)
        assumeTrue("libmpv не найден", KinoMpvNative.apiVersion() != 0)

        val clip = File("../app/src/androidTest/assets/kino-test.mp4").absoluteFile
        assumeTrue("нет тестового клипа: $clip", clip.isFile)

        val session = runCatching { MpvSessions.create(0L) }.getOrNull()
        assertNotNull("MpvSessions.create(0) вернул null", session)
        try {
            session!!.load(clip.absolutePath)
            val loaded = withTimeoutOrNull(20_000) {
                session.events().firstOrNull { it.name == "file-loaded" }
            }
            assertNotNull("внешнее окно mpv не прислало file-loaded", loaded)
        } finally {
            session!!.close()
        }
    }
}
