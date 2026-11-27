package hd.kinoshka.app.player.desktop

import com.google.gson.JsonElement
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

/**
 * Общий контракт desktop-плеера: реализация может быть как прямой JNA-обёрткой
 * libmpv ([MpvPlayer]), так и Rust-ядром kino_core ([RustMpvSession]).
 */
interface MpvSession {
    fun load(url: String): Int
    fun setPaused(paused: Boolean)
    fun isPaused(): Boolean
    fun togglePause(): Boolean
    fun positionSeconds(): Double?
    fun durationSeconds(): Double?
    fun seekTo(seconds: Double)
    fun setSpeed(speed: Float)
    fun speed(): Float
    fun setVolume(percent: Int)
    fun setMuted(muted: Boolean)
    fun setHeaders(headers: Map<String, String>)

    /** Выбор аудиодорожки по mpv-идентификатору (`aid`). */
    fun setAudioTrack(id: Int)

    /** Выбор субтитров по mpv-идентификатору (`sid`); null отключает субтитры. */
    fun setSubtitleTrack(id: Int?)

    /** Переход к главе по её позиции в `chapter-list` (0-based, как `chapter` в mpv). */
    fun setChapter(index: Int)

    /** Точка A A-B повтора в секундах; null снимает точку (`ab-loop-a=no`). */
    fun setAbLoopA(seconds: Double?)

    /** Точка B A-B повтора в секундах; null снимает точку (`ab-loop-b=no`). */
    fun setAbLoopB(seconds: Double?)

    /** Снять обе точки A-B (`ab-loop-a=no` и `ab-loop-b=no`). */
    fun clearAbLoop()
    fun stop(): Int
    fun close()

    /** События mpv; JNA-путь их пока не отдаёт. */
    fun events(): Flow<MpvEvent> = emptyFlow()
}

/**
 * Разобранное событие mpv. Только значения, без native-указателей, поэтому
 * событие безопасно передавать между потоками и хранить в UI-состоянии.
 */
data class MpvEvent(
    val id: Int,
    val name: String,
    val property: String? = null,
    val value: JsonElement? = null,
    val reason: Int? = null,
    val error: Int? = null,
    val replyUserdata: Long? = null,
)

/**
 * Фабрика плеера. По умолчанию используется Rust-ядро; отключить его можно
 * явно через `KINO_PLAYER_CORE=kotlin` или `-Dkino.playerCore=kotlin`.
 * Любая ошибка Rust-инициализации (нет kino_core, нет libmpv, bad init)
 * откатывается на JNA libmpv.
 */
object MpvSessions {
    fun create(wid: Long): MpvSession {
        if (kotlinRequested()) {
            println("MPV: Kotlin/JNA core session (wid=$wid) — выбран KINO_PLAYER_CORE=kotlin")
            return MpvPlayer.create(wid)
        }
        val rust = runCatching { RustMpvSession.create(wid) }
        val session = rust.getOrNull()
        if (session != null) {
            println("MPV: Rust core session (wid=$wid)")
            return session
        }
        val reason = rust.exceptionOrNull()?.message ?: "RustMpvSession.create() == null"
        println("MPV: Rust core недоступен — fallback на JNA libmpv ($reason)")
        return MpvPlayer.create(wid)
    }

    private fun kotlinRequested(): Boolean =
        System.getenv("KINO_PLAYER_CORE")?.equals("kotlin", ignoreCase = true) == true ||
            System.getProperty("kino.playerCore")?.equals("kotlin", ignoreCase = true) == true
}

/**
 * Тонкая JNA-обёртка libmpv — фундамент desktop-плеера.
 * Вывод картинки: mpv рендерит в native-дочернее окно через опцию wid (HWND из Compose-иерархии).
 */
interface LibMpv : Library {
    fun mpv_client_api_version(): NativeLong
    fun mpv_create(): Pointer?
    fun mpv_initialize(handle: Pointer): Int
    fun mpv_set_property_string(handle: Pointer, name: String, value: String): Int
    fun mpv_get_property_string(handle: Pointer, name: String): Pointer?
    fun mpv_free(data: Pointer)
    fun mpv_command(handle: Pointer, args: Array<String?>): Int
    fun mpv_terminate_destroy(handle: Pointer)
}

object MpvNative {
    @Volatile
    private var lib: LibMpv? = null

    fun load(): LibMpv {
        lib?.let { return it }
        synchronized(this) {
            lib?.let { return it }
            searchDir()?.let { System.setProperty("jna.library.path", it) }
            val loaded = try {
                Native.load("mpv", LibMpv::class.java)
            } catch (_: UnsatisfiedLinkError) {
                Native.load("libmpv-2", LibMpv::class.java)
            }
            lib = loaded
            return loaded
        }
    }

