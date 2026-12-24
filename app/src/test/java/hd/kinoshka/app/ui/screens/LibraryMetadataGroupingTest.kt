package hd.kinoshka.app.ui.screens

import hd.kinoshka.app.data.local.LibraryGroupType
import hd.kinoshka.app.data.local.SeasonSummary
import hd.kinoshka.app.data.local.ShikimoriAnimeCache
import hd.kinoshka.app.data.local.ShikimoriRatesSnapshot
import hd.kinoshka.app.data.local.UserFilmStatus
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.data.model.EpisodeItem
import hd.kinoshka.app.data.model.FilmDetails
import hd.kinoshka.app.data.model.SeasonItem
import hd.kinoshka.app.data.model.ShikimoriAnimeDetails
import hd.kinoshka.app.data.model.ShikimoriAnimeItem
import hd.kinoshka.app.data.model.ShikimoriUserRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline-тесты свежего merge метаданных библиотеки (Shikimori-кэш / кэш деталей KP /
 * summary сезонов), плиточных подписей и группировки. Регрессия пользователя: плитки
 * держали устаревшие тип/статус/год/число серий из профиля/истории, а группировка
 * «По статусу»/«По типу» раскладывала кино и аниме неверно.
 */
class LibraryMetadataGroupingTest {

    private fun item(
        id: Int,
        title: String = "Тайтл $id",
        subtitle: String? = null,
        posterUrl: String? = null,
        ratingText: String? = null,
        type: String? = null,
        isRussian: Boolean = false,
        status: UserFilmStatus? = null,
        userRating: Int? = null,
        note: String? = null,
        watchedSeasons: Int? = null,
        watchedEpisodes: Int? = null,
        totalEpisodesInSeason: Int? = null,
        totalSeasons: Int? = null,
        totalEpisodes: Int? = null,
        episodesAired: Int? = null,
        animeKind: String? = null,
        releaseStatus: String? = null,
        releaseYear: Int? = null
    ) = LibraryUiItem(
        kinopoiskId = id,
        title = title,
        subtitle = subtitle,
        posterUrl = posterUrl,
        ratingText = ratingText,
        type = type,
        isRussian = isRussian,
        viewedAtMillis = null,
        viewedAtLabel = null,
        status = status,
        userRating = userRating,
        note = note,
        watchedSeasons = watchedSeasons,
        watchedEpisodes = watchedEpisodes,
        totalEpisodesInSeason = totalEpisodesInSeason,
        totalSeasons = totalSeasons,
        totalEpisodes = totalEpisodes,
        updatedAt = 100L,
        episodesAired = episodesAired,
        animeKind = animeKind,
        releaseStatus = releaseStatus,
        releaseYear = releaseYear
    )

    private fun cache(
        id: Int,
        episodes: Int? = 12,
        episodesAired: Int? = 12,
        kind: String? = "tv",
        score: String? = "8.5",
        status: String? = "released",
        year: Int? = 2024,
        posterUrl: String? = "https://smarthard.net/static/animes/$id.jpeg"
    ) = ShikimoriAnimeCache(
        shikimoriId = id,
        name = "Anime $id",
        russian = "Аниме $id",
        posterUrl = posterUrl,
        episodes = episodes,
        episodesAired = episodesAired,
        kind = kind,
        score = score,
        status = status,
        year = year
    )

    private fun episodes(count: Int) = List(count) { EpisodeItem(seasonNumber = 1, episodeNumber = it + 1) }

    @Test
    fun `fresh shikimori cache overrides stale anime metadata but keeps user fields`() {
        val animeId = ANIME_ID_OFFSET + 123
        val stale = item(
            id = animeId,
            type = "ANIME",
            subtitle = "Old Name",
            totalEpisodes = 12,
            animeKind = "movie",
            releaseStatus = "anons",
            releaseYear = 2019,
            ratingText = "6.0",
            episodesAired = 0,
            status = UserFilmStatus.WATCHING,
            userRating = 9,
            note = "не трогать",
            watchedEpisodes = 4,
            isRussian = true
        )
        val fresh = cache(id = 123, episodes = 220, episodesAired = 220, kind = "tv", score = "8.5", status = "released", year = 2002)

        val merged = stale.mergeDetailsMetadata(null).mergeAnimeCache(fresh)

        assertEquals(220, merged.totalEpisodes)
        assertEquals(220, merged.episodesAired)
        assertEquals("tv", merged.animeKind)
        assertEquals("released", merged.releaseStatus)
        assertEquals(2002, merged.releaseYear)
        assertEquals("8.5", merged.ratingText)
        assertEquals(UserFilmStatus.WATCHING, merged.status)
        assertEquals(9, merged.userRating)
        assertEquals("не трогать", merged.note)
        assertEquals(4, merged.watchedEpisodes)
        assertTrue(merged.isRussian)
        assertEquals(listOf("ТВ", "220 эп."), merged.libraryMetaParts())
        assertEquals("ТВ", merged.libraryTypeLabel())
    }

