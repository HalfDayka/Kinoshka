package hd.kinoshka.app.player.desktop

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.jna.Pointer
import com.sun.jna.ptr.DoubleByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

/**
 * Плеер поверх Rust-ядра kino_core: libmpv загружается самим ядром динамически.
 *
 * Все FFI-вызовы (команды, свойства и `wait_event_json`) сериализованы одним
 * lock'ом, поэтому [close] не может освободить handle между проверкой и
 * обращением. Уничтожение идемпотентно и происходит ровно один раз.
 */
class RustMpvSession private constructor(
    private val lib: KinoMpvLibrary,
    initialHandle: Pointer,
) : MpvSession {
    companion object {
        private const val AB_LOOP_OFF = "no"

        private data class Observation(val userdata: Long, val name: String, val format: Int)

        /**
         * Стандартный набор mpvEx-свойств. `userdata` 1..8 возвращается в
         * `replyUserdata` события `property-change`; `format` — mpv_format из
         * client.h ([KinoMpvFormat]).
         */
        private val standardObservations = listOf(
            Observation(1L, "time-pos", KinoMpvFormat.DOUBLE),
            Observation(2L, "duration", KinoMpvFormat.DOUBLE),
            Observation(3L, "pause", KinoMpvFormat.FLAG),
            Observation(4L, "volume", KinoMpvFormat.DOUBLE),
            Observation(5L, "mute", KinoMpvFormat.FLAG),
            Observation(6L, "track-list", KinoMpvFormat.STRING),
            Observation(7L, "chapter-list", KinoMpvFormat.STRING),
            Observation(8L, "chapter", KinoMpvFormat.INT64),
        )

        /** null — kino_core не загрузился, libmpv недоступен или init упал. */
        fun create(wid: Long): RustMpvSession? {
            val lib = KinoMpvNative.load() ?: return null
            val handle = runCatching { lib.kino_mpv_create() }.getOrNull() ?: return null
            val session = RustMpvSession(lib, handle)
            return try {
                session.configure(wid)
                session
            } catch (t: Throwable) {
                println("[Kino] Rust mpv init failed: ${t.message}")
                session.close()
                null
            }
        }
    }

    private val lock = Any()
    private var handle: Pointer? = initialHandle
    private var closed = false

    private fun configure(wid: Long) {
        val current = handle ?: error("kino_mpv_create() == null")
        // wid=0 — внешнее окно mpv (macOS/Linux fallback и ручной режим).
        if (wid > 0) lib.kino_mpv_set_option_i64(current, "wid", wid)
        lib.kino_mpv_set_option_string(current, "hwdec", "auto-safe")
        lib.kino_mpv_set_option_string(current, "keep-open", "always")
        lib.kino_mpv_set_option_string(current, "input-default-bindings", "no")
        lib.kino_mpv_set_option_string(current, "osc", "no")
        lib.kino_mpv_set_option_string(current, "terminal", "yes")
        lib.kino_mpv_set_option_string(current, "msg-level", "cplayer=v,file=v,vo=v")
        val rc = lib.kino_mpv_initialize(current)
        check(rc >= 0) { "kino_mpv_initialize() = $rc" }

        // Наблюдение best-effort: отсутствие символа/свойства не должно
        // валить инициализацию плеера.
        standardObservations.forEach { observation ->
            val observeRc = runCatching {
                lib.kino_mpv_observe_property(
                    current,
                    observation.userdata,
                    observation.name,
                    observation.format,
                )
            }.getOrDefault(Int.MIN_VALUE)
            if (observeRc < 0) {
                println("[Kino] mpv observe ${observation.name} failed: $observeRc")
            }
        }
    }

    override fun load(url: String): Int = command("loadfile", url, "replace")

    override fun setPaused(paused: Boolean) = setProperty("pause", if (paused) "yes" else "no")

    override fun isPaused(): Boolean = getProperty("pause") == "yes"

    override fun togglePause(): Boolean {
        val next = !isPaused()
        setPaused(next)
        return next
    }

    override fun positionSeconds(): Double? = getDouble("time-pos")

    override fun durationSeconds(): Double? = getDouble("duration")

    override fun seekTo(seconds: Double) = setProperty("time-pos", seconds.toString())

    override fun setSpeed(speed: Float) = setProperty("speed", speed.toString())

    override fun speed(): Float = (getDouble("speed") ?: 1.0).toFloat()

    override fun setVolume(percent: Int) =
        setProperty("volume", percent.coerceIn(0, 130).toString())

    override fun setMuted(muted: Boolean) = setProperty("mute", if (muted) "yes" else "no")

    override fun setHeaders(headers: Map<String, String>) {
        setProperty(
            "http-header-fields",
            headers.entries.joinToString(",") {
                "${it.key}: ${it.value.replace(",", "\\,")}"
            },
        )
    }

    override fun setAudioTrack(id: Int) = setProperty("aid", id.toString())

    override fun setSubtitleTrack(id: Int?) = setProperty("sid", id?.toString() ?: "no")

    override fun setChapter(index: Int) = setProperty("chapter", index.toString())

    override fun setAbLoopA(seconds: Double?) = setProperty("ab-loop-a", abLoopValue(seconds))

    override fun setAbLoopB(seconds: Double?) = setProperty("ab-loop-b", abLoopValue(seconds))

    override fun clearAbLoop() {
        setProperty("ab-loop-a", AB_LOOP_OFF)
        setProperty("ab-loop-b", AB_LOOP_OFF)
    }

    /** mpv принимает секунды строкой; `no` — штатное снятие точки. */
    private fun abLoopValue(seconds: Double?): String = seconds?.toString() ?: AB_LOOP_OFF

    override fun stop(): Int = command("stop")

    override fun close() {
        val toDestroy = synchronized(lock) {
            if (closed) return
            closed = true
            val current = handle
            handle = null
            if (current != null) {
                // Best-effort unobserve до destroy: снимает подписки в libmpv,
                // ошибки игнорируем — свойства всё равно умрут вместе с handle.
                standardObservations.forEach { observation ->
                    runCatching {
                        lib.kino_mpv_unobserve_property(current, observation.userdata)
                    }
                }
            }
            current
        }
        if (toDestroy != null) {
            runCatching { lib.kino_mpv_destroy(toDestroy) }
        }
    }

    /**
     * Холодный Flow: один `wait_event_json(100)` за итерацию на Dispatchers.IO.
     * `none` — это таймаут, а не событие, поэтому пропускается. Поток
     * завершается при [close] или ошибке ожидания.
     */
    override fun events(): Flow<MpvEvent> = flow {
        while (currentCoroutineContext().isActive) {
            val json = waitEventJson(100) ?: break
            val event = parseEvent(json)
            if (event == null || event.name == "none") continue
            emit(event)
        }
    }.flowOn(Dispatchers.IO)

    private fun command(vararg args: String): Int = synchronized(lock) {
        val current = handle
        if (closed || current == null) return@synchronized -1
        runCatching { KinoMpvNative.command(lib, current, args.toList()) }.getOrDefault(-1)
    }

    private fun setProperty(name: String, value: String) {
        synchronized(lock) {
            val current = handle
            if (closed || current == null) return@synchronized
            runCatching { lib.kino_mpv_set_property_string(current, name, value) }
            Unit
        }
    }

    private fun getProperty(name: String): String? = synchronized(lock) {
        val current = handle
        if (closed || current == null) return@synchronized null
        val data = runCatching {
            lib.kino_mpv_get_property_string(current, name)
        }.getOrNull() ?: return@synchronized null
        try {
            data.getString(0, "UTF-8")
        } finally {
            runCatching { lib.kino_string_free(data) }
        }
    }

    private fun getDouble(name: String): Double? {
        val out = DoubleByReference(0.0)
        val rc = synchronized(lock) {
            val current = handle
            if (closed || current == null) return@synchronized Int.MIN_VALUE
            runCatching {
                lib.kino_mpv_get_property_double(current, name, out)
            }.getOrDefault(Int.MIN_VALUE)
        }
        return if (rc >= 0) out.value else null
    }

    private fun waitEventJson(timeoutMs: Int): String? = synchronized(lock) {
        val current = handle
        if (closed || current == null) return@synchronized null
        val data = runCatching {
            lib.kino_mpv_wait_event_json(current, timeoutMs)
        }.getOrNull() ?: return@synchronized null
        try {
            data.getString(0, "UTF-8")
        } finally {
            runCatching { lib.kino_string_free(data) }
        }
    }

    private fun parseEvent(json: String): MpvEvent? = runCatching {
        val obj = JsonParser.parseString(json).asJsonObject
        MpvEvent(
            id = obj.intOrNull("id") ?: 0,
            name = obj.stringOrNull("name") ?: "unknown",
            property = obj.stringOrNull("property"),
            value = obj.elementOrNull("value"),
            reason = obj.intOrNull("reason"),
            error = obj.intOrNull("error"),
            replyUserdata = obj.longOrNull("replyUserdata"),
        )
    }.getOrNull()

    private fun JsonObject.elementOrNull(name: String): JsonElement? =
        get(name)?.takeUnless { it.isJsonNull }

    private fun JsonObject.stringOrNull(name: String): String? =
        elementOrNull(name)?.asString

    private fun JsonObject.intOrNull(name: String): Int? =
        elementOrNull(name)?.asInt

    private fun JsonObject.longOrNull(name: String): Long? =
        elementOrNull(name)?.asLong
}
