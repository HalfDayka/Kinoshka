package hd.kinoshka.app.data.feed

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Дисковый кэш признаков тайтла: жанры/страны/год/тип из details.
 *
 * Библиотека может быть большой, а details — дорогими. После первого изучения
 * повторные запуски читают признаки с диска и не дёргают сеть. Это одновременно
 * ускоряет ленту и не даёт «изучению библиотеки» каждый раз начинать с нуля.
 */
class FeedFeatureCache(context: Context) {

    data class Entry(
        val genres: List<String> = emptyList(),
        val countries: List<String> = emptyList(),
        val year: Int? = null,
        val type: String? = null,
        val savedAt: Long = System.currentTimeMillis()
    )

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun get(id: Int): Entry? {
        if (id <= 0) return null
        val raw = prefs.getString(key(id), null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val savedAt = obj.optLong("at", 0L)
            if (System.currentTimeMillis() - savedAt > TTL_MS) return null
            Entry(
                genres = obj.optJSONArray("g").stringList(),
                countries = obj.optJSONArray("c").stringList(),
                year = obj.optInt("y", 0).takeIf { it > 0 },
                type = obj.optString("t").takeIf { it.isNotBlank() },
                savedAt = savedAt
            )
        }.getOrNull()
    }

    fun put(id: Int, entry: Entry) {
        if (id <= 0 || entry.genres.isEmpty() && entry.countries.isEmpty() && entry.year == null && entry.type == null) {
            return
        }
        runCatching {
            val obj = JSONObject()
                .put("g", JSONArray(entry.genres))
                .put("c", JSONArray(entry.countries))
                .put("y", entry.year ?: 0)
                .put("t", entry.type ?: "")
                .put("at", System.currentTimeMillis())
            prefs.edit().putString(key(id), obj.toString()).apply()
        }
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun JSONArray?.stringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { i ->
            optString(i).trim().takeIf { it.isNotBlank() }
        }
    }

    private fun key(id: Int) = "f_$id"

    companion object {
        private const val PREFS_NAME = "feed_title_features_v1"
        private const val TTL_MS = 30L * 24L * 60L * 60L * 1000L
    }
}
