package hd.kinoshka.app.data.source

import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору cvh-плейлиста и мастер-вариантов.
 * HTTP/кэши остаются в Kotlin; `null` — нативного результата нет.
 */
object ShikimoriVideoNative {
    interface Provider {
        fun playlistJson(body: String): String?
        fun masterVariantsJson(masterBody: String, masterUrl: String): String?
    }

    @Volatile
    var provider: Provider? = null

    fun parsePlaylist(body: String?): Pair<String?, List<ShikimoriVideoApi.CvhItem>>? {
        val json = call { it.playlistJson(body ?: "") } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val title = root.optString("titleName").trim().takeIf { it.isNotEmpty() }
                ?: root.optString("title").trim().takeIf { it.isNotEmpty() }
            val items = root.optJSONArray("items") ?: return title to emptyList()
            val out = ArrayList<ShikimoriVideoApi.CvhItem>(items.length())
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val vkId = item.optString("vkId").takeIf { it.isNotBlank() } ?: continue
                out += ShikimoriVideoApi.CvhItem(
                    vkId = vkId,
                    voiceStudio = item.optString("voiceStudio"),
                    voiceType = item.optString("voiceType"),
                    season = item.optInt("season", 1),
                    episode = item.optInt("episode", 0).takeIf { it > 0 } ?: 1
                )
            }
            title to out
        }.getOrNull()
    }

    fun parseMasterVariants(masterBody: String, masterUrl: String): Map<String, String>? {
        val json = call { it.masterVariantsJson(masterBody, masterUrl) } ?: return null
        return runCatching {
            val array = org.json.JSONArray(json)
            val out = LinkedHashMap<String, String>(array.length())
            for (index in 0 until array.length()) {
                val row = array.optJSONArray(index) ?: continue
                if (row.length() < 2) continue
                out[row.getString(0)] = row.getString(1)
            }
            out
        }.getOrNull()
    }

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
