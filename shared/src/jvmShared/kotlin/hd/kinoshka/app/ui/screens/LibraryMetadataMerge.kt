package hd.kinoshka.app.ui.screens

import hd.kinoshka.app.data.local.LibraryGroupType
import hd.kinoshka.app.data.local.SeasonSummary
import hd.kinoshka.app.data.local.ShikimoriAnimeCache
import hd.kinoshka.app.data.local.ShikimoriRatesSnapshot
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.data.model.FilmDetails
import hd.kinoshka.app.data.model.SeasonItem
import hd.kinoshka.app.data.model.ShikimoriAnimeDetails
import hd.kinoshka.app.data.model.ShikimoriAnimeItem
import hd.kinoshka.app.data.model.upgradeShikimoriImageUrl
import hd.kinoshka.app.data.source.HentaiStreamResolver
import java.util.Calendar
import java.util.Locale

/**
 * Чистые хелперы библиотеки: свежий merge метаданных (кэш Shikimori, кэш деталей KP,
 * summary сезонов) и производные от них подписи/группировка. Вынесены из ViewModel/UI,
 * чтобы одни и те же правила использовали сборка библиотеки и точечные обновления
 * после открытия карточки, а также чтобы их можно было проверить offline-тестами.
 *
 * Главный принцип: локальные пользовательские поля (статус, прогресс, оценка, заметка,
 * isRussian) не трогаются, а устаревшие метаданные (тип, kind, статус релиза, год,
 * число серий, рейтинг, постер) перекрываются свежими непустыми значениями.
 */

private val LIBRARY_SERIES_TYPES = setOf("TV_SERIES", "MINI_SERIES", "TV_SHOW", "SERIES")

private fun currentCalendarYear(): Int = Calendar.getInstance().get(Calendar.YEAR)

/** Тип тайтла из Кинопоиска/деталей к нормализованному виду (FILM/TV_SERIES/MINI_SERIES/…). */
fun String?.normalizedFilmType(): String? {
    val raw = this?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val normalized = raw.uppercase(Locale.US).replace('-', '_').replace(' ', '_')
    return when (normalized) {
        "MOVIE", "TV_MOVIE" -> "FILM"
        "SERIES" -> "TV_SERIES"
        else -> normalized
    }
}

fun LibraryUiItem.isAnimeLibraryItem(): Boolean =
    kinopoiskId >= ANIME_ID_OFFSET || type == "ANIME"

fun LibraryUiItem.isSeriesLibraryItem(): Boolean {
    if (isAnimeLibraryItem()) return true
    if (type.normalizedFilmType() in LIBRARY_SERIES_TYPES) return true
    // Legacy/восстановленные из бэкапа сериалы без type: те же признаки, что у
    // libraryTypeLabel() («Сериал»), чтобы плитка/прогресс не расходились с группировкой.
    return type.isNullOrBlank() && ((totalSeasons ?: 0) > 0 || (totalEpisodes ?: 0) > 1)
}

/** Нормализованный тип из кэша деталей: явный type, иначе serial → TV_SERIES/FILM. */
fun FilmDetails.normalizedLibraryType(): String? {
    val explicit = type.normalizedFilmType()
    if (explicit != null) return explicit
    return when (serial) {
        true -> "TV_SERIES"
        false -> "FILM"
        null -> null
    }
}

fun FilmDetails.isSeriesDetails(): Boolean =
    serial == true || normalizedLibraryType() in LIBRARY_SERIES_TYPES

/** Год релиза из деталей: year, иначе startYear (валидный диапазон). */
fun FilmDetails.libraryYear(): Int? =
    year?.takeIf { it in 1900..2100 } ?: startYear?.takeIf { it in 1900..2100 }

/**
 * Нормализованный статус релиза для кино/сериалов в терминах Shikimori
 * ("anons"/"ongoing"/"released"), чтобы группировка «По статусу» работала единообразно.
 *
 * productionStatus Кинопоиска:
 *  ANNOUNCED/PRE_PRODUCTION → anons;
 *  FILMING/POST_PRODUCTION → ongoing;
 *  COMPLETED → released.
 * Если productionStatus нет: completed=true → released; год в будущем → anons;
 * сериал с completed=false → ongoing; иначе при известном годе → released; без данных → null.
 */
