package hd.kinoshka.app.data.source

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Мост к нативному индексу Shikimori. Держит opaque handle в Rust, поэтому
 * карты (десятки тысяч ключей) не пересылаются через FFI на каждый матч.
 *
 * Владелец [Delegate] — [ShikiOfflineIndex]: он закрывает делегат при
 * завершении жизни индекса. После [Delegate.close] матчи не выполняются.
 */
object ShikiIndexNative {
    interface Delegate : AutoCloseable {
        fun match(
            norms: List<String>,
            solids: Set<String>,
            cores: Set<String>
        ): ShikiOfflineIndex.Match?

        /** Освобождает ресурсы; реализация обязана быть идемпотентной. */
        override fun close() = Unit
    }

    interface Provider {
        fun parse(jsonBytes: ByteArray): Delegate?
    }

    @Volatile
    var provider: Provider? = null

    fun buildQuery(
        norms: List<String>,
        solids: Set<String>,
        cores: Set<String>
    ): String {
        val query = JsonObject()
        query.add("norms", JsonArray().apply { norms.forEach { add(it) } })
        query.add("solids", JsonArray().apply { solids.forEach { add(it) } })
        query.add("cores", JsonArray().apply { cores.forEach { add(it) } })
        return query.toString()
    }

    fun parseMatch(json: String?): ShikiOfflineIndex.Match? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JsonParser.parseString(json).asJsonObject
            val ids = root.getAsJsonArray("entryIds")?.map { it.asInt }.orEmpty()
            val level = root.get("level")?.asString ?: return null
            if (ids.isEmpty()) null else ShikiOfflineIndex.Match(ids, level)
        }.getOrNull()
    }
}

/**
 * Делегат поверх opaque handle из Rust.
 *
 * [lock] сериализует FFI-вызов и освобождение: [close] не может освободить
 * handle, пока [match] его использует, а после [close] новые матчи сразу
 * возвращают null. Построение query и разбор JSON идут вне lock.
 */
internal class NativeShikiDelegate(
    handle: Long,
    private val matchJson: (Long, String) -> String?,
    private val free: (Long) -> Unit
) : ShikiIndexNative.Delegate {
    private val lock = Any()
    private var handle = handle

    override fun match(
        norms: List<String>,
        solids: Set<String>,
        cores: Set<String>
    ): ShikiOfflineIndex.Match? {
        // Query собирается до lock: тяжёлая сериализация не блокирует close.
        val query = ShikiIndexNative.buildQuery(norms, solids, cores)
        val json = synchronized(lock) {
            val current = handle
            if (current == 0L) return null
            runCatching { matchJson(current, query) }.getOrNull()
        }
        // JSON-разбор — тоже вне lock.
        return ShikiIndexNative.parseMatch(json)
    }

    override fun close() {
        // Забираем handle под lock и обнуляем: повторный close — no-op.
        val current = synchronized(lock) {
            val value = handle
            handle = 0L
            value
        }
        if (current != 0L) {
            // Освобождение вне lock: free не должен ждать завершения match.
            runCatching { free(current) }
        }
    }
}
