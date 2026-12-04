package hd.kinoshka.app.data.diagnostics

import org.json.JSONArray
import org.json.JSONObject

/**
 * Structured debug state for the in-app test bridge. Kept in the shared module so the anime
 * picker (shared) and the player (app) can update the same snapshot without a dependency cycle.
 * In a release build nothing reads the HTTP endpoint; the object is tiny and allocation-free
 * apart from explicit updates.
 */
object DebugState {
    private val lock = Any()
    private val root = JSONObject()
    private val events = JSONArray()
    private var updatedAt = 0L

    fun screen(name: String, extras: Map<String, Any?> = emptyMap()) {
        synchronized(lock) {
            root.put("screen", name)
            with(root) { extras.forEach { (key, value) -> putValue(key, value) } }
            touch()
        }
    }

    fun title(name: String, shikimoriId: Int, kinopoiskId: Int) {
        synchronized(lock) {
            root.put("title", name)
            root.put("shikimoriId", shikimoriId)
            root.put("kinopoiskId", kinopoiskId)
            touch()
        }
    }

    fun pickerStep(step: String, dub: String? = null, episode: Int? = null) {
        synchronized(lock) {
            root.put("pickerStep", step)
            dub?.let { root.put("selectedDub", it) }
            episode?.let { root.put("selectedEpisode", it) }
            touch()
        }
    }

    fun source(name: String, status: String, count: Int = 0, message: String? = null) {
        synchronized(lock) {
            val sources = root.optJSONObject("sources") ?: JSONObject().also { root.put("sources", it) }
            sources.put(
                name,
                JSONObject().apply {
                    put("status", status)
                    put("count", count)
                    message?.let { put("message", it) }
                }
            )
            touch()
        }
    }

    fun player(
        mediaId: String,
        title: String,
        episode: Int?,
        positionSec: Int?,
        durationSec: Int?,
        paused: Boolean?,
        source: String? = null,
        quality: String? = null,
    ) {
        synchronized(lock) {
            val player = root.optJSONObject("player") ?: JSONObject().also { root.put("player", it) }
            player.put("mediaId", mediaId)
            player.put("title", title)
            episode?.let { player.put("episode", it) }
            positionSec?.let { player.put("positionSec", it) }
            durationSec?.let { player.put("durationSec", it) }
            paused?.let { player.put("paused", it) }
            source?.let { player.put("source", it) }
            quality?.let { player.put("quality", it) }
            touch()
        }
    }

    fun event(message: String) {
        synchronized(lock) {
            events.put(message.take(300))
            while (events.length() > 40) events.remove(0)
            touch()
        }
    }

    fun snapshot(): String = synchronized(lock) {
        JSONObject(root.toString()).apply {
            put("updatedAtMs", updatedAt)
            put("events", JSONArray(events.toString()))
        }.toString(2)
    }

    private fun JSONObject.putValue(key: String, value: Any?) {
        when (value) {
            null -> put(key, JSONObject.NULL)
            is Boolean, is Int, is Long, is Double -> put(key, value)
            else -> put(key, value.toString())
        }
    }

    private fun touch() {
        updatedAt = System.currentTimeMillis()
    }
}
