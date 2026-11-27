package hd.kinoshka.app.data.source

import org.json.JSONArray

/**
 * Мост к нативному (Rust) HLS-download-планировщику: выбор варианта, разбор
 * сегментов/Range/ключей, локальный VOD-плейлист и AES-128-CBC.
 *
 * HTTP, файлы, прогресс и foreground service остаются в Kotlin.
 */
object DownloadNative {
    interface Provider {
        fun pickVariant(
            masterBody: String,
            baseUrl: String,
            preferredQuality: String?
        ): String?

        fun segmentsJson(body: String, baseUrl: String): String?
        fun localPlaylist(initName: String?, writtenJson: String): String?
        fun decrypt(cipher: ByteArray, key: ByteArray, iv: ByteArray): ByteArray?
    }

    @Volatile
    var provider: Provider? = null

    fun pickVariant(
        masterBody: String,
        baseUrl: String,
        preferredQuality: String?
    ): String? = call { it.pickVariant(masterBody, baseUrl, preferredQuality) }
        ?.takeIf(String::isNotBlank)

    fun segmentsJson(body: String, baseUrl: String): String? =
        call { it.segmentsJson(body, baseUrl) }

    fun localPlaylist(
        initName: String?,
        written: List<Pair<String, Double>>
    ): String? {
        val rows = JSONArray()
        written.forEach { (name, duration) ->
            rows.put(JSONArray().apply {
                put(name)
                put(duration)
            })
        }
        return call { it.localPlaylist(initName, rows.toString()) }
    }

    fun decrypt(cipher: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? =
        call { it.decrypt(cipher, key, iv) }

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
