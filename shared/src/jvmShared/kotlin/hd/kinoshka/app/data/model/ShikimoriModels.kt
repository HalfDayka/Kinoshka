package hd.kinoshka.app.data.model

import com.google.gson.annotations.SerializedName
import java.util.Locale

const val ANIME_ID_OFFSET = 100_000_000

enum class ShikimoriImageQuality {
    ORIGINAL,   // Full size original poster
    PREVIEW,    // Medium preview poster
    SMALL,      // Thumbnail (x96)
    ICON        // Micro icon (x48)
}

data class ShikimoriImage(
    @SerializedName("original") val original: String? = null,
    @SerializedName("preview") val preview: String? = null,
    // Note: Shikimori API returns x96 and x48 only (no x100 field exists)
    @SerializedName("x96") val x96: String? = null,
    @SerializedName("x48") val x48: String? = null,
    // User avatars (whoami) come in different sizes up to x160; posters never have this field
    @SerializedName("x160") val x160: String? = null
) {
    /** Returns true if all image paths are Shikimori's generic "missing" placeholders */
    val isMissingPlaceholder: Boolean
        get() {
            val paths = listOfNotNull(original, preview, x96, x48, x160)
            return paths.isEmpty() || paths.all { it.contains("missing") }
        }

    fun getUrl(quality: ShikimoriImageQuality = ShikimoriImageQuality.ORIGINAL, animeId: Int? = null): String? {
        val rawPath = when (quality) {
            ShikimoriImageQuality.ORIGINAL -> original ?: preview ?: x96 ?: x48
            ShikimoriImageQuality.PREVIEW  -> preview ?: original ?: x96 ?: x48
            ShikimoriImageQuality.SMALL    -> x96 ?: preview ?: original ?: x48
            ShikimoriImageQuality.ICON     -> x48 ?: x96 ?: preview ?: original
        }

        if ((rawPath == null || rawPath.contains("missing")) && animeId != null && animeId > 0) {
            return "https://smarthard.net/static/animes/$animeId.jpeg"
        }

        if (rawPath == null) return null

        return if (rawPath.startsWith("/")) "https://shiki-mori.com$rawPath" else rawPath
    }

    fun getFullOriginalUrl(animeId: Int? = null): String? =
        // Shikimori's own `original` is only ~225 px wide. Prefer smarthard's HD poster
        // whenever the anime id is known; the image loader falls back to the Shikimori
        // original automatically if smarthard has no file for this title.
        if (animeId != null && animeId > 0) {
            "https://smarthard.net/static/animes/$animeId.jpeg"
        } else {
            getUrl(ShikimoriImageQuality.ORIGINAL)
        }

    /**
     * Poster previews are shown in grids, cards and pickers — all of them deserve the sharp
     * source. Coil still downsamples to the view bounds, so the grid uses a tile-sized bitmap.
     */
    fun getFullPreviewUrl(animeId: Int? = null): String? = getFullOriginalUrl(animeId)
}

/**
 * Upgrades any Shikimori anime poster URL (x48/x96/x160/preview and even the 225 px
 * `original`) to smarthard's HD poster. Old library/history entries keep working
 * without a data migration.
 */
fun upgradeShikimoriImageUrl(url: String?): String? {
    val raw = url?.takeIf { it.isNotBlank() } ?: return null
    if (raw.contains("missing", ignoreCase = true)) return raw
    if (raw.contains("smarthard.net")) return raw
    val animeId = Regex("""/animes/(?:original/|preview/|x48/|x96/|x160/)?(\d+)\.(?:jpe?g|png|webp)""")
        .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?: return raw
    return "https://smarthard.net/static/animes/$animeId.jpeg"
}

data class ShikimoriStudio(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String,
    @SerializedName("filtered_name") val filteredName: String? = null,
    @SerializedName("real") val real: Boolean? = null,
    @SerializedName("image") val image: String? = null
)