    @Test
    fun `ongoing anime with unknown total uses aired episodes for total and tile`() {
        val stale = item(
            id = ANIME_ID_OFFSET + 5,
            type = "ANIME",
            totalEpisodes = 12,
            episodesAired = 12,
            animeKind = "tv",
            releaseStatus = "ongoing",
            releaseYear = 2024
        )
        val fresh = cache(id = 5, episodes = 0, episodesAired = 31, kind = "tv", score = "7.9", status = "ongoing", year = 2024)

        val merged = stale.mergeDetailsMetadata(null).mergeAnimeCache(fresh)

        assertEquals(31, merged.totalEpisodes)
        assertEquals(31, merged.episodesAired)
        assertEquals("ongoing", merged.releaseStatus)
        assertEquals(listOf("ТВ", "31 эп."), merged.libraryMetaParts())
        assertEquals(listOf("Онгоинг"), listOf(merged).groupForLibrary(LibraryGroupType.RELEASE_STATUS).map { it.label })
    }

    @Test
    fun `fresh details rating and poster win over older cache score and stale profile year`() {
        val animeId = ANIME_ID_OFFSET + 7
        val stale = item(
            id = animeId,
            type = "ANIME",
            posterUrl = "https://old/poster.jpg",
            ratingText = "5.0",
            totalEpisodes = 1,
            animeKind = "movie",
            releaseStatus = "anons",
            releaseYear = 2010
        )
        val details = FilmDetails(
            kinopoiskId = animeId,
            nameRu = "Свежее имя",
            posterUrl = "https://smarthard.net/static/animes/7.jpeg",
            ratingKinopoisk = 8.93,
            year = 2024,
            type = "TV_SERIES",
            serial = true,
            completed = false
        )
        val fresh = cache(id = 7, episodes = 12, episodesAired = 12, kind = "tv", score = "8.0", status = "ongoing", year = null)

        val mergedWithDetails = stale.mergeDetailsMetadata(details, currentYear = 2026)
        val merged = mergedWithDetails.mergeAnimeCache(fresh, includeRating = false)

        assertEquals("Свежее имя", merged.title)
        assertEquals("https://smarthard.net/static/animes/7.jpeg", merged.posterUrl)
        assertEquals("8.9", merged.ratingText)
        assertEquals(2024, merged.releaseYear)
        assertEquals("tv", merged.animeKind)
        assertEquals("ongoing", merged.releaseStatus)
        assertEquals(12, merged.totalEpisodes)
        assertEquals(listOf("ТВ", "12 эп."), merged.libraryMetaParts())
    }

    @Test
    fun `anime movie hides single episode and null kind series is not labeled as film`() {
        val movie = item(
            id = ANIME_ID_OFFSET + 9,
            type = "ANIME",
            totalEpisodes = 1,
            episodesAired = 1,
            animeKind = "movie",
            releaseStatus = "released",
            releaseYear = 2020
        )
        assertEquals(listOf("Фильм"), movie.libraryMetaParts())
        assertEquals("Фильм", movie.libraryTypeLabel())

        val ongoingSeries = item(
            id = ANIME_ID_OFFSET + 10,
            type = "ANIME",
            totalEpisodes = 1,
            animeKind = null,
            releaseStatus = "ongoing",
            releaseYear = 2024
        )
        assertEquals("ТВ", ongoingSeries.libraryTypeLabel())
        assertEquals(listOf("ТВ"), ongoingSeries.libraryMetaParts())

        val mergedSeries = ongoingSeries
            .mergeDetailsMetadata(null)
            .mergeAnimeCache(cache(id = 10, episodes = 1, episodesAired = 1, kind = "tv", status = "ongoing", year = 2024))
        assertEquals("tv", mergedSeries.animeKind)
        assertEquals("ТВ", mergedSeries.libraryTypeLabel())
    }

