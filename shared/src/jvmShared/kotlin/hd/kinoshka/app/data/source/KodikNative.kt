package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.KodikMovieCandidate
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MovieEpisodeRef
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору и ранжированию Kodik-кандидатов.
 *
 * HTTP-запросы к провайдеру и склейка `MatchOrigin` остаются в Kotlin.
 * Провайдер вызывается только с уже полученным JSON; `null` означает
 * «нативного результата нет» и включает текущий Kotlin-парсер.
 */
object KodikNative {
    interface Provider {
        fun parseCandidatesJson(itemsJson: String): String?
        fun acceptedCandidatesJson(requestJson: String, candidatesJson: String, origin: String): String?
        fun rankJson(requestJson: String, candidatesJson: String): String?
        fun normalizeTitle(raw: String): String?
        fun normalizeImdb(raw: String?): String?
    }

    @Volatile
    var provider: Provider? = null

    fun parseCandidates(items: List<JSONObject>): List<KodikMovieCandidate>? {
        val array = JSONArray()
        items.forEach { array.put(it) }
        return parseCandidatesJson(array.toString())
    }

    fun parseCandidates(source: String): List<KodikMovieCandidate>? =
        parseCandidatesJson(source)

    fun acceptedCandidates(
        request: MoviePlaybackRequest,
        candidates: List<KodikMovieCandidate>,
        origin: KodikMovieParser.MatchOrigin
    ): List<KodikMovieCandidate>? {
        val json = call {
            it.acceptedCandidatesJson(
                requestJson(request),
                candidatesJson(candidates),
                origin.name
            )
        } ?: return null
        return decodeCandidates(json)
    }

    fun rank(
        request: MoviePlaybackRequest,
        candidates: List<KodikMovieCandidate>
    ): List<KodikMovieCandidate>? {
        val json = call { it.rankJson(requestJson(request), candidatesJson(candidates)) }
            ?: return null
        return decodeCandidates(json)
    }

    // Kotlin's normalizeTitle maps a blank input to an empty string, not null,
    // so do not collapse the valid empty result into the "native unavailable"
    // sentinel.
    fun normalizeTitle(raw: String): String? = call { it.normalizeTitle(raw) }

    fun normalizeImdb(raw: String?): String? = call { it.normalizeImdb(raw) }

    private fun parseCandidatesJson(source: String): List<KodikMovieCandidate>? {
        val json = call { it.parseCandidatesJson(source) } ?: return null
        return decodeCandidates(json)
    }

    private fun decodeCandidates(json: String): List<KodikMovieCandidate>? = runCatching {
        val array = JSONArray(json)
        val out = ArrayList<KodikMovieCandidate>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            out += KodikMovieCandidate(
                sourceIndex = item.optInt("sourceIndex", index),
                kinopoiskId = item.optionalInt("kinopoiskId"),
                imdbId = item.string("imdbId"),
                title = item.string("title"),
                originalTitle = item.string("originalTitle"),
                year = item.optionalInt("year"),
                kind = when (item.string("kind")) {
                    "SERIES" -> MovieContentKind.SERIES
                    "MOVIE" -> MovieContentKind.MOVIE
                    else -> MovieContentKind.UNKNOWN
                },
                translationId = item.string("translationId"),
                translationTitle = item.string("translationTitle"),
                topLevelPlayerUrl = item.string("topLevelPlayerUrl"),
                episodes = decodeEpisodes(item.optJSONArray("episodes"))
            )
        }
        out
    }.getOrNull()

    private fun decodeEpisodes(array: JSONArray?): List<MovieEpisodeRef> {
        if (array == null) return emptyList()
        val out = ArrayList<MovieEpisodeRef>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val playerUrl = item.string("playerUrl") ?: continue
            out += MovieEpisodeRef(
                seasonNumber = item.optInt("seasonNumber", 1),
                episodeNumber = item.optInt("episodeNumber", 0),
                title = item.string("title"),
                playerUrl = playerUrl
            )
        }
        return out
    }

    private fun requestJson(request: MoviePlaybackRequest): String = JSONObject().apply {
        put("kinopoiskId", request.kinopoiskId ?: JSONObject.NULL)
        put("imdbId", request.imdbId ?: JSONObject.NULL)
        put("titles", JSONArray(request.titles))
        put("year", request.year ?: JSONObject.NULL)
        put("kind", request.kind.name)
    }.toString()

    private fun candidatesJson(candidates: List<KodikMovieCandidate>): String {
        val array = JSONArray()
        candidates.forEach { candidate ->
            array.put(JSONObject().apply {
                put("sourceIndex", candidate.sourceIndex)
                put("kinopoiskId", candidate.kinopoiskId ?: JSONObject.NULL)
                put("imdbId", candidate.imdbId ?: JSONObject.NULL)
                put("title", candidate.title ?: JSONObject.NULL)
                put("originalTitle", candidate.originalTitle ?: JSONObject.NULL)
                put("year", candidate.year ?: JSONObject.NULL)
                put("kind", candidate.kind.name)
                put("translationId", candidate.translationId ?: JSONObject.NULL)
                put("translationTitle", candidate.translationTitle ?: JSONObject.NULL)
                put("topLevelPlayerUrl", candidate.topLevelPlayerUrl ?: JSONObject.NULL)
                put("episodes", JSONArray().apply {
                    candidate.episodes.forEach { episode ->
                        put(JSONObject().apply {
                            put("seasonNumber", episode.seasonNumber)
                            put("episodeNumber", episode.episodeNumber)
                            put("title", episode.title ?: JSONObject.NULL)
                            put("playerUrl", episode.playerUrl)
                        })
                    }
                })
            })
        }
        return array.toString()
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
