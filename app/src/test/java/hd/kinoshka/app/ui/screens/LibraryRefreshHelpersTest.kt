package hd.kinoshka.app.ui.screens

import hd.kinoshka.app.data.local.SeasonSummary
import hd.kinoshka.app.data.local.ShikimoriAnimeCache
import hd.kinoshka.app.data.local.UserFilmProfile
import hd.kinoshka.app.data.local.UserFilmStatus
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.data.model.FilmDetails
import hd.kinoshka.app.data.model.NameOnly
import hd.kinoshka.app.data.model.ShikimoriAnimeDetails
import hd.kinoshka.app.data.model.ShikimoriAnimeItem
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/**
 * Offline-тесты чистых хелперов ручного refresh библиотеки: план обновления,
 * сборка свежих записей Shikimori-кэша и обновлений профилей, merge деталей/плиток,
 * признак сериала, классификация ошибок КП и потокобезопасный гейт refresh.
 */
class LibraryRefreshHelpersTest {

    private fun animeCache(
        id: Int,
        name: String? = "Anime $id",
        russian: String? = "Аниме $id",
        posterUrl: String? = "https://smarthard.net/static/animes/$id.jpeg",
        episodes: Int? = 12,
        episodesAired: Int? = 12,
        kind: String? = "tv",
        score: String? = "8.0",
        status: String? = "released",
        year: Int? = 2024,
        isAdult: Boolean? = null,
        genreChecked: Boolean = false,
        savedAtMs: Long = 100L,
        metaChecked: Boolean = true
    ) = ShikimoriAnimeCache(
        shikimoriId = id,
        name = name,
        russian = russian,
        posterUrl = posterUrl,
        episodes = episodes,
        episodesAired = episodesAired,
        kind = kind,
        score = score,
        status = status,
        year = year,
        isAdult = isAdult,
        genreChecked = genreChecked,
        savedAtMs = savedAtMs,
        metaChecked = metaChecked
    )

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

    private fun item(
        id: Int,
        title: String = "Тайтл $id",
        subtitle: String? = null,
        posterUrl: String? = null,
        ratingText: String? = null,
        type: String? = null,
        status: UserFilmStatus? = UserFilmStatus.WATCHING,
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
        isRussian = false,
        viewedAtMillis = null,
        viewedAtLabel = null,
        status = status,
        userRating = null,
        note = null,
        watchedSeasons = null,
        watchedEpisodes = null,
        totalEpisodesInSeason = totalEpisodesInSeason,
        totalSeasons = totalSeasons,
        totalEpisodes = totalEpisodes,
        updatedAt = 100L,
        episodesAired = episodesAired,
        animeKind = animeKind,
        releaseStatus = releaseStatus,
        releaseYear = releaseYear
    )

    private fun profile(
        id: Int,
        type: String? = null,
        totalSeasons: Int? = null,
        totalEpisodes: Int? = null
    ) = UserFilmProfile(
        kinopoiskId = id,
        title = "Профиль $id",
        subtitle = null,
        posterUrl = null,
        ratingText = null,
        type = type,
        status = UserFilmStatus.WATCHING,
        userRating = null,
        note = null,
        watchedSeasons = null,
        watchedEpisodes = null,
        totalEpisodesInSeason = null,
        totalSeasons = totalSeasons,
        totalEpisodes = totalEpisodes,
        updatedAt = 100L
    )

    private fun httpError(code: Int): HttpException =
        HttpException(Response.error<Any>(code, "".toResponseBody()))