    @Test
    fun `film gets fresh type year rating poster and release status from details cache`() {
        val raw = item(
            id = 42,
            title = "Старое название",
            posterUrl = "https://old/42.jpg",
            ratingText = "5.0",
            type = null,
            isRussian = true,
            status = UserFilmStatus.DROPPED,
            userRating = 7,
            note = "заметка",
            watchedEpisodes = 2
        )
        val details = FilmDetails(
            kinopoiskId = 42,
            nameRu = "Новый фильм",
            nameOriginal = "New Film",
            posterUrl = "https://kp/42.jpg",
            ratingKinopoisk = 7.84,
            year = 2021,
            type = "FILM",
            serial = false,
            completed = true,
            productionStatus = "COMPLETED"
        )

        val merged = raw.mergeDetailsMetadata(details, currentYear = 2026)

        assertEquals("Новый фильм", merged.title)
        assertEquals("https://kp/42.jpg", merged.posterUrl)
        assertEquals("7.8", merged.ratingText)
        assertEquals("FILM", merged.type)
        assertEquals("2021", merged.subtitle)
        assertEquals(2021, merged.releaseYear)
        assertEquals("released", merged.releaseStatus)
        // Пользовательские поля не затёрты.
        assertEquals(UserFilmStatus.DROPPED, merged.status)
        assertEquals(7, merged.userRating)
        assertEquals("заметка", merged.note)
        assertEquals(2, merged.watchedEpisodes)
        assertTrue(merged.isRussian)

        assertEquals(listOf("2021"), merged.libraryMetaParts())
        assertEquals("Фильм", merged.libraryTypeLabel())
        assertEquals("Завершён", merged.libraryReleaseStatusLabel(2026))
        assertEquals(2021, merged.libraryGroupYear())
        assertEquals("7–7.9", merged.libraryScoreGroupLabel())
    }

    @Test
    fun `series gets type status and season summary totals and tile shows episode count`() {
        val raw = item(id = 43)
        val details = FilmDetails(
            kinopoiskId = 43,
            nameRu = "Сериал",
            year = 2022,
            type = "TV_SERIES",
            serial = true,
            completed = false,
            productionStatus = "FILMING",
            ratingKinopoisk = 8.2
        )
        val summary = SeasonSummary(totalSeasons = 2, totalEpisodes = 20, totalEpisodesInSeason = 10)

        val merged = raw.mergeDetailsMetadata(details, summary, currentYear = 2026)

        assertEquals("TV_SERIES", merged.type)
        assertEquals("2022", merged.subtitle)
        assertEquals(2022, merged.releaseYear)
        assertEquals("ongoing", merged.releaseStatus)
        assertEquals(2, merged.totalSeasons)
        assertEquals(20, merged.totalEpisodes)
        assertEquals(10, merged.totalEpisodesInSeason)
        assertEquals(listOf("2022", "20 эп."), merged.libraryMetaParts())
        assertEquals("Сериал", merged.libraryTypeLabel())
        assertEquals("Онгоинг", merged.libraryReleaseStatusLabel(2026))
        assertEquals(2022, merged.libraryGroupYear())
    }

    @Test
    fun `film details statuses normalize to shikimori like statuses`() {
        fun status(
            production: String? = null,
            completed: Boolean? = null,
            year: Int? = null,
            serial: Boolean? = null
        ) = FilmDetails(
            kinopoiskId = 100,
            type = "TV_SERIES",
            productionStatus = production,
            completed = completed,
            year = year,
            serial = serial
        ).libraryReleaseStatus(currentYear = 2026)

        assertEquals("anons", status(production = "ANNOUNCED"))
        assertEquals("anons", status(production = "PRE_PRODUCTION"))
        assertEquals("ongoing", status(production = "FILMING"))
        assertEquals("ongoing", status(production = "POST_PRODUCTION"))
        assertEquals("released", status(production = "COMPLETED"))
        assertEquals("released", status(completed = true, year = 2021))
        assertEquals("anons", status(year = 2027))
        assertEquals("ongoing", status(serial = true, completed = false, year = 2022))
        assertEquals("released", status(year = 2020))
        assertNull(status())
    }

    @Test
    fun `non anime release status label falls back to year when status missing`() {
        val future = item(id = 44, type = "FILM", subtitle = "2027", releaseStatus = null)
        assertEquals("Анонс", future.libraryReleaseStatusLabel(2026))
        assertEquals(listOf("2027"), future.libraryMetaParts())

        val past = item(id = 45, type = "FILM", subtitle = "2020", releaseStatus = null)
        assertEquals("Завершён", past.libraryReleaseStatusLabel(2026))

        val unknown = item(id = 46, type = "FILM", releaseStatus = null)
        assertEquals("Другое", unknown.libraryReleaseStatusLabel(2026))

        // У аниме подзаголовок — оригинальное название, а не год: не парсим его как год.
        val animeNoStatus = item(id = ANIME_ID_OFFSET + 11, type = "ANIME", subtitle = "2027", releaseStatus = null)
        assertEquals("Другое", animeNoStatus.libraryReleaseStatusLabel(2026))
        assertNull(animeNoStatus.libraryGroupYear())
    }