fun FilmDetails.libraryReleaseStatus(currentYear: Int = currentCalendarYear()): String? {
    val production = productionStatus?.trim()?.lowercase(Locale.US).orEmpty()
    when (production) {
        "anons", "announced", "pre_production", "pre-production" -> return "anons"
        "ongoing", "filming", "post_production", "post-production" -> return "ongoing"
        "released", "completed" -> return "released"
    }
    val releaseYear = libraryYear()
    return when {
        completed == true -> "released"
        releaseYear != null && releaseYear > currentYear -> "anons"
        serial == true && completed == false -> "ongoing"
        completed == false && releaseYear == null -> "ongoing"
        releaseYear != null -> "released"
        else -> null
    }
}

/** Сводка сезонов KP-сериала: число сезонов, серий всего и серий в первом сезоне. */
fun summarizeSeasons(seasons: List<SeasonItem>): SeasonSummary? {
    if (seasons.isEmpty()) return null
    val totalSeasons = seasons.size
    val totalEpisodes = seasons.sumOf { it.episodes.orEmpty().size }
    if (totalSeasons <= 0 || totalEpisodes <= 0) return null
    val firstSeason = seasons.minByOrNull { it.number } ?: seasons.first()
    return SeasonSummary(
        totalSeasons = totalSeasons,
        totalEpisodes = totalEpisodes,
        totalEpisodesInSeason = firstSeason.episodes.orEmpty().size.takeIf { it > 0 }
    )
}

/** Итоговое число серий аниме для профиля/плитки: известный total, иначе вышедшие серии. */
fun resolveAnimeTotalEpisodes(episodes: Int?, episodesAired: Int?): Int? {
    episodes?.takeIf { it > 0 }?.let { return it }
    // Для онгоинга без известного total показываем число вышедших серий; для завершённых
    // без total вышедшие серии — тоже лучший доступный ориентир.
    return episodesAired?.takeIf { it > 0 }
}

/** 18+-вердикт по краткому объекту батча (без полных details): жанры + каталог hanime. */
fun isAdultBriefItem(item: ShikimoriAnimeItem): Boolean {
    val hasAdultGenre = item.genres.orEmpty().any { g ->
        val n = (g.russian ?: g.name).lowercase()
        n.contains("хентай") || n.contains("hentai") || n.contains("эротик") || n.contains("ecchi")
    }
    return hasAdultGenre || HentaiStreamResolver.isKnownHentai(item.name, item.russian)
}

/**
 * Кэш-запись из краткого/серверного объекта Shikimori (rate.anime / батч / snapshot).
 * Отсутствующие поля (null) добираются из [prev], [nowMs] — момент актуальности данных.
 * isAdult: true из prev или сигнала объекта; «чистый» false из краткого объекта не
 * выдумываем (каталог/жанры могли быть не загружены) — только prev.isAdult.
 * genreChecked наследуется от prev; metaChecked=true — набор метаданных уже сверен.
 */
fun ShikimoriAnimeItem.toAnimeCacheEntry(
    prev: ShikimoriAnimeCache?,
    nowMs: Long = System.currentTimeMillis()
): ShikimoriAnimeCache {
    return ShikimoriAnimeCache(
        shikimoriId = id,
        name = name ?: prev?.name,
        russian = russian ?: prev?.russian,
        posterUrl = posterUrl ?: prev?.posterUrl,
        episodes = episodes ?: prev?.episodes,
        episodesAired = episodesAired ?: prev?.episodesAired,
        kind = kind ?: prev?.kind,
        score = score ?: prev?.score,
        status = status ?: prev?.status,
        year = airedOn?.take(4)?.toIntOrNull() ?: prev?.year,
        isAdult = when {
            prev?.isAdult == true -> true
            isAdultBriefItem(this) -> true
            else -> prev?.isAdult
        },
        genreChecked = prev?.genreChecked ?: false,
        savedAtMs = nowMs,
        metaChecked = true
    )
}

/**
 * Эффективный кэш аниме для сборки библиотеки с учётом дискового снапшота рейтов.
 * Если снапшот новее локальной записи (entry == null или snapshot.savedAtMs > entry.savedAtMs),
 * поля anime из снапшота накатываются через [toAnimeCacheEntry] (fallback на локальную
 * запись, savedAtMs = snapshot.savedAtMs). Если локальный кэш новее/равен (например,
 * карточку открывали позже сетевого пула) — остаётся локальный кэш: после сетевого пула
 * снапшот с тем же таймстемпом не должен перебивать более свежие данные.
 * Чистая функция: prefs не трогает, вызывается в том числе во время buildInitialState().
 */