    @Test
    fun `splitLibraryRefreshIds separates anime and films, dedupes sorts and converts rates`() {
        val plan = splitLibraryRefreshIds(
            historyIds = listOf(0, -3, 10, ANIME_ID_OFFSET + 20, 10, 300),
            profileIds = listOf(300, 42, 42, ANIME_ID_OFFSET + 5, ANIME_ID_OFFSET - 1, -1),
            shikimoriRateIds = listOf(7, 7, 0, -2, 20, ANIME_ID_OFFSET, ANIME_ID_OFFSET + 9)
        )

        assertEquals(
            listOf(ANIME_ID_OFFSET + 5, ANIME_ID_OFFSET + 7, ANIME_ID_OFFSET + 20),
            plan.animeKpIds
        )
        assertEquals(
            listOf(10, 42, 300, ANIME_ID_OFFSET - 1),
            plan.filmKpIds
        )
        assertEquals(listOf(5, 7, 20), plan.animeShikimoriIds)
        assertFalse(plan.isEmpty)

        val empty = splitLibraryRefreshIds(
            historyIds = listOf(0, -5),
            profileIds = emptyList(),
            shikimoriRateIds = listOf(-1, 0, ANIME_ID_OFFSET)
        )
        assertTrue(empty.isEmpty)
        assertTrue(empty.animeKpIds.isEmpty())
        assertTrue(empty.filmKpIds.isEmpty())
        assertTrue(empty.animeShikimoriIds.isEmpty())

        // kp-id ровно на offset даёт сырой shikimoriId=0 и в план сырых id не попадает.
        val offsetOnly = LibraryRefreshPlan(animeKpIds = listOf(ANIME_ID_OFFSET))
        assertTrue(offsetOnly.animeShikimoriIds.isEmpty())
        assertFalse(offsetOnly.isEmpty)
    }