data class ShikimoriGenre(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String,
    @SerializedName("russian") val russian: String? = null,
    @SerializedName("kind") val kind: String? = null,
    /** Тип записи: "Anime"/"Manga" (поле kind всегда "genre" — по нему не фильтровать). */
    @SerializedName("entry_type") val entryType: String? = null
)

data class ShikimoriFranchiseNode(
    @SerializedName("id") val id: Int,
    @SerializedName("date") val date: Long? = null,
    @SerializedName("name") val name: String? = null,
    @SerializedName("image_url") val imageUrl: String? = null,
    @SerializedName("url") val url: String? = null,
    @SerializedName("year") val year: Int? = null,
    @SerializedName("kind") val kind: String? = null,
    @SerializedName("weight") val weight: Int? = null
)

data class ShikimoriFranchiseLink(
    @SerializedName("id") val id: Long? = null,
    @SerializedName("source_id") val sourceId: Int,
    @SerializedName("target_id") val targetId: Int,
    @SerializedName("source") val sourceIndex: Int? = null,
    @SerializedName("target") val targetIndex: Int? = null,
    @SerializedName("weight") val weight: Int? = null,
    @SerializedName("relation") val relation: String? = null
)

data class ShikimoriFranchiseResponse(
    @SerializedName("links") val links: List<ShikimoriFranchiseLink> = emptyList(),
    @SerializedName("nodes") val nodes: List<ShikimoriFranchiseNode> = emptyList(),
    @SerializedName("current_id") val currentId: Int? = null
)

data class ShikimoriAnimeItem(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String?,
    @SerializedName("russian") val russian: String?,
    @SerializedName("image") val image: ShikimoriImage?,
    @SerializedName("url") val url: String?,
    @SerializedName("kind") val kind: String?,
    @SerializedName("score") val score: String?,
    @SerializedName("status") val status: String?,
    @SerializedName("episodes") val episodes: Int? = 0,
    @SerializedName("episodes_aired") val episodesAired: Int? = 0,
    @SerializedName("aired_on") val airedOn: String? = null,
    @SerializedName("released_on") val releasedOn: String? = null,
    /**
     * Жанры есть и в краткой выдаче /api/animes (нужны 18+-вердиктам без полных details).
     * Nullable осознанно: сервер иногда присылает явный null, а Gson игнорирует
     * Kotlin-дефолты и кладёт null в non-null поле → NPE на .any (краш 2026-09-07).
     */
    @SerializedName("genres") val genres: List<ShikimoriGenre>? = null
) {
    val displayTitle: String get() = russian?.takeIf { it.isNotBlank() } ?: name ?: "Аниме"
    /** Poster URL — uses Shikimori URL, or falls back to smarthard.net HD poster if missing */
    val posterUrl: String? get() = image?.getFullOriginalUrl(id) ?: image?.getFullPreviewUrl(id) ?: "https://smarthard.net/static/animes/$id.jpeg"

    fun toFilmItem(): FilmItem {
        val yearInt = airedOn?.take(4)?.toIntOrNull()
        val ratingDouble = score?.toDoubleOrNull()
        val appTitle = russian?.takeIf { it.isNotBlank() } ?: name ?: "Аниме"
        val appOriginalTitle = name?.takeIf { it != appTitle }
        
        val kindStr = when (kind?.lowercase()) {
            "tv" -> "ТВ"
            "movie" -> "Фильм"
            "ova" -> "OVA"
            "ona" -> "ONA"
            "special" -> "Спешл"
            else -> null
        }
        val epStr = if (status == "ongoing" && episodesAired != null && episodesAired > 0) {
            if (episodes != null && episodes > 0) "$episodesAired/$episodes эп." else "$episodesAired"
        } else if (episodes != null && episodes > 0) {
            "$episodes эп."
        } else null

        val extraInfo = listOfNotNull(kindStr, epStr).joinToString(" • ")

        val countriesList = mutableListOf(NameOnly(country = "Япония"))
        if (extraInfo.isNotBlank()) {
            countriesList.add(NameOnly(country = extraInfo))
        }

        return FilmItem(
            kinopoiskId = id + ANIME_ID_OFFSET,
            nameRu = appTitle,
            nameOriginal = appOriginalTitle,
            posterUrlPreview = image?.getFullOriginalUrl(id) ?: image?.getFullPreviewUrl(id) ?: "https://smarthard.net/static/animes/$id.jpeg",
            ratingKinopoisk = ratingDouble,
            year = yearInt,
            countries = countriesList
        )
    }
}

