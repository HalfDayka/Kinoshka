package hd.kinoshka.app.data.repo

import hd.kinoshka.app.data.api.KinopoiskApi
import hd.kinoshka.app.data.api.ShikimoriApi
import hd.kinoshka.app.data.api.shikimoriRequestCacheControl
import hd.kinoshka.app.data.model.FilmDetails
import hd.kinoshka.app.data.model.FilmImagesResponse
import hd.kinoshka.app.data.model.FilmLinksResponse
import hd.kinoshka.app.data.model.FilmSeasonsResponse
import hd.kinoshka.app.data.model.FilmVideosResponse
import hd.kinoshka.app.data.model.FilmsResponse
import hd.kinoshka.app.data.model.FiltersResponse
import hd.kinoshka.app.data.model.SeasonItem
import hd.kinoshka.app.data.model.ShikimoriAnimeItem
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.http.Headers
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation

class LibraryRefreshDataLayerTest {

    private class FakeKinopoiskApi : KinopoiskApi {
        var detailsCalls = 0
        var seasonsCalls = 0
        var detailsResult: FilmDetails = FilmDetails(kinopoiskId = 0)
        var seasonsResult: FilmSeasonsResponse = FilmSeasonsResponse()
        var detailsFailure: Throwable? = null
        var seasonsFailure: Throwable? = null

        override suspend fun popular(type: String, page: Int): FilmsResponse = FilmsResponse()

        override suspend fun search(
            keyword: String?,
            countries: Int?,
            genres: Int?,
            order: String?,
            type: String?,
            ratingFrom: Int?,
            ratingTo: Int?,
            yearFrom: Int?,
            yearTo: Int?,
            page: Int
        ): FilmsResponse = FilmsResponse()

        override suspend fun filters(): FiltersResponse = FiltersResponse()

        override suspend fun details(id: Int): FilmDetails {
            detailsCalls++
            detailsFailure?.let { throw it }
            return detailsResult
        }

        override suspend fun seasons(id: Int): FilmSeasonsResponse {
            seasonsCalls++
            seasonsFailure?.let { throw it }
            return seasonsResult
        }

        override suspend fun similars(id: Int): FilmLinksResponse = FilmLinksResponse()

        override suspend fun relations(id: Int): FilmLinksResponse = FilmLinksResponse()

        override suspend fun images(id: Int, type: String, page: Int): FilmImagesResponse = FilmImagesResponse()

        override suspend fun videos(id: Int): FilmVideosResponse = FilmVideosResponse()
    }

    private class FakeShikimoriApi {
        val calls = mutableListOf<Pair<String, List<Any?>>>()
        var byIdsResult: List<ShikimoriAnimeItem> = emptyList()
        var byIdsFreshResult: List<ShikimoriAnimeItem> = emptyList()

