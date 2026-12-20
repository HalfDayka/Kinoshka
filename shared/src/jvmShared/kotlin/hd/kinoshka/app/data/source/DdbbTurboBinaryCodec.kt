package hd.kinoshka.app.data.source

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Декодер бинарного ответа Rust-ядра. Формат общий для desktop (JNA) и
 * Android (JNI), поэтому разбор живёт в jvmShared, а не в платформенных
 * загрузчиках.
 *
 * little-endian:
 * `u32 count` + записи/пары, каждая строка — `u32 len` + UTF-8 bytes.
 * Public for unit tests (:app depends on :shared as a separate module).
 */
object DdbbTurboBinaryCodec {
    fun decodeEntries(bytes: ByteArray): List<DdbbTurboNative.Entry>? = runCatching {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count < 0 || count > 100_000) return null
        ArrayList<DdbbTurboNative.Entry>(count).apply {
            repeat(count) {
                val title = readString(buf)
                val labelLength = buf.int
                val label = if (labelLength == -1) null else readString(buf, labelLength)
                val ladderCount = buf.int
                if (ladderCount < 0 || ladderCount > 100) return null
                val ladder = ArrayList<Pair<String, String>>(ladderCount)
                repeat(ladderCount) {
                    val quality = readString(buf)
                    val url = readString(buf)
                    ladder += quality to url
                }
                add(DdbbTurboNative.Entry(title, label, ladder))
            }
        }
    }.getOrNull()

    fun decodePairs(bytes: ByteArray): List<Pair<String, String>>? = runCatching {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count < 0 || count > 100) return null
        ArrayList<Pair<String, String>>(count).apply {
            repeat(count) {
                val quality = readString(buf)
                val url = readString(buf)
                add(quality to url)
            }
        }
    }.getOrNull()

    private fun readString(buf: ByteBuffer): String = readString(buf, buf.int)

    private fun readString(buf: ByteBuffer, length: Int): String {
        if (length < 0 || length > buf.remaining()) return ""
        val bytes = ByteArray(length)
        buf.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }
}