    @Test
    fun `type normalization and series detection from film details`() {
        assertEquals("TV_SERIES", "tv-series".normalizedFilmType())
        assertEquals("FILM", "movie".normalizedFilmType())
        assertEquals("FILM", "TV Movie".normalizedFilmType())

        val serialByFlag = FilmDetails(kinopoiskId = 50, type = null, serial = true)
        assertEquals("TV_SERIES", serialByFlag.normalizedLibraryType())
        assertTrue(serialByFlag.isSeriesDetails())

        val miniSeries = FilmDetails(kinopoiskId = 51, type = "MINI_SERIES")
        assertTrue(miniSeries.isSeriesDetails())

        val film = FilmDetails(kinopoiskId = 52, type = "FILM", serial = false)
        assertFalse(film.isSeriesDetails())
    }

    @Test
    fun `season summary uses all seasons and first season episode count`() {
        val seasons = listOf(
            SeasonItem(number = 2, episodes = episodes(12)),
            SeasonItem(number = 1, episodes = episodes(10))
        )
        val summary = summarizeSeasons(seasons)
        assertEquals(2, summary?.totalSeasons)
        assertEquals(22, summary?.totalEpisodes)
        assertEquals(10, summary?.totalEpisodesInSeason)

        assertNull(summarizeSeasons(emptyList()))
        assertNull(summarizeSeasons(listOf(SeasonItem(number = 1, episodes = emptyList()))))
    }

    @Test
    fun `full anime details create fresh cache entry preserving adult verdict and flags`() {
        val details = ShikimoriAnimeDetails(
            id = 321,
            name = "Naruto",
            russian = "Наруто",
            image = null,
            url = null,
            kind = "tv",
            score = "8.5",
            status = "released",
            episodes = 220,
            episodesAired = 220,
            airedOn = "2002-10-03"
        )

        val entry = details.toAnimeCacheEntry(isAdult = false, nowMs = 555L)

        assertEquals(321, entry.shikimoriId)
        assertEquals("Наруто", entry.russian)
        assertEquals("Naruto", entry.name)
        assertEquals("https://smarthard.net/static/animes/321.jpeg", entry.posterUrl)
        assertEquals(220, entry.episodes)
        assertEquals(220, entry.episodesAired)
        assertEquals("tv", entry.kind)
        assertEquals("8.5", entry.score)
        assertEquals("released", entry.status)
        assertEquals(2002, entry.year)
        assertEquals(false, entry.isAdult)
        assertTrue(entry.genreChecked)
        assertTrue(entry.metaChecked)
        assertEquals(555L, entry.savedAtMs)
    }

