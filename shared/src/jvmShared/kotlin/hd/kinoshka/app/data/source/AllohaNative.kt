package hd.kinoshka.app.data.source

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import hd.kinoshka.app.data.model.DdbbEpisodeTrack

/**
 * Мост к нативному (Rust) разбору Alloha-каталога.
 *
 * Провайдер ставит платформенный загрузчик ядра: на desktop — [DesktopRustCore],
 * на Android — [AndroidRustCore]. Провайдер возвращает JSON `SourceParse` из
 * C ABI, а декодирование в Kotlin-модель живёт здесь, поэтому обе платформы
 * используют один контракт.
 *
 * Любой `null` (нет провайдера, нет символа в старой DLL/.so, исключение
 * JNI/JNA, битый JSON) означает «нативного результата нет»: вызывающий код
 * уходит на текущий Kotlin-парсер. Порядок `voiceRows`/`tracks` сохраняется
 * как в JSON от Rust.
 */
object AllohaNative {
    interface Provider {
        /** JSON `SourceParse` (camelCase) или null. */
        fun parseCatalogJson(kinopoiskId: Int, catalogJson: String): String?

        /** true/false для Alloha-iframe; null — нативного ответа нет. */
        fun isIframe(url: String): Boolean?

        /** Нормализованное имя перевода или null. */
        fun normalizeName(raw: String): String?
    }

    @Volatile
    var provider: Provider? = null

    /** Разобранный каталог или null, если native недоступен/вернул ошибку. */
    fun parseCatalog(kinopoiskId: Int, catalogJson: String): DdbbStreamResolver.SourceParse? {
        val json = callProvider { it.parseCatalogJson(kinopoiskId, catalogJson) } ?: return null
        return runCatching { decode(json) }.getOrNull()
    }

    /** Результат native-детектора или null, если native недоступен. */
    fun isIframe(url: String): Boolean? = callProvider { it.isIframe(url) }

    /** Нормализованное native-имя или null, если native недоступен. */
    fun normalizeName(raw: String): String? = callProvider { it.normalizeName(raw) }

    private fun decode(json: String): DdbbStreamResolver.SourceParse {
        val root = JsonParser.parseString(json).asJsonObject
        return DdbbStreamResolver.SourceParse(
            sourceName = root.requiredString("sourceName"),
            url = root.requiredString("url"),
            headers = root.stringMap("headers"),
            qualities = root.stringMap("qualities"),
            voiceRows = root.getAsJsonArray("voiceRows")?.map { element ->
                val pair = element.asJsonArray
                require(pair.size() >= 2) { "Alloha SourceParse: bad voiceRows pair" }
                pair[0].asString to pair[1].asString
            } ?: emptyList(),
            tracks = root.getAsJsonArray("tracks")?.map { element ->
                val track = element.asJsonObject
                DdbbEpisodeTrack(
                    dubId = track.requiredString("dubId"),
                    dubTitle = track.requiredString("dubTitle"),
                    seasonNumber = track.requiredInt("seasonNumber"),
                    episodeNumber = track.requiredInt("episodeNumber"),
                    title = track.optionalString("title"),
                    playerUrl = track.requiredString("playerUrl")
                )
            } ?: emptyList(),
            ladders = root.nestedStringMap("ladders"),
            headersByUrl = root.nestedStringMap("headersByUrl")
        )
    }

    private fun JsonObject.stringMap(name: String): Map<String, String> {
        val element = get(name) ?: return emptyMap()
        if (!element.isJsonObject) return emptyMap()
        return element.asJsonObject.toFlatStringMap()
    }

    private fun JsonObject.toFlatStringMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>(size())
        for ((key, value) in entrySet()) {
            if (value.isJsonPrimitive) out[key] = value.asString
        }
        return out
    }

    private fun JsonObject.nestedStringMap(name: String): Map<String, Map<String, String>> {
        val element = get(name) ?: return emptyMap()
        if (!element.isJsonObject) return emptyMap()
        val out = LinkedHashMap<String, Map<String, String>>(element.asJsonObject.size())
        for ((key, value) in element.asJsonObject.entrySet()) {
            if (value.isJsonObject) {
                out[key] = value.asJsonObject.toFlatStringMap()
            }
        }
        return out
    }

    private fun JsonObject.requiredString(name: String): String {
        val element = get(name)
        require(element != null && element.isJsonPrimitive) {
            "Alloha SourceParse: missing $name"
        }
        return element.asString
    }

    private fun JsonObject.requiredInt(name: String): Int {
        val element = get(name)
        require(element != null && element.isJsonPrimitive) {
            "Alloha SourceParse: missing $name"
        }
        return element.asInt
    }

    private fun JsonObject.optionalString(name: String): String? {
        val element = get(name) ?: return null
        if (element.isJsonNull || !element.isJsonPrimitive) return null
        return element.asString
    }

    private inline fun <T> callProvider(call: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { call(active) }.getOrNull()
    }
}
