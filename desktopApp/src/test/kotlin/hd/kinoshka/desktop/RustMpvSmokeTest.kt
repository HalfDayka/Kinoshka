package hd.kinoshka.desktop

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.jna.Pointer
import hd.kinoshka.app.player.desktop.KinoMpvFormat
import hd.kinoshka.app.player.desktop.KinoMpvLibrary
import hd.kinoshka.app.player.desktop.KinoMpvNative
import hd.kinoshka.app.player.desktop.MpvEvent
import hd.kinoshka.app.player.desktop.RustMpvSession
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Дымовой тест Rust-плеера (kino_core + динамически загруженный libmpv).
 * Видео/аудио не нужны: везде `vo=null`, `ao=null`, `idle=yes`.
 * Если ядро или libmpv не собраны, тест пропускается.
 */
class RustMpvSmokeTest {

    private fun library(): KinoMpvLibrary {
        val lib = KinoMpvNative.load()
        assumeTrue(
            "kino_core не собран/не найден — запустите :desktopApp:cargoBuild",
            lib != null,
        )
        assumeTrue(
            "libmpv не найден (kino_mpv_api_version() == 0)",
            KinoMpvNative.apiVersion() != 0,
        )
        return lib!!
    }

    /** Создаёт handle с options и инициализирует его. */
    private fun nullPlayer(lib: KinoMpvLibrary): Pointer {
        val handle = lib.kino_mpv_create()
        assumeTrue("kino_mpv_create() == null", handle != null)
        val active = handle!!
        var configured = false
        try {
            assertEquals(0, lib.kino_mpv_set_option_string(active, "vo", "null"))
            assertEquals(0, lib.kino_mpv_set_option_string(active, "ao", "null"))
            assertEquals(0, lib.kino_mpv_set_option_i64(active, "idle", 1L))
            assertEquals(0, lib.kino_mpv_initialize(active))
            configured = true
            return active
        } finally {
            if (!configured) lib.kino_mpv_destroy(active)
        }
    }

    private fun waitEventName(lib: KinoMpvLibrary, handle: Pointer, timeoutMs: Int): String? {
        val pointer = lib.kino_mpv_wait_event_json(handle, timeoutMs) ?: return null
        val text = try {
            pointer.getString(0, "UTF-8")
        } finally {
            lib.kino_string_free(pointer)
        }
        return runCatching {
            JsonParser.parseString(text).asJsonObject.get("name").asString
        }.getOrNull()
    }