    @Test
    fun `grouping uses refreshed metadata and keeps fixed section order`() {
        val anime = item(
            id = ANIME_ID_OFFSET + 60,
            type = "ANIME",
            totalEpisodes = 12,
            animeKind = "movie",
            releaseStatus = "anons",
            releaseYear = 2019,
            ratingText = "6.0"
        ).mergeDetailsMetadata(
            FilmDetails(
                kinopoiskId = ANIME_ID_OFFSET + 60,
                posterUrl = "https://smarthard.net/static/animes/60.jpeg",
                ratingKinopoisk = 8.91,
                year = 2024
            ),
            currentYear = 2026
        ).mergeAnimeCache(
            cache(id = 60, episodes = 24, episodesAired = 13, kind = "tv", score = "8.9", status = "ongoing", year = 2024),
            includeRating = false
        )

        val film = item(id = 61).mergeDetailsMetadata(
            FilmDetails(
                kinopoiskId = 61,
                nameRu = "Фильм",
                ratingKinopoisk = 7.8,
                year = 2021,
                type = "FILM",
                serial = false,
                completed = true
            ),
            currentYear = 2026
        )

        val series = item(id = 62).mergeDetailsMetadata(
            FilmDetails(
                kinopoiskId = 62,
                nameRu = "Сериал",
                ratingKinopoisk = 8.2,
                year = 2022,
                type = "TV_SERIES",
                serial = true,
                completed = false,
                productionStatus = "FILMING"
            ),
            SeasonSummary(totalSeasons = 2, totalEpisodes = 20, totalEpisodesInSeason = 10),
            currentYear = 2026
        )

        val futureFilm = item(id = 63, type = "FILM", subtitle = "2027", releaseStatus = null, ratingText = null)

        val library = listOf(series, film, anime, futureFilm)

        // TYPE: фиксированный порядок ТВ → Фильм → Сериал.
        val typeSections = library.groupForLibrary(LibraryGroupType.TYPE)
        assertEquals(listOf("ТВ", "Фильм", "Сериал"), typeSections.map { it.label })
        assertEquals(listOf(anime.kinopoiskId), typeSections.first { it.label == "ТВ" }.items.map { it.kinopoiskId })
        assertEquals(
            setOf(film.kinopoiskId, futureFilm.kinopoiskId),
            typeSections.first { it.label == "Фильм" }.items.map { it.kinopoiskId }.toSet()
        )
        assertEquals(listOf(series.kinopoiskId), typeSections.first { it.label == "Сериал" }.items.map { it.kinopoiskId })

        // RELEASE_STATUS: Анонс → Онгоинг → Завершён.
        val statusSections = library.groupForLibrary(LibraryGroupType.RELEASE_STATUS)
        assertEquals(listOf("Анонс", "Онгоинг", "Завершён"), statusSections.map { it.label })
        assertEquals(setOf(futureFilm.kinopoiskId), statusSections.first { it.label == "Анонс" }.items.map { it.kinopoiskId }.toSet())
        assertEquals(
            setOf(anime.kinopoiskId, series.kinopoiskId),
            statusSections.first { it.label == "Онгоинг" }.items.map { it.kinopoiskId }.toSet()
        )
        assertEquals(listOf(film.kinopoiskId), statusSections.first { it.label == "Завершён" }.items.map { it.kinopoiskId })

        // YEAR: по убыванию.
        val yearSections = library.groupForLibrary(LibraryGroupType.YEAR)
        assertEquals(listOf("2027", "2024", "2022", "2021"), yearSections.map { it.label })
        assertEquals(listOf(anime.kinopoiskId), yearSections.first { it.key == "2024" }.items.map { it.kinopoiskId })

        // SCORE: фиксированные диапазоны по убыванию.
        val scoreSections = library.groupForLibrary(LibraryGroupType.SCORE)
        assertEquals(listOf("8–8.9", "7–7.9", "Без оценки"), scoreSections.map { it.label })
        assertEquals(
            setOf(anime.kinopoiskId, series.kinopoiskId),
            scoreSections.first { it.label == "8–8.9" }.items.map { it.kinopoiskId }.toSet()
        )
        assertEquals(listOf(film.kinopoiskId), scoreSections.first { it.label == "7–7.9" }.items.map { it.kinopoiskId })
        assertEquals(listOf(futureFilm.kinopoiskId), scoreSections.first { it.label == "Без оценки" }.items.map { it.kinopoiskId })

        // NONE: одна секция без заголовка, исходный порядок сохранён.
        val none = library.groupForLibrary(LibraryGroupType.NONE)
        assertEquals(1, none.size)
        assertEquals("", none.single().label)
        assertEquals(library.map { it.kinopoiskId }, none.single().items.map { it.kinopoiskId })
    }

    private fun animeItem(
        id: Int,
        name: String? = "Anime $id",
        russian: String? = "Аниме $id",
        kind: String? = "tv",
        score: String? = "8.0",
        status: String? = "released",
        episodes: Int? = 12,
        episodesAired: Int? = 12,
        airedOn: String? = "2024-01-01"
    ) = ShikimoriAnimeItem(
        id = id,
        name = name,
        russian = russian,
        image = null,
        url = null,
        kind = kind,
        score = score,
        status = status,
        episodes = episodes,
        episodesAired = episodesAired,
        airedOn = airedOn
    )

