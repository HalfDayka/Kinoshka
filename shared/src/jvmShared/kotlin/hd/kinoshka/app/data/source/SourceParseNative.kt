package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import org.json.JSONArray
import org.json.JSONObject

/**
 * Мост к нативному (Rust) merge/rank каталога `SourceParse` и HLS-лестницам.
 * Сеть и turbo-нативные вызовы остаются в Kotlin; `null` — fallback.
 */
object SourceParseNative {
    interface Provider {
        fun mergeJson(parsesJson: String): String?
        fun translationSourcesJson(parsesJson: String): String?
        fun hlsLadderJson(body: String, masterUrl: String): String?
        fun ladderJson(fileField: String): String?
    }

    @Volatile
    var provider: Provider? = null

    internal fun decodeSourceParse(json: String): DdbbStreamResolver.SourceParse? =
        runCatching { decodeParse(JSONObject(json)) }.getOrNull()

    fun merge(parses: List<DdbbStreamResolver.SourceParse>): DdbbStreamResolver.SourceParse? {
        val json = call { it.mergeJson(parsesJson(parses)) } ?: return null
        return runCatching { decodeParse(JSONObject(json)) }.getOrNull()
    }

    fun translationSources(
        parses: List<DdbbStreamResolver.SourceParse>
    ): Map<String, String>? {
        val json = call { it.translationSourcesJson(parsesJson(parses)) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            val out = LinkedHashMap<String, String>(root.length())
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out[key] = root.optString(key)
            }
            out
        }.getOrNull()
    }

    fun parseHlsVariantLadder(body: String, masterUrl: String): Map<String, String>? {
        val json = call { it.hlsLadderJson(body, masterUrl) } ?: return null
        return decodePairs(json)
    }

    fun parseLadder(fileField: String): Map<String, String>? {
        val json = call { it.ladderJson(fileField) } ?: return null
        return decodePairs(json)
    }

    private fun decodePairs(json: String): Map<String, String>? = runCatching {
        val array = JSONArray(json)
        val out = LinkedHashMap<String, String>(array.length())
        for (index in 0 until array.length()) {
            val row = array.optJSONArray(index) ?: continue
            if (row.length() < 2) continue
            out[row.getString(0)] = row.getString(1)
        }
        out
    }.getOrNull()

    private fun parsesJson(parses: List<DdbbStreamResolver.SourceParse>): String {
        val array = JSONArray()
        parses.forEach { parse -> array.put(encodeParse(parse)) }
        return array.toString()
    }

    private fun encodeParse(parse: DdbbStreamResolver.SourceParse): JSONObject = JSONObject().apply {
        put("sourceName", parse.sourceName)
        put("url", parse.url)
        put("headers", JSONObject(parse.headers as Map<*, *>))
        put("qualities", JSONObject(parse.qualities as Map<*, *>))
        put("voiceRows", JSONArray().apply {
            parse.voiceRows.forEach { (title, url) ->
                put(JSONArray().apply {
                    put(title)
                    put(url)
                })
            }
        })
        put("tracks", JSONArray().apply {
            parse.tracks.forEach { track -> put(encodeTrack(track)) }
        })
        put("ladders", JSONObject().apply {
            parse.ladders.forEach { (url, ladder) ->
                put(url, JSONObject(ladder as Map<*, *>))
            }
        })
        put("headersByUrl", JSONObject().apply {
            parse.headersByUrl.forEach { (url, headers) ->
                put(url, JSONObject(headers as Map<*, *>))
            }
        })
    }

    private fun encodeTrack(track: DdbbEpisodeTrack): JSONObject = JSONObject().apply {
        put("dubId", track.dubId)
        put("dubTitle", track.dubTitle)
        put("seasonNumber", track.seasonNumber)
        put("episodeNumber", track.episodeNumber)
        put("title", track.title ?: JSONObject.NULL)
        put("playerUrl", track.playerUrl)
        put("audioTrackIndex", track.audioTrackIndex ?: JSONObject.NULL)
    }

    private fun decodeParse(root: JSONObject): DdbbStreamResolver.SourceParse =
        DdbbStreamResolver.SourceParse(
            sourceName = root.optString("sourceName"),
            url = root.optString("url"),
            headers = root.stringMap("headers"),
            qualities = root.stringMap("qualities"),
            voiceRows = root.optJSONArray("voiceRows")?.let { rows ->
                buildList(rows.length()) {
                    for (index in 0 until rows.length()) {
                        val pair = rows.optJSONArray(index) ?: continue
                        if (pair.length() < 2) continue
                        add(pair.getString(0) to pair.getString(1))
                    }
                }
            }.orEmpty(),
            tracks = root.optJSONArray("tracks")?.let { tracks ->
                buildList(tracks.length()) {
                    for (index in 0 until tracks.length()) {
                        val track = tracks.optJSONObject(index) ?: continue
                        add(
                            DdbbEpisodeTrack(
                                dubId = track.optString("dubId"),
                                dubTitle = track.optString("dubTitle"),
                                seasonNumber = track.optInt("seasonNumber", 0),
                                episodeNumber = track.optInt("episodeNumber", 0),
                                title = track.optionalString("title"),
                                playerUrl = track.optString("playerUrl"),
                                audioTrackIndex = track.optionalInt("audioTrackIndex")
                            )
                        )
                    }
                }
            }.orEmpty(),
            ladders = root.nestedStringMap("ladders"),
            headersByUrl = root.nestedStringMap("headersByUrl")
        )

    private fun JSONObject.stringMap(name: String): Map<String, String> {
        val objectValue = optJSONObject(name) ?: return emptyMap()
        val out = LinkedHashMap<String, String>(objectValue.length())
        val keys = objectValue.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = objectValue.optString(key)
        }
        return out
    }

    private fun JSONObject.nestedStringMap(name: String): Map<String, Map<String, String>> {
        val objectValue = optJSONObject(name) ?: return emptyMap()
        val out = LinkedHashMap<String, Map<String, String>>(objectValue.length())
        val keys = objectValue.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val nested = objectValue.optJSONObject(key) ?: continue
            out[key] = stringMapFrom(nested)
        }
        return out
    }

    private fun stringMapFrom(objectValue: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>(objectValue.length())
        val keys = objectValue.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = objectValue.optString(key)
        }
        return out
    }

    private fun JSONObject.optionalString(name: String): String? {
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
