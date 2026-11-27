package hd.kinoshka.app.data.source

import org.json.JSONArray
import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору shikivideos и группировке рядов.
 * HTTP, кэши и ленивый resolve остаются в Kotlin.
 */
object SmarthardNative {
    interface Provider {
        fun recordsJson(body: String): String?
        fun groupsJson(recordsJson: String): String?
    }

    @Volatile
    var provider: Provider? = null

    fun parseRecords(body: String): List<SmarthardApi.SmarthardRecord>? {
        val json = call { it.recordsJson(body) } ?: return null
        return runCatching { decodeRecords(JSONArray(json)) }.getOrNull()
    }

    fun groupRecords(records: List<SmarthardApi.SmarthardRecord>): List<SmarthardApi.SmarthardGroup>? {
        val json = call { it.groupsJson(recordsJson(records)) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            val out = ArrayList<SmarthardApi.SmarthardGroup>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val kind = item.optString("kind")
                val author = item.optString("author")
                val group = SmarthardApi.SmarthardGroup(
                    kind = kind,
                    author = author,
                    translationId = item.optString("translationId")
                )
                decodeEpisodeRecords(item.optJSONObject("episodeRecords"))?.let { rows ->
                    group.episodeRecords.putAll(rows)
                }
                decodeEpisodeCandidates(item.optJSONObject("episodeCandidates"))?.let { rows ->
                    group.episodeCandidates.putAll(rows)
                }
                out += group
            }
            out
        }.getOrNull()
    }

    private fun decodeRecords(array: JSONArray): List<SmarthardApi.SmarthardRecord> {
        val out = ArrayList<SmarthardApi.SmarthardRecord>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            out += decodeRecord(item)
        }
        return out
    }

    private fun decodeRecord(item: JSONObject): SmarthardApi.SmarthardRecord =
        SmarthardApi.SmarthardRecord(
            id = item.optInt("id"),
            animeId = item.optInt("animeId"),
            episode = item.optInt("episode"),
            kind = item.optString("kind"),
            language = item.optString("language"),
            author = item.optString("author"),
            url = item.optString("url")
        )

    private fun decodeEpisodeRecords(json: JSONObject?): LinkedHashMap<Int, SmarthardApi.SmarthardRecord>? {
        if (json == null) return null
        val out = LinkedHashMap<Int, SmarthardApi.SmarthardRecord>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val episode = key.toIntOrNull() ?: continue
            val record = json.optJSONObject(key) ?: continue
            out[episode] = decodeRecord(record)
        }
        return out
    }

    private fun decodeEpisodeCandidates(json: JSONObject?): HashMap<Int, List<SmarthardApi.SmarthardRecord>>? {
        if (json == null) return null
        val out = HashMap<Int, List<SmarthardApi.SmarthardRecord>>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val episode = key.toIntOrNull() ?: continue
            val records = json.optJSONArray(key) ?: continue
            out[episode] = decodeRecords(records)
        }
        return out
    }

    private fun recordsJson(records: List<SmarthardApi.SmarthardRecord>): String {
        val array = JSONArray()
        records.forEach { record ->
            array.put(JSONObject().apply {
                put("id", record.id)
                put("animeId", record.animeId)
                put("episode", record.episode)
                put("kind", record.kind)
                put("language", record.language)
                put("author", record.author)
                put("url", record.url)
            })
        }
        return array.toString()
    }

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