    @Test
    fun `server rate anime cache entry refreshes fields and falls back to prev only for nulls`() {
        val prev = ShikimoriAnimeCache(
            shikimoriId = 123,
            name = "Old name",
            russian = "Старое",
            posterUrl = "https://old/poster.jpg",
            episodes = 12,
            episodesAired = 12,
            kind = "tv",
            score = "7.0",
            status = "ongoing",
            year = 2024,
            isAdult = true,
            genreChecked = true,
            savedAtMs = 100L,
            metaChecked = false
        )
        val freshAnime = animeItem(
            id = 123,
            name = "Naruto",
            russian = "Наруто",
            kind = "tv",
            score = "8.5",
            status = "released",
            episodes = 24,
            episodesAired = 24,
            airedOn = "2002-10-03"
        )

        val entry = freshAnime.toAnimeCacheEntry(prev = prev, nowMs = 1_000L)

        assertEquals(123, entry.shikimoriId)
        assertEquals("Naruto", entry.name)
        assertEquals("Наруто", entry.russian)
        assertEquals(24, entry.episodes)
        assertEquals(24, entry.episodesAired)
        assertEquals("tv", entry.kind)
        assertEquals("8.5", entry.score)
        assertEquals("released", entry.status)
        assertEquals(2002, entry.year)
        assertEquals(1_000L, entry.savedAtMs)
        assertTrue(entry.metaChecked)
        assertTrue(entry.genreChecked)
        assertTrue(entry.isAdult == true)

        // Null-поля серверного объекта берутся из prev; adult=false не выдумывается.
        val sparse = ShikimoriAnimeItem(
            id = 123,
            name = null,
            russian = null,
            image = null,
            url = null,
            kind = null,
            score = null,
            status = null,
            episodes = null,
            episodesAired = null,
            airedOn = null
        )
        val fallback = sparse.toAnimeCacheEntry(prev = prev, nowMs = 500L)
        assertEquals("Old name", fallback.name)
        assertEquals("Старое", fallback.russian)
        assertEquals(12, fallback.episodes)
        assertEquals(12, fallback.episodesAired)
        assertEquals("tv", fallback.kind)
        assertEquals("7.0", fallback.score)
        assertEquals("ongoing", fallback.status)
        assertEquals(2024, fallback.year)
        assertEquals(500L, fallback.savedAtMs)
        assertTrue(fallback.genreChecked)
        assertTrue(fallback.isAdult == true)

        val cleanPrev = prev.copy(isAdult = null, genreChecked = false)
        val cleanFallback = sparse.toAnimeCacheEntry(prev = cleanPrev, nowMs = 500L)
        assertNull(cleanFallback.isAdult)
        assertFalse(cleanFallback.genreChecked)
        assertNull(sparse.toAnimeCacheEntry(prev = null, nowMs = 500L).isAdult)
    }

    @Test
    fun `fresh server rate data is not regressed by the old local cache after merge`() {
        val oldCache = ShikimoriAnimeCache(
            shikimoriId = 200,
            name = "Old",
            russian = "Старое",
            posterUrl = null,
            episodes = null,
            episodesAired = 12,
            kind = "tv",
            score = "7.0",
            status = "ongoing",
            year = 2024,
            savedAtMs = 100L,
            metaChecked = true
        )
        val freshRateAnime = animeItem(
            id = 200,
            kind = "tv",
            score = "8.6",
            status = "released",
            episodes = 24,
            episodesAired = 24,
            airedOn = "2024-04-01"
        )
        val updatedCache = freshRateAnime.toAnimeCacheEntry(prev = oldCache, nowMs = 200L)
        val tileFromFreshRate = item(
            id = ANIME_ID_OFFSET + 200,
            type = "ANIME",
            totalEpisodes = 24,
            episodesAired = 24,
            animeKind = "tv",
            releaseStatus = "released",
            releaseYear = 2024,
            ratingText = "8.6"
        )

        val merged = tileFromFreshRate.mergeAnimeCache(updatedCache)
        assertEquals(24, merged.totalEpisodes)
        assertEquals(24, merged.episodesAired)
        assertEquals("tv", merged.animeKind)
        assertEquals("released", merged.releaseStatus)
        assertEquals(2024, merged.releaseYear)
        assertEquals("8.6", merged.ratingText)
        assertEquals(listOf("ТВ", "24 эп."), merged.libraryMetaParts())

        // Именно старый кэш давал регрессию «Онгоинг, 12 эп.» — свежий кэш её не даёт.
        val regressedByStaleCache = tileFromFreshRate.mergeAnimeCache(oldCache)
        assertEquals("ongoing", regressedByStaleCache.releaseStatus)
        assertEquals(12, regressedByStaleCache.episodesAired)
    }

    @Test
    fun `rates snapshot newer than local cache refreshes effective cache and tile`() {
        val localOld = ShikimoriAnimeCache(
            shikimoriId = 300,
            name = "Old",
            russian = "Старое",
            posterUrl = null,
            episodes = null,
            episodesAired = 12,
            kind = "tv",
            score = "7.0",
            status = "ongoing",
            year = 2025,
            isAdult = true,
            genreChecked = true,
            savedAtMs = 100L,
            metaChecked = true
        )
        val snapshotAnime = animeItem(
            id = 300,
            name = "Fresh",
            russian = "Новое",
            kind = "tv",
            score = "8.8",
            status = "released",
            episodes = 24,
            episodesAired = 24,
            airedOn = null
        )
        val snapshot = ShikimoriRatesSnapshot(
            userId = 7,
            savedAtMs = 200L,
            rates = listOf(ShikimoriUserRate(targetId = 300, anime = snapshotAnime))
        )

        val effective = mergeAnimeCacheWithRatesSnapshot(mapOf(300 to localOld), snapshot)
        val entry = effective.getValue(300)

        assertEquals("Fresh", entry.name)
        assertEquals("Новое", entry.russian)
        assertEquals(24, entry.episodes)
        assertEquals(24, entry.episodesAired)
        assertEquals("released", entry.status)
        assertEquals("8.8", entry.score)
        assertEquals(2025, entry.year) // airedOn null → fallback из prev
        assertEquals(200L, entry.savedAtMs)
        assertTrue(entry.metaChecked)
        assertTrue(entry.genreChecked)
        assertTrue(entry.isAdult == true)

        val staleTile = item(
            id = ANIME_ID_OFFSET + 300,
            type = "ANIME",
            totalEpisodes = 12,
            episodesAired = 12,
            animeKind = "tv",
            releaseStatus = "ongoing",
            releaseYear = 2025
        )
        val merged = staleTile.mergeAnimeCache(entry)
        assertEquals(24, merged.totalEpisodes)
        assertEquals(24, merged.episodesAired)
        assertEquals("released", merged.releaseStatus)
        assertEquals("8.8", merged.ratingText)
        assertEquals(listOf("ТВ", "24 эп."), merged.libraryMetaParts())
    }