data class ShikimoriAnimeDetails(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String?,
    @SerializedName("russian") val russian: String?,
    @SerializedName("image") val image: ShikimoriImage?,
    @SerializedName("url") val url: String?,
    @SerializedName("kind") val kind: String?,
    @SerializedName("score") val score: String?,
    @SerializedName("status") val status: String?,
    @SerializedName("episodes") val episodes: Int? = 0,
    @SerializedName("episodes_aired") val episodesAired: Int? = 0,
    @SerializedName("aired_on") val airedOn: String? = null,
    @SerializedName("released_on") val releasedOn: String? = null,
    @SerializedName("rating") val rating: String? = null,
    @SerializedName("duration") val duration: Int? = null,
    @SerializedName("description") val description: String? = null,
    @SerializedName("description_html") val descriptionHtml: String? = null,
    @SerializedName("franchise") val franchise: String? = null,
    @SerializedName("studios") val studios: List<ShikimoriStudio> = emptyList(),
    // Nullable: сервер иногда присылает явный null, Gson игнорирует Kotlin-дефолты
    // (тот же краш, что у краткого объекта 2026-09-07). Читать только через .orEmpty().
    @SerializedName("genres") val genres: List<ShikimoriGenre>? = null,
    @SerializedName("japanese") val japanese: List<String>? = emptyList(),
    @SerializedName("english") val english: List<String>? = emptyList(),
    @SerializedName("synonyms") val synonyms: List<String>? = emptyList(),
    @SerializedName("license_name_ru") val licenseNameRu: String? = null,
    @SerializedName("licensors") val licensors: List<String>? = emptyList(),
    @SerializedName("next_episode_at") val nextEpisodeAt: String? = null,
    @SerializedName("source") val source: String? = null,
    @SerializedName("season") val season: String? = null,
    @SerializedName("rates_scores_stats") val ratesScoresStats: List<ShikimoriStat>? = emptyList(),
    @SerializedName("rates_statuses_stats") val ratesStatusesStats: List<ShikimoriStat>? = emptyList()
) {
    fun toFilmDetails(): FilmDetails {
        val yearInt = airedOn?.take(4)?.toIntOrNull()
        val ratingDouble = score?.toDoubleOrNull()
        val appTitle = russian?.takeIf { it.isNotBlank() } ?: name ?: "Аниме"
        val appOriginalTitle = name?.takeIf { it != appTitle }

        val cleanDescription = description
            ?.replace(Regex("\\[/?(anime|character|manga|person|entry|comment|topic|club|user)=?\\d*]"), "")
            ?.replace(Regex("\\[/?(b|i|u|s|url)]"), "")
            ?.trim()

        val genresList = genres.orEmpty().map {
            NameOnly(genre = it.russian ?: it.name, shikimoriGenreId = it.id)
        }
        val studioNames = studios.mapNotNull { it.name }.joinToString(", ")
        val kindStr = when (kind?.lowercase()) {
            "tv" -> "ТВ"
            "movie" -> "Фильм"
            "ova" -> "OVA"
            "ona" -> "ONA"
            "special" -> "Спешл"
            else -> "Аниме"
        }
        val epInfo = if (status == "ongoing" && episodesAired != null && episodesAired > 0) {
            "$episodesAired из ${if (episodes != null && episodes > 0) episodes else "?"} эп."
        } else if (episodes != null && episodes > 0) {
            "$episodes эп."
        } else null

        val countriesList = mutableListOf(NameOnly(country = "Япония"))
        countriesList.add(NameOnly(country = kindStr))
        if (epInfo != null) countriesList.add(NameOnly(country = "Серии: $epInfo"))
        if (studioNames.isNotBlank()) countriesList.add(NameOnly(country = "Студия: $studioNames"))
        if (!franchise.isNullOrBlank()) countriesList.add(NameOnly(country = "Франшиза: ${franchise.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }}"))

        val mappedType = when (kind?.lowercase()) {
            "movie" -> "FILM"
            "tv", "ova", "ona", "special" -> "TV_SERIES"
            else -> "TV_SERIES"
        }

        val statusFormatted = when (status?.lowercase()) {
            "released" -> "Вышло"
            "ongoing" -> "Онгоинг (выходит)"
            "anons" -> "Анонс"
            else -> status.orEmpty()
        }
        val sloganStr = listOfNotNull(
            "Статус: $statusFormatted",
            epInfo?.let { "Серии: $it" }
        ).joinToString(" • ")

        val smarthardHdUrl = "https://smarthard.net/static/animes/$id.jpeg"
        val shikiPreviewUrl = image?.getFullPreviewUrl(id)

        // For details page and cover viewer, ALWAYS prioritize high-resolution HD poster from smarthard.net (240KB+) for maximum clarity
        val bestPosterUrl = smarthardHdUrl

        return FilmDetails(
            kinopoiskId = id + ANIME_ID_OFFSET,
            kinopoiskHDId = null,
            imdbId = null,
            nameRu = appTitle,
            nameEn = null,
            nameOriginal = appOriginalTitle,
            posterUrl = bestPosterUrl,
            posterUrlPreview = shikiPreviewUrl ?: bestPosterUrl,
            coverUrl = bestPosterUrl,
            logoUrl = null,
            reviewsCount = null,
            ratingGoodReview = null,
            ratingGoodReviewVoteCount = null,
            ratingKinopoisk = ratingDouble,
            ratingKinopoiskVoteCount = null,
            ratingImdb = null,
            ratingImdbVoteCount = null,
            ratingFilmCritics = null,
            ratingFilmCriticsVoteCount = null,
            ratingAwait = null,
            ratingAwaitCount = null,
            ratingRfCritics = null,
            ratingRfCriticsVoteCount = null,
            webUrl = "https://shiki-mori.com${url ?: "/animes/$id"}",
            year = yearInt,
            filmLength = duration,
            slogan = sloganStr,
            description = cleanDescription,
            shortDescription = null,
            editorAnnotation = null,
            productionStatus = status,
            type = mappedType,
            ratingMpaa = rating,
            ratingAgeLimits = rating,
            hasImax = false,
            has3D = false,
            startYear = yearInt,
            endYear = releasedOn?.take(4)?.toIntOrNull(),
            serial = mappedType == "TV_SERIES",
            shortFilm = kind?.lowercase() == "special",
            completed = status == "released",
            genres = genresList,
            countries = countriesList
        )
    }

    private fun formatStatus(status: String): String {
        return when (status.lowercase()) {
            "released" -> "Вышло"
            "ongoing" -> "Онгоинг (выходит)"
            "anons" -> "Анонс"
            else -> status
        }
    }
}