fun mergeAnimeCacheWithRatesSnapshot(
    localCache: Map<Int, ShikimoriAnimeCache>,
    snapshot: ShikimoriRatesSnapshot?
): Map<Int, ShikimoriAnimeCache> {
    if (snapshot == null || snapshot.rates.isEmpty()) return localCache
    val effective = localCache.toMutableMap()
    var changed = false
    for (rate in snapshot.rates) {
        val anime = rate.anime ?: continue
        val id = anime.id.takeIf { it > 0 } ?: rate.targetId.takeIf { it > 0 } ?: continue
        val prev = localCache[id]
        if (prev != null && prev.savedAtMs >= snapshot.savedAtMs) continue
        val entry = anime.toAnimeCacheEntry(prev = prev, nowMs = snapshot.savedAtMs)
        effective[id] = if (entry.shikimoriId == id) entry else entry.copy(shikimoriId = id)
        changed = true
    }
    return if (changed) effective else localCache
}

/** Свежая запись дискового кэша Shikimori из полных деталей открытой карточки. */
fun ShikimoriAnimeDetails.toAnimeCacheEntry(
    isAdult: Boolean,
    nowMs: Long = System.currentTimeMillis()
): ShikimoriAnimeCache {
    val poster = upgradeShikimoriImageUrl(image?.getFullOriginalUrl(id))
        ?: "https://smarthard.net/static/animes/$id.jpeg"
    return ShikimoriAnimeCache(
        shikimoriId = id,
        name = name,
        russian = russian,
        posterUrl = poster,
        episodes = episodes,
        episodesAired = episodesAired,
        kind = kind,
        score = score,
        status = status,
        year = airedOn?.take(4)?.toIntOrNull(),
        isAdult = isAdult,
        genreChecked = true,
        savedAtMs = nowMs,
        metaChecked = true
    )
}

/**
 * Явный Shikimori-статус из кэша деталей аниме (toFilmDetails кладёт status в
 * productionStatus): только anons/ongoing/released. Без fallback по году/complete —
 * для аниме это выдумало бы неверный статус.
 */
private fun FilmDetails.explicitAnimeReleaseStatus(): String? {
    val normalized = productionStatus?.trim()?.lowercase(Locale.US) ?: return null
    return when (normalized) {
        "anons", "ongoing", "released" -> normalized
        else -> null
    }
}

/** Fallback kind аниме из типа кэша деталей (только если kind ещё не известен). */
private fun FilmDetails.animeKindFallback(): String? = when (normalizedLibraryType()) {
    "FILM" -> "movie"
    "TV_SERIES" -> "tv"
    else -> null
}

/**
 * Свежий merge метаданных из кэша деталей (и summary сезонов для кино):
 * - для аниме обновляет название/постер/рейтинг, год-фолбэк (приоритетный год — из кэша
 *   Shikimori), явный статус релиза и fallback kind (FILM→movie / TV_SERIES→tv), если
 *   kind ещё не известен;
 * - для кино/сериалов обновляет type, subtitle-год, releaseYear, рейтинг, постер,
 *   нормализованный releaseStatus и totals из summary сезонов.
 * Пользовательские поля не меняются: копируются только метаданные.
 */
fun LibraryUiItem.mergeDetailsMetadata(
    details: FilmDetails?,
    seasonSummary: SeasonSummary? = null,
    currentYear: Int = currentCalendarYear()
): LibraryUiItem {
    var result = this
    if (details != null) {
        val isAnime = isAnimeLibraryItem()
        val freshTitle = details.nameRu?.takeIf { it.isNotBlank() }
            ?: details.nameOriginal?.takeIf { it.isNotBlank() }
            ?: details.nameEn?.takeIf { it.isNotBlank() }
        val freshPoster = details.posterUrl?.takeIf { it.isNotBlank() }
            ?: details.posterUrlPreview?.takeIf { it.isNotBlank() }
        val freshRating = details.ratingKinopoisk
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { "%.1f".format(Locale.US, it) }
        val freshYear = details.libraryYear()
        result = if (isAnime) {
            val knownKind = animeKind?.takeIf { it.isNotBlank() }
            result.copy(
                title = freshTitle ?: title,
                posterUrl = freshPoster ?: posterUrl,
                ratingText = freshRating ?: ratingText,
                releaseYear = freshYear ?: releaseYear,
                releaseStatus = details.explicitAnimeReleaseStatus() ?: releaseStatus,
                animeKind = knownKind ?: details.animeKindFallback()
            )
        } else {
            result.copy(
                title = freshTitle ?: title,
                posterUrl = freshPoster ?: posterUrl,
                ratingText = freshRating ?: ratingText,
                type = details.normalizedLibraryType() ?: type,
                subtitle = freshYear?.toString() ?: subtitle,
                releaseYear = freshYear ?: releaseYear,
                releaseStatus = details.libraryReleaseStatus(currentYear) ?: releaseStatus
            )
        }
    }
    return result.mergeSeasonSummary(seasonSummary)
}

