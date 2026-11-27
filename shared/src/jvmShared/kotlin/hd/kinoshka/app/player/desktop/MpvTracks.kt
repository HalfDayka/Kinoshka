package hd.kinoshka.app.player.desktop

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * Аудио- или субтитровая дорожка из mpv-свойства `track-list`.
 *
 * Поля повторяют mpv-схему, но все необязательные значения нормализованы:
 * отсутствующий заголовок/язык — null, отсутствующие флаги — false.
 */
data class MpvTrack(
    val id: Int,
    val type: String,
    val title: String? = null,
    val lang: String? = null,
    val selected: Boolean = false,
    val external: Boolean = false,
    val codec: String? = null,
    val channels: Int? = null,
) {
    val isAudio: Boolean get() = type == TYPE_AUDIO

    val isSubtitle: Boolean get() = type == TYPE_SUBTITLE

    companion object {
        const val TYPE_AUDIO = "audio"
        const val TYPE_SUBTITLE = "subtitle"

        /** В `track-list` mpv называет субтитры `sub`; в модели — `subtitle`. */
        const val TYPE_SUBTITLE_MPV = "sub"
    }
}

/**
 * Разбирает JSON-значение mpv-свойства `track-list` (обычно приходит строкой
 * в `property-change.value`) в список аудио/субтитровых дорожек.
 *
 * Терпимость к входу:
 * - null, пустая строка, битый JSON, не-массив — пустой список;
 * - видео-дорожки и записи без валидного `id`/`type` отбрасываются;
 * - `type=sub` (как его отдаёт mpv) нормализуется в `subtitle`;
 * - `selected`/`external` принимают и bool, и mpv-строки yes/no;
 * - количество каналов читается из `audio-channels`, `channels` или
 *   `demux-channel-count`.
 */
fun parseMpvTrackList(json: String?): List<MpvTrack> {
    val text = json?.trim().orEmpty()
    if (text.isEmpty() || text == "null") return emptyList()
    val root = runCatching { JsonParser.parseString(text) }.getOrNull() ?: return emptyList()
    val array = when {
        root.isJsonArray -> root.asJsonArray
        root.isJsonObject -> root.asJsonObject
            .get("track-list")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
        else -> null
    } ?: return emptyList()
    return array.mapNotNull(::parseMpvTrack)
}

private fun parseMpvTrack(element: JsonElement): MpvTrack? {
    val obj = element as? JsonObject ?: return null
    val id = obj.intOrNull("id") ?: return null
    val rawType = obj.stringOrNull("type") ?: return null
    val type = when (rawType) {
        MpvTrack.TYPE_AUDIO -> MpvTrack.TYPE_AUDIO
        MpvTrack.TYPE_SUBTITLE, MpvTrack.TYPE_SUBTITLE_MPV -> MpvTrack.TYPE_SUBTITLE
        else -> return null
    }
    return MpvTrack(
        id = id,
        type = type,
        title = obj.stringOrNull("title"),
        lang = obj.stringOrNull("lang"),
        selected = obj.booleanOrFalse("selected"),
        external = obj.booleanOrFalse("external"),
        codec = obj.stringOrNull("codec"),
        channels = obj.intOrNull("audio-channels")
            ?: obj.intOrNull("channels")
            ?: obj.intOrNull("demux-channel-count"),
    )
}

private fun JsonObject.elementOrNull(name: String): JsonElement? =
    get(name)?.takeUnless { it.isJsonNull }

/** Строка без пустых значений: mpv иногда отдаёт "" вместо отсутствия поля. */
private fun JsonObject.stringOrNull(name: String): String? {
    val value = elementOrNull(name) as? JsonPrimitive ?: return null
    if (!value.isString) return null
    return value.asString.trim().takeIf { it.isNotEmpty() }
}

private fun JsonObject.intOrNull(name: String): Int? {
    val value = elementOrNull(name) as? JsonPrimitive ?: return null
    return when {
        value.isNumber -> runCatching { value.asInt }.getOrNull()
        value.isString -> value.asString.trim().toIntOrNull()
        else -> null
    }
}

private fun JsonObject.booleanOrFalse(name: String): Boolean {
    val value = elementOrNull(name) as? JsonPrimitive ?: return false
    return when {
        value.isBoolean -> runCatching { value.asBoolean }.getOrDefault(false)
        value.isNumber -> runCatching { value.asInt != 0 }.getOrDefault(false)
        value.isString -> when (value.asString.trim().lowercase()) {
            "yes", "true", "1" -> true
            else -> false
        }
        else -> false
    }
}
