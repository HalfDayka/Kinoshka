package hd.kinoshka.desktop

import com.google.gson.JsonNull
import com.google.gson.JsonPrimitive
import hd.kinoshka.app.player.desktop.MpvChapter
import hd.kinoshka.app.player.desktop.MpvEvent
import hd.kinoshka.app.player.desktop.RustMpvSession
import hd.kinoshka.app.player.desktop.parseMpvChapterList
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Парсер mpv `chapter-list` и live-проверка глав на реальном mkv
 * (10 c, 3 главы Intro/Middle/End). Live-часть пропускается, если нет
 * kino_core/libmpv или тестового файла.
 */
class MpvChaptersTest {

    // --- parser -----------------------------------------------------------------

    @Test
    fun `parses mpv chapter list preserving order and titles`() {
        val chapters = parseMpvChapterList(REAL_CHAPTER_LIST)

        assertEquals(listOf(0, 1, 2), chapters.map { it.index })
        assertEquals(listOf("Intro", "Middle", "End"), chapters.map { it.title })
        assertEquals(0.0, chapters[0].timeSeconds, 0.001)
        assertEquals(3.0, chapters[1].timeSeconds, 0.001)
        assertEquals(7.0, chapters[2].timeSeconds, 0.001)
    }

    @Test
    fun `null blank broken json and non arrays return empty list`() {
        val inputs = listOf(
            null,
            "",
            "   ",
            "null",
            "not json",
            "{}",
            "{\"chapter-list\":null}",
            "\"chapter-list\"",
            "42",
            "true",
            "[]",
        )
        inputs.forEach { input ->
            assertTrue("вход: $input", parseMpvChapterList(input).isEmpty())
        }
    }

    @Test
    fun `accepts an object containing a chapter list array`() {
        val chapters = parseMpvChapterList(
            """{"chapter-list":[{"title":"Only","time":0.0}]}"""
        )
        assertEquals(1, chapters.size)
        assertEquals(0, chapters.single().index)
        assertEquals("Only", chapters.single().title)
    }

    @Test
    fun `keeps array positions when an entry is malformed and tolerates string values`() {
        val chapters = parseMpvChapterList(
            """
            [
              {"title": "Intro", "time": 0},
              {"title": "Без времени"},
              "not an object",
              {"title": "", "time": "7.5", "id": "ignored"},
              {"title": "Null time", "time": null}
            ]
            """.trimIndent()
        )

        // Индекс — исходная позиция в массиве mpv, а не порядок валидных записей.
        assertEquals(listOf(0, 3), chapters.map { it.index })
        assertEquals("Intro", chapters[0].title)
        assertEquals(0.0, chapters[0].timeSeconds, 0.001)
        assertNull("пустой title нормализуется в null", chapters[1].title)
        assertEquals(7.5, chapters[1].timeSeconds, 0.001)
    }

    @Test
    fun `missing optional title becomes null and zero time is valid`() {
        val chapters = parseMpvChapterList("""[{"time":0.0},{"title":"  End  ","time":9.9}]""")

        assertEquals(2, chapters.size)
        assertNull(chapters[0].title)
        assertEquals(0.0, chapters[0].timeSeconds, 0.001)
        assertEquals("End", chapters[1].title)
        assertEquals(9.9, chapters[1].timeSeconds, 0.001)
    }

    @Test
    fun `chapter list event value is unwrapped to json text`() {
        val json = """[{"title":"Intro","time":0.0}]"""

        assertEquals(json, PlayerEventReducer.chapterListJsonOrNull(JsonPrimitive(json)))
        assertEquals(json, PlayerEventReducer.chapterListJsonOrNull(parseArray(json)))
        assertNull(PlayerEventReducer.chapterListJsonOrNull(JsonNull.INSTANCE))
        assertNull(PlayerEventReducer.chapterListJsonOrNull(null))
    }

    @Test
    fun `chapter index event value accepts int64 number and string`() {
        assertEquals(2, PlayerEventReducer.intOrNull(JsonPrimitive(2)))
        assertEquals(3, PlayerEventReducer.intOrNull(JsonPrimitive("3")))
        assertNull(PlayerEventReducer.intOrNull(JsonPrimitive(true)))
        assertNull(PlayerEventReducer.intOrNull(JsonPrimitive("chapter")))
        assertNull(PlayerEventReducer.intOrNull(JsonNull.INSTANCE))
        assertNull(PlayerEventReducer.intOrNull(null))
    }

    // --- live mpv ---------------------------------------------------------------