/** Метаданные сезонов KP-сериала поверх элемента библиотеки (только не-аниме). */
fun LibraryUiItem.mergeSeasonSummary(summary: SeasonSummary?): LibraryUiItem {
    if (summary == null || isAnimeLibraryItem()) return this
    return copy(
        totalSeasons = summary.totalSeasons.takeIf { it > 0 } ?: totalSeasons,
        totalEpisodes = summary.totalEpisodes.takeIf { it > 0 } ?: totalEpisodes,
        totalEpisodesInSeason = summary.totalEpisodesInSeason?.takeIf { it > 0 } ?: totalEpisodesInSeason
    )
}

/**
 * Свежий merge Shikimori-кэша аниме поверх элемента библиотеки. Кэш авторитетнее
 * устаревших полей профиля/истории/рейта:
 * - totalEpisodes: свежий episodes > 0; для онгоинга с неизвестным total (0/null) — episodesAired;
 *   если вышедших серий больше сохранённого total, берём вышедшие (total был устаревшим);
 * - episodesAired: свежее значение (включая 0), иначе прежнее;
 * - animeKind/releaseStatus/releaseYear/ratingText (score) — свежие непустые значения;
 *   [includeRating] = false сохраняет рейтинг из свежего detailsCache (он авторитетнее);
 * - posterUrl — только если у элемента постера нет (свежий detailsCache-постер приходит из mergeDetailsMetadata).
 */
fun LibraryUiItem.mergeAnimeCache(
    cache: ShikimoriAnimeCache,
    includeRating: Boolean = true
): LibraryUiItem {
    if (kinopoiskId < ANIME_ID_OFFSET) return this
    val freshEpisodes = cache.episodes?.takeIf { it > 0 }
    val freshAired = cache.episodesAired?.takeIf { it >= 0 }
    val status = cache.status?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.US) ?: releaseStatus
    val aired = freshAired ?: episodesAired
    val total = when {
        freshEpisodes != null -> freshEpisodes
        status.equals("ongoing", true) && aired != null && aired > 0 -> aired
        aired != null && (totalEpisodes ?: 0) < aired -> aired
        else -> totalEpisodes
    }
    return copy(
        posterUrl = posterUrl?.takeIf { it.isNotBlank() }
            ?: cache.posterUrl?.takeIf { it.isNotBlank() },
        totalEpisodes = total,
        episodesAired = aired,
        animeKind = cache.kind?.trim()?.takeIf { it.isNotEmpty() } ?: animeKind,
        releaseStatus = status,
        releaseYear = cache.year?.takeIf { it > 0 } ?: releaseYear,
        ratingText = if (includeRating) {
            cache.score?.trim()?.takeIf { it.isNotEmpty() } ?: ratingText
        } else {
            ratingText
        }
    )
}

/** Свежий календарь Shikimori: nextEpisodeAt/episodesAired/total поверх кэша. */
fun LibraryUiItem.mergeCalendarMetadata(
    calendarEpisodes: Int?,
    calendarEpisodesAired: Int?,
    nextEpisodeAt: String?
): LibraryUiItem {
    if (kinopoiskId < ANIME_ID_OFFSET) return this
    val freshEpisodes = calendarEpisodes?.takeIf { it > 0 }
    val freshAired = calendarEpisodesAired?.takeIf { it >= 0 }
    val aired = freshAired ?: episodesAired
    val total = when {
        freshEpisodes != null -> freshEpisodes
        releaseStatus.equals("ongoing", true) && aired != null && (totalEpisodes ?: 0) < aired -> aired
        else -> totalEpisodes
    }
    return copy(
        nextEpisodeAt = nextEpisodeAt ?: this.nextEpisodeAt,
        episodesAired = aired,
        totalEpisodes = total
    )
}

