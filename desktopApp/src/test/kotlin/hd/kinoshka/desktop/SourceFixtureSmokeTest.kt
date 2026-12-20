package hd.kinoshka.desktop

import org.junit.Assert.assertTrue
import org.junit.Test

class SourceFixtureSmokeTest {

    @Test
    fun `reads shared fixture via kino fixtures property`() {
        val text = SourceFixtureLoader.text("manifests/master_basic.m3u8")
        assertTrue(text.contains("#EXTM3U"))
        assertTrue(text.contains("RESOLUTION="))
    }
}