    @Test
    fun `buildAnimeCacheRefreshEntries refreshes fields, keeps prev flags and null zero fallbacks`() {
        val prevFresh = animeCache(
            id = 123,
            name = "Old Name",
            russian = "Старое имя",
            episodes = 12,
            episodesAired = 12,
            kind = "movie",
            score = "7.0",
            status = "released",
            year = 2020,
            isAdult = true,
            genreChecked = true,
            savedAtMs = 10L,
            metaChecked = false
        )
        val fresh = animeItem(
            id = 123,
            name = "Fresh Name",
            russian = "Свежее имя",
            kind = "tv",
            score = "8.7",
            status = "ongoing",
            episodes = 24,
            episodesAired = 13,
            airedOn = "2024-04-01"
        )

        val sparsePrev = animeCache(
            id = 124,
            name = "Keep Name",
            russian = "Хранить имя",
            posterUrl = "https://old/p.jpg",
            episodes = 12,
            episodesAired = 7,
            kind = "ona",
            score = "8.1",
            status = "ongoing",
            year = 2021,
            isAdult = null,
            genreChecked = false,
            savedAtMs = 20L
        )
        val sparse = ShikimoriAnimeItem(
            id = 124,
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

        val zeroPrev = animeCache(
            id = 125,
            name = "Keep 125",
            russian = "Хранить 125",
            episodes = 12,
            episodesAired = 7,
            kind = "tv",
            score = "8.4",
            status = "ongoing",
            year = 2022,
            isAdult = false,
            genreChecked = true,
            savedAtMs = 30L
        )
        // Дефолты ShikimoriAnimeItem: episodes/episodesAired = 0, name/score/status null.
        val zeroDefaults = ShikimoriAnimeItem(
            id = 125,
            name = "Новое имя 125",
            russian = null,
            image = null,
            url = null,
            kind = null,
            score = null,
            status = null
        )

        val entries = buildAnimeCacheRefreshEntries(
            briefById = linkedMapOf(
                123 to fresh,
                124 to sparse,
                125 to zeroDefaults,
                0 to animeItem(id = 0),
                -5 to animeItem(id = -5)
            ),
            prevCache = mapOf(123 to prevFresh, 124 to sparsePrev, 125 to zeroPrev),
            nowMs = 9_000L
        ).associateBy { it.shikimoriId }

        assertEquals(setOf(123, 124, 125), entries.keys)

        val freshEntry = entries.getValue(123)
        assertEquals("Fresh Name", freshEntry.name)
        assertEquals("Свежее имя", freshEntry.russian)
        assertEquals(24, freshEntry.episodes)
        assertEquals(13, freshEntry.episodesAired)
        assertEquals("tv", freshEntry.kind)
        assertEquals("8.7", freshEntry.score)
        assertEquals("ongoing", freshEntry.status)
        assertEquals(2024, freshEntry.year)
        assertEquals(fresh.posterUrl, freshEntry.posterUrl)
        assertEquals(true, freshEntry.isAdult)
        assertTrue(freshEntry.genreChecked)
        assertTrue(freshEntry.metaChecked)
        assertEquals(9_000L, freshEntry.savedAtMs)

        val sparseEntry = entries.getValue(124)
        assertEquals("Keep Name", sparseEntry.name)
        assertEquals("Хранить имя", sparseEntry.russian)
        assertEquals(12, sparseEntry.episodes)
        assertEquals(7, sparseEntry.episodesAired)
        assertEquals("ona", sparseEntry.kind)
        assertEquals("8.1", sparseEntry.score)
        assertEquals("ongoing", sparseEntry.status)
        assertEquals(2021, sparseEntry.year)
        assertNull(sparseEntry.isAdult)
        assertFalse(sparseEntry.genreChecked)
        assertTrue(sparseEntry.metaChecked)
        assertEquals(9_000L, sparseEntry.savedAtMs)

        val zeroEntry = entries.getValue(125)
        assertEquals("Новое имя 125", zeroEntry.name)
        assertEquals("Хранить 125", zeroEntry.russian)
        assertEquals(12, zeroEntry.episodes)
        assertEquals(7, zeroEntry.episodesAired)
        assertEquals("tv", zeroEntry.kind)
        assertEquals("8.4", zeroEntry.score)
        assertEquals("ongoing", zeroEntry.status)
        assertEquals(2022, zeroEntry.year)
        assertEquals(false, zeroEntry.isAdult)
        assertTrue(zeroEntry.genreChecked)
        assertTrue(zeroEntry.metaChecked)
        assertEquals(9_000L, zeroEntry.savedAtMs)
    }

    @Test
    fun `buildAnimeProfileMetadataUpdates maps titles rating poster and total episodes`() {
        val withTotal = animeCache(
            id = 55,
            name = "Name 55",
            russian = "Русское 55",
            posterUrl = "https://poster/55.jpg",
            score = " 8.5 ",
            episodes = 24,
            episodesAired = 12
        )
        val ongoingNoTotal = animeCache(
            id = 56,
            name = "Only Name 56",
            russian = "   ",
            posterUrl = " ",
            score = null,
            episodes = 0,
            episodesAired = 31
        )
        val empty = animeCache(
            id = 57,
            name = " ",
            russian = null,
            posterUrl = " ",
            score = " ",
            episodes = null,
            episodesAired = null
        )
        val invalid = animeCache(id = 0)

        val updates = buildAnimeProfileMetadataUpdates(
            listOf(withTotal, ongoingNoTotal, empty, invalid)
        ).associateBy { it.kinopoiskId }

        assertEquals(setOf(ANIME_ID_OFFSET + 55, ANIME_ID_OFFSET + 56), updates.keys)

        val first = updates.getValue(ANIME_ID_OFFSET + 55)
        assertEquals("Русское 55", first.title)
        assertEquals("8.5", first.ratingText)
        assertEquals("https://poster/55.jpg", first.posterUrl)
        assertEquals(24, first.totalEpisodes)
        assertNull(first.type)
        assertNull(first.subtitle)
        assertNull(first.totalEpisodesInSeason)
        assertNull(first.totalSeasons)

        val second = updates.getValue(ANIME_ID_OFFSET + 56)
        assertEquals("Only Name 56", second.title)
        assertNull(second.ratingText)
        assertNull(second.posterUrl)
        assertEquals(31, second.totalEpisodes)
    }

    @Test
    fun `buildFilmProfileMetadataUpdate maps details and summary with locale dot rating`() {
        val details = FilmDetails(
            kinopoiskId = 42,
            nameRu = "Фильм",
            nameOriginal = "Original",
            nameEn = "English",
            posterUrl = "https://kp/poster.jpg",
            posterUrlPreview = "https://kp/preview.jpg",
            ratingKinopoisk = 8.93,
            year = 2021,
            type = "FILM",
            serial = false,
            completed = true
        )
        val summary = SeasonSummary(
            totalSeasons = 2,
            totalEpisodes = 20,
            totalEpisodesInSeason = 10
        )

        val update = buildFilmProfileMetadataUpdate(42, details, summary)
        assertNotNull(update)
        update!!
        assertEquals(42, update.kinopoiskId)
        assertEquals("Фильм", update.title)
        assertEquals("https://kp/poster.jpg", update.posterUrl)
        assertEquals("8.9", update.ratingText)
        assertEquals("FILM", update.type)
        assertEquals("2021", update.subtitle)
        assertEquals(10, update.totalEpisodesInSeason)
        assertEquals(2, update.totalSeasons)
        assertEquals(20, update.totalEpisodes)

        val fallbackDetails = FilmDetails(
            kinopoiskId = 43,
            nameRu = " ",
            nameOriginal = null,
            nameEn = "English Title",
            posterUrl = " ",
            posterUrlPreview = "https://kp/preview43.jpg",
            ratingKinopoisk = null,
            year = null,
            startYear = 2024,
            type = null,
            serial = true
        )
        val fallback = buildFilmProfileMetadataUpdate(43, fallbackDetails, null)
        assertNotNull(fallback)
        fallback!!
        assertEquals("English Title", fallback.title)
        assertEquals("https://kp/preview43.jpg", fallback.posterUrl)
        assertNull(fallback.ratingText)
        assertEquals("TV_SERIES", fallback.type)
        assertEquals("2024", fallback.subtitle)
        assertNull(fallback.totalEpisodesInSeason)
        assertNull(fallback.totalSeasons)
        assertNull(fallback.totalEpisodes)

        // Null summary не затирает старые totals: поля остаются null.
        val noSummary = buildFilmProfileMetadataUpdate(42, details, null)
        assertNotNull(noSummary)
        assertNull(noSummary!!.totalEpisodesInSeason)
        assertNull(noSummary.totalSeasons)
        assertNull(noSummary.totalEpisodes)

        assertNull(buildFilmProfileMetadataUpdate(0, details, summary))
        assertNull(buildFilmProfileMetadataUpdate(-7, details, summary))
    }

    @Test
    fun `shouldRefreshSeasons detects series from details, item and legacy profile`() {
        val filmDetails = FilmDetails(kinopoiskId = 12, type = "FILM", serial = false)
        val filmItem = item(id = 12, type = "FILM")

        assertTrue(
            shouldRefreshSeasons(
                FilmDetails(kinopoiskId = 10, type = "TV_SERIES"),
                existingItem = null,
                existingProfile = null
            )
        )
        assertTrue(
            shouldRefreshSeasons(
                FilmDetails(kinopoiskId = 11, type = null, serial = true),
                existingItem = null,
                existingProfile = null
            )
        )
        assertTrue(
            shouldRefreshSeasons(
                filmDetails,
                existingItem = item(id = 12, type = "TV_SERIES"),
                existingProfile = null
            )
        )
        assertTrue(
            shouldRefreshSeasons(
                filmDetails,
                existingItem = item(id = 12, type = null, totalEpisodes = 20),
                existingProfile = null
            )
        )
        assertTrue(
            shouldRefreshSeasons(
                filmDetails,
                existingItem = filmItem,
                existingProfile = profile(12, type = "TV_SERIES")
            )
        )
        assertTrue(
            shouldRefreshSeasons(
                filmDetails,
                existingItem = filmItem,
                existingProfile = profile(12, type = null, totalSeasons = 2)
            )
        )
        assertTrue(
            shouldRefreshSeasons(
                filmDetails,
                existingItem = filmItem,
                existingProfile = profile(12, type = " ", totalEpisodes = 2)
            )
        )
        // Явный не-сериальный type не уходит в fallback по totals.
        assertFalse(
            shouldRefreshSeasons(
                filmDetails,
                existingItem = filmItem,
                existingProfile = profile(12, type = "FILM", totalSeasons = 2, totalEpisodes = 20)
            )
        )
        assertFalse(
            shouldRefreshSeasons(
                filmDetails,
                existingItem = filmItem,
                existingProfile = profile(12, type = null, totalEpisodes = 1)
            )
        )
        assertFalse(shouldRefreshSeasons(filmDetails, existingItem = filmItem, existingProfile = null))
        assertFalse(shouldRefreshSeasons(filmDetails, existingItem = null, existingProfile = null))
    }

    @Test
    fun `mergeFreshAnimeCache refreshes details fields and preserves description and old values`() {
        val old = FilmDetails(
            kinopoiskId = ANIME_ID_OFFSET + 77,
            nameRu = "Старое",
            nameOriginal = "Old",
            posterUrl = "https://old/p.jpg",
            posterUrlPreview = "https://old/preview.jpg",
            ratingKinopoisk = 5.0,
            year = 2010,
            startYear = 2010,
            productionStatus = "COMPLETED",
            type = "FILM",
            serial = false,
            completed = true,
            description = "Описание не трогать",
            genres = listOf(NameOnly(genre = "Экшен"))
        )
        val fresh = animeCache(
            id = 77,
            name = "Fresh Name",
            russian = "Свежее",
            posterUrl = "https://new/p.jpg",
            episodes = 24,
            episodesAired = 13,
            kind = "tv",
            score = "8.6",
            status = "ongoing",
            year = 2024
        )

        val merged = old.mergeFreshAnimeCache(fresh)

        assertEquals("Свежее", merged.nameRu)
        assertEquals("Fresh Name", merged.nameOriginal)
        assertEquals("https://new/p.jpg", merged.posterUrl)
        assertEquals("https://new/p.jpg", merged.posterUrlPreview)
        assertEquals(8.6, merged.ratingKinopoisk!!, 0.0001)
        assertEquals(2024, merged.year)
        assertEquals(2024, merged.startYear)
        assertEquals("ongoing", merged.productionStatus)
        assertEquals("TV_SERIES", merged.type)
        assertEquals(true, merged.serial)
        assertEquals(false, merged.completed)
        assertEquals("Описание не трогать", merged.description)
        assertEquals(listOf(NameOnly(genre = "Экшен")), merged.genres)

        val movieMerged = old.mergeFreshAnimeCache(
            fresh.copy(kind = "movie", status = "released", score = "7.4", year = 2020)
        )
        assertEquals("FILM", movieMerged.type)
        assertEquals(false, movieMerged.serial)
        assertEquals(true, movieMerged.completed)
        assertEquals("released", movieMerged.productionStatus)

        val sparse = ShikimoriAnimeCache(
            shikimoriId = 77,
            name = null,
            russian = null,
            posterUrl = null,
            episodes = null,
            episodesAired = null,
            kind = null,
            score = null,
            status = null,
            year = null,
            isAdult = null,
            genreChecked = false
        )
        val kept = old.mergeFreshAnimeCache(sparse)
        assertEquals(old, kept)

        val film = FilmDetails(kinopoiskId = 42, nameRu = "Фильм", type = "FILM", serial = false)
        assertSame(film, film.mergeFreshAnimeCache(fresh))
    }

    @Test
    fun `mergeAnimeCache updates display metadata only when requested and keeps default behavior`() {
        val animeId = ANIME_ID_OFFSET + 88
        val stale = item(
            id = animeId,
            title = "Старое имя",
            subtitle = "Old Sub",
            posterUrl = "https://old/p.jpg",
            ratingText = "5.0",
            type = "ANIME",
            totalEpisodes = 1,
            episodesAired = 1,
            animeKind = "movie",
            releaseStatus = "anons",
            releaseYear = 2019
        )
        val cache = animeCache(
            id = 88,
            name = "Fresh Sub",
            russian = "Свежее имя",
            posterUrl = "https://new/p.jpg",
            episodes = 24,
            episodesAired = 13,
            kind = "tv",
            score = "8.6",
            status = "ongoing",
            year = 2024
        )

        val withDisplay = stale.mergeAnimeCache(cache, includeDisplayMetadata = true)
        assertEquals("Свежее имя", withDisplay.title)
        assertEquals("Fresh Sub", withDisplay.subtitle)
        assertEquals("https://new/p.jpg", withDisplay.posterUrl)
        assertEquals("8.6", withDisplay.ratingText)
        assertEquals(24, withDisplay.totalEpisodes)
        assertEquals(13, withDisplay.episodesAired)
        assertEquals("tv", withDisplay.animeKind)
        assertEquals("ongoing", withDisplay.releaseStatus)
        assertEquals(2024, withDisplay.releaseYear)

        val defaultMerge = stale.mergeAnimeCache(cache)
        assertEquals("Старое имя", defaultMerge.title)
        assertEquals("Old Sub", defaultMerge.subtitle)
        assertEquals("https://old/p.jpg", defaultMerge.posterUrl)
        assertEquals("8.6", defaultMerge.ratingText)
        assertEquals(24, defaultMerge.totalEpisodes)

        val noPoster = stale.copy(posterUrl = null)
        assertEquals("https://new/p.jpg", noPoster.mergeAnimeCache(cache).posterUrl)
        assertEquals("https://new/p.jpg", noPoster.mergeAnimeCache(cache, includeDisplayMetadata = true).posterUrl)

        val blankRussian = cache.copy(russian = " ", name = "Only Name", posterUrl = " ")
        val fallbackDisplay = stale.mergeAnimeCache(blankRussian, includeDisplayMetadata = true)
        assertEquals("Only Name", fallbackDisplay.title)
        assertEquals("Only Name", fallbackDisplay.subtitle)
        assertEquals("https://old/p.jpg", fallbackDisplay.posterUrl)
    }

    @Test
    fun `mergeAdultVerdictCacheEntry keeps checked prev metadata and only updates adult fields`() {
        val prev = animeCache(
            id = 90,
            name = "Свежее имя",
            russian = "Свежее русское",
            posterUrl = "https://fresh/poster.jpg",
            episodes = 24,
            episodesAired = 13,
            kind = "tv",
            score = "8.9",
            status = "ongoing",
            year = 2025,
            isAdult = false,
            genreChecked = true,
            savedAtMs = 555L,
            metaChecked = true
        )
        // Старый краткий батч: все поля метаданных отличаются от свежего prev.
        val staleBrief = animeItem(
            id = 90,
            name = "Old Brief Name",
            russian = "Старое краткое",
            kind = "movie",
            score = "5.5",
            status = "released",
            episodes = 1,
            episodesAired = 1,
            airedOn = "2010-01-01"
        )
        val fresh = staleBrief.toAnimeCacheEntry(prev = prev, nowMs = 999L)
        assertEquals("Old Brief Name", fresh.name)
        assertTrue(fresh.metaChecked)
        assertTrue(fresh.genreChecked)
        assertEquals(false, fresh.isAdult)
        assertEquals(999L, fresh.savedAtMs)

        for ((adult, genre) in listOf(true to true, false to false, null to false, true to false)) {
            val merged = mergeAdultVerdictCacheEntry(
                prev = prev,
                fresh = fresh,
                isAdult = adult,
                genreChecked = genre
            )
            assertEquals(prev.shikimoriId, merged.shikimoriId)
            assertEquals(prev.name, merged.name)
            assertEquals(prev.russian, merged.russian)
            assertEquals(prev.posterUrl, merged.posterUrl)
            assertEquals(prev.episodes, merged.episodes)
            assertEquals(prev.episodesAired, merged.episodesAired)
            assertEquals(prev.kind, merged.kind)
            assertEquals(prev.score, merged.score)
            assertEquals(prev.status, merged.status)
            assertEquals(prev.year, merged.year)
            assertEquals(prev.savedAtMs, merged.savedAtMs)
            assertTrue(merged.metaChecked)
            assertEquals(adult, merged.isAdult)
            assertEquals(genre, merged.genreChecked)
        }

        // Null-вердикт не превращается в false, а shikimoriId нормализуется по fresh.
        val mergedNull = mergeAdultVerdictCacheEntry(prev, fresh, isAdult = null, genreChecked = false)
        assertNull(mergedNull.isAdult)
        assertFalse(mergedNull.genreChecked)
        val mergedOtherId = mergeAdultVerdictCacheEntry(
            prev = prev,
            fresh = fresh.copy(shikimoriId = 991),
            isAdult = true,
            genreChecked = true
        )
        assertEquals(991, mergedOtherId.shikimoriId)
        assertEquals(prev.name, mergedOtherId.name)
    }

    @Test
    fun `mergeAdultVerdictCacheEntry fills fresh entry when prev is missing or unchecked`() {
        val fresh = animeCache(
            id = 91,
            name = "Fresh 91",
            russian = "Свежий 91",
            posterUrl = "https://fresh/91.jpg",
            episodes = 12,
            episodesAired = 8,
            kind = "tv",
            score = "8.2",
            status = "ongoing",
            year = 2026,
            isAdult = null,
            genreChecked = false,
            savedAtMs = 777L,
            metaChecked = true
        )

        // prev == null: метаданные fresh сохраняются, null не превращается в false.
        val noPrev = mergeAdultVerdictCacheEntry(prev = null, fresh = fresh, isAdult = null, genreChecked = false)
        assertEquals(fresh, noPrev)
        assertNull(noPrev.isAdult)
        assertFalse(noPrev.genreChecked)

        val noPrevAdult = mergeAdultVerdictCacheEntry(prev = null, fresh = fresh, isAdult = true, genreChecked = true)
        assertEquals(fresh.copy(isAdult = true, genreChecked = true), noPrevAdult)

        // prev.metaChecked == false: старое заполнение, fresh перекрывает метаданные.
        val uncheckedPrev = animeCache(
            id = 91,
            name = "Old 91",
            russian = "Старый 91",
            posterUrl = "https://old/91.jpg",
            episodes = 1,
            episodesAired = 1,
            kind = "movie",
            score = "4.0",
            status = "released",
            year = 2005,
            isAdult = false,
            genreChecked = false,
            savedAtMs = 10L,
            metaChecked = false
        )
        val filled = mergeAdultVerdictCacheEntry(
            prev = uncheckedPrev,
            fresh = fresh,
            isAdult = true,
            genreChecked = true
        )
        assertEquals("Fresh 91", filled.name)
        assertEquals("Свежий 91", filled.russian)
        assertEquals("https://fresh/91.jpg", filled.posterUrl)
        assertEquals(12, filled.episodes)
        assertEquals(8, filled.episodesAired)
        assertEquals("tv", filled.kind)
        assertEquals("8.2", filled.score)
        assertEquals("ongoing", filled.status)
        assertEquals(2026, filled.year)
        assertEquals(777L, filled.savedAtMs)
        assertTrue(filled.metaChecked)
        assertEquals(true, filled.isAdult)
        assertTrue(filled.genreChecked)
    }

    @Test
    fun `mergeAdultVerdictCacheEntry stage 2 keeps checked metadata while applying full details verdict`() {
        val prev = animeCache(
            id = 92,
            name = "Свежие метаданные",
            russian = "Свежие русские",
            posterUrl = "https://fresh/92.jpg",
            episodes = 24,
            episodesAired = 14,
            kind = "tv",
            score = "8.7",
            status = "ongoing",
            year = 2025,
            isAdult = false,
            genreChecked = false,
            savedAtMs = 500L,
            metaChecked = true
        )
        val details = ShikimoriAnimeDetails(
            id = 92,
            name = "Details Name",
            russian = "Детали 92",
            image = null,
            url = null,
            kind = "movie",
            score = "6.4",
            status = "released",
            episodes = 1,
            episodesAired = 1,
            airedOn = "2012-05-05",
            rating = "rx"
        )
        val fresh = details.toAnimeCacheEntry(isAdult = true, nowMs = 1_234L)
        // Полные details приносят другие метаданные и свежий таймстемп.
        assertEquals("Details Name", fresh.name)
        assertEquals(1_234L, fresh.savedAtMs)
        assertTrue(fresh.metaChecked)
        assertTrue(fresh.genreChecked)
        assertEquals(true, fresh.isAdult)

        val merged = mergeAdultVerdictCacheEntry(
            prev = prev,
            fresh = fresh,
            isAdult = true,
            genreChecked = true
        )
        assertEquals(prev.shikimoriId, merged.shikimoriId)
        assertEquals(prev.name, merged.name)
        assertEquals(prev.russian, merged.russian)
        assertEquals(prev.posterUrl, merged.posterUrl)
        assertEquals(prev.episodes, merged.episodes)
        assertEquals(prev.episodesAired, merged.episodesAired)
        assertEquals(prev.kind, merged.kind)
        assertEquals(prev.score, merged.score)
        assertEquals(prev.status, merged.status)
        assertEquals(prev.year, merged.year)
        assertEquals(prev.savedAtMs, merged.savedAtMs)
        assertTrue(merged.metaChecked)
        assertEquals(true, merged.isAdult)
        assertTrue(merged.genreChecked)

        // Без metaChecked prev этап 2 по-прежнему сохраняет полную запись из details.
        val fromDetails = mergeAdultVerdictCacheEntry(
            prev = null,
            fresh = fresh,
            isAdult = true,
            genreChecked = true
        )
        assertEquals(fresh, fromDetails)
        assertEquals("Details Name", fromDetails.name)
        assertEquals(1_234L, fromDetails.savedAtMs)
    }

    @Test
    fun `kinopoisk error classification separates daily limit and transient errors`() {
        assertTrue(isKinopoiskDailyLimitError(httpError(402)))
        assertFalse(isKinopoiskDailyLimitError(httpError(429)))
        assertFalse(isKinopoiskDailyLimitError(httpError(500)))
        assertFalse(isKinopoiskDailyLimitError(IOException("offline")))
        assertFalse(isKinopoiskDailyLimitError(IllegalStateException("x")))

        assertTrue(isTransientKinopoiskError(IOException("offline")))
        assertTrue(isTransientKinopoiskError(httpError(408)))
        assertTrue(isTransientKinopoiskError(httpError(429)))
        assertTrue(isTransientKinopoiskError(httpError(500)))
        assertTrue(isTransientKinopoiskError(httpError(503)))
        assertFalse(isTransientKinopoiskError(httpError(402)))
        assertFalse(isTransientKinopoiskError(httpError(404)))
        assertFalse(isTransientKinopoiskError(IllegalStateException("x")))
    }

    @Test
    fun `library refresh gate allows only one active refresh`() {
        val gate = LibraryRefreshGate()
        assertFalse(gate.isActive())
        assertTrue(gate.tryEnter())
        assertTrue(gate.isActive())
        assertFalse(gate.tryEnter())
        assertTrue(gate.isActive())
        gate.leave()
        assertFalse(gate.isActive())
        assertTrue(gate.tryEnter())
        assertTrue(gate.isActive())
        gate.leave()
        // Повторный leave безопасен.
        gate.leave()
        assertFalse(gate.isActive())
        assertTrue(gate.tryEnter())
        gate.leave()
    }
}
