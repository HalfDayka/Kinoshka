package hd.kinoshka.app.data.source

import org.json.JSONArray
import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору Anixart: озвучки, источники, серии,
 * подписанный target и объединение серий нескольких хостов.
 *
 * HTTP/зеркала/токены/кэши остаются в Kotlin. `null` — нативного результата
 * нет, вызывающий использует текущий Kotlin-парсер.
 */
object AnixartNative {
    interface Provider {
        fun dubbersJson(responseJson: String): String?
        fun sourcesJson(responseJson: String): String?
        fun sourcesUpdatesJson(responseJson: String, dubberId: Int): String?
        fun episodesJson(responseJson: String): String?
        fun targetEpisodeJson(responseJson: String, fallbackPosition: Int): String?
        fun unionEpisodesJson(perSourceJson: String): String?
        fun orderSourcesJson(sourcesJson: String): String?
    }

    @Volatile
    var provider: Provider? = null

    fun parseDubbers(response: JSONObject): List<AnixartVideoResolver.Dubber>? {
        val json = call { it.dubbersJson(response.toString()) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            val out = ArrayList<AnixartVideoResolver.Dubber>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                out += AnixartVideoResolver.Dubber(
                    id = item.optInt("id"),
                    name = item.optString("name"),
                    isSub = item.optBoolean("isSub", false),
                    viewCount = item.optInt("viewCount", 0),
                    pinned = item.optBoolean("pinned", false)
                )
            }
            out
        }.getOrNull()
    }

    fun parseSources(response: JSONObject): List<AnixartVideoResolver.VideoSource>? {
        val json = call { it.sourcesJson(response.toString()) } ?: return null
        return decodeSources(json)
    }

    fun parseSourcesFromUpdates(
        response: JSONObject,
        dubberId: Int
    ): List<AnixartVideoResolver.VideoSource>? {
        val json = call { it.sourcesUpdatesJson(response.toString(), dubberId) } ?: return null
        return decodeSources(json)
    }

    fun parseEpisodes(response: JSONObject): List<AnixartVideoResolver.Episode>? {
        val json = call { it.episodesJson(response.toString()) } ?: return null
        return runCatching { decodeEpisodes(JSONArray(json)) }.getOrNull()
    }

    fun parseTargetEpisode(
        response: JSONObject,
        fallbackPosition: Int
    ): AnixartVideoResolver.Episode? {
        val json = call { it.targetEpisodeJson(response.toString(), fallbackPosition) } ?: return null
        if (json == "null") return null
        return runCatching { JSONObject(json).toEpisode() }.getOrNull()
    }

    fun unionEpisodes(
        perSource: List<List<AnixartVideoResolver.Episode>>
    ): AnixartVideoResolver.UnitedEpisodes? {
        val array = JSONArray()
        perSource.forEach { episodes ->
            array.put(JSONArray().apply {
                episodes.forEach { episode -> put(episode.toJson()) }
            })
        }
        val json = call { it.unionEpisodesJson(array.toString()) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val best = LinkedHashMap<Int, String>()
            root.optJSONObject("bestQuality")?.let { qualities ->
                val keys = qualities.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val position = key.toIntOrNull() ?: continue
                    best[position] = qualities.optString(key)
                }
            }
            AnixartVideoResolver.UnitedEpisodes(
                episodes = decodeEpisodes(root.optJSONArray("episodes").orEmptyArray()),
                bestQuality = best
            )
        }.getOrNull()
    }

    private fun decodeSources(json: String): List<AnixartVideoResolver.VideoSource>? = runCatching {
        val array = JSONArray(json)
        val out = ArrayList<AnixartVideoResolver.VideoSource>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.optInt("id", 0)
            if (id <= 0) continue
            out += AnixartVideoResolver.VideoSource(id, item.optString("name"))
        }
        out
    }.getOrNull()

    private fun decodeEpisodes(array: JSONArray): List<AnixartVideoResolver.Episode> {
        val out = ArrayList<AnixartVideoResolver.Episode>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            out += item.toEpisode()
        }
        return out
    }

    private fun JSONObject.toEpisode(): AnixartVideoResolver.Episode =
        AnixartVideoResolver.Episode(
            position = optInt("position", -1),
            name = optString("name").ifBlank { "Серия" },
            url = optString("url"),
            iframe = optBoolean("iframe", false)
        )

    private fun AnixartVideoResolver.Episode.toJson(): JSONObject = JSONObject().apply {
        put("position", position)
        put("name", name)
        put("url", url)
        put("iframe", iframe)
    }

    private fun JSONArray?.orEmptyArray(): JSONArray = this ?: JSONArray()

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