/**
 * Заменяет элемент с тем же kinopoiskId в несортированной базе библиотеки.
 * Возвращает исходный список, если элемент не найден или не изменился.
 */
fun replaceLibraryItem(
    base: List<LibraryUiItem>,
    updated: LibraryUiItem
): List<LibraryUiItem> {
    val index = base.indexOfFirst { it.kinopoiskId == updated.kinopoiskId }
    if (index < 0 || base[index] == updated) return base
    val copy = base.toMutableList()
    copy[index] = updated
    return copy
}

// ---------------------------------------------------------------------------
// Плитки и группировка библиотеки
// ---------------------------------------------------------------------------

private fun LibraryUiItem.animeKindFallbackLabel(): String {
    val episodes = totalEpisodes ?: 0
    val aired = episodesAired ?: 0
    val ongoing = releaseStatus.equals("ongoing", true)
    val looksSeries = episodes > 1 || aired > 1 || ongoing || type == "TV_SERIES"
    return if (looksSeries) "ТВ" else "Фильм"
}

private fun LibraryUiItem.animeTypeLabel(): String {
    return when (animeKind?.trim()?.lowercase(Locale.US)) {
        "tv" -> "ТВ"
        "movie" -> "Фильм"
        "ova" -> "OVA"
        "ona" -> "ONA"
        "special", "tv_special" -> "Спешл"
        "music" -> "Музыка"
        null, "" -> animeKindFallbackLabel()
        else -> "Аниме"
    }
}

/**
 * Число серий для плитки/группировки: >1. Для аниме при онгоинге и отсутствии/устаревании
 * total показываем вышедшие серии (согласовано со страницей, где для онгоинга видно episodesAired).
 */
fun LibraryUiItem.libraryEpisodeCountForDisplay(): Int? {
    val total = totalEpisodes?.takeIf { it > 1 }
    if (isAnimeLibraryItem()) {
        val aired = episodesAired?.takeIf { it > 1 }
        return when {
            total != null && aired != null && releaseStatus.equals("ongoing", true) -> maxOf(total, aired)
            total != null -> total
            else -> aired
        }
    }
    return total
}

/** Мета-строка плитки библиотеки в стиле Обзора: аниме — «ТВ • N эп.», далее год/серии. */
fun LibraryUiItem.libraryMetaParts(): List<String> {
    return if (isAnimeLibraryItem()) {
        val typeStr = animeTypeLabel()
        val episodes = libraryEpisodeCountForDisplay()
        listOfNotNull(typeStr, episodes?.let { "$it эп." })
    } else {
        val yearText = subtitle?.takeIf { it.isNotBlank() }
            ?: releaseYear?.takeIf { it in 1900..2100 }?.toString()
        val episodes = if (isSeriesLibraryItem()) {
            libraryEpisodeCountForDisplay()
        } else {
            null
        }
        listOfNotNull(yearText, episodes?.let { "$it эп." })
    }
}

/** Тип тайтла для группировки/статистики: аниме — kind Shikimori (ТВ/Фильм/OVA/ONA/Спешл),
 *  кино — нормализованный тип Кинопоиска (Фильм/Сериал/…). */
fun LibraryUiItem.libraryTypeLabel(): String {
    if (isAnimeLibraryItem()) {
        return animeTypeLabel()
    }
    return when (type.normalizedFilmType()) {
        "FILM", "MULTI_PART_FILM" -> "Фильм"
        "TV_SERIES", "MINI_SERIES", "TV_SHOW" -> "Сериал"
        "MUSIC_VIDEO" -> "Клип"
        "VIDEO" -> "Видео"
        else -> when {
            // Старые записи без типа, но с данными сериала: не сваливаем в «Другое».
            type.isNullOrBlank() && ((totalSeasons ?: 0) > 0 || (totalEpisodes ?: 0) > 1) -> "Сериал"
            else -> "Другое"
        }
    }
}

/**
 * Статус релиза для группировки: анонс/онгоинг/завершён (Shikimori или нормализованный
 * из деталей KP). Для не-аниме без releaseStatus: год в будущем → «Анонс», известный
 * прошедший/текущий год → «Завершён», без данных → «Другое». У аниме без статуса — «Другое».
 */
