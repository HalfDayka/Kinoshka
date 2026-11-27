package hd.kinoshka.desktop

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import hd.kinoshka.app.player.desktop.KinoMpvFormat
import hd.kinoshka.app.player.desktop.KinoMpvLibrary
import hd.kinoshka.app.player.desktop.KinoMpvNative
import hd.kinoshka.app.player.desktop.MpvTrack
import hd.kinoshka.app.player.desktop.parseMpvTrackList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Парсер mpv `track-list` и live-проверка на реальном mkv (2 audio + 2 sub).
 * Live-часть пропускается, если нет kino_core/libmpv или тестового файла.
 */
class MpvTracksTest {

    // --- parser -----------------------------------------------------------------

    @Test
    fun `parses real mpv track list with two audio and two subtitles`() {
        val tracks = parseMpvTrackList(REAL_TRACK_LIST)

        // Видео отфильтровано, порядок аудио/субтитров сохранён.
        assertEquals(listOf(2, 3, 4, 5), tracks.map { it.id })
        assertTrue(tracks.none { it.type == "video" })

        val russian = tracks.single { it.id == 2 }
        assertEquals(MpvTrack.TYPE_AUDIO, russian.type)
        assertTrue(russian.isAudio)
        assertEquals("Russian", russian.title)
        assertEquals("rus", russian.lang)
        assertTrue(russian.selected)
        assertFalse(russian.external)
        assertEquals("mp3", russian.codec)
        // mpv отдаёт demux-channel-count, а не channels.
        assertEquals(2, russian.channels)

        val english = tracks.single { it.id == 3 }
        assertEquals("English", english.title)
        assertEquals("eng", english.lang)
        assertFalse(english.selected)
        assertEquals(2, english.channels)

        val russianSubs = tracks.single { it.id == 4 }
        assertEquals(MpvTrack.TYPE_SUBTITLE, russianSubs.type)
        assertTrue(russianSubs.isSubtitle)
        assertEquals("Russian subs", russianSubs.title)
        assertEquals("subrip", russianSubs.codec)

        val englishSubs = tracks.single { it.id == 5 }
        assertTrue(englishSubs.isSubtitle)
        assertTrue(englishSubs.selected)
        assertTrue(englishSubs.external)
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
            "{\"track-list\":null}",
            "\"track-list\"",
            "42",
            "[]",
        )
        inputs.forEach { input ->
            assertTrue("вход: $input", parseMpvTrackList(input).isEmpty())
        }
    }

    @Test
    fun `skips video and malformed entries but keeps tolerant values`() {
        val json = """
            [
              {"id": 1, "type": "video", "title": "Video"},
              {"type": "audio", "title": "Без id"},
              {"id": 8, "type": "audio", "title": "String flags",
               "selected": "yes", "external": "no", "codec": "aac", "channels": "6"},
              {"id": "9", "type": "subtitle", "title": "String id", "selected": true},
              {"id": 10, "type": "attachment", "title": "Font"},
              "not an object"
            ]
        """.trimIndent()

        val tracks = parseMpvTrackList(json)
        assertEquals(listOf(8, 9), tracks.map { it.id })
        assertTrue(tracks[0].selected)
        assertFalse(tracks[0].external)
        assertEquals(6, tracks[0].channels)
        assertTrue(tracks[1].selected)
        assertTrue(tracks[1].isSubtitle)
    }

    @Test
    fun `missing optional fields become null and empty strings are normalized`() {
        val tracks = parseMpvTrackList(
            """
            [
              {"id": 1, "type": "audio", "title": "", "lang": null,
               "selected": false, "external": false}
            ]
            """.trimIndent()
        )

        assertEquals(1, tracks.size)
        val track = tracks.single()
        assertEquals(null, track.title)
        assertEquals(null, track.lang)
        assertEquals(null, track.channels)
        assertEquals(null, track.codec)
    }

    @Test
    fun `accepts an object containing a track list array`() {
        val tracks = parseMpvTrackList(
            """{"track-list":[{"id": 3, "type": "subtitle", "selected": true}]}"""
        )
        assertEquals(1, tracks.size)
        assertEquals(3, tracks.single().id)
        assertTrue(tracks.single().isSubtitle)
    }

    // --- live mpv ---------------------------------------------------------------

    /**
     * Загружает C:\Temp\opencode\kino-tracks.mkv в headless mpv (vo/ao=null),
     * ждёт track-list с 2 audio + 2 sub, затем переключает aid/sid и проверяет,
     * что mpv применил выбор.
     */
    @Test
    fun `rust mpv reports two audio and two subtitles and switches aid and sid`() {
        val sample = sampleFile()
        val lib = KinoMpvNative.load()
        assumeTrue("kino_core не собран/не найден — запустите :desktopApp:cargoBuild", lib != null)
        assumeTrue("libmpv не найден", KinoMpvNative.apiVersion() != 0)
        val activeLib = lib!!

        val handle = activeLib.kino_mpv_create()
        assumeTrue("kino_mpv_create() == null", handle != null)
        val h = handle!!
        try {
            assertEquals(0, activeLib.kino_mpv_set_option_string(h, "vo", "null"))
            assertEquals(0, activeLib.kino_mpv_set_option_string(h, "ao", "null"))
            assertEquals(0, activeLib.kino_mpv_set_option_i64(h, "idle", 1L))
            assertEquals(0, activeLib.kino_mpv_set_option_string(h, "pause", "yes"))
            // Не зависим от пользовательского mpv.conf: он может отключить
            // авто-выбор субтитров или подгрузить скрипты.
            assertEquals(0, activeLib.kino_mpv_set_option_string(h, "config", "no"))
            assertEquals(0, activeLib.kino_mpv_set_option_string(h, "load-scripts", "no"))
            assertEquals(0, activeLib.kino_mpv_initialize(h))

            assertTrue(
                "observe track-list failed",
                activeLib.kino_mpv_observe_property(
                    h,
                    TRACK_LIST_USERDATA,
                    "track-list",
                    KinoMpvFormat.STRING,
                ) >= 0,
            )
            assertEquals(
                0,
                KinoMpvNative.command(
                    activeLib,
                    h,
                    listOf("loadfile", sample.absolutePath, "replace"),
                ),
            )

            var lastJson: String? = null
            var audio: List<MpvTrack> = emptyList()
            var subtitles: List<MpvTrack> = emptyList()
            val deadline = System.currentTimeMillis() + LIVE_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val event = nextEvent(activeLib, h) ?: break
                if (!event.isTrackListEvent()) continue
                val json = PlayerEventReducer.trackListJsonOrNull(event.get("value"))
                lastJson = json
                val parsed = parseMpvTrackList(json)
                audio = parsed.filter { it.isAudio }
                subtitles = parsed.filter { it.isSubtitle }
                println(
                    "MPV track-list event: audio=${audio.size} subs=${subtitles.size} " +
                        "selectedAudio=${audio.filter { it.selected }.map { it.id }} " +
                        "selectedSubs=${subtitles.filter { it.selected }.map { it.id }}"
                )
                // Ждём не только список, но и назначенные mpv дорожки по умолчанию:
                // первый track-list после loadfile может прийти до выбора selected.
                if (audio.size == 2 && subtitles.size == 2 &&
                    audio.any { it.selected } && subtitles.any { it.selected }
                ) {
                    break
                }
            }

            println("MPV live track-list: $lastJson")
            assertEquals("audio tracks, track-list=$lastJson", 2, audio.size)
            assertEquals("subtitle tracks, track-list=$lastJson", 2, subtitles.size)
            assertTrue("ни одна аудиодорожка не selected", audio.any { it.selected })
            assertTrue("ни одна субтитровая дорожка не selected", subtitles.any { it.selected })

            val targetAudio = audio.first { !it.selected }
            assertEquals(
                0,
                activeLib.kino_mpv_set_property_string(h, "aid", targetAudio.id.toString()),
            )
            assertEquals(
                "aid после переключения",
                targetAudio.id.toString(),
                getString(activeLib, h, "aid"),
            )
            val afterAudio = waitTrackList(activeLib, h) { parsed ->
                parsed.any { it.isAudio && it.id == targetAudio.id && it.selected }
            }
            assertNotNull("track-list не подтвердил выбор аудио ${targetAudio.id}", afterAudio)

            val targetSubtitle = subtitles.first { !it.selected }
            assertEquals(
                0,
                activeLib.kino_mpv_set_property_string(h, "sid", targetSubtitle.id.toString()),
            )
            assertEquals(
                "sid после переключения",
                targetSubtitle.id.toString(),
                getString(activeLib, h, "sid"),
            )
            val afterSubtitle = waitTrackList(activeLib, h) { parsed ->
                parsed.any { it.isSubtitle && it.id == targetSubtitle.id && it.selected }
            }
            assertNotNull("track-list не подтвердил выбор субтитров ${targetSubtitle.id}", afterSubtitle)

            assertEquals(0, activeLib.kino_mpv_set_property_string(h, "sid", "no"))
            assertNotEquals(
                targetSubtitle.id.toString(),
                getString(activeLib, h, "sid"),
            )
            val afterOff = waitTrackList(activeLib, h) { parsed ->
                parsed.none { it.isSubtitle && it.selected }
            }
            assertNotNull("track-list не подтвердил отключение субтитров (sid=no)", afterOff)
        } finally {
            activeLib.kino_mpv_destroy(h)
        }
    }

    // --- live helpers -----------------------------------------------------------

    private fun sampleFile(): File {
        val configured = System.getenv("KINO_TRACKS_SAMPLE")
            ?: System.getProperty("kino.tracks.sample")
        val file = File(configured ?: DEFAULT_SAMPLE)
        assumeTrue("нет тестового mkv: ${file.absolutePath}", file.isFile)
        return file
    }

    private fun nextEvent(lib: KinoMpvLibrary, handle: com.sun.jna.Pointer): JsonObject? {
        val pointer = lib.kino_mpv_wait_event_json(handle, 200) ?: return null
        val text = try {
            pointer.getString(0, "UTF-8")
        } finally {
            lib.kino_string_free(pointer)
        }
        return runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
    }

    private fun JsonObject.isTrackListEvent(): Boolean =
        get("name")?.asString == "property-change" &&
            get("property")?.asString == "track-list"

    private fun waitTrackList(
        lib: KinoMpvLibrary,
        handle: com.sun.jna.Pointer,
        timeoutMs: Int = 5_000,
        predicate: (List<MpvTrack>) -> Boolean,
    ): List<MpvTrack>? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val event = nextEvent(lib, handle) ?: return null
            if (!event.isTrackListEvent()) continue
            val parsed = parseMpvTrackList(
                PlayerEventReducer.trackListJsonOrNull(event.get("value"))
            )
            if (predicate(parsed)) return parsed
        }
        return null
    }

    private fun getString(lib: KinoMpvLibrary, handle: com.sun.jna.Pointer, name: String): String? {
        val pointer = lib.kino_mpv_get_property_string(handle, name) ?: return null
        return try {
            pointer.getString(0, "UTF-8")
        } finally {
            lib.kino_string_free(pointer)
        }
    }

    private companion object {
        const val LIVE_TIMEOUT_MS = 20_000
        const val TRACK_LIST_USERDATA = 77L
        const val DEFAULT_SAMPLE = "C:\\Temp\\opencode\\kino-tracks.mkv"

        /** Реальный JSON из mpv 0.4x: video + 2 audio + 2 subtitle. */
        val REAL_TRACK_LIST = """
            [
              {
                "id": 1,
                "type": "video",
                "src-id": 1,
                "title": "Sample",
                "lang": "und",
                "image": false,
                "albumart": false,
                "default": true,
                "forced": false,
                "dependent": false,
                "visual-impaired": false,
                "hearing-impaired": false,
                "external": false,
                "selected": true,
                "codec": "h264",
                "codec-desc": "H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10",
                "demux-w": 1280,
                "demux-h": 720,
                "demux-fps": 30.0
              },
              {
                "id": 2,
                "type": "audio",
                "src-id": 1,
                "title": "Russian",
                "lang": "rus",
                "image": false,
                "albumart": false,
                "default": true,
                "forced": false,
                "dependent": false,
                "visual-impaired": false,
                "hearing-impaired": false,
                "external": false,
                "selected": true,
                "codec": "mp3",
                "demux-channel-count": 2,
                "demux-channels": "stereo",
                "demux-samplerate": 48000
              },
              {
                "id": 3,
                "type": "audio",
                "src-id": 2,
                "title": "English",
                "lang": "eng",
                "external": false,
                "selected": false,
                "codec": "mp3",
                "demux-channel-count": 2
              },
              {
                "id": 4,
                "type": "sub",
                "src-id": 3,
                "title": "Russian subs",
                "lang": "rus",
                "external": false,
                "selected": false,
                "codec": "subrip"
              },
              {
                "id": 5,
                "type": "sub",
                "src-id": 4,
                "title": "English subs",
                "lang": "eng",
                "external": true,
                "selected": true,
                "codec": "subrip"
              }
            ]
        """.trimIndent()
    }
}
