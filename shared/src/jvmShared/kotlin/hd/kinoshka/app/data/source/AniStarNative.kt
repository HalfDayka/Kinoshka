package hd.kinoshka.app.data.source

import org.json.JSONArray
import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору AniStar: плеер-страница и torrent-блок.
 * Поиск, зеркала, заголовки и кэши остаются в Kotlin.
 */
object AniStarNative {
    interface Provider {
        fun episodesJson(body: String, base: String): String?
        fun torrentsJson(articleBody: String, base: String): String?
    }

    @Volatile
    var provider: Provider? = null

    fun episodes(body: String, base: String): List<AniStarResolver.AniStarEpisode>? {
        val json = call { it.episodesJson(body, base) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            val out = ArrayList<AniStarResolver.AniStarEpisode>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val label = item.string("label") ?: continue
                var qualities = decodeQualities(item.optJSONObject("qualities"))
                if (qualities.isEmpty()) {
                    val url = item.string("url") ?: continue
                    qualities = linkedMapOf((item.string("quality") ?: "Auto") to url)
                }
                out += AniStarResolver.AniStarEpisode(
                    number = item.optInt("number", out.size + 1),
                    label = label,
                    qualities = qualities
                )
            }
            out
        }.getOrNull()
    }

    fun torrents(articleBody: String, base: String): List<AniStarResolver.AniStarTorrent>? {
        val json = call { it.torrentsJson(articleBody, base) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            val out = ArrayList<AniStarResolver.AniStarTorrent>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                out += AniStarResolver.AniStarTorrent(
                    label = item.string("label") ?: "Торрент",
                    torrentUrl = item.string("url"),
                    magnet = item.string("magnet")
                )
            }
            out
        }.getOrNull()
    }

    private fun decodeQualities(json: JSONObject?): LinkedHashMap<String, String> {
        if (json == null) return LinkedHashMap()
        val out = LinkedHashMap<String, String>(json.length())
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = json.optString(key)
            if (key.isNotBlank() && value.isNotBlank()) out[key] = value
        }
        return out
    }

    private fun JSONObject.string(name: String): String? {
        val value = opt(name) ?: return null
        if (value == JSONObject.NULL) return null
        return value.toString().takeIf(String::isNotBlank)
    }

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
