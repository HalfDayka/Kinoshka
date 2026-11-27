package hd.kinoshka.app.ui.common

/**
 * Цепочка фолбэк-URL для постеров аниме: зеркала smarthard ↔ shikimori.
 * Общая для Android- (Coil) и desktop- (Skia) реализаций KinoRemoteImage.
 */
fun buildImageUrlFallbacks(rawUrl: String?): List<String> {
    val str = rawUrl ?: return emptyList()
    val urls = mutableListOf<String>()
    urls.add(str)

    // Shikimori's franchise endpoint uses this placeholder for not-yet-uploaded covers.
    // The digits in "missing_x96" are not an anime id — never derive a fallback from it.
    if (str.contains("missing_", ignoreCase = true) || str.contains("/assets/globals/", ignoreCase = true)) {
        return urls
    }

    val idRegex = Regex("""(?:animes/|animes/original/|animes/preview/|animes/x96/|animes/x48/|animes/|/static/animes/)?(\d+)(?:\.jpeg|\.jpg|\?|/|$)""")
    val match = idRegex.find(str)
    val animeId = match?.groupValues?.get(1)?.toIntOrNull()

    if (str.contains("smarthard.net") && animeId != null && animeId > 0) {
        val shikimoriMirrors = listOf(
            "https://shikimori.io/system/animes/original/$animeId.jpg",
            "https://shikimori.io/system/animes/original/$animeId.png",
            "https://shikimori.one/system/animes/original/$animeId.jpg",
            "https://shikimori.one/system/animes/original/$animeId.png",
        )
        if (AnimePosterHealth.smarthardBlocked) {
            // The HD mirror already failed this session: skip it entirely so grids
            // paint from the fast Shikimori original instead of timing out per tile.
            urls.clear()
            urls.addAll(shikimoriMirrors)
            urls.add(str)
        } else {
            urls.addAll(shikimoriMirrors)
        }
    } else if (str.contains("shikimori")) {
        val otherExt = when {
            str.contains(".png", ignoreCase = true) -> str.replace(Regex("""(?i)\.png($|\?)"""), ".jpg$1")
            str.contains(".jpg", ignoreCase = true) -> str.replace(Regex("""(?i)\.jpg($|\?)"""), ".png$1")
            else -> null
        }
        if (str.contains("shikimori.io")) {
            urls.add(str.replace("shikimori.io", "shikimori.one"))
            otherExt?.let { urls.add(it.replace("shikimori.io", "shikimori.one")) }
        } else if (str.contains("shikimori.one")) {
            urls.add(str.replace("shikimori.one", "shikimori.io"))
            otherExt?.let { urls.add(it.replace("shikimori.one", "shikimori.io")) }
        }
        otherExt?.let { urls.add(it) }
        if (animeId != null && animeId > 0 && !AnimePosterHealth.smarthardBlocked) {
            urls.add("https://smarthard.net/static/animes/$animeId.jpeg")
        }
    }
    return urls.distinct()
}

/**
 * HD-постер аниме — тот же, что страница тайтла (smarthard HD, 240KB+):
 * shikimori-URL → `https://smarthard.net/static/animes/{id}.jpeg`.
 * Smarthard-URL возвращает как есть (уже HD), остальное — null.
 * Не загрузится HD — вызывающий код показывает исходник через fallbackModel.
 */
fun preferHdAnimePosterUrl(rawUrl: String?): String? {
    val str = rawUrl ?: return null
    if (!str.contains("shikimori") && !str.contains("smarthard.net")) return null
    if (str.contains("smarthard.net")) return str
    val animeId = Regex("""/animes/(?:original/|preview/|x96/|x48/)?(\d+)\.jpe?g""")
        .find(str)?.groupValues?.get(1)?.toIntOrNull()
    if (animeId == null || animeId <= 0) return null
    return "https://smarthard.net/static/animes/$animeId.jpeg"
}