    @Test
    fun `local cache newer or equal to rates snapshot wins over stale snapshot fields`() {
        val localFresh = ShikimoriAnimeCache(
            shikimoriId = 400,
            name = "Local",
            russian = "Локальное",
            posterUrl = null,
            episodes = null,
            episodesAired = 30,
            kind = "tv",
            score = "8.4",
            status = "ongoing",
            year = 2025,
            genreChecked = true,
            savedAtMs = 300L,
            metaChecked = true
        )
        val snapshotAnime = animeItem(
            id = 400,
            name = "Snapshot",
            russian = "Снапшот",
            kind = "tv",
            score = "8.1",
            status = "released",
            episodes = 12,
            episodesAired = 12,
            airedOn = "2024-01-01"
        )
        val snapshot = ShikimoriRatesSnapshot(
            userId = 7,
            savedAtMs = 200L,
            rates = listOf(ShikimoriUserRate(targetId = 400, anime = snapshotAnime))
        )

        val effective = mergeAnimeCacheWithRatesSnapshot(mapOf(400 to localFresh), snapshot)
        assertSame(localFresh, effective.getValue(400))

        // Плитка, собранная из устаревшего snapshot-рейта, правится свежим локальным кэшем.
        val snapshotTile = item(
            id = ANIME_ID_OFFSET + 400,
            type = "ANIME",
            totalEpisodes = 12,
            episodesAired = 12,
            animeKind = "tv",
            releaseStatus = "released",
            releaseYear = 2024,
            ratingText = "8.1"
        )
        val merged = snapshotTile.mergeAnimeCache(effective.getValue(400))
        assertEquals(30, merged.totalEpisodes)
        assertEquals(30, merged.episodesAired)
        assertEquals("ongoing", merged.releaseStatus)
        assertEquals(2025, merged.releaseYear)
        assertEquals("8.4", merged.ratingText)
        assertEquals(listOf("ТВ", "30 эп."), merged.libraryMetaParts())

        // Сетевой пул пишет cache и snapshot с одинаковым savedAtMs: локальный кэш
        // (с adult/genre-флагами) не должен затираться тем же снапшотом.
        val localSameTime = localFresh.copy(savedAtMs = 200L, isAdult = true)
        val sameSnapshot = snapshot.copy(savedAtMs = 200L)
        val effectiveSame = mergeAnimeCacheWithRatesSnapshot(mapOf(400 to localSameTime), sameSnapshot)
        assertSame(localSameTime, effectiveSame.getValue(400))
    }

    @Test
    fun `rates snapshot fills missing local cache entry`() {
        val snapshot = ShikimoriRatesSnapshot(
            userId = 7,
            savedAtMs = 250L,
            rates = listOf(
                ShikimoriUserRate(
                    targetId = 500,
                    anime = animeItem(
                        id = 500,
                        kind = "tv",
                        score = "9.0",
                        status = "released",
                        episodes = 13,
                        episodesAired = 13,
                        airedOn = "2023-01-01"
                    )
                )
            )
        )

        val effective = mergeAnimeCacheWithRatesSnapshot(emptyMap(), snapshot)
        val entry = effective.getValue(500)
        assertEquals(13, entry.episodes)
        assertEquals("released", entry.status)
        assertEquals(2023, entry.year)
        assertEquals(250L, entry.savedAtMs)
        assertTrue(entry.metaChecked)
    }

