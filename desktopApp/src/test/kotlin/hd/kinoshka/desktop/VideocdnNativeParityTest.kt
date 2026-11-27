package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.VideocdnNative
import hd.kinoshka.app.data.source.WebmasterStreamSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Parity desktop JNA: C ABI VideoCDN и исторический Kotlin-парсер должны
 * выдавать одинаковые данные на golden-входах. Если Rust-ядро не собрано,
 * native-тесты пропускаются; fallback-тест работает всегда.
 */
class VideocdnNativeParityTest {

    private val qualityRaw =
        "[1080p]//cdn.example/movie/1080.mp4 or https://backup/1080.mp4," +
            "[720p]https://cdn.example/720.mp4,[480p]//cdn.example/480.mp4"

    private val filesValue =
        """{&quot;0&quot;:&quot;&quot;,&quot;615&quot;:&quot;[{\&quot;file\&quot;:\&quot;[1080p]//h/x/a.mp4,[720p]//h/x/b.mp4\&quot;}]&quot;,&quot;616&quot;:&quot;[{\&quot;folder\&quot;:[{\&quot;id\&quot;:\&quot;1_1\&quot;,\&quot;file\&quot;:\&quot;[720p]//h/s1e1.mp4\&quot;},{\&quot;id\&quot;:\&quot;1_2\&quot;,\&quot;file\&quot;:\&quot;[1080p]//h/s1e2.mp4\&quot;}]}]&quot;}"""

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            VideocdnNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = VideocdnNative.provider
        VideocdnNative.provider = null
        return try {
            block()
        } finally {
            VideocdnNative.provider = saved
        }
    }

    @Test
    fun `quality list native matches kotlin fallback and keeps order`() {
        requireNative()

        val native = VideocdnNative.parseQualityList(qualityRaw)
        assertNotNull("native quality list не разобрался", native)
        val kotlin = kotlinOnly { WebmasterStreamSources.parseVideocdnQualityList(qualityRaw) }

        assertEquals(kotlin, native)
        assertEquals(listOf("1080p", "720p", "480p"), native!!.keys.toList())
        assertEquals("https://cdn.example/movie/1080.mp4", native["1080p"])
        assertEquals("https://cdn.example/720.mp4", native["720p"])
        assertEquals("https://cdn.example/480.mp4", native["480p"])
    }

    @Test
    fun `files native matches kotlin fallback and keeps ladder order`() {
        requireNative()

        val native = VideocdnNative.parseFiles(filesValue)
        assertNotNull("native files не разобрались", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVideocdnFiles(filesValue).perTranslation
        }

        assertEquals(kotlin, native)

        val by615 = native!!["615"]
        assertNotNull(by615)
        assertEquals(
            listOf("1080p", "720p"),
            by615!![null]!!.keys.toList(),
        )
        assertEquals("https://h/x/a.mp4", by615[null]!!["1080p"])
        assertEquals("https://h/x/b.mp4", by615[null]!!["720p"])

        val by616 = native["616"]
        assertNotNull(by616)
        assertEquals(listOf("1_1", "1_2"), by616!!.keys.toList())
        assertEquals("https://h/s1e1.mp4", by616["1_1"]!!["720p"])
        assertEquals("https://h/s1e2.mp4", by616["1_2"]!!["1080p"])
        assertNull(by616[null])
    }

    @Test
    fun `files preserve upstream translation and folder order`() {
        requireNative()

        // 700 before 699 and 1_10 before 1_2: episode order must not be sorted.
        val payload =
            """{&quot;700&quot;:&quot;[{\&quot;folder\&quot;:[{\&quot;id\&quot;:\&quot;1_10\&quot;,\&quot;file\&quot;:\&quot;[720p]//h/e10.mp4\&quot;},{\&quot;id\&quot;:\&quot;1_2\&quot;,\&quot;file\&quot;:\&quot;[720p]//h/e2.mp4\&quot;}]}]&quot;,&quot;699&quot;:&quot;[{\&quot;id\&quot;:\&quot;\&quot;,\&quot;file\&quot;:\&quot;[1080p]//h/movie.mp4\&quot;}]&quot;}"""

        val native = VideocdnNative.parseFiles(payload)
        assertNotNull("native files не разобрались", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVideocdnFiles(payload).perTranslation
        }

        assertEquals(kotlin, native)
        assertEquals(listOf("700", "699"), native!!.keys.toList())
        assertEquals(listOf("1_10", "1_2"), native["700"]!!.keys.toList())
        assertEquals(listOf(null), native["699"]!!.keys.toList())
    }

    @Test
    fun `folder key native returns pair and rejects malformed keys`() {
        requireNative()

        assertEquals(1 to 2, VideocdnNative.parseFolderKey("1_2"))
        assertNull(VideocdnNative.parseFolderKey("1_2_3"))
        assertNull(VideocdnNative.parseFolderKey("movie"))
        assertNull(VideocdnNative.parseFolderKey(""))
    }

    @Test
    fun `kotlin fallback still parses when no native provider is installed`() {
        val ladder = kotlinOnly {
            WebmasterStreamSources.parseVideocdnQualityList(qualityRaw)
        }
        assertEquals(listOf("1080p", "720p", "480p"), ladder.keys.toList())

        val files = kotlinOnly {
            WebmasterStreamSources.parseVideocdnFiles(filesValue)
        }
        assertEquals(setOf("615", "616"), files.perTranslation.keys)
        assertTrue(files.perTranslation.getValue("616").containsKey("1_1"))
    }
}