        val api: ShikimoriApi = Proxy.newProxyInstance(
            ShikimoriApi::class.java.classLoader,
            arrayOf(ShikimoriApi::class.java)
        ) { proxy, method, args ->
            val argList = args?.toList().orEmpty()
            calls += method.name to argList
            when (method.name) {
                "getByIds" -> byIdsResult
                "getByIdsFresh" -> byIdsFreshResult
                "toString" -> "FakeShikimoriApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected ShikimoriApi call: ${method.name}")
            }
        } as ShikimoriApi
    }

    private fun animeItem(id: Int, title: String) = ShikimoriAnimeItem(
        id = id,
        name = "Name $id",
        russian = title,
        image = null,
        url = null,
        kind = "tv",
        score = "8.0",
        status = "released"
    )

    private fun nonContinuationArgs(call: Pair<String, List<Any?>>): List<Any?> =
        call.second.filterNot { it is Continuation<*> }

    @Test
    fun `films details uses cache and forceRefresh bypasses it`() = runBlocking {
        val api = FakeKinopoiskApi()
        api.detailsResult = FilmDetails(kinopoiskId = 10, nameRu = "Старое")
        val repo = FilmsRepository(api)

        assertEquals("Старое", repo.details(10).nameRu)
        assertEquals(1, api.detailsCalls)

        api.detailsResult = FilmDetails(kinopoiskId = 10, nameRu = "Свежее")
        // Обычный повтор — из in-memory кэша, без сети.
        assertEquals("Старое", repo.details(10).nameRu)
        assertEquals(1, api.detailsCalls)

        assertEquals("Свежее", repo.details(10, forceRefresh = true).nameRu)
        assertEquals(2, api.detailsCalls)

        // Свежий результат обновил кэш.
        assertEquals("Свежее", repo.details(10).nameRu)
        assertEquals(2, api.detailsCalls)
    }

    @Test
    fun `films details forceRefresh keeps cached value on network error`() = runBlocking {
        val api = FakeKinopoiskApi()
        api.detailsResult = FilmDetails(kinopoiskId = 10, nameRu = "Старое")
        val repo = FilmsRepository(api)
        assertEquals("Старое", repo.details(10).nameRu)

        api.detailsFailure = IOException("offline")
        try {
            repo.details(10, forceRefresh = true)
            fail("Expected IOException")
        } catch (_: IOException) {
        }
        api.detailsFailure = null

        assertEquals("Старое", repo.details(10).nameRu)
        assertEquals(2, api.detailsCalls)
    }

    @Test
    fun `films seasons uses cache and forceRefresh bypasses it with distinct numbers`() = runBlocking {
        val api = FakeKinopoiskApi()
        api.seasonsResult = FilmSeasonsResponse(
            total = 3,
            items = listOf(
                SeasonItem(number = 1),
                SeasonItem(number = 1),
                SeasonItem(number = 0)
            )
        )
        val repo = FilmsRepository(api)

        assertEquals(listOf(1, 0), repo.seasons(10).map { it.number })
        assertEquals(1, api.seasonsCalls)
        assertEquals(listOf(1, 0), repo.seasons(10).map { it.number })
        assertEquals(1, api.seasonsCalls)

        // Ошибка forceRefresh не портит старый кэш.
        api.seasonsFailure = IOException("offline")
        try {
            repo.seasons(10, forceRefresh = true)
            fail("Expected IOException")
        } catch (_: IOException) {
        }
        api.seasonsFailure = null
        assertEquals(listOf(1, 0), repo.seasons(10).map { it.number })
        assertEquals(2, api.seasonsCalls)

        api.seasonsResult = FilmSeasonsResponse(
            total = 2,
            items = listOf(SeasonItem(number = 2), SeasonItem(number = 2))
        )
        assertEquals(listOf(2), repo.seasons(10, forceRefresh = true).map { it.number })
        assertEquals(3, api.seasonsCalls)
        assertEquals(listOf(2), repo.seasons(10).map { it.number })
        assertEquals(3, api.seasonsCalls)
    }

    @Test
    fun `animesByIds forceRefresh uses getByIdsFresh and plain call uses getByIds`() = runBlocking {
        val fake = FakeShikimoriApi()
        val freshItem = animeItem(1, "Свежий")
        val cachedItem = animeItem(1, "Старый")
        fake.byIdsFreshResult = listOf(freshItem)
        fake.byIdsResult = listOf(cachedItem)
        val repo = AnimeRepository(fake.api)

        val fresh = repo.animesByIds(listOf(3, 2, 1), genre = 7, forceRefresh = true)
        assertEquals(listOf(freshItem), fresh)
        assertEquals(listOf("getByIdsFresh"), fake.calls.map { it.first })
        val freshArgs = nonContinuationArgs(fake.calls.single())
        assertEquals("3,2,1", freshArgs[0] as String)
        assertEquals(false, freshArgs[1] as Boolean)
        assertEquals(3, freshArgs[2] as Int)
        assertEquals(7, freshArgs[3] as Int)

        fake.calls.clear()
        val cached = repo.animesByIds(listOf(3, 2, 1), genre = 7, forceRefresh = false)
        assertEquals(listOf(cachedItem), cached)
        assertEquals(listOf("getByIds"), fake.calls.map { it.first })
        assertEquals("3,2,1", nonContinuationArgs(fake.calls.single())[0] as String)
    }

    @Test
    fun `animesByIds caps batch at 50 distinct ids and skips network for empty list`() = runBlocking {
        val fake = FakeShikimoriApi()
        val repo = AnimeRepository(fake.api)

        assertTrue(repo.animesByIds(emptyList(), forceRefresh = true).isEmpty())
        assertTrue(fake.calls.isEmpty())

        repo.animesByIds(listOf(1, 1) + (2..60).toList(), forceRefresh = true)
        val args = nonContinuationArgs(fake.calls.single())
        assertEquals((1..50).joinToString(","), args[0] as String)
        assertEquals(50, args[2] as Int)
    }

    @Test
    fun `shikimoriRequestCacheControl respects explicit header and preserves default ages`() {
        assertEquals("public, max-age=86400", shikimoriRequestCacheControl("/api/animes", null))
        val encodedPath = "https://shiki-mori.com/api/animes?ids=1".toHttpUrl().encodedPath
        assertEquals("/api/animes", encodedPath)
        assertEquals("public, max-age=86400", shikimoriRequestCacheControl(encodedPath, null))

        assertEquals("no-cache", shikimoriRequestCacheControl("/api/animes", "no-cache"))
        assertEquals("no-cache", shikimoriRequestCacheControl("/api/calendar", "no-cache"))
        assertEquals("no-cache", shikimoriRequestCacheControl("/api/users/whoami", "no-cache"))
        assertEquals(
            "  private, max-age=0  ",
            shikimoriRequestCacheControl("/api/animes", "  private, max-age=0  ")
        )

        assertEquals("public, max-age=86400", shikimoriRequestCacheControl("/api/genres", null))
        assertEquals("public, max-age=86400", shikimoriRequestCacheControl("/api/characters/7", null))
        assertEquals("public, max-age=900", shikimoriRequestCacheControl("/api/calendar", null))
        assertEquals("public, max-age=900", shikimoriRequestCacheControl("/api/topics", null))
        assertEquals("public, max-age=120", shikimoriRequestCacheControl("/api/comments/5", null))
        assertNull(shikimoriRequestCacheControl("/api/users/whoami", null))
        assertNull(shikimoriRequestCacheControl("/api/topics/123/comments", null))
        assertNull(shikimoriRequestCacheControl("/oauth/token", null))
    }

    @Test
    fun `getByIdsFresh declares Cache-Control no-cache header annotation`() {
        val candidates = ShikimoriApi::class.java.declaredMethods
            .filter { it.name == "getByIdsFresh" }
        assertTrue("ShikimoriApi.getByIdsFresh not found", candidates.isNotEmpty())
        val method = candidates.firstOrNull { it.getAnnotation(Headers::class.java) != null }
            ?: candidates.first()
        val headers = method.getAnnotation(Headers::class.java)
        assertNotNull("getByIdsFresh must be annotated with @Headers", headers)
        assertTrue(
            "Expected 'Cache-Control: no-cache' in @Headers",
            headers!!.value.any { it.equals("Cache-Control: no-cache", ignoreCase = true) }
        )
    }
}
