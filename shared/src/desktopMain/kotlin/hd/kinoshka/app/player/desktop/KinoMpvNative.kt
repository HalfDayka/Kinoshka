package hd.kinoshka.app.player.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.DoubleByReference
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/**
 * Значения `mpv_format` из client.h. Используются в [KinoMpvLibrary.kino_mpv_observe_property]
 * и в [RustMpvSession]; не заменять магическими числами.
 */
object KinoMpvFormat {
    const val NONE = 0
    const val STRING = 1
    const val OSD_STRING = 2
    const val FLAG = 3
    const val INT64 = 4
    const val DOUBLE = 5
}

/**
 * C ABI Rust-ядра kino_core (feature `mpv`). Все строки — UTF-8, все
 * возвращённые ядром строки освобождаются через [kino_string_free].
 */
interface KinoMpvLibrary : Library {
    fun kino_mpv_api_version(): Int
    fun kino_mpv_create(): Pointer?
    fun kino_mpv_set_option_string(handle: Pointer, name: String, value: String): Int
    fun kino_mpv_set_option_i64(handle: Pointer, name: String, value: Long): Int
    fun kino_mpv_initialize(handle: Pointer): Int
    fun kino_mpv_destroy(handle: Pointer)
    fun kino_mpv_command(handle: Pointer, argc: Int, argv: Pointer): Int
    fun kino_mpv_set_property_string(handle: Pointer, name: String, value: String): Int
    fun kino_mpv_get_property_string(handle: Pointer, name: String): Pointer?
    fun kino_mpv_get_property_double(handle: Pointer, name: String, out: DoubleByReference): Int
    fun kino_mpv_observe_property(handle: Pointer, userdata: Long, name: String, format: Int): Int
    fun kino_mpv_unobserve_property(handle: Pointer, userdata: Long): Int
    fun kino_mpv_wait_event_json(handle: Pointer, timeoutMs: Int): Pointer?
    fun kino_string_free(ptr: Pointer)
}

/**
 * Загрузчик kino_core для desktop-плеера.
 *
 * Порядок: env `KINO_CORE_LIB`, затем `-Dkino.core.lib`, затем извлечение
 * bundled-копии из classpath (`/native/<os>-<arch>/kino_core.dll` — её кладёт
 * `desktopApp/build.gradle.kts`), затем обычный `Native.load("kino_core")`
 * (java.library.path/PATH). Если библиотека не найдена, [load] возвращает
 * null — плеер откатывается на JNA libmpv.
 */
object KinoMpvNative {
    private const val LIB_BASE = "kino_core"

    private val loadOptions = mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")

    @Volatile
    private var library: KinoMpvLibrary? = null

    @Volatile
    private var loadAttempted = false

    @Volatile
    var libraryPath: String? = null
        private set

    @Synchronized
    fun load(): KinoMpvLibrary? {
        library?.let { return it }
        if (loadAttempted) return null
        loadAttempted = true

        val explicit = System.getenv("KINO_CORE_LIB")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("kino.core.lib")?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            val candidate = File(explicit)
            val nameOrPath = if (candidate.isFile) candidate.absolutePath else explicit
            loadPath(nameOrPath)?.let { return publish(it, nameOrPath) }
        }

        // Основной загрузчик уже мог извлечь kino_core из classpath. Используем
        // тот же файл, чтобы в процессе не было двух копий Rust-ядра.
        hd.kinoshka.app.data.source.DesktopRustCore.loadedLibraryPath
            ?.takeIf { it.isNotBlank() }
            ?.let { path -> loadPath(path)?.let { return publish(it, path) } }

        // Упакованное приложение: DLL лежит в jar как ресурс и копируется во
        // временную папку (Windows держит DLL загруженной до конца процесса).
        val resource = "/native/${osTag()}-${archTag()}/${libraryFileName()}"
        val bundled = extractBundled(resource)
        if (bundled != null) {
            loadPath(bundled.absolutePath)?.let { return publish(it, bundled.absolutePath) }
        }

        val loaded = loadPath(LIB_BASE)
        if (loaded != null) {
            return publish(loaded, null)
        }
        println("[Kino] kino_core не найден (java.library.path/PATH)")
        return null
    }

    private fun publish(loaded: KinoMpvLibrary, path: String?): KinoMpvLibrary {
        library = loaded
        libraryPath = path
        if (path != null) {
            println("[Kino] kino_core загружен: $path")
        }
        return loaded
    }

    private fun loadPath(nameOrPath: String): KinoMpvLibrary? =
        runCatching {
            Native.load(nameOrPath, KinoMpvLibrary::class.java, loadOptions)
        }.onFailure {
            println("[Kino] kino_core не загружен из $nameOrPath: ${it.message}")
        }.getOrNull()

    private fun extractBundled(resource: String): File? {
        val input = KinoMpvNative::class.java.getResourceAsStream(resource) ?: return null
        return runCatching {
            input.use { stream ->
                val dir = Files.createTempDirectory("kino-core").toFile()
                val target = File(dir, libraryFileName())
                Files.copy(stream, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                target
            }
        }.onFailure {
            println("[Kino] не удалось извлечь $resource: ${it.message}")
        }.getOrNull()
    }

    private fun libraryFileName(): String = when {
        osTag() == "windows" -> "$LIB_BASE.dll"
        osTag() == "macos" -> "lib$LIB_BASE.dylib"
        else -> "lib$LIB_BASE.so"
    }

    private fun osTag(): String {
        val os = System.getProperty("os.name").lowercase(Locale.ROOT)
        return when {
            os.contains("win") -> "windows"
            os.contains("mac") || os.contains("darwin") -> "macos"
            else -> "linux"
        }
    }

    private fun archTag(): String {
        val arch = System.getProperty("os.arch").lowercase(Locale.ROOT)
        return when {
            arch.contains("aarch64") || arch.contains("arm64") -> "arm64"
            arch.contains("arm") -> "arm"
            else -> "x64"
        }
    }

    /** Версия client API libmpv; 0 — ядро или libmpv недоступны. */
    fun apiVersion(): Int = runCatching {
        load()?.kino_mpv_api_version() ?: 0
    }.getOrDefault(0)

    /**
     * Вызов `kino_mpv_command` с NULL-терминированным массивом UTF-8 строк.
     * Память живёт до возврата из libmpv и освобождается в finally.
     */
    fun command(lib: KinoMpvLibrary, handle: Pointer, args: List<String>): Int {
        val strings = ArrayList<Memory>(args.size)
        var pointers: Memory? = null
        try {
            args.forEach { arg ->
                val bytes = arg.toByteArray(Charsets.UTF_8)
                val memory = Memory(bytes.size.toLong() + 1)
                memory.write(0, bytes, 0, bytes.size)
                memory.setByte(bytes.size.toLong(), 0)
                strings += memory
            }
            pointers = Memory(Native.POINTER_SIZE.toLong() * (args.size + 1))
            val stride = Native.POINTER_SIZE.toLong()
            strings.forEachIndexed { index, memory ->
                pointers.setPointer(index * stride, memory)
            }
            pointers.setPointer(args.size * stride, null)
            return lib.kino_mpv_command(handle, args.size, pointers)
        } finally {
            pointers?.close()
            strings.forEach { runCatching { it.close() } }
        }
    }
}