    /**
     * Ждёт `property-change` по имени свойства, отбрасывая остальные события.
     * [predicate] позволяет дождаться конкретного значения, а не первой
     * (начальной) нотификации.
     */
    private fun waitPropertyEvent(
        lib: KinoMpvLibrary,
        handle: Pointer,
        property: String,
        timeoutMs: Int = 5_000,
        predicate: (JsonObject) -> Boolean = { true },
    ): JsonObject? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val pointer = lib.kino_mpv_wait_event_json(handle, 100) ?: return null
            val event = try {
                JsonParser.parseString(pointer.getString(0, "UTF-8")).asJsonObject
            } finally {
                lib.kino_string_free(pointer)
            }
            if (event.get("name")?.asString == "property-change" &&
                event.get("property")?.asString == property &&
                predicate(event)
            ) {
                return event
            }
        }
        return null
    }

    private fun JsonObject.doubleValue(): Double? =
        get("value")?.takeUnless { it.isJsonNull }?.asDouble

    private fun JsonObject.booleanValue(): Boolean? =
        get("value")?.takeUnless { it.isJsonNull }?.asBoolean

    @Test
    fun `create initialize set and get volume then destroy twice`() {
        val lib = library()
        val handle = nullPlayer(lib)
        try {
            assertEquals(0, lib.kino_mpv_set_property_string(handle, "volume", "42.5"))
            val volume = lib.kino_mpv_get_property_string(handle, "volume")
            assertNotNull("volume должен читаться", volume)
            try {
                val value = volume!!.getString(0, "UTF-8").toDouble()
                assertEquals(42.5, value, 0.01)
            } finally {
                volume?.let { lib.kino_string_free(it) }
            }
        } finally {
            lib.kino_mpv_destroy(handle)
            // Повторный destroy по тому же указателю — no-op (Rust-реестр handles).
            lib.kino_mpv_destroy(handle)
        }
    }

    @Test
    fun `twenty create initialize destroy cycles`() {
        val lib = library()
        repeat(20) {
            val handle = nullPlayer(lib)
            lib.kino_mpv_destroy(handle)
        }
    }

    @Test
    fun `observe volume and pause emits property change then unobserve`() {
        val lib = library()
        val handle = nullPlayer(lib)
        val volumeUserdata = 1L
        val pauseUserdata = 2L
        try {
            assertTrue(
                "kino_mpv_observe_property(volume) failed",
                lib.kino_mpv_observe_property(
                    handle,
                    volumeUserdata,
                    "volume",
                    KinoMpvFormat.DOUBLE,
                ) >= 0,
            )
            assertTrue(
                "kino_mpv_observe_property(pause) failed",
                lib.kino_mpv_observe_property(
                    handle,
                    pauseUserdata,
                    "pause",
                    KinoMpvFormat.FLAG,
                ) >= 0,
            )

            assertEquals(0, lib.kino_mpv_set_property_string(handle, "volume", "37.5"))
            assertEquals(0, lib.kino_mpv_set_property_string(handle, "pause", "yes"))

            val volume = waitPropertyEvent(lib, handle, "volume") { event ->
                event.doubleValue()?.let { abs(it - 37.5) < 0.01 } == true
            }
            assertNotNull("нет property-change volume=37.5", volume)
            assertEquals(volumeUserdata, volume!!.get("replyUserdata").asLong)
            assertEquals(37.5, volume.doubleValue()!!, 0.01)

            val pause = waitPropertyEvent(lib, handle, "pause") { event ->
                event.booleanValue() == true
            }
            assertNotNull("нет property-change pause=true", pause)
            assertEquals(pauseUserdata, pause!!.get("replyUserdata").asLong)
            assertTrue(pause.booleanValue()!!)

            assertTrue(
                "kino_mpv_unobserve_property(volume) failed",
                lib.kino_mpv_unobserve_property(handle, volumeUserdata) >= 0,
            )
            assertTrue(
                "kino_mpv_unobserve_property(pause) failed",
                lib.kino_mpv_unobserve_property(handle, pauseUserdata) >= 0,
            )
        } finally {
            lib.kino_mpv_destroy(handle)
            // Повторный destroy — no-op.
            lib.kino_mpv_destroy(handle)
        }
    }

    @Test
    fun `rust session observes volume and pause events and closes twice`() {
        library()
        val session = RustMpvSession.create(0)
        assumeTrue("RustMpvSession не создался (libmpv/init)", session != null)
        val active = session!!
        try {
            active.setVolume(33)
            active.setPaused(true)

            val seen = mutableListOf<MpvEvent>()
            val matched = runBlocking {
                withTimeoutOrNull(8_000) {
                    active.events().firstOrNull { event ->
                        seen += event
                        val volume = seen.any {
                            it.name == "property-change" &&
                                it.property == "volume" &&
                                abs((it.value?.takeUnless { value -> value.isJsonNull }?.asDouble ?: Double.NaN) - 33.0) < 0.01
                        }
                        val pause = seen.any {
                            it.name == "property-change" &&
                                it.property == "pause" &&
                                it.value?.asBoolean == true
                        }
                        volume && pause
                    }
                }
            }
            assertNotNull("events() не отдал property-change volume/pause", matched)

            val volume = seen.first {
                it.property == "volume" &&
                    abs((it.value?.takeUnless { value -> value.isJsonNull }?.asDouble ?: Double.NaN) - 33.0) < 0.01
            }
            // userdata из стандартного набора RustMpvSession: volume=4, pause=3.
            assertEquals(4L, volume.replyUserdata)
            val pause = seen.first { it.property == "pause" && it.value?.asBoolean == true }
            assertEquals(3L, pause.replyUserdata)
        } finally {
            active.close()
            // Повторный close идемпотентен и не трогает уже уничтоженный handle.
            active.close()
        }
    }

    @Test
    fun `wait event timeout returns none json`() {
        val lib = library()
        val handle = nullPlayer(lib)
        try {
            // `idle=yes` асинхронно постит idle после initialize — дожидаемся его,
            // чтобы очередь событий была действительно пустой.
            val deadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < deadline) {
                if (waitEventName(lib, handle, 100) == "idle") break
            }
            // Сливаем всё, что успело встать в очередь за idle.
            repeat(256) {
                if (waitEventName(lib, handle, 0) == "none") return@repeat
            }

            val name = waitEventName(lib, handle, 100)
            assertNotNull("wait_event_json(100) не вернул JSON", name)
            assertEquals("none", name)
        } finally {
            lib.kino_mpv_destroy(handle)
        }
    }
}
