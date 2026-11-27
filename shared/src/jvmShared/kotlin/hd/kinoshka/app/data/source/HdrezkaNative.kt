package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.MovieContentKind
import org.json.JSONArray
import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору HDRezka.
 *
 * Сеть, cookies, Anubis-HTTP и зеркала остаются в Kotlin: провайдер двигает
 * только чистые функции — выдачу поиска, карточку тайтла, лестницу качеств и
 * PoW. Любой `null` (нет провайдера, битый JSON, исключение JNI) означает
 * «нативного результата нет», и вызывающий код использует текущий Kotlin-путь.
 */
object HdrezkaNative {
    interface Provider {
        fun searchHitsJson(base: String, html: String): String?
        fun titlePageJson(url: String, html: String): String?
        fun translatorsJson(html: String): String?
        fun postId(html: String): String?
        fun defaultTranslator(html: String): String?
        fun seasonsJson(html: String): String?
        fun episodesJson(html: String, season: Int): String?
        fun ladderFromUrlJson(raw: String): String?
        fun isAnubisChallenge(html: String): Boolean?
        fun anubisChallengeJson(html: String): String?
        fun solveAnubisJson(randomData: String, difficulty: Int, maxAttempts: Int): String?
        fun anubisPassUrl(
            base: String,
            basePrefix: String,
            id: String,
            hashHex: String,
            nonce: Long,
            redir: String,
            elapsedMs: Long
        ): String?
    }

    @Volatile
    var provider: Provider? = null

    fun searchHits(base: String, html: String): List<HdrezkaApi.SearchHit>? {
        val json = call { it.searchHitsJson(base, html) } ?: return null
        return runCatching {
            val array = JSONArray(json)
            val out = ArrayList<HdrezkaApi.SearchHit>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val title = item.string("title") ?: continue
                val url = item.string("url") ?: continue
                out += HdrezkaApi.SearchHit(
                    title = title,
                    url = url,
                    year = item.optionalInt("year"),
                    kind = when (item.string("kind")) {
                        "series" -> MovieContentKind.SERIES
                        "movie" -> MovieContentKind.MOVIE
                        else -> MovieContentKind.UNKNOWN
                    }
                )
            }
            out
        }.getOrNull()
    }

    fun titlePage(url: String, html: String): HdrezkaApi.TitlePage? {
        val json = call { it.titlePageJson(url, html) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val postId = root.string("postId") ?: return null
            val seasons = root.optJSONArray("seasons").intList()
            val episodesJson = root.optJSONObject("episodes")
            val episodes = LinkedHashMap<Int, List<HdrezkaApi.EpisodeRef>>()
            for (season in seasons) {
                val list = episodesJson?.optJSONArray(season.toString())?.let(::decodeEpisodes).orEmpty()
                if (list.isNotEmpty()) episodes[season] = list
            }
            HdrezkaApi.TitlePage(
                url = root.string("url") ?: url,
                postId = postId,
                translators = decodeTranslators(root.optJSONArray("translators")),
                defaultTranslatorId = root.string("defaultTranslatorId"),
                seasons = seasons,
                episodes = episodes
            )
        }.getOrNull()
    }

    fun translators(html: String): List<HdrezkaApi.Translator>? {
        val json = call { it.translatorsJson(html) } ?: return null
        return runCatching { decodeTranslators(JSONArray(json)) }.getOrNull()
    }

    fun postId(html: String): String? = call { it.postId(html) }?.takeIf(String::isNotBlank)

    fun defaultTranslator(html: String): String? =
        call { it.defaultTranslator(html) }?.takeIf(String::isNotBlank)

    fun seasons(html: String): List<Int>? {
        val json = call { it.seasonsJson(html) } ?: return null
        return runCatching { JSONArray(json).intList() }.getOrNull()
    }

    fun episodes(html: String, season: Int): List<HdrezkaApi.EpisodeRef>? {
        val json = call { it.episodesJson(html, season) } ?: return null
        return runCatching { decodeEpisodes(JSONArray(json)) }.getOrNull()
    }

    fun ladderFromUrl(raw: String): Pair<String, Map<String, String>>? {
        val json = call { it.ladderFromUrlJson(raw) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val playerUrl = root.string("playerUrl") ?: return null
            val ladder = LinkedHashMap<String, String>()
            val rows = root.optJSONArray("ladder") ?: JSONArray()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONArray(index) ?: continue
                if (row.length() < 2) continue
                ladder[row.getString(0)] = row.getString(1)
            }
            playerUrl to ladder
        }.getOrNull()
    }

    fun isAnubisChallenge(html: String): Boolean? = call { it.isAnubisChallenge(html) }

    fun anubisChallenge(html: String): HdrezkaApi.AnubisChallenge? {
        val json = call { it.anubisChallengeJson(html) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            HdrezkaApi.AnubisChallenge(
                id = root.string("id") ?: return null,
                randomData = root.string("randomData") ?: return null,
                difficulty = root.optionalInt("difficulty") ?: return null,
                basePrefix = root.string("basePrefix").orEmpty()
            )
        }.getOrNull()
    }

    fun solveAnubis(
        randomData: String,
        difficulty: Int,
        maxAttempts: Int = 2_000_000
    ): Pair<Long, String>? {
        val json = call { it.solveAnubisJson(randomData, difficulty, maxAttempts) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            root.optLong("nonce") to (root.string("hash") ?: return null)
        }.getOrNull()
    }

    fun anubisPassUrl(
        base: String,
        basePrefix: String,
        id: String,
        hashHex: String,
        nonce: Long,
        redir: String,
        elapsedMs: Long
    ): String? = call {
        it.anubisPassUrl(base, basePrefix, id, hashHex, nonce, redir, elapsedMs)
    }?.takeIf(String::isNotBlank)

    private fun decodeTranslators(array: JSONArray?): List<HdrezkaApi.Translator> {
        if (array == null) return emptyList()
        val out = ArrayList<HdrezkaApi.Translator>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.string("id") ?: continue
            val name = item.string("name") ?: continue
            out += HdrezkaApi.Translator(id, name)
        }
        return out
    }

    private fun decodeEpisodes(array: JSONArray): List<HdrezkaApi.EpisodeRef> {
        val out = ArrayList<HdrezkaApi.EpisodeRef>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val season = item.optionalInt("season") ?: continue
            val number = item.optionalInt("number") ?: continue
            out += HdrezkaApi.EpisodeRef(season, number, item.string("title"))
        }
        return out
    }

    private fun JSONArray.intList(): List<Int> {
        val out = ArrayList<Int>(length())
        for (index in 0 until length()) {
            val value = optInt(index, Int.MIN_VALUE)
            if (value != Int.MIN_VALUE) out += value
        }
        return out
    }

    private fun JSONObject.string(name: String): String? {
        val value = opt(name) ?: return null
        if (value == JSONObject.NULL) return null
        return value.toString().takeIf(String::isNotBlank)
    }

    private fun JSONObject.optionalInt(name: String): Int? {
        val value = opt(name) ?: return null
        if (value == JSONObject.NULL) return null
        return (value as? Number)?.toInt()
    }

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
