package hd.kinoshka.app.data.source

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Мост к нативному (Rust) разбору Collaps и Voidboost.
 *
 * Провайдер ставит платформенный загрузчик ядра: на desktop — [DesktopRustCore],
 * на Android — [AndroidRustCore]. Провайдер возвращает JSON/строки из C ABI, а
 * сборка Kotlin-моделей живёт здесь, поэтому обе платформы используют один
 * контракт. Сеть, `collapsQualityLadder` и `resolveVoidboost` остаются в
 * [WebmasterStreamSources].
 *
 * Любой `null` (нет провайдера, нет символа в старой DLL/.so, исключение
 * JNI/JNA, битый JSON) означает «нативного результата нет»: вызывающий код
 * уходит на текущий Kotlin-парсер. Пустой результат (`""`, `{}`, пустые
 * списки) — валидный ответ «ничего не нашлось», как и у Kotlin-фолбэка.
 */
object WebmasterNative {
    interface Provider {
        /** JSON `CollapsParse` (camelCase) или null. */
        fun collapsParseMakePlayerJson(html: String): String?

        /** Готовый mpv EDL или null (нет символа/ошибка). */
        fun collapsEdl(videoUrl: String, audioUrl: String?): String?

        /** JSON `VoidboostEmbed` (camelCase) или null. */
        fun voidboostParseEmbedJson(html: String): String?

        /** Декодированный `file` blob; `""` — валидный «мусор». */
        fun voidboostDecodeFile(raw: String): String?

        /** Упорядоченный JSON-объект `{quality: url}` или null. */
        fun voidboostParseQualityChunksJson(decoded: String): String?
    }

    @Volatile
    var provider: Provider? = null

    /** Разобранный `makePlayer` или null, если native недоступен/упал. */
    fun parseCollapsMakePlayer(html: String): WebmasterStreamSources.CollapsParse? {
        val json = callProvider { it.collapsParseMakePlayerJson(html) } ?: return null
        return runCatching { decodeCollaps(json) }.getOrNull()
    }

    /** EDL из native или null: вызывающий уходит на Kotlin-сборку. */
    fun collapsEdl(videoUrl: String, audioUrl: String?): String? =
        callProvider { it.collapsEdl(videoUrl, audioUrl) }

    /** Разобранный embed или null, если native недоступен/упал. */
    fun parseVoidboostEmbed(html: String): WebmasterStreamSources.VoidboostEmbed? {
        val json = callProvider { it.voidboostParseEmbedJson(html) } ?: return null
        return runCatching { decodeEmbed(json) }.getOrNull()
    }

    /**
     * Декодированный blob или null. Native `""` возвращается как валидный
     * результат и не включает Kotlin-фолбэк — как у прежнего декодера.
     */
    fun decodeVoidboostFile(raw: String): String? =
        callProvider { it.voidboostDecodeFile(raw) }

    /**
     * Упорядоченная лестница или null. Пустой объект — валидный результат
     * «ничего не нашлось», как и у Kotlin-парсера.
     */
    fun parseVoidboostQualityChunks(decoded: String): LinkedHashMap<String, String>? {
        val json = callProvider { it.voidboostParseQualityChunksJson(decoded) } ?: return null
        return runCatching {
            val root = JsonParser.parseString(json).asJsonObject
            val ladder = LinkedHashMap<String, String>(root.size())
            for ((quality, url) in root.entrySet()) {
                if (url.isJsonPrimitive) ladder[quality] = url.asString
            }
            ladder
        }.getOrNull()
    }

    private fun decodeCollaps(json: String): WebmasterStreamSources.CollapsParse {
        val root = JsonParser.parseString(json).asJsonObject
        val seasons = root.getAsJsonArray("seasons")?.map { element ->
            val season = element.asJsonObject
            WebmasterStreamSources.CollapsSeason(
                number = season.requiredInt("number"),
                episodes = season.getAsJsonArray("episodes")?.map { episodeElement ->
                    val episode = episodeElement.asJsonObject
                    WebmasterStreamSources.CollapsEpisode(
                        number = episode.requiredInt("number"),
                        hls = episode.requiredString("hls"),
                        title = episode.optionalString("title"),
                        audioNames = episode.stringArray("audioNames"),
                        audioOrder = episode.intArray("audioOrder"),
                        mp4 = episode.optionalString("mp4")
                    )
                } ?: emptyList()
            )
        } ?: emptyList()
        return WebmasterStreamSources.CollapsParse(
            seasons = seasons,
            movieHls = root.optionalString("movieHls"),
            movieAudio = root.stringArray("movieAudio"),
            movieMp4 = root.optionalString("movieMp4")
        )
    }

    private fun decodeEmbed(json: String): WebmasterStreamSources.VoidboostEmbed {
        val root = JsonParser.parseString(json).asJsonObject
        return WebmasterStreamSources.VoidboostEmbed(
            voices = root.getAsJsonArray("voices")?.map { element ->
                val voice = element.asJsonObject
                WebmasterStreamSources.VoidboostVoice(
                    token = voice.requiredString("token"),
                    name = voice.requiredString("name")
                )
            } ?: emptyList(),
            seasons = root.getAsJsonArray("seasons")?.map { it.asInt } ?: emptyList(),
            episodes = root.getAsJsonArray("episodes")?.map { element ->
                val episode = element.asJsonObject
                WebmasterStreamSources.VoidboostEpisodeRef(
                    number = episode.requiredInt("number"),
                    title = episode.optionalString("title")
                )
            } ?: emptyList()
        )
    }

    private fun JsonObject.stringArray(name: String): List<String> {
        val element = get(name) ?: return emptyList()
        if (!element.isJsonArray) return emptyList()
        return element.asJsonArray.map { it.asString }
    }

    private fun JsonObject.intArray(name: String): List<Int> {
        val element = get(name) ?: return emptyList()
        if (!element.isJsonArray) return emptyList()
        return element.asJsonArray.mapNotNull { value ->
            value.takeIf { it.isJsonPrimitive }?.asInt
        }
    }

    private fun JsonObject.requiredString(name: String): String {
        val element = get(name)
        require(element != null && element.isJsonPrimitive) {
            "Webmaster JSON: missing $name"
        }
        return element.asString
    }

    private fun JsonObject.requiredInt(name: String): Int {
        val element = get(name)
        require(element != null && element.isJsonPrimitive) {
            "Webmaster JSON: missing $name"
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
