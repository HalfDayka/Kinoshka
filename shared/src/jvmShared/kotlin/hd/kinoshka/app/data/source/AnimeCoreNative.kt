package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.EpisodeSkips
import hd.kinoshka.app.data.model.SkipRange
import org.json.JSONArray
import org.json.JSONObject

/**
 * Мост к нативному (Rust) ядру аниме-источников: AniLiberty (серии/тайминги)
 * и Kodik (токены, ROT/base64 URL, m3u8-ссылки, серии).
 *
 * HTTP/оркестрация/кэши остаются в Kotlin; `null` — нативного результата нет.
 */
object AnimeCoreNative {
    interface Provider {
        fun anilibertyEpisodesJson(releaseJson: String): String?
        fun anilibertySkipsJson(releaseJson: String): String?
        fun kodikTokensJson(body: String): String?
        fun kodikDecodeToken(value: String): String?
        fun kodikDecodeUrl(value: String): String?
        fun kodikLinksJson(body: String): String?
        fun kodikEpisodesJson(itemJson: String): String?
    }

    @Volatile
    var provider: Provider? = null

    fun anilibertyEpisodes(release: JSONObject): List<AnimeEpisode>? {
        val json = call { it.anilibertyEpisodesJson(release.toString()) } ?: return null
        return runCatching { decodeEpisodes(JSONArray(json)) }.getOrNull()
    }

    fun anilibertySkips(release: JSONObject): Map<Int, EpisodeSkips>? {
        val json = call { it.anilibertySkipsJson(release.toString()) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val out = LinkedHashMap<Int, EpisodeSkips>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val number = key.toIntOrNull() ?: continue
                val item = root.optJSONObject(key) ?: continue
                out[number] = EpisodeSkips(
                    opening = item.optJSONObject("opening")?.toSkipRange(),
                    ending = item.optJSONObject("ending")?.toSkipRange(),
                    sourceDurationSec = item.optInt("sourceDurationSec", 0)
                        .takeIf { it > 0 }
                )
            }
            out
        }.getOrNull()
    }

    fun kodikTokens(body: String): List<String>? {
        val json = call { it.kodikTokensJson(body) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            buildList(array.length()) {
                for (index in 0 until array.length()) {
                    array.optString(index).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }.getOrNull()
    }

    fun decodeKodikToken(value: String): String? =
        call { it.kodikDecodeToken(value) }

    fun decodeKodikUrl(value: String): String? =
        call { it.kodikDecodeUrl(value) }

    fun kodikLinks(body: String): Map<String, String>? {
        val json = call { it.kodikLinksJson(body) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            val out = LinkedHashMap<String, String>(array.length())
            for (index in 0 until array.length()) {
                val row = array.optJSONArray(index) ?: continue
                if (row.length() < 2) continue
                out[row.getString(0)] = row.getString(1)
            }
            out
        }.getOrNull()
    }

    fun kodikEpisodes(item: JSONObject): List<AnimeEpisode>? {
        val json = call { it.kodikEpisodesJson(item.toString()) } ?: return null
        return runCatching { decodeEpisodes(JSONArray(json)) }.getOrNull()
    }

    private fun decodeEpisodes(array: JSONArray): List<AnimeEpisode> {
        val out = ArrayList<AnimeEpisode>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val number = item.optInt("number", 0)
            if (number <= 0) continue
            out += AnimeEpisode(
                number = number,
                title = item.string("title"),
                link = item.string("link"),
                id = item.optInt("id", 0).takeIf { it > 0 },
                season = item.optInt("season", 0).takeIf { it > 0 },
                maxQuality = item.string("maxQuality")
            )
        }
        return out
    }

    private fun JSONObject.toSkipRange(): SkipRange =
        SkipRange(
            startSec = optInt("startSec", -1),
            endSec = optInt("endSec", -1)
        )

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
