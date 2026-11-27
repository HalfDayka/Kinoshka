package hd.kinoshka.app.data.source

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import hd.kinoshka.app.data.model.DdbbEpisodeTrack

/**
 * Мост к нативному (Rust) разбору VideoHUB.
 *
 * Провайдер ставит платформенный загрузчик ядра: на desktop — [DesktopRustCore],
 * на Android — [AndroidRustCore]. Он возвращает JSON из C ABI, а декодирование
 * в Kotlin-модели живёт здесь, поэтому обе платформы используют один контракт.
 *
 * Любой `null` (нет провайдера, нет символа в старой DLL/.so, исключение JNI/JNA,
 * битый JSON) означает «нативного результата нет»: вызывающий код уходит на
 * текущий Kotlin-парсер. Порядок `voiceRows`/`tracks`/качеств сохраняется как в
 * JSON от Rust.
 */
object VideoHubNative {
    interface Provider {
        /** JSON `SourceParse` (camelCase) для сериала или null. */
        fun parsePlaylistJson(json: String, isSeries: Boolean): String?

        /** Упорядоченный JSON-объект `{quality: url}` или null. */
        fun parseVideoJson(json: String): String?

        /** true/false для `videohub://`; null — нативного ответа нет. */
        fun isLazyLink(url: String): Boolean?
    }

    @Volatile
    var provider: Provider? = null

    /** Разобранный плейлист или null, если native недоступен/вернул ошибку. */
    fun parsePlaylist(json: String, isSeries: Boolean): DdbbStreamResolver.SourceParse? {
        val native = callProvider { it.parsePlaylistJson(json, isSeries) } ?: return null
        return runCatching { decodeSourceParse(native) }.getOrNull()
    }

    /**
     * Упорядоченная лестница качеств или null. Пустой объект считается
     * отрицательным результатом, как и пустой `sources` у Kotlin-парсера.
     */
    fun parseVideo(json: String): LinkedHashMap<String, String>? {
        val native = callProvider { it.parseVideoJson(json) } ?: return null
        return runCatching {
            val root = JsonParser.parseString(native).asJsonObject
            val ladder = LinkedHashMap<String, String>(root.size())
            for ((quality, url) in root.entrySet()) {
                if (url.isJsonPrimitive) ladder[quality] = url.asString
            }
            ladder.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** Результат native-детектора или null, если native недоступен. */
    fun isLazyLink(url: String): Boolean? = callProvider { it.isLazyLink(url) }

    /**
     * Ключ максимального качества по числу в имени (`2160p` > `1440p` > ...).
     * При равенстве побеждает первый ключ, как у `maxByOrNull`.
     */
    fun bestQualityKey(qualities: Map<String, String>): String? =
        qualities.keys.maxByOrNull { it.removeSuffix("p").toIntOrNull() ?: 0 }

    private fun decodeSourceParse(json: String): DdbbStreamResolver.SourceParse {
        val root = JsonParser.parseString(json).asJsonObject
        return DdbbStreamResolver.SourceParse(
            sourceName = root.requiredString("sourceName"),
            url = root.requiredString("url"),
            headers = root.stringMap("headers"),
            qualities = root.stringMap("qualities"),
            voiceRows = root.getAsJsonArray("voiceRows")?.map { element ->
                val pair = element.asJsonArray
                require(pair.size() >= 2) { "VideoHub SourceParse: bad voiceRows pair" }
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
            "VideoHub SourceParse: missing $name"
        }
        return element.asString
    }

    private fun JsonObject.requiredInt(name: String): Int {
        val element = get(name)
        require(element != null && element.isJsonPrimitive) {
            "VideoHub SourceParse: missing $name"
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
