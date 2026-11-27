package hd.kinoshka.app.data.source

import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору Stremio-манифеста/meta/streams.
 *
 * HTTP, кэши и выбор addon остаются в Kotlin. `null` — нативного результата
 * нет (нет провайдера, битый JSON, исключение JNI): вызывающий использует
 * текущий Kotlin-парсер.
 */
object StremioNative {
    interface Provider {
        fun manifestJson(raw: String): String?
        fun metaVideosJson(raw: String): String?
        fun streamsJson(raw: String): String?
        fun proxyHeadersJson(streamJson: String): String?
    }

    @Volatile
    var provider: Provider? = null

    fun parseManifest(raw: String): StremioAddonResolver.StremioManifest? {
        val json = call { it.manifestJson(raw) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val id = root.string("id") ?: return null
            StremioAddonResolver.StremioManifest(
                id = id,
                version = root.optString("version").trim(),
                name = root.optString("name").trim().ifEmpty { id },
                hasMovieStream = root.optBoolean("hasMovieStream", false),
                hasSeriesStream = root.optBoolean("hasSeriesStream", false),
                hasSeriesMeta = root.optBoolean("hasSeriesMeta", false)
            )
        }.getOrNull()
    }

    fun parseMetaVideos(raw: String): List<StremioAddonResolver.MetaEpisode>? {
        val json = call { it.metaVideosJson(raw) } ?: return null
        return runCatching {
            val array = org.json.JSONArray(json)
            val out = ArrayList<StremioAddonResolver.MetaEpisode>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                out += StremioAddonResolver.MetaEpisode(
                    season = item.optInt("season", -1),
                    episode = item.optInt("episode", -1),
                    title = item.optString("title").trim().takeIf { it.isNotEmpty() }
                )
            }
            out
        }.getOrNull()
    }

    fun parseStreams(raw: String): Pair<List<StremioAddonResolver.StremioStream>, Int>? {
        val json = call { it.streamsJson(raw) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val array = root.optJSONArray("streams") ?: return emptyList<StremioAddonResolver.StremioStream>() to 0
            val out = ArrayList<StremioAddonResolver.StremioStream>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val label = item.string("label") ?: continue
                val url = item.string("url") ?: continue
                out += StremioAddonResolver.StremioStream(
                    label = label,
                    url = url,
                    headers = decodeHeaders(item.optJSONObject("headers"))
                )
            }
            out to root.optInt("total", 0).coerceAtLeast(0)
        }.getOrNull()
    }

    fun proxyRequestHeaders(stream: JSONObject): Map<String, String>? {
        val json = call { it.proxyHeadersJson(stream.toString()) } ?: return null
        return runCatching { decodeHeaders(JSONObject(json)) }.getOrNull()
    }

    private fun decodeHeaders(headers: JSONObject?): Map<String, String> {
        if (headers == null) return emptyMap()
        val out = LinkedHashMap<String, String>(headers.length())
        val keys = headers.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = headers.optString(key)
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