data class ShikimoriScreenshot(
    @SerializedName("original") val original: String,
    @SerializedName("preview") val preview: String
) {
    fun getFullOriginalUrl(): String = if (original.startsWith("/")) "https://shiki-mori.com$original" else original
    fun getFullPreviewUrl(): String = getFullOriginalUrl()
}

data class ShikimoriRelatedItem(
    @SerializedName("relation") val relation: String? = null,
    @SerializedName("relation_russian") val relationRussian: String? = null,
    @SerializedName("anime") val anime: ShikimoriAnimeItem? = null
)

/** Элемент блока «Видео» на странице аниме (api/animes/{id}/videos). */
data class ShikimoriVideoItem(
    @SerializedName("id") val id: Int = 0,
    /** Страница ролика на хостинге (youtube.com/watch?v=…, video.sibnet.ru/…). */
    @SerializedName("url") val url: String? = null,
    @SerializedName("image_url") val imageUrl: String? = null,
    /** Embed-плеер хостинга; для ютуба обычно дублирует url. */
    @SerializedName("player_url") val playerUrl: String? = null,
    @SerializedName("name") val name: String? = null,
    @SerializedName("website") val website: String? = null,
    @SerializedName("kind") val kind: String? = null
)

data class ShikimoriStat(
    @SerializedName("name") val name: Any? = null,
    @SerializedName("value") val value: Int? = 0
)

