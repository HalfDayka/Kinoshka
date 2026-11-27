package hd.kinoshka.app.player.desktop

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * Глава из mpv-свойства `chapter-list`.
 *
 * `index` — позиция главы в массиве mpv: именно это значение принимает
 * свойство `chapter` при переключении. `title` необязателен (mpv отдаёт
 * пустую строку, если названия нет), `timeSeconds` — начало главы.
 */
data class MpvChapter(
    val index: Int,
    val title: String? = null,
    val timeSeconds: Double,
)

/**
 * Разбирает JSON-значение mpv-свойства `chapter-list` (обычно приходит
 * строкой в `property-change.value`) в список глав.
 *
 * Терпимость к входу:
 * - null, пустая строка, битый JSON, не-массив — пустой список;
 * - поддерживается как массив, так и объект с полем `chapter-list`;
 * - записи без числового `time` отбрасываются, остальные сохраняют
 *   исходную позицию в массиве (индекс mpv не пересчитывается);
 * - `title` обрезается и нормализуется в null, если пустой;
 * - `time` принимает и число, и numeric-строку.
 */
fun parseMpvChapterList(json: String?): List<MpvChapter> {
    val text = json?.trim().orEmpty()
    if (text.isEmpty() || text == "null") return emptyList()
    val root = runCatching { JsonParser.parseString(text) }.getOrNull() ?: return emptyList()
    val array = when {
        root.isJsonArray -> root.asJsonArray
        root.isJsonObject -> root.asJsonObject
            .get("chapter-list")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
        else -> null
    } ?: return emptyList()
    return array.mapIndexedNotNull { index, element -> parseMpvChapter(index, element) }
}

private fun parseMpvChapter(index: Int, element: JsonElement): MpvChapter? {
    val obj = element as? JsonObject ?: return null
    val time = obj.doubleOrNull("time") ?: return null
    return MpvChapter(
        index = index,
        title = obj.stringOrNull("title"),
        timeSeconds = time,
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

private fun JsonObject.doubleOrNull(name: String): Double? {
    val value = elementOrNull(name) as? JsonPrimitive ?: return null
    return when {
        value.isNumber -> runCatching { value.asDouble }.getOrNull()
        value.isString -> value.asString.trim().toDoubleOrNull()
        else -> null
    }
}
