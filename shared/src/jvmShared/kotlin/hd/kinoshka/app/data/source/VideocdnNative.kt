package hd.kinoshka.app.data.source

import com.google.gson.JsonParser

/**
 * Мост к нативному (Rust) разбору VideoCDN.
 *
 * Провайдер ставит платформенный загрузчик ядра: на desktop — [DesktopRustCore],
 * на Android — [AndroidRustCore]. Провайдер возвращает JSON из C ABI, а разбор
 * в Kotlin-модели живёт здесь, поэтому обе платформы используют один контракт.
 *
 * Любой `null` (нет провайдера, нет символа в старой DLL/.so, исключение JNI/JNA,
 * битый JSON) означает «нативного результата нет»: вызывающий код уходит на
 * текущий Kotlin-парсер. Пустой список/объект — валидный результат «ничего не
 * нашлось», как и у Kotlin-фолбэка.
 */
object VideocdnNative {
    interface Provider {
        /** JSON-массив `[[quality, url], ...]` или null. */
        fun parseQualityListJson(raw: String): String?

        /** JSON-объект `{translationId: {folderKey: {quality: url}}}` или null. */
        fun parseFilesJson(filesValue: String): String?

        /** JSON-пара `[season, episode]` или null. */
        fun parseFolderKeyJson(key: String): String?
    }

    @Volatile
    var provider: Provider? = null

    /**
     * Упорядоченная лестница качеств или null, если native недоступен/упал.
     * Порядок ключей сохраняется: он задаёт порядок пунктов в меню качеств.
     */
    fun parseQualityList(raw: String): LinkedHashMap<String, String>? {
        val json = callProvider { it.parseQualityListJson(raw) } ?: return null
        return runCatching {
            val array = JsonParser.parseString(json).asJsonArray
            val out = LinkedHashMap<String, String>(array.size())
            for (item in array) {
                val pair = item.asJsonArray
                if (pair.size() < 2) continue
                out[pair[0].asString] = pair[1].asString
            }
            out
        }.getOrNull()
    }

    /**
     * Разбор `files` в форму текущего Kotlin-парсера: translation id ->
     * (folder id или null для фильма) -> упорядоченная лестница качеств.
     * Порядок переводов/папок/качеств сохраняется как в JSON от Rust.
     */
    fun parseFiles(
        filesValue: String
    ): Map<String, Map<String?, Map<String, String>>>? {
        val json = callProvider { it.parseFilesJson(filesValue) } ?: return null
        return runCatching {
            val root = JsonParser.parseString(json).asJsonObject
            val translations =
                LinkedHashMap<String, Map<String?, Map<String, String>>>(root.size())
            for ((translationId, foldersElement) in root.entrySet()) {
                val folders = foldersElement.asJsonObject
                val byFolder = LinkedHashMap<String?, Map<String, String>>(folders.size())
                for ((folderKey, ladderElement) in folders.entrySet()) {
                    val ladder = LinkedHashMap<String, String>()
                    for ((quality, url) in ladderElement.asJsonObject.entrySet()) {
                        ladder[quality] = url.asString
                    }
                    // Rust uses "" for a movie/null folder id; Kotlin's model
                    // (and the existing fallback) uses a null key.
                    byFolder[folderKey.takeIf { it.isNotEmpty() }] = ladder
                }
                translations[translationId] = byFolder
            }
            translations
        }.getOrNull()
    }

    /** `"1_2"` -> `(1, 2)`, либо null (в том числе когда native недоступен). */
    fun parseFolderKey(key: String): Pair<Int, Int>? {
        val json = callProvider { it.parseFolderKeyJson(key) } ?: return null
        return runCatching {
            val pair = JsonParser.parseString(json).asJsonArray
            if (pair.size() != 2) null else pair[0].asInt to pair[1].asInt
        }.getOrNull()
    }

    private inline fun <T> callProvider(call: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { call(active) }.getOrNull()
    }
}