fun LibraryUiItem.libraryReleaseStatusLabel(currentYear: Int = currentCalendarYear()): String {
    val normalized = releaseStatus?.trim()?.lowercase(Locale.US)
    val known = when (normalized) {
        "anons" -> "Анонс"
        "ongoing" -> "Онгоинг"
        "released" -> "Завершён"
        else -> null
    }
    if (known != null) return known
    if (isAnimeLibraryItem()) return "Другое"
    val year = libraryGroupYear()
    return when {
        year != null && year > currentYear -> "Анонс"
        year != null -> "Завершён"
        else -> "Другое"
    }
}

/** Год для группировки: свежий releaseYear; для кино — fallback из subtitle-года. */
fun LibraryUiItem.libraryGroupYear(): Int? {
    releaseYear?.takeIf { it in 1900..2100 }?.let { return it }
    if (isAnimeLibraryItem()) return null
    return subtitle?.trim()?.toIntOrNull()?.takeIf { it in 1900..2100 }
}

/** Диапазон оценки для группировки: по рейтингу Shikimori/КП, без оценки — отдельная группа. */
fun LibraryUiItem.libraryScoreGroupLabel(): String {
    val rating = libraryRating() ?: return "Без оценки"
    return when {
        rating >= 9.0 -> "9–10"
        rating >= 8.0 -> "8–8.9"
        rating >= 7.0 -> "7–7.9"
        rating >= 6.0 -> "6–6.9"
        else -> "Ниже 6"
    }
}

/** Секция группировки библиотеки: подпись-заголовок + тайтлы в сохранённом порядке сортировки. */
data class LibraryGroupSection(
    val key: String,
    val label: String,
    val items: List<LibraryUiItem>
) {
    val showHeader: Boolean get() = label.isNotEmpty()
}

/**
 * Разбивает отсортированный список вкладки на группы по выбранному признаку. Внутри групп
 * порядок не трогается (его задаёт сортировка), группы упорядочены естественно для
 * признака: тип/статус — по фиксированному списку, год — по убыванию, оценка — по диапазонам.
 */
fun List<LibraryUiItem>.groupForLibrary(group: LibraryGroupType): List<LibraryGroupSection> {
    if (group == LibraryGroupType.NONE || isEmpty()) {
        return listOf(LibraryGroupSection(key = "", label = "", items = this))
    }
    return when (group) {
        LibraryGroupType.TYPE -> groupByFixedOrder(listOf("ТВ", "Фильм", "OVA", "ONA", "Спешл", "Музыка", "Сериал")) { it.libraryTypeLabel() }
        LibraryGroupType.RELEASE_STATUS -> groupByFixedOrder(listOf("Анонс", "Онгоинг", "Завершён", "Другое")) { it.libraryReleaseStatusLabel() }
        LibraryGroupType.SCORE -> groupByFixedOrder(listOf("9–10", "8–8.9", "7–7.9", "6–6.9", "Ниже 6", "Без оценки")) { it.libraryScoreGroupLabel() }
        LibraryGroupType.YEAR -> groupBy { it.libraryGroupYear() }
            .entries
            // Год по убыванию, «Без года» — последней группой.
            .sortedWith(
                compareBy<Map.Entry<Int?, List<LibraryUiItem>>> { it.key == null }
                    .thenByDescending { it.key ?: Int.MIN_VALUE }
            )
            .map { entry ->
                LibraryGroupSection(
                    key = entry.key?.toString() ?: "no_year",
                    label = entry.key?.toString() ?: "Без года",
                    items = entry.value
                )
            }
        LibraryGroupType.NONE -> listOf(LibraryGroupSection(key = "", label = "", items = this))
    }
}

/** Группы по [selector] в порядке фиксированного списка [order]; неперечисленные — в конце по алфавиту. */
private fun List<LibraryUiItem>.groupByFixedOrder(
    order: List<String>,
    selector: (LibraryUiItem) -> String
): List<LibraryGroupSection> {
    return groupBy(selector)
        .entries
        .sortedWith(
            compareBy(
                { entry -> order.indexOf(entry.key).let { if (it < 0) order.size else it } },
                { it.key }
            )
        )
        .map { LibraryGroupSection(key = it.key, label = it.key, items = it.value) }
}
