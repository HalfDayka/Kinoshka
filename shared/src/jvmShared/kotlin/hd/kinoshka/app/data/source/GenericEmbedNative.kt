package hd.kinoshka.app.data.source

import org.json.JSONObject

/**
 * Мост к нативному (Rust) разбору произвольных embed-страниц custom-источников
 * и ddbb: turbo blob и Collaps/Venom HLS. HTTP остаётся в Kotlin.
 */
object GenericEmbedNative {
    interface Provider {
        fun parseJson(
            sourceName: String,
            dubIdPrefix: String,
            embedUrl: String,
            html: String,
            headersJson: String
        ): String?

        fun collapsJson(
            typeName: String,
            headersJson: String,
            qualitiesJson: String,
            html: String
        ): String?

        fun extractJson(html: String, embedUrl: String): String?
    }

    @Volatile
    var provider: Provider? = null

    fun parse(
        sourceName: String,
        dubIdPrefix: String,
        embedUrl: String,
        html: String,
        headers: Map<String, String>
    ): DdbbStreamResolver.SourceParse? {
        val json = call {
            it.parseJson(sourceName, dubIdPrefix, embedUrl, html, jsonObject(headers))
        } ?: return null
        return SourceParseNative.decodeSourceParse(json)
    }

    fun collaps(
        typeName: String,
        headers: Map<String, String>,
        qualities: Map<String, String>,
        html: String
    ): DdbbStreamResolver.SourceParse? {
        val json = call {
            it.collapsJson(typeName, jsonObject(headers), jsonObject(qualities), html)
        } ?: return null
        return SourceParseNative.decodeSourceParse(json)
    }

    fun extract(html: String, embedUrl: String): Pair<Map<String, String>, Map<String, String>>? {
        val json = call { it.extractJson(html, embedUrl) } ?: return null
        return runCatching {
            val root = JSONObject(json)
            root.stringMap("headers") to root.stringMap("qualities")
        }.getOrNull()
    }

    private fun jsonObject(values: Map<String, String>): String {
        val objectValue = JSONObject()
        values.forEach { (key, value) -> objectValue.put(key, value) }
        return objectValue.toString()
    }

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

    private inline fun <T> call(block: (Provider) -> T?): T? {
        val active = provider ?: return null
        return runCatching { block(active) }.getOrNull()
    }
}