    /**
     * Загружает C:\Temp\opencode\kino-tracks-chapters.mkv через настоящий
     * [RustMpvSession], ждёт chapter-list из 3 глав, затем setChapter(2)
     * и проверяет, что `chapter` = 2, а `time-pos` ушёл к началу третьей
     * главы (~7 c).
     */
    @Test
    fun `rust session observes three chapters and switches to the third`() {
        val sample = sampleFile()
        val session = RustMpvSession.create(0)
        assumeTrue("RustMpvSession не создался (libmpv/init)", session != null)
        val active = session!!

        try {
            // Не даём тесту проигрывать звук; главы доступны и на паузе.
            active.setPaused(true)
            val seen = mutableListOf<MpvEvent>()
            var chapters: List<MpvChapter> = emptyList()

            active.load(sample.absolutePath)
            val loaded = runBlocking {
                withTimeoutOrNull(LIVE_TIMEOUT_MS) {
                    active.events().firstOrNull { event ->
                        seen += event
                        if (event.name == "property-change" && event.property == "chapter-list") {
                            chapters = parseMpvChapterList(
                                PlayerEventReducer.chapterListJsonOrNull(event.value)
                            )
                            println(
                                "MPV chapter-list event: ${chapters.size} chapters " +
                                    chapters.joinToString { "${it.index}:${it.title}@${it.timeSeconds}" }
                            )
                        }
                        chapters.size == 3 && seen.any { it.property == "chapter" }
                    }
                }
            }

            assertNotNull("chapter-list с 3 главами не пришёл", loaded)
            assertEquals(listOf(0, 1, 2), chapters.map { it.index })
            assertEquals(listOf("Intro", "Middle", "End"), chapters.map { it.title })
            // mpv может сдвинуть времена на начало таймлайна контейнера
            // (у этого mkv — на -0.08 c), поэтому проверяем интервалы.
            assertEquals(3.0, chapters[1].timeSeconds - chapters[0].timeSeconds, 0.05)
            assertEquals(4.0, chapters[2].timeSeconds - chapters[1].timeSeconds, 0.05)
            assertEquals(7.0, chapters[2].timeSeconds, 0.25)

            // userdata 7/8 из standardObservations RustMpvSession.
            val chapterListEvent = seen.last {
                it.name == "property-change" && it.property == "chapter-list"
            }
            assertEquals(7L, chapterListEvent.replyUserdata)
            val initialChapterEvent = seen.first { it.property == "chapter" }
            assertEquals(8L, initialChapterEvent.replyUserdata)
            assertEquals(0, PlayerEventReducer.intOrNull(initialChapterEvent.value))

            val expectedStart = chapters[2].timeSeconds
            active.setChapter(2)

            var chapterIndex: Int? = null
            var timePos: Double? = null
            var chapterEvent: MpvEvent? = null
            val switched = runBlocking {
                withTimeoutOrNull(LIVE_TIMEOUT_MS) {
                    active.events().firstOrNull { event ->
                        if (event.name != "property-change") return@firstOrNull false
                        when (event.property) {
                            "chapter" -> {
                                chapterIndex = PlayerEventReducer.intOrNull(event.value)
                                chapterEvent = event
                            }
                            "time-pos" -> timePos = PlayerEventReducer.numberOrNull(event.value)
                        }
                        val pos = timePos
                        chapterIndex == 2 && pos != null && abs(pos - expectedStart) < 1.0
                    }
                }
            }

            println("MPV chapter switch: chapter=$chapterIndex time-pos=$timePos")
            assertNotNull("chapter не переключился на 2 (time-pos=$timePos)", switched)
            assertEquals(2, chapterIndex)
            // userdata 8 из standardObservations RustMpvSession.
            assertEquals(8L, chapterEvent?.replyUserdata)
            assertNotNull("time-pos не пришёл после setChapter(2)", timePos)
            assertTrue(
                "time-pos=$timePos, ожидали ~$expectedStart",
                abs(timePos!! - expectedStart) < 1.0,
            )
        } finally {
            active.close()
        }
    }

    // --- helpers ----------------------------------------------------------------

    private fun sampleFile(): File {
        val configured = System.getenv("KINO_CHAPTERS_SAMPLE")
            ?: System.getProperty("kino.chapters.sample")
        val file = File(configured ?: DEFAULT_SAMPLE)
        assumeTrue("нет тестового mkv: ${file.absolutePath}", file.isFile)
        return file
    }

    private fun parseArray(json: String) =
        com.google.gson.JsonParser.parseString(json)

    private companion object {
        const val LIVE_TIMEOUT_MS = 20_000L
        const val DEFAULT_SAMPLE = "C:\\Temp\\opencode\\kino-tracks-chapters.mkv"

        /** Реальная форма chapter-list: title + time; id игнорируется. */
        val REAL_CHAPTER_LIST = """
            [
              {"title":"Intro","time":0.000000},
              {"title":"Middle","time":3.000000,"id":1},
              {"title":"End","time":7.000000,"id":2}
            ]
        """.trimIndent()
    }
}
