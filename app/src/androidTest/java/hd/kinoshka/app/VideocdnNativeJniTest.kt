package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.VideocdnNative
import hd.kinoshka.app.data.source.WebmasterStreamSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * JNI smoke для VideoCDN на реальном `libkino_core.so`.
 *
 * Запуск: `:app:connectedDebugAndroidTest --tests "*VideocdnNativeJniTest*"`.
 * Если `.so` не попала в APK (например, собрана с `-Pkino.rust.skip=true`),
 * тесты пропускаются через Assume, а не падают.
 */
@RunWith(AndroidJUnit4::class)
class VideocdnNativeJniTest {

    private val qualityRaw =
        "[1080p]//cdn.example/movie/1080.mp4 or https://backup/1080.mp4," +
            "[720p]https://cdn.example/720.mp4,[480p]//cdn.example/480.mp4"

    private val filesValue =
        """{&quot;0&quot;:&quot;&quot;,&quot;615&quot;:&quot;[{\&quot;file\&quot;:\&quot;[1080p]//h/x/a.mp4,[720p]//h/x/b.mp4\&quot;}]&quot;,&quot;616&quot;:&quot;[{\&quot;folder\&quot;:[{\&quot;id\&quot;:\&quot;1_1\&quot;,\&quot;file\&quot;:\&quot;[720p]//h/s1e1.mp4\&quot;},{\&quot;id\&quot;:\&quot;1_2\&quot;,\&quot;file\&quot;:\&quot;[1080p]//h/s1e2.mp4\&quot;}]}]&quot;}"""

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "libkino_core.so / JNI VideoCDN provider недоступен",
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
    fun qualityListGoesThroughJniAndMatchesKotlin() {
        requireNative()

        val native = VideocdnNative.parseQualityList(qualityRaw)
        assertNotNull("JNI quality list не разобрался", native)
        val kotlin = kotlinOnly { WebmasterStreamSources.parseVideocdnQualityList(qualityRaw) }

        assertEquals(kotlin, native)
        assertEquals(listOf("1080p", "720p", "480p"), native!!.keys.toList())
        assertEquals("https://cdn.example/movie/1080.mp4", native["1080p"])
        assertEquals("https://cdn.example/720.mp4", native["720p"])
        assertEquals("https://cdn.example/480.mp4", native["480p"])
    }

    @Test
    fun filesGoThroughJniAndMatchKotlin() {
        requireNative()

        val native = VideocdnNative.parseFiles(filesValue)
        assertNotNull("JNI files не разобрались", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVideocdnFiles(filesValue).perTranslation
        }

        assertEquals(kotlin, native)

        val by615 = native!!["615"]
        assertNotNull(by615)
        assertEquals(listOf("1080p", "720p"), by615!![null]!!.keys.toList())
        assertEquals("https://h/x/a.mp4", by615[null]!!["1080p"])

        val by616 = native["616"]
        assertNotNull(by616)
        assertEquals(listOf("1_1", "1_2"), by616!!.keys.toList())
        assertEquals("https://h/s1e1.mp4", by616["1_1"]!!["720p"])
        assertEquals("https://h/s1e2.mp4", by616["1_2"]!!["1080p"])
        assertNull(by616[null])
    }

    @Test
    fun filesPreserveUpstreamOrder() {
        requireNative()

        // 700 before 699 and 1_10 before 1_2: JNI must not sort episode folders.
        val payload =
            """{&quot;700&quot;:&quot;[{\&quot;folder\&quot;:[{\&quot;id\&quot;:\&quot;1_10\&quot;,\&quot;file\&quot;:\&quot;[720p]//h/e10.mp4\&quot;},{\&quot;id\&quot;:\&quot;1_2\&quot;,\&quot;file\&quot;:\&quot;[720p]//h/e2.mp4\&quot;}]}]&quot;,&quot;699&quot;:&quot;[{\&quot;id\&quot;:\&quot;\&quot;,\&quot;file\&quot;:\&quot;[1080p]//h/movie.mp4\&quot;}]&quot;}"""

        val native = VideocdnNative.parseFiles(payload)
        assertNotNull("JNI files не разобрались", native)
        val kotlin = kotlinOnly {
            WebmasterStreamSources.parseVideocdnFiles(payload).perTranslation
        }

        assertEquals(kotlin, native)
        assertEquals(listOf("700", "699"), native!!.keys.toList())
        assertEquals(listOf("1_10", "1_2"), native["700"]!!.keys.toList())
    }

    @Test
    fun folderKeyGoesThroughJni() {
        requireNative()

        assertEquals(1 to 2, VideocdnNative.parseFolderKey("1_2"))
        assertNull(VideocdnNative.parseFolderKey("1_2_3"))
        assertNull(VideocdnNative.parseFolderKey("movie"))
    }
}
