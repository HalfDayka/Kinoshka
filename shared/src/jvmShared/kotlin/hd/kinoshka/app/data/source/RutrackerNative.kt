package hd.kinoshka.app.data.source

import org.json.JSONArray

/**
 * Мост к нативному (Rust) разбору Rutracker: поисковая выдача, username и
 * детектор login-формы. Cookies/HTTP/mirrors остаются в Kotlin.
 */
object RutrackerNative {
    interface Provider {
        fun trackerJson(html: String, baseUrl: String): String?
        fun username(html: String): String?
        fun isLoginPage(html: String): Boolean?
    }

    @Volatile
    var provider: Provider? = null

    fun parseTrackerPage(
        html: String,
        baseUrl: String
    ): List<AnimeStreamResolver.TorrentLink>? {
        val json = call { it.trackerJson(html, baseUrl) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            val out = ArrayList<AnimeStreamResolver.TorrentLink>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                out += AnimeStreamResolver.TorrentLink(
                    quality = item.optString("quality"),
                    size = item.optString("size"),
                    seeders = item.optInt("seeders", 0),
                    leechers = item.optInt("leechers", 0),
                    magnet = item.string("magnet"),
                    torrentUrl = item.string("torrentUrl"),
                    label = item.string("label"),
                    hash = item.string("hash"),
                    uploadedAt = item.string("uploadedAt"),
                    source = item.optString("source", "Rutracker"),
                    codec = item.string("codec")
                )
            }
            out
        }.getOrNull()
    }

    fun parseUsername(html: String): String? =
        call { it.username(html) }?.takeIf(String::isNotBlank)

    fun isLoginPage(html: String): Boolean? = call { it.isLoginPage(html) }

    private fun org.json.JSONObject.string(name: String): String? {
        val value = opt(name) ?: return null
        if (value == org.json.JSONObject.NULL) return null
        return value.toString().takeIf(String::isNotBlank)
    }

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