    /**
     * Ищем libmpv в MPV_PATH, в `mpv/` рядом с рабочей директорией и в
     * resources-папках packaged-приложения (`app/resources` у jpackage);
     * иначе — системный PATH.
     */
    private fun searchDir(): String? {
        val env = System.getenv("MPV_PATH")?.let(::File)
        if (env != null) {
            when {
                env.isDirectory -> return env.absolutePath
                env.isFile -> return env.parentFile?.absolutePath
            }
        }
        val exeDir = ProcessHandle.current().info().command().orElse(null)
            ?.let(::File)?.parentFile
        val candidates = buildList {
            add(File("mpv"))
            add(File("../mpv"))
            add(File("resources"))
            add(File("app/resources"))
            add(File("app/mpv"))
            add(File("lib/app/resources"))
            add(File("lib/app/mpv"))
            if (exeDir != null) {
                add(File(exeDir, "mpv"))
                add(File(exeDir, "resources"))
                add(File(exeDir, "app/resources"))
                add(File(exeDir, "app/mpv"))
                // Linux jpackage: executable in bin/, app resources in lib/app.
                add(File(exeDir, "../lib/app/resources"))
                add(File(exeDir, "../lib/app/mpv"))
            }
        }
        return candidates.firstOrNull { it.isDirectory && hasMpvLibrary(it) }?.absolutePath
    }

    private fun hasMpvLibrary(dir: File): Boolean {
        val names = setOf(
            "libmpv-2.dll", "mpv-2.dll", "libmpv.dll",
            "libmpv.so.2", "libmpv.so",
            "libmpv.2.dylib", "libmpv.dylib",
        )
        return dir.listFiles()?.any { it.isFile && it.name in names } == true
    }

    /** Дымовая проверка: грузится ли libmpv и какая у неё версия client API. */
    fun probe(): String = try {
        val version = load().mpv_client_api_version().toLong()
        "libmpv подключён — client API ${version shr 16}.${version and 0xFFFF}"
    } catch (t: Throwable) {
        "libmpv не найден (${t.message}). Запустите tools/fetch-libmpv.ps1 или задайте MPV_PATH."
    }
}

/**
 * Одна mpv-сессия, привязанная к native-окну (wid). Создание — после того как
 * целевой HWND реально существует (канвас показан на экране).
 */
class MpvPlayer private constructor(
    private val lib: LibMpv,
    private val handle: Pointer,
) : MpvSession {
    companion object {
        private const val AB_LOOP_OFF = "no"

        fun create(wid: Long): MpvPlayer {
            val lib = MpvNative.load()
            val handle = lib.mpv_create() ?: error("mpv_create() == null")
            // wid=0 — внешнее окно mpv (macOS/Linux fallback и ручной режим).
            if (wid > 0) lib.mpv_set_property_string(handle, "wid", wid.toString())
            lib.mpv_set_property_string(handle, "hwdec", "auto-safe")
            lib.mpv_set_property_string(handle, "keep-open", "always")
            lib.mpv_set_property_string(handle, "input-default-bindings", "no")
            lib.mpv_set_property_string(handle, "osc", "no")
            // Диагностика: пишем лог mpv в stderr (попадает в лог gradle run).
            lib.mpv_set_property_string(handle, "terminal", "yes")
            lib.mpv_set_property_string(handle, "msg-level", "cplayer=v,file=v,vo=v")
            val rc = lib.mpv_initialize(handle)
            if (rc != 0) {
                lib.mpv_terminate_destroy(handle)
                error("mpv_initialize() = $rc")
            }
            return MpvPlayer(lib, handle)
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

    override fun positionSeconds(): Double? = getProperty("time-pos")?.toDoubleOrNull()

    override fun durationSeconds(): Double? = getProperty("duration")?.toDoubleOrNull()

    override fun seekTo(seconds: Double) = setProperty("time-pos", seconds.toString())

    /** Скорость воспроизведения (1.0 = обычная), как speed-меню mpvEx. */
    override fun setSpeed(speed: Float) = setProperty("speed", speed.toString())

    override fun speed(): Float = getProperty("speed")?.toFloatOrNull() ?: 1f

    override fun setVolume(percent: Int) = setProperty("volume", percent.coerceIn(0, 130).toString())

    override fun setMuted(muted: Boolean) = setProperty("mute", if (muted) "yes" else "no")

    /**
     * HTTP-заголовки для сетевых запросов mpv (Referer/User-Agent для Kodik и т.п.).
     * Пустая map сбрасывает свойство в "", чтобы после проксированного потока
     * не остался stale Referer.
     */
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

    override fun stop() = command("stop")

    override fun close() {
        runCatching { lib.mpv_terminate_destroy(handle) }
    }

    private fun command(vararg args: String): Int {
        val argv = arrayOfNulls<String>(args.size + 1)
        args.forEachIndexed { index, arg -> argv[index] = arg }
        return lib.mpv_command(handle, argv)
    }

    private fun setProperty(name: String, value: String) {
        lib.mpv_set_property_string(handle, name, value)
    }

    fun getProperty(name: String): String? {
        val data = lib.mpv_get_property_string(handle, name) ?: return null
        val value = data.getString(0, "UTF-8")
        lib.mpv_free(data)
        return value
    }
}