data class ShikimoriRole(
    @SerializedName("roles") val roles: List<String>? = emptyList(),
    @SerializedName("roles_russian") val rolesRussian: List<String>? = emptyList(),
    @SerializedName("character") val character: ShikimoriCharacter? = null
)

data class ShikimoriCharacter(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String? = null,
    @SerializedName("russian") val russian: String? = null,
    @SerializedName("image") val image: ShikimoriImage? = null
)

data class ShikimoriWhoami(
    @SerializedName("id") val id: Int,
    @SerializedName("nickname") val nickname: String? = null,
    @SerializedName("avatar") val avatar: String? = null,
    @SerializedName("image") val image: ShikimoriImage? = null
)

/** Аватар пользователя Shikimori: x160 крупнее x48 из поля avatar, путь может быть относительным. */
val ShikimoriWhoami.displayAvatarUrl: String?
    get() {
        val img = image
        val raw = when {
            img != null && !img.isMissingPlaceholder ->
                img.x160 ?: img.preview ?: img.x96 ?: img.x48 ?: img.original
            else -> avatar?.takeIf { !it.contains("missing", ignoreCase = true) }
        } ?: return null
        return if (raw.startsWith("/")) "https://shiki-mori.com$raw" else raw
    }

data class ShikimoriUserRate(
    @SerializedName("id") val id: Int = 0,
    @SerializedName("user_id") val userId: Int = 0,
    @SerializedName("target_id") val targetId: Int = 0,
    @SerializedName("target_type") val targetType: String = "Anime",
    @SerializedName("score") val score: Int = 0,
    @SerializedName("status") val status: String = "planned",
    @SerializedName("episodes") val episodes: Int = 0,
    @SerializedName("rewatches") val rewatches: Int = 0,
    @SerializedName("text") val text: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("anime") val anime: ShikimoriAnimeItem? = null
) {
    fun getUpdatedEpochMillis(): Long {
        val dateStr = updatedAt ?: createdAt ?: return 0L
        // java.time доступен на всех платформах проекта (minSdk 26), поэтому
        // прежняя ветка с SimpleDateFormat под API < 26 удалена при переносе в shared.
        return runCatching {
            java.time.OffsetDateTime.parse(dateStr).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }
}

/**
 * Человекочитаемая метка времени для диагностики синка Shikimori: дата в системной
 * зоне телефона + сырые мс. Пишется в KLog рядом с сырым `updated_at` сервера, чтобы
 * было видно, какое время говорит приложение (updatedAt профиля), а какое — сайт.
 */
fun formatSyncTimeMs(ms: Long): String {
    if (ms <= 0) return "n/a"
    return runCatching {
        java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
    }.getOrDefault(ms.toString())
}

data class ShikimoriCalendarItem(
    @SerializedName("next_episode") val nextEpisode: Int? = null,
    @SerializedName("next_episode_at") val nextEpisodeAt: String? = null,
    @SerializedName("duration") val duration: Int? = null,
    @SerializedName("anime") val anime: ShikimoriAnimeItem? = null
)

data class ShikimoriTopic(
    @SerializedName("id") val id: Int,
    @SerializedName("topic_title") val topicTitle: String? = null,
    @SerializedName("body") val body: String? = null,
    @SerializedName("html_body") val htmlBody: String? = null,
    @SerializedName("html_footer") val htmlFooter: String? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("comments_count") val commentsCount: Int = 0,
    @SerializedName("user") val user: ShikimoriWhoami? = null,
    @SerializedName("linked") val linked: ShikimoriAnimeItem? = null
)

/** Комментарий к топику (api/comments?commentable_type=Topic). Только чтение. */
data class ShikimoriComment(
    @SerializedName("id") val id: Int,
    @SerializedName("user") val user: ShikimoriWhoami? = null,
    @SerializedName("body") val body: String? = null,
    @SerializedName("html_body") val htmlBody: String? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
    @SerializedName("is_offtopic") val isOfftopic: Boolean = false
)

/** Топик обсуждения аниме и его первая страница комментариев. */
data class ShikimoriCommentsPage(
    val topicId: Int,
    val totalCount: Int,
    val comments: List<ShikimoriComment>
)

private val commentParentRef = Regex(
    """\[(?:comment|quote)=c?(\d+)(?:;[^\]]*)?\]""",
    RegexOption.IGNORE_CASE
)

/**
 * ID комментария, на который отвечает автор: первый [comment=…] или [quote=c…]
 * в начале тела. Shikimori не отдаёт parent_id, поэтому связь восстанавливается
 * из BBCode-разметки ответа.
 */
fun ShikimoriComment.parentCommentId(): Int? {
    val text = body?.trimStart() ?: return null
    val match = commentParentRef.find(text) ?: return null
    if (match.range.first != 0) return null
    return match.groupValues.getOrNull(1)?.toIntOrNull()
}

data class ShikimoriTokenResponse(
    @SerializedName("access_token") val accessToken: String,
    @SerializedName("token_type") val tokenType: String = "Bearer",
    @SerializedName("expires_in") val expiresIn: Long = 0,
    @SerializedName("refresh_token") val refreshToken: String? = null,
    @SerializedName("scope") val scope: String? = null,
    @SerializedName("created_at") val createdAt: Long = 0
)

data class ShikimoriCharacterDetails(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String? = null,
    @SerializedName("russian") val russian: String? = null,
    @SerializedName("image") val image: ShikimoriImage? = null,
    @SerializedName("url") val url: String? = null,
    @SerializedName("alt_name") val altName: String? = null,
    @SerializedName("japanese") val japanese: String? = null,
    @SerializedName("description") val description: String? = null,
    @SerializedName("description_html") val descriptionHtml: String? = null,
    @SerializedName("animes") val animes: List<ShikimoriAnimeItem>? = emptyList()
) {
    val displayTitle: String get() = russian?.takeIf { it.isNotBlank() } ?: name ?: "Персонаж"
    val imageUrl: String? get() = image?.getFullOriginalUrl() ?: image?.getFullPreviewUrl()
}

data class UserRateRequest(
    @SerializedName("user_rate") val userRate: UserRateData
)

data class UserRateData(
    @SerializedName("user_id") val userId: Int,
    @SerializedName("target_id") val targetId: Int,
    @SerializedName("target_type") val targetType: String = "Anime",
    @SerializedName("status") val status: String? = null,
    @SerializedName("episodes") val episodes: Int? = null,
    @SerializedName("score") val score: Int? = null,
    @SerializedName("text") val text: String? = null,
    @SerializedName("rewatches") val rewatches: Int? = null
)

data class UserRateUpdateRequest(
    @SerializedName("user_rate") val userRate: UserRateUpdateData
)

data class UserRateUpdateData(
    @SerializedName("status") val status: String? = null,
    @SerializedName("episodes") val episodes: Int? = null,
    @SerializedName("score") val score: Int? = null,
    @SerializedName("text") val text: String? = null,
    @SerializedName("rewatches") val rewatches: Int? = null
)