    @Test
    fun `legacy non anime series without type shows episodes and progress consistently`() {
        val legacy = item(
            id = 77,
            type = null,
            totalEpisodes = 20,
            totalSeasons = 2,
            totalEpisodesInSeason = 10,
            watchedSeasons = 1,
            watchedEpisodes = 3
        )

        assertTrue(legacy.isSeriesLibraryItem())
        assertEquals("Сериал", legacy.libraryTypeLabel())
        assertEquals(listOf("20 эп."), legacy.libraryMetaParts())
        assertTrue(item(id = 78, type = "  ", totalEpisodes = 20).isSeriesLibraryItem())

        val progress = legacy.toWatchProgressUi()
        assertNotNull(progress)
        assertEquals(0.15f, progress!!.progress, 0.001f)
        assertTrue(progress.progressLabel.contains("Сезон 1 из 2"))
    }

    @Test
    fun `anime details cache provides release status and kind fallback without local cache`() {
        val stale = item(
            id = ANIME_ID_OFFSET + 80,
            type = "ANIME",
            animeKind = null,
            releaseStatus = null,
            releaseYear = null,
            totalEpisodes = 1
        )
        val details = FilmDetails(
            kinopoiskId = ANIME_ID_OFFSET + 80,
            nameRu = "Аниме",
            posterUrl = "https://smarthard.net/static/animes/80.jpeg",
            ratingKinopoisk = 8.14,
            year = 2024,
            productionStatus = "released",
            type = "TV_SERIES",
            serial = true
        )

        val merged = stale.mergeDetailsMetadata(details, currentYear = 2026)
        assertEquals("released", merged.releaseStatus)
        assertEquals("tv", merged.animeKind)
        assertEquals(2024, merged.releaseYear)
        assertEquals("8.1", merged.ratingText)
        assertEquals("ТВ", merged.libraryTypeLabel())
        assertEquals(listOf("ТВ"), merged.libraryMetaParts())

        // Свежий cache.kind/status всё равно приоритетнее detailsCache.
        val overridden = merged.mergeAnimeCache(
            cache(id = 80, episodes = 12, episodesAired = 7, kind = "ona", score = "8.4", status = "ongoing", year = 2025)
        )
        assertEquals("ona", overridden.animeKind)
        assertEquals("ongoing", overridden.releaseStatus)
        assertEquals(2025, overridden.releaseYear)

        // Уже известный kind (ova) не перетирается fallback'ом TV_SERIES→tv.
        val ova = item(id = ANIME_ID_OFFSET + 81, type = "ANIME", animeKind = "ova", releaseStatus = null)
        val ovaMerged = ova.mergeDetailsMetadata(
            details.copy(kinopoiskId = ANIME_ID_OFFSET + 81, productionStatus = "ongoing"),
            currentYear = 2026
        )
        assertEquals("ova", ovaMerged.animeKind)
        assertEquals("ongoing", ovaMerged.releaseStatus)

        // FILM→movie, anons из явного productionStatus.
        val movie = item(id = ANIME_ID_OFFSET + 82, type = "ANIME", animeKind = null, releaseStatus = null)
        val movieMerged = movie.mergeDetailsMetadata(
            FilmDetails(
                kinopoiskId = ANIME_ID_OFFSET + 82,
                type = "FILM",
                productionStatus = "anons",
                year = 2026
            ),
            currentYear = 2026
        )
        assertEquals("movie", movieMerged.animeKind)
        assertEquals("anons", movieMerged.releaseStatus)
        assertEquals(listOf("Фильм"), movieMerged.libraryMetaParts())

        // Неизвестный status (FILMING) не превращается в анонс по году у аниме.
        val unknown = item(id = ANIME_ID_OFFSET + 83, type = "ANIME", animeKind = null, releaseStatus = null)
        val unknownMerged = unknown.mergeDetailsMetadata(
            FilmDetails(
                kinopoiskId = ANIME_ID_OFFSET + 83,
                type = "TV_SERIES",
                productionStatus = "FILMING",
                year = 2027
            ),
            currentYear = 2026
        )
        assertNull(unknownMerged.releaseStatus)
        assertEquals("tv", unknownMerged.animeKind)
    }

    @Test
    fun `replaceLibraryItem updates matching entry in place and keeps order`() {
        val first = item(id = 1, title = "Первый", ratingText = "7.0")
        val second = item(id = 2, title = "Второй", ratingText = "8.0")
        val base = listOf(first, second)
        val updatedSecond = second.copy(ratingText = "9.5", totalEpisodes = 20, type = "TV_SERIES")

        val replaced = replaceLibraryItem(base, updatedSecond)
        assertEquals(2, replaced.size)
        assertEquals(first, replaced[0])
        assertEquals(updatedSecond, replaced[1])

        // Неизменённый/отсутствующий элемент не создаёт новый список.
        assertSame(base, replaceLibraryItem(base, second))
        assertSame(base, replaceLibraryItem(base, item(id = 99)))
    }
}
