package hd.kinoshka.app.data.jellyfin

import hd.kinoshka.app.data.source.SourceErrorCode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class JellyfinApiTest {

    private class RecordingTransport(
        private val responder: (JellyfinHttpRequest) -> JellyfinHttpResponse
    ) : JellyfinTransport {
        val requests = ArrayList<JellyfinHttpRequest>()

        override suspend fun execute(request: JellyfinHttpRequest): JellyfinHttpResponse {
            requests += request
            return responder(request)
        }
    }

    private fun session(
        token: String = "tok-123",
        baseUrl: String = "http://jelly.example:8096"
    ) = JellyfinSession(
        baseUrl = baseUrl,
        serverId = "srv-1",
        serverName = "Home",
        userId = "user-1",
        userName = "alice",
        accessToken = token
    )

    private fun <T> JellyfinOutcome<T>.requireSuccess(): T = when (this) {
        is JellyfinOutcome.Success -> value
        is JellyfinOutcome.Failure -> throw AssertionError("expected Success, got $this")
    }

    private fun JellyfinOutcome<*>.requireFailure(): JellyfinOutcome.Failure = when (this) {
        is JellyfinOutcome.Failure -> this
        is JellyfinOutcome.Success -> throw AssertionError("expected Failure, got $this")
    }

    // --- normalizeServerUrl -----------------------------------------------------------

    @Test
    fun `normalizeServerUrl accepts http https LAN hosts and reverse proxy paths`() {
        assertEquals("http://192.168.1.10:8096", JellyfinApi.normalizeServerUrl("  http://192.168.1.10:8096/  "))
        assertEquals("https://jellyfin.example.com", JellyfinApi.normalizeServerUrl("https://jellyfin.example.com"))
        assertEquals("https://jellyfin.example.com", JellyfinApi.normalizeServerUrl("https://jellyfin.example.com///"))
        assertEquals("http://localhost:8096/jellyfin", JellyfinApi.normalizeServerUrl("http://localhost:8096/jellyfin/"))
        assertEquals(
            "http://192.168.1.10:8096/media/jellyfin",
            JellyfinApi.normalizeServerUrl("http://192.168.1.10:8096/media/jellyfin/")
        )
        assertEquals("http://[::1]:8096", JellyfinApi.normalizeServerUrl("http://[::1]:8096/"))
        assertEquals("https://example.com", JellyfinApi.normalizeServerUrl("HTTPS://Example.COM/"))
    }

    @Test
    fun `normalizeServerUrl rejects unsupported or unsafe inputs`() {
        val invalid = listOf(
            "",
            "   ",
            "jellyfin.local",
            "ftp://192.168.1.10",
            "file:///etc/passwd",
            "http://user:pass@192.168.1.10:8096",
            "http://192.168.1.10:8096?api_key=x",
            "http://192.168.1.10:8096/#frag",
            "http://192.168.1.10:8096#",
            "http://{host}:8096",
            "http://192.168.1.10:8096/../admin",
            "http://192.168.1.10:8096/./admin",
            "http://192.168.1.10:8096/a b",
            "http://",
            "http://host:0",
            "http://host:99999",
            "http://host:abc",
            "http://host\\path",
            "http://host:"
        )
        for (raw in invalid) {
            assertNull("expected reject: $raw", JellyfinApi.normalizeServerUrl(raw))
        }
    }

    // --- authHeader -------------------------------------------------------------------

    @Test
    fun `authHeader builds MediaBrowser header and escapes values`() {
        assertEquals(
            "MediaBrowser Client=\"Kinoshka\", Device=\"Kinoshka\", DeviceId=\"dev-1\", Version=\"1.2.1\"",
            JellyfinApi.authHeader("dev-1", "1.2.1")
        )
        assertEquals(
            "MediaBrowser Client=\"Kinoshka\", Device=\"TV\", DeviceId=\"dev-1\", Version=\"1.2.1\", Token=\"tok-9\"",
            JellyfinApi.authHeader("dev-1", "1.2.1", deviceName = "TV", token = "tok-9")
        )

        val header = JellyfinApi.authHeader(
            deviceId = "dev\"1\r\nX-Injected: yes",
            clientVersion = "1.2.1\r\nEvil",
            deviceName = "My \"TV\"\\box\r\n"
        )
        assertFalse(header.contains("\r"))
        assertFalse(header.contains("\n"))
        assertTrue(header.contains("Device=\"My \\\"TV\\\"\\\\box\""))
        assertTrue(header.contains("DeviceId=\"dev\\\"1X-Injected: yes\""))
        assertTrue(header.contains("Version=\"1.2.1Evil\""))
        assertFalse(header.contains("Token="))

        assertFalse(JellyfinApi.authHeader("d", "1", token = "").contains("Token="))
        assertFalse(JellyfinApi.authHeader("d", "1", token = "   ").contains("Token="))
    }

    // --- authenticate -----------------------------------------------------------------

    @Test
    fun `authenticate posts credentials and parses session`() = runBlocking {
        val transport = RecordingTransport {
            JellyfinHttpResponse(
                200,
                """{"AccessToken":"tok-abc","ServerId":"srv-1","ServerName":"Home","User":{"Id":"user-1","Name":"alice"}}"""
            )
        }
        val outcome = JellyfinApi.authenticate(
            baseUrl = "  http://192.168.1.5:8096/jellyfin/  ",
            username = "alice",
            password = "secret-pass",
            deviceId = "dev-1",
            clientVersion = "1.2.1",
            transport = transport
        )

        val session = outcome.requireSuccess()
        assertEquals("http://192.168.1.5:8096/jellyfin", session.baseUrl)
        assertEquals("srv-1", session.serverId)
        assertEquals("Home", session.serverName)
        assertEquals("user-1", session.userId)
        assertEquals("alice", session.userName)
        assertEquals("tok-abc", session.accessToken)

        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("http://192.168.1.5:8096/jellyfin/Users/AuthenticateByName", request.url)
        assertEquals("application/json", request.headers["Content-Type"])
        assertEquals("application/json", request.headers["Accept"])
        assertEquals(JellyfinApi.authHeader("dev-1", "1.2.1"), request.headers["X-Emby-Authorization"])
        assertFalse(request.headers.getValue("X-Emby-Authorization").contains("Token="))

        val body = JSONObject(request.body!!)
        assertEquals("alice", body.getString("Username"))
        assertEquals("secret-pass", body.getString("Pw"))
    }

    @Test
    fun `authenticate rejects invalid base url without calling transport`() = runBlocking {
        val transport = RecordingTransport { JellyfinHttpResponse(200, "{}") }
        val failure = JellyfinApi.authenticate(
            baseUrl = "ftp://192.168.1.5:8096",
            username = "alice",
            password = "secret-pass",
            deviceId = "dev-1",
            clientVersion = "1.2.1",
            transport = transport
        ).requireFailure()

        assertEquals(SourceErrorCode.UNKNOWN, failure.code)
        assertNull(failure.httpStatus)
        assertFalse(failure.message.contains("ftp"))
        assertFalse(failure.message.contains("192.168.1.5"))
        assertFalse(failure.message.contains("secret-pass"))
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `authenticate maps HTTP errors through SourceErrorClassifier`() = runBlocking {
        val cases = listOf(
            Triple(401, SourceErrorCode.AUTH_REQUIRED, 401),
            Triple(403, SourceErrorCode.ACCESS_DENIED, 403),
            Triple(429, SourceErrorCode.HTTP_RATE_LIMIT, 429),
            Triple(500, SourceErrorCode.HTTP_SERVER_ERROR, 500),
            Triple(503, SourceErrorCode.HTTP_SERVER_ERROR, 503),
            Triple(404, SourceErrorCode.UNKNOWN, 404)
        )
        for ((status, expectedCode, expectedStatus) in cases) {
            val transport = RecordingTransport { JellyfinHttpResponse(status, """{"error":"secret-pass"}""") }
            val failure = JellyfinApi.authenticate(
                baseUrl = "http://192.168.1.5:8096",
                username = "alice",
                password = "secret-pass",
                deviceId = "dev-1",
                clientVersion = "1.2.1",
                transport = transport
            ).requireFailure()

            assertEquals("status $status", expectedCode, failure.code)
            assertEquals("status $status", expectedStatus, failure.httpStatus)
            assertFalse(failure.message.contains("192.168.1.5"))
            assertFalse(failure.message.contains("secret-pass"))
            assertFalse(failure.message.contains("tok"))
        }
    }

    @Test
    fun `authenticate maps parse failures without leaking response secrets`() = runBlocking {
        val bodies = listOf(
            "not json",
            "",
            "[]",
            """{"ServerId":"srv","ServerName":"Home","User":{"Id":"u1","Name":"alice"}}""",
            """{"AccessToken":"","ServerId":"srv","User":{"Id":"u1"}}""",
            """{"AccessToken":"tok-secret","ServerId":"srv","User":{"Name":"alice"}}"""
        )
        for (body in bodies) {
            val transport = RecordingTransport { JellyfinHttpResponse(200, body) }
            val failure = JellyfinApi.authenticate(
                baseUrl = "http://192.168.1.5:8096",
                username = "alice",
                password = "secret-pass",
                deviceId = "dev-1",
                clientVersion = "1.2.1",
                transport = transport
            ).requireFailure()

            assertEquals(SourceErrorCode.PARSE_FAILED, failure.code)
            assertNull(failure.httpStatus)
            assertFalse(failure.message.contains("tok-secret"))
            assertFalse(failure.message.contains("secret-pass"))
            assertFalse(failure.message.contains("192.168.1.5"))
        }
    }

    @Test
    fun `authenticate classifies network exceptions through SourceErrorClassifier`() = runBlocking {
        suspend fun failureFor(error: Throwable): JellyfinOutcome.Failure = JellyfinApi.authenticate(
            baseUrl = "http://192.168.1.5:8096",
            username = "alice",
            password = "secret-pass",
            deviceId = "dev-1",
            clientVersion = "1.2.1",
            transport = JellyfinTransport { _ -> throw error }
        ).requireFailure()

        val readTimeout = failureFor(SocketTimeoutException("read timed out"))
        assertEquals(SourceErrorCode.READ_TIMEOUT, readTimeout.code)
        assertNull(readTimeout.httpStatus)

        val connectTimeout = failureFor(SocketTimeoutException("connect timed out"))
        assertEquals(SourceErrorCode.CONNECTION_TIMEOUT, connectTimeout.code)

        val io = failureFor(IOException("failed http://192.168.1.5:8096 secret-pass"))
        assertEquals(SourceErrorCode.NETWORK_UNAVAILABLE, io.code)
        assertFalse(io.message.contains("192.168.1.5"))
        assertFalse(io.message.contains("secret-pass"))
        assertFalse(io.message.contains("http://"))
    }

    @Test
    fun `parseAuthResponse tolerates alternate server id location and rejects broken input`() {
        val ok = JellyfinApi.parseAuthResponse(
            """{"AccessToken":"tok","ServerName":"Home","User":{"Id":"u1","Name":"alice","ServerId":"srv-user"}}""",
            "http://jelly.example:8096/"
        ).requireSuccess()
        assertEquals("http://jelly.example:8096", ok.baseUrl)
        assertEquals("srv-user", ok.serverId)
        assertEquals("Home", ok.serverName)
        assertEquals("u1", ok.userId)
        assertEquals("alice", ok.userName)
        assertEquals("tok", ok.accessToken)

        val broken = listOf(
            "",
            "not json",
            "[]",
            "{}",
            """{"AccessToken":"tok"}""",
            """{"AccessToken":"tok","User":{"Name":"alice"}}"""
        )
        for (json in broken) {
            val failure = JellyfinApi.parseAuthResponse(json, "http://jelly.example:8096").requireFailure()
            assertEquals(SourceErrorCode.PARSE_FAILED, failure.code)
            assertNull(failure.httpStatus)
        }
    }

    // --- parseItemsJson / fetchItems --------------------------------------------------

    @Test
    fun `parseItemsJson handles movies series episodes other and loose field types`() {
        val json = """
            {
              "Items": [
                {
                  "Id": "m1",
                  "Name": "Матрица",
                  "OriginalTitle": "The Matrix",
                  "Type": "Movie",
                  "ProductionYear": 1999,
                  "Overview": "  Нео выбирает красную таблетку  ",
                  "RunTimeTicks": 72000000000,
                  "CommunityRating": 8.7,
                  "ImageTags": {"Primary": "tag-m"},
                  "SeriesId": null,
                  "IndexNumber": null,
                  "ParentIndexNumber": null
                },
                {
                  "Id": "s1",
                  "Name": "Сериал",
                  "Type": "Series",
                  "ProductionYear": "2019",
                  "CommunityRating": "8",
                  "RunTimeTicks": "36000000000",
                  "PrimaryImageTag": "tag-s"
                },
                {
                  "Id": "s2",
                  "Name": "Сериал 2",
                  "Type": "series",
                  "ProductionYear": "unknown",
                  "CommunityRating": "7.25"
                },
                {
                  "Id": "e1",
                  "Name": "Серия 3",
                  "Type": "Episode",
                  "SeriesId": "s1",
                  "IndexNumber": 3,
                  "ParentIndexNumber": 2,
                  "ImageTags": {"Primary": "tag-e"}
                },
                {
                  "Id": "se1",
                  "Name": "Сезон 1",
                  "Type": "Season",
                  "IndexNumber": 1
                },
                {
                  "Id": "b1",
                  "Name": "Коллекция",
                  "Type": "BoxSet",
                  "CommunityRating": 9
                },
                {
                  "Id": "x1",
                  "Name": "Без полей"
                },
                {
                  "Name": "Без id",
                  "Type": "Movie"
                },
                "not-an-object"
              ]
            }
        """.trimIndent()

        val items = JellyfinApi.parseItemsJson(json).requireSuccess()
        assertEquals(7, items.size)

        val movie = items[0]
        assertEquals("m1", movie.id)
        assertEquals("Матрица", movie.name)
        assertEquals("The Matrix", movie.originalTitle)
        assertEquals(1999, movie.year)
        assertEquals(JellyfinItemType.MOVIE, movie.type)
        assertEquals("Нео выбирает красную таблетку", movie.overview)
        assertEquals(72000000000L, movie.runtimeTicks)
        assertEquals(8.7, movie.rating!!, 0.0)
        assertEquals("tag-m", movie.primaryImageTag)
        assertNull(movie.seriesId)
        assertNull(movie.seasonNumber)
        assertNull(movie.episodeNumber)
        assertNull(movie.indexNumber)
        assertNull(movie.parentIndexNumber)

        val series = items[1]
        assertEquals(JellyfinItemType.SERIES, series.type)
        assertEquals(2019, series.year)
        assertEquals(8.0, series.rating!!, 0.0)
        assertEquals(36000000000L, series.runtimeTicks)
        assertEquals("tag-s", series.primaryImageTag)
        assertNull(series.originalTitle)
        assertNull(series.overview)

        val series2 = items[2]
        assertEquals(JellyfinItemType.SERIES, series2.type)
        assertNull(series2.year)
        assertEquals(7.25, series2.rating!!, 0.0)

        val episode = items[3]
        assertEquals(JellyfinItemType.EPISODE, episode.type)
        assertEquals("s1", episode.seriesId)
        assertEquals(3, episode.indexNumber)
        assertEquals(2, episode.parentIndexNumber)
        assertEquals(2, episode.seasonNumber)
        assertEquals(3, episode.episodeNumber)
        assertEquals("tag-e", episode.primaryImageTag)

        val season = items[4]
        assertEquals(JellyfinItemType.SEASON, season.type)
        assertEquals(1, season.indexNumber)
        assertEquals(1, season.seasonNumber)
        assertNull(season.episodeNumber)

        val boxSet = items[5]
        assertEquals(JellyfinItemType.OTHER, boxSet.type)
        assertEquals(9.0, boxSet.rating!!, 0.0)
        assertNull(boxSet.runtimeTicks)

        val minimal = items[6]
        assertEquals("x1", minimal.id)
        assertEquals(JellyfinItemType.OTHER, minimal.type)
        assertNull(minimal.originalTitle)
        assertNull(minimal.year)
        assertNull(minimal.overview)
        assertNull(minimal.runtimeTicks)
        assertNull(minimal.rating)
        assertNull(minimal.primaryImageTag)
        assertNull(minimal.seriesId)
        assertNull(minimal.seasonNumber)
        assertNull(minimal.episodeNumber)
        assertNull(minimal.indexNumber)
        assertNull(minimal.parentIndexNumber)
    }

    @Test
    fun `parseItemsJson returns empty list for missing or null items and fails on broken JSON`() {
        assertTrue(JellyfinApi.parseItemsJson("{}").requireSuccess().isEmpty())
        assertTrue(JellyfinApi.parseItemsJson("""{"Items":null}""").requireSuccess().isEmpty())
        assertTrue(JellyfinApi.parseItemsJson("""{"Items":[]}""").requireSuccess().isEmpty())

        val failure = JellyfinApi.parseItemsJson("{not json").requireFailure()
        assertEquals(SourceErrorCode.PARSE_FAILED, failure.code)
        assertNull(failure.httpStatus)
        assertEquals(SourceErrorCode.PARSE_FAILED, JellyfinApi.parseItemsJson("[]").requireFailure().code)
    }

    @Test
    fun `fetchItems builds encoded query and sends token header`() = runBlocking {
        val transport = RecordingTransport {
            JellyfinHttpResponse(
                200,
                """{"Items":[{"Id":"m1","Name":"Матрица","Type":"Movie","ProductionYear":1999}]}"""
            )
        }
        val outcome = JellyfinApi.fetchItems(
            session = session(),
            parentId = "lib-1",
            includeItemTypes = listOf(JellyfinItemType.MOVIE, JellyfinItemType.SERIES),
            searchTerm = "матрица 2020",
            recursive = true,
            startIndex = 10,
            limit = 25,
            transport = transport
        )

        val items = outcome.requireSuccess()
        assertEquals(1, items.size)
        assertEquals("m1", items[0].id)
        assertEquals(JellyfinItemType.MOVIE, items[0].type)
        assertEquals(1999, items[0].year)

        val request = transport.requests.single()
        assertEquals("GET", request.method)
        val url = request.url
        assertTrue(url.startsWith("http://jelly.example:8096/Users/user-1/Items?"))
        assertTrue(url.contains("IncludeItemTypes=Movie,Series"))
        assertTrue(url.contains("Recursive=true"))
        assertTrue(
            url.contains(
                "Fields=Overview,OriginalTitle,ProductionYear,RunTimeTicks,CommunityRating," +
                    "PrimaryImageAspectRatio,SeriesId,SeasonId,IndexNumber,ParentIndexNumber,UserData"
            )
        )
        assertTrue(url.contains("ImageTypeLimit=1"))
        assertTrue(url.contains("EnableImageTypes=Primary"))
        assertTrue(url.contains("SearchTerm=%D0%BC%D0%B0%D1%82%D1%80%D0%B8%D1%86%D0%B0%202020"))
        assertTrue(url.contains("ParentId=lib-1"))
        assertTrue(url.contains("StartIndex=10"))
        assertTrue(url.contains("Limit=25"))
        assertFalse(url.contains(" "))
        assertFalse(url.contains("+"))
        assertFalse(url.contains("tok-123"))
        assertFalse(url.contains("X-Emby-Token"))
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("tok-123", request.headers["X-Emby-Token"])
        assertNull(request.body)
    }

    @Test
    fun `fetchItems defaults omit optional filters and encode non-recursive types`() = runBlocking {
        val defaultTransport = RecordingTransport { JellyfinHttpResponse(200, """{"Items":[]}""") }
        assertTrue(JellyfinApi.fetchItems(session(), transport = defaultTransport).requireSuccess().isEmpty())
        val defaultUrl = defaultTransport.requests.single().url
        assertTrue(defaultUrl.contains("IncludeItemTypes=Movie,Series"))
        assertTrue(defaultUrl.contains("Recursive=true"))
        assertTrue(defaultUrl.contains("StartIndex=0"))
        assertTrue(defaultUrl.contains("Limit=60"))
        assertFalse(defaultUrl.contains("SearchTerm="))
        assertFalse(defaultUrl.contains("ParentId="))

        val filteredTransport = RecordingTransport { JellyfinHttpResponse(200, """{"Items":[]}""") }
        JellyfinApi.fetchItems(
            session = session(),
            includeItemTypes = listOf(JellyfinItemType.EPISODE, JellyfinItemType.OTHER),
            recursive = false,
            transport = filteredTransport
        ).requireSuccess()
        val filteredUrl = filteredTransport.requests.single().url
        assertTrue(filteredUrl.contains("IncludeItemTypes=Episode"))
        assertFalse(filteredUrl.contains("Movie"))
        assertTrue(filteredUrl.contains("Recursive=false"))
    }

    @Test
    fun `fetchItems maps HTTP failure without exposing url or token`() = runBlocking {
        val transport = RecordingTransport { JellyfinHttpResponse(500, "server exploded") }
        val failure = JellyfinApi.fetchItems(session(), transport = transport).requireFailure()
        assertEquals(SourceErrorCode.HTTP_SERVER_ERROR, failure.code)
        assertEquals(500, failure.httpStatus)
        assertFalse(failure.message.contains("jelly.example"))
        assertFalse(failure.message.contains("tok-123"))
        assertFalse(failure.message.contains("server exploded"))
    }

    // --- seasons / episodes -----------------------------------------------------------

    @Test
    fun `fetchSeasons calls Shows Seasons endpoint and parses season items`() = runBlocking {
        val transport = RecordingTransport {
            JellyfinHttpResponse(
                200,
                """{"Items":[
                    {"Id":"sea-2","Name":"Сезон 2","Type":"Season","IndexNumber":2},
                    {"Id":"sea-1","Name":"Сезон 1","Type":"Season","IndexNumber":1}
                ]}"""
            )
        }
        val seasons = JellyfinApi.fetchSeasons(session(), "series-1", transport).requireSuccess()
        assertEquals(listOf("sea-2", "sea-1"), seasons.map { it.id })
        assertEquals(listOf(JellyfinItemType.SEASON, JellyfinItemType.SEASON), seasons.map { it.type })
        assertEquals(listOf(2, 1), seasons.map { it.seasonNumber })
        assertEquals(listOf(2, 1), seasons.map { it.indexNumber })

        val request = transport.requests.single()
        assertEquals("GET", request.method)
        assertEquals(
            "http://jelly.example:8096/Shows/series-1/Seasons?UserId=user-1" +
                "&Fields=Overview,ProductionYear,RunTimeTicks,PrimaryImageAspectRatio,IndexNumber,ParentIndexNumber,UserData",
            request.url
        )
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("tok-123", request.headers["X-Emby-Token"])
        assertNull(request.body)
    }

    @Test
    fun `parseEpisodesJson sorts episodes and falls back to SeasonNumber`() {
        val json = """
            {
              "Items": [
                {"Id":"e2","Name":"Серия 2","ParentIndexNumber":1,"IndexNumber":2,"Overview":"o2","RunTimeTicks":24000000000},
                {"Id":"e3","Name":"Серия 3","SeasonNumber":1,"IndexNumber":3},
                {"Id":"e1","Name":"Серия 1","ParentIndexNumber":1,"IndexNumber":1,"RunTimeTicks":"12000000000"},
                {"Id":"e4","Name":"Серия 1 (сезон 2)","ParentIndexNumber":2,"IndexNumber":1},
                {"Name":"Без id","ParentIndexNumber":1,"IndexNumber":9},
                "not-an-object"
              ]
            }
        """.trimIndent()

        val episodes = JellyfinApi.parseEpisodesJson(json).requireSuccess()
        assertEquals(listOf("e1", "e2", "e3", "e4"), episodes.map { it.id })
        assertEquals(listOf(1, 1, 1, 2), episodes.map { it.seasonNumber })
        assertEquals(listOf(1, 2, 3, 1), episodes.map { it.episodeNumber })

        val e1 = episodes[0]
        assertEquals("Серия 1", e1.name)
        assertEquals("o2", episodes[1].overview)
        assertEquals(24000000000L, episodes[1].runtimeTicks)
        assertEquals(12000000000L, e1.runtimeTicks)
        assertNull(e1.overview)
        assertEquals(1, episodes[2].seasonNumber)
        assertEquals(3, episodes[2].episodeNumber)
        assertNull(episodes[2].runtimeTicks)
        assertEquals(2, episodes[3].seasonNumber)
        assertEquals(1, episodes[3].episodeNumber)

        assertTrue(JellyfinApi.parseEpisodesJson("{}").requireSuccess().isEmpty())
        assertTrue(JellyfinApi.parseEpisodesJson("""{"Items":null}""").requireSuccess().isEmpty())
        assertTrue(JellyfinApi.parseEpisodesJson("""{"Items":[]}""").requireSuccess().isEmpty())
        assertEquals(SourceErrorCode.PARSE_FAILED, JellyfinApi.parseEpisodesJson("oops").requireFailure().code)
        assertEquals(SourceErrorCode.PARSE_FAILED, JellyfinApi.parseEpisodesJson("[]").requireFailure().code)
    }

    @Test
    fun `fetchEpisodes calls Shows Episodes endpoint with optional season filter`() = runBlocking {
        val body = """{"Items":[
            {"Id":"e2","Name":"Серия 2","ParentIndexNumber":1,"IndexNumber":2},
            {"Id":"e1","Name":"Серия 1","ParentIndexNumber":1,"IndexNumber":1}
        ]}"""
        val transport = RecordingTransport { JellyfinHttpResponse(200, body) }
        val episodes = JellyfinApi.fetchEpisodes(
            session = session(),
            seriesId = "series-1",
            seasonNumber = 2,
            transport = transport
        ).requireSuccess()
        assertEquals(listOf("e1", "e2"), episodes.map { it.id })
        assertEquals(listOf(1, 2), episodes.map { it.episodeNumber })

        val request = transport.requests.single()
        assertEquals("GET", request.method)
        assertEquals(
            "http://jelly.example:8096/Shows/series-1/Episodes?UserId=user-1" +
                "&Fields=Overview,RunTimeTicks,IndexNumber,ParentIndexNumber,UserData&Season=2",
            request.url
        )
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("tok-123", request.headers["X-Emby-Token"])
        assertNull(request.body)

        val allTransport = RecordingTransport { JellyfinHttpResponse(200, """{"Items":[]}""") }
        assertTrue(JellyfinApi.fetchEpisodes(session(), "series-1", transport = allTransport).requireSuccess().isEmpty())
        val allUrl = allTransport.requests.single().url
        assertFalse(allUrl.contains("Season="))
        assertEquals(
            "http://jelly.example:8096/Shows/series-1/Episodes?UserId=user-1" +
                "&Fields=Overview,RunTimeTicks,IndexNumber,ParentIndexNumber,UserData",
            allUrl
        )
    }

    @Test
    fun `fetchSeasons and fetchEpisodes map HTTP errors`() = runBlocking {
        val seasonsFailure = JellyfinApi.fetchSeasons(
            session(),
            "series-1",
            RecordingTransport { JellyfinHttpResponse(401, "unauthorized") }
        ).requireFailure()
        assertEquals(SourceErrorCode.AUTH_REQUIRED, seasonsFailure.code)
        assertEquals(401, seasonsFailure.httpStatus)

        val episodesFailure = JellyfinApi.fetchEpisodes(
            session(),
            "series-1",
            transport = RecordingTransport { JellyfinHttpResponse(404, "missing") }
        ).requireFailure()
        assertEquals(SourceErrorCode.UNKNOWN, episodesFailure.code)
        assertEquals(404, episodesFailure.httpStatus)
        assertFalse(episodesFailure.message.contains("jelly.example"))
    }

    // --- stream / imageUrl ------------------------------------------------------------

    @Test
    fun `streamUrl and stream keep token out of URL by default`() {
        val s = session(token = "tok-123")
        val plain = JellyfinApi.streamUrl(s, "item-1")
        assertEquals("http://jelly.example:8096/Videos/item-1/stream?static=true", plain)
        assertFalse(plain.contains("tok-123"))
        assertFalse(plain.contains("api_key"))

        val withSource = JellyfinApi.streamUrl(s, "item-1", mediaSourceId = "ms-1")
        assertEquals(
            "http://jelly.example:8096/Videos/item-1/stream?static=true&mediaSourceId=ms-1",
            withSource
        )

        val withKey = JellyfinApi.streamUrl(s, "item-1", mediaSourceId = "ms-1", includeApiKey = true)
        assertEquals(
            "http://jelly.example:8096/Videos/item-1/stream?static=true&mediaSourceId=ms-1&api_key=tok-123",
            withKey
        )

        assertEquals(mapOf("X-Emby-Token" to "tok-123"), JellyfinApi.streamHeaders(s))

        val stream = JellyfinApi.stream(s, "item-1", mediaSourceId = "ms-1")
        assertEquals(withSource, stream.url)
        assertEquals(mapOf("X-Emby-Token" to "tok-123"), stream.headers)
        assertEquals(mapOf("Auto" to withSource), stream.qualities)

        val streamWithKey = JellyfinApi.stream(s, "item-1", includeApiKeyInUrl = true)
        assertTrue(streamWithKey.url.contains("&api_key=tok-123"))
        assertEquals(streamWithKey.url, streamWithKey.qualities["Auto"])
        assertEquals(mapOf("X-Emby-Token" to "tok-123"), streamWithKey.headers)
    }

    @Test
    fun `stream and image urls encode ids and image options`() {
        val s = session(token = "tok-123")
        assertEquals(
            "http://jelly.example:8096/Videos/a%2Fb%20c/stream?static=true",
            JellyfinApi.streamUrl(s, "a/b c")
        )

        val image = JellyfinApi.imageUrl(s, "item-1")
        assertEquals(
            "http://jelly.example:8096/Items/item-1/Images/Primary?maxHeight=480&quality=90&api_key=tok-123",
            image
        )

        val imageNoKey = JellyfinApi.imageUrl(
            session = s,
            itemId = "item-1",
            tag = "tag 1/x",
            maxHeight = 720,
            includeApiKey = false
        )
        assertEquals(
            "http://jelly.example:8096/Items/item-1/Images/Primary?maxHeight=720&quality=90&tag=tag%201%2Fx",
            imageNoKey
        )
        assertFalse(imageNoKey.contains("api_key"))
        assertFalse(imageNoKey.contains("tok-123"))
    }

    @Test
    fun `reverse proxy path is preserved in api stream and image urls`() {
        val s = session(baseUrl = "http://jelly.example:8096/jellyfin/")
        assertEquals(
            "http://jelly.example:8096/jellyfin/Videos/item-1/stream?static=true",
            JellyfinApi.streamUrl(s, "item-1")
        )
        assertEquals(
            "http://jelly.example:8096/jellyfin/Items/item-1/Images/Primary?maxHeight=480&quality=90",
            JellyfinApi.imageUrl(s, "item-1", includeApiKey = false)
        )
    }

    // --- secrets in toString ----------------------------------------------------------

    @Test
    fun `session and http models do not expose tokens in toString`() {
        val s = session(token = "super-secret-token")
        val text = s.toString()
        assertFalse(text.contains("super-secret-token"))
        assertTrue(text.contains("accessToken=***"))
        assertTrue(text.contains("userId=user-1"))

        val request = JellyfinHttpRequest(
            method = "GET",
            url = "http://jelly.example:8096/Users/user-1/Items",
            headers = mapOf("X-Emby-Token" to "super-secret-token")
        )
        assertFalse(request.toString().contains("super-secret-token"))

        val response = JellyfinHttpResponse(200, """{"AccessToken":"super-secret-token"}""")
        assertFalse(response.toString().contains("super-secret-token"))

        val stream = JellyfinApi.stream(s, "item-1", includeApiKeyInUrl = true)
        assertFalse(stream.toString().contains("super-secret-token"))
    }

    // --- UserData / пагинация / отметка просмотра --------------------------------------

    @Test
    fun `parseItemsJson and parseEpisodesJson read UserData played and playback position`() {
        val itemsJson = """
            {
              "Items": [
                {"Id":"m-played","Name":"Просмотрен","Type":"Movie","RunTimeTicks":72000000000,
                 "UserData":{"Played":true,"PlaybackPositionTicks":72000000000}},
                {"Id":"m-progress","Name":"На середине","Type":"Movie","RunTimeTicks":72000000000,
                 "UserData":{"Played":"false","PlaybackPositionTicks":"36000000000"}},
                {"Id":"m-string-true","Name":"Строкой","Type":"Series",
                 "UserData":{"Played":"TRUE","PlaybackPositionTicks":"10000000"}},
                {"Id":"m-number-true","Name":"Числом","Type":"Movie",
                 "UserData":{"Played":1,"PlaybackPositionTicks":0}},
                {"Id":"m-bad","Name":"Мусор","Type":"Movie",
                 "UserData":{"Played":"nope","PlaybackPositionTicks":"oops"}},
                {"Id":"m-neg","Name":"Отрицательная","Type":"Movie",
                 "UserData":{"Played":false,"PlaybackPositionTicks":-500}},
                {"Id":"m-none","Name":"Без UserData","Type":"Movie"},
                {"Id":"m-null","Name":"UserData null","Type":"Movie","UserData":null}
              ]
            }
        """.trimIndent()
        val items = JellyfinApi.parseItemsJson(itemsJson).requireSuccess()

        val played = items.first { it.id == "m-played" }
        assertTrue(played.played)
        assertEquals(72000000000L, played.playbackPositionTicks)

        val progress = items.first { it.id == "m-progress" }
        assertFalse(progress.played)
        assertEquals(36000000000L, progress.playbackPositionTicks)

        val stringTrue = items.first { it.id == "m-string-true" }
        assertTrue(stringTrue.played)
        assertEquals(10000000L, stringTrue.playbackPositionTicks)

        val numberTrue = items.first { it.id == "m-number-true" }
        assertTrue(numberTrue.played)
        assertEquals(0L, numberTrue.playbackPositionTicks)

        val bad = items.first { it.id == "m-bad" }
        assertFalse(bad.played)
        assertNull(bad.playbackPositionTicks)

        val neg = items.first { it.id == "m-neg" }
        assertFalse(neg.played)
        assertNull(neg.playbackPositionTicks)

        val none = items.first { it.id == "m-none" }
        assertFalse(none.played)
        assertNull(none.playbackPositionTicks)

        val nullUserData = items.first { it.id == "m-null" }
        assertFalse(nullUserData.played)
        assertNull(nullUserData.playbackPositionTicks)

        val episodesJson = """
            {"Items":[
              {"Id":"e1","Name":"Серия 1","ParentIndexNumber":1,"IndexNumber":1,"RunTimeTicks":24000000000,
               "UserData":{"Played":true,"PlaybackPositionTicks":24000000000},
               "ImageTags":{"Primary":"ep-tag"}},
              {"Id":"e2","Name":"Серия 2","ParentIndexNumber":1,"IndexNumber":2,
               "UserData":{"Played":"true","PlaybackPositionTicks":"12000000000"}}
            ]}
        """.trimIndent()
        val episodes = JellyfinApi.parseEpisodesJson(episodesJson).requireSuccess()
        assertEquals("e1", episodes[0].id)
        assertTrue(episodes[0].played)
        assertEquals(24000000000L, episodes[0].playbackPositionTicks)
        assertEquals("ep-tag", episodes[0].primaryImageTag)
        assertTrue(episodes[1].played)
        assertEquals(12000000000L, episodes[1].playbackPositionTicks)
        assertNull(episodes[1].primaryImageTag)
    }

    @Test
    fun `fetchItemsPage parses TotalRecordCount and StartIndex and tolerates missing`() = runBlocking {
        val transport = RecordingTransport {
            JellyfinHttpResponse(
                200,
                """{"Items":[{"Id":"m1","Name":"A","Type":"Movie"},{"Id":"m2","Name":"B","Type":"Series"}],
                    "TotalRecordCount":125,"StartIndex":60}"""
            )
        }
        val page = JellyfinApi.fetchItemsPage(
            session = session(),
            searchTerm = "a",
            startIndex = 60,
            limit = 2,
            transport = transport
        ).requireSuccess()
        assertEquals(listOf("m1", "m2"), page.items.map { it.id })
        assertEquals(125, page.totalCount)
        assertEquals(60, page.startIndex)

        val request = transport.requests.single()
        assertEquals("GET", request.method)
        assertTrue(request.url.contains("SearchTerm=a"))
        assertTrue(request.url.contains("StartIndex=60"))
        assertTrue(request.url.contains("Limit=2"))
        assertTrue(
            request.url.contains(
                "Fields=Overview,OriginalTitle,ProductionYear,RunTimeTicks,CommunityRating," +
                    "PrimaryImageAspectRatio,SeriesId,SeasonId,IndexNumber,ParentIndexNumber,UserData"
            )
        )
        assertEquals("tok-123", request.headers["X-Emby-Token"])
        assertFalse(request.url.contains("tok-123"))
        assertNull(request.body)

        val missingCount = RecordingTransport {
            JellyfinHttpResponse(200, """{"Items":[{"Id":"m1","Name":"A","Type":"Movie"}]}""")
        }
        val noCountPage = JellyfinApi.fetchItemsPage(
            session = session(),
            startIndex = 30,
            limit = 60,
            transport = missingCount
        ).requireSuccess()
        assertEquals(1, noCountPage.items.size)
        assertNull(noCountPage.totalCount)
        assertEquals(30, noCountPage.startIndex)

        val parsedNullCount = JellyfinApi.parseItemsPageJson(
            """{"Items":[],"TotalRecordCount":null}"""
        ).requireSuccess()
        assertNull(parsedNullCount.totalCount)
        assertEquals(0, parsedNullCount.startIndex)

        val parsedInvalid = JellyfinApi.parseItemsPageJson(
            """{"Items":[],"StartIndex":-1,"TotalRecordCount":-5}""",
            fallbackStartIndex = 7
        ).requireSuccess()
        assertNull(parsedInvalid.totalCount)
        assertEquals(7, parsedInvalid.startIndex)

        val broken = RecordingTransport { JellyfinHttpResponse(200, "not json") }
        assertEquals(
            SourceErrorCode.PARSE_FAILED,
            JellyfinApi.fetchItemsPage(session(), transport = broken).requireFailure().code
        )

        val httpError = RecordingTransport { JellyfinHttpResponse(503, "down") }
        val failure = JellyfinApi.fetchItemsPage(session(), transport = httpError).requireFailure()
        assertEquals(SourceErrorCode.HTTP_SERVER_ERROR, failure.code)
        assertEquals(503, failure.httpStatus)
        assertFalse(failure.message.contains("tok-123"))
    }

    @Test
    fun `markPlayed posts and deletes PlayedItems with token header`() = runBlocking {
        val postTransport = RecordingTransport { JellyfinHttpResponse(200, """{"Played":true}""") }
        assertEquals(
            JellyfinOutcome.Success(Unit),
            JellyfinApi.markPlayed(session(), "item/1", played = true, transport = postTransport)
        )
        val post = postTransport.requests.single()
        assertEquals("POST", post.method)
        assertEquals("http://jelly.example:8096/Users/user-1/PlayedItems/item%2F1", post.url)
        assertEquals("application/json", post.headers["Accept"])
        assertEquals("tok-123", post.headers["X-Emby-Token"])
        assertNull(post.body)
        assertFalse(post.url.contains("tok-123"))

        val deleteTransport = RecordingTransport { JellyfinHttpResponse(204, "") }
        assertEquals(
            JellyfinOutcome.Success(Unit),
            JellyfinApi.markPlayed(session(), "item-1", played = false, transport = deleteTransport)
        )
        val delete = deleteTransport.requests.single()
        assertEquals("DELETE", delete.method)
        assertEquals("http://jelly.example:8096/Users/user-1/PlayedItems/item-1", delete.url)
        assertEquals("tok-123", delete.headers["X-Emby-Token"])
        assertNull(delete.body)

        val blankTransport = RecordingTransport { JellyfinHttpResponse(200, "") }
        val blankFailure = JellyfinApi.markPlayed(session(), "   ", transport = blankTransport).requireFailure()
        assertEquals(SourceErrorCode.UNKNOWN, blankFailure.code)
        assertNull(blankFailure.httpStatus)
        assertTrue(blankTransport.requests.isEmpty())
    }

    @Test
    fun `markPlayed maps http and network errors without leaking secrets`() = runBlocking {
        val cases = listOf(
            401 to SourceErrorCode.AUTH_REQUIRED,
            403 to SourceErrorCode.ACCESS_DENIED,
            500 to SourceErrorCode.HTTP_SERVER_ERROR,
            503 to SourceErrorCode.HTTP_SERVER_ERROR
        )
        for ((status, expectedCode) in cases) {
            val transport = RecordingTransport { JellyfinHttpResponse(status, "tok-123 jelly.example") }
            val failure = JellyfinApi.markPlayed(session(), "item-1", transport = transport).requireFailure()
            assertEquals("status $status", expectedCode, failure.code)
            assertEquals("status $status", status, failure.httpStatus)
            assertFalse(failure.message.contains("tok-123"))
            assertFalse(failure.message.contains("jelly.example"))
        }

        val ioTransport = RecordingTransport { throw IOException("failed http://jelly.example:8096 tok-123") }
        val ioFailure = JellyfinApi.markPlayed(session(), "item-1", transport = ioTransport).requireFailure()
        assertEquals(SourceErrorCode.NETWORK_UNAVAILABLE, ioFailure.code)
        assertNull(ioFailure.httpStatus)
        assertFalse(ioFailure.message.contains("tok-123"))
        assertFalse(ioFailure.message.contains("jelly.example"))
    }

    // --- playback progress reporting ---------------------------------------------------

    @Test
    fun `reportPlaybackProgress posts progress payload with token header`() = runBlocking {
        val transport = RecordingTransport { JellyfinHttpResponse(200, "") }
        val outcome = JellyfinApi.reportPlaybackProgress(
            session = session(),
            itemId = "  item/42  ",
            positionMs = 12_345L,
            isPaused = true,
            transport = transport
        )
        assertEquals(JellyfinOutcome.Success(Unit), outcome)

        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("http://jelly.example:8096/Sessions/Playing/Progress", request.url)
        assertEquals("application/json", request.headers["Content-Type"])
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("tok-123", request.headers["X-Emby-Token"])
        assertFalse(request.url.contains("tok-123"))

        val body = JSONObject(request.body!!)
        assertEquals("item/42", body.getString("ItemId"))
        assertEquals(123_450_000L, body.getLong("PositionTicks"))
        assertTrue(body.getBoolean("IsPaused"))
        assertEquals("DirectPlay", body.getString("PlayMethod"))
        assertEquals(4, body.length())
    }

    @Test
    fun `reportPlaybackStopped accepts 204 and sends only stopped fields`() = runBlocking {
        val transport = RecordingTransport { JellyfinHttpResponse(204, "") }
        assertEquals(
            JellyfinOutcome.Success(Unit),
            JellyfinApi.reportPlaybackStopped(
                session = session(token = "tok-stop"),
                itemId = "item-7",
                positionMs = 90_000L,
                transport = transport
            )
        )

        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("http://jelly.example:8096/Sessions/Playing/Stopped", request.url)
        assertEquals("application/json", request.headers["Content-Type"])
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("tok-stop", request.headers["X-Emby-Token"])
        assertFalse(request.url.contains("tok-stop"))

        val body = JSONObject(request.body!!)
        assertEquals("item-7", body.getString("ItemId"))
        assertEquals(900_000_000L, body.getLong("PositionTicks"))
        assertEquals("DirectPlay", body.getString("PlayMethod"))
        assertFalse(body.has("IsPaused"))
        assertEquals(3, body.length())
    }

    @Test
    fun `playback reports clamp negative and overflowing positions`() = runBlocking {
        val progressTransport = RecordingTransport { JellyfinHttpResponse(204, "") }
        assertEquals(
            JellyfinOutcome.Success(Unit),
            JellyfinApi.reportPlaybackProgress(
                session = session(),
                itemId = "item-1",
                positionMs = -5_000L,
                transport = progressTransport
            )
        )
        val negativeBody = JSONObject(progressTransport.requests.single().body!!)
        assertEquals(0L, negativeBody.getLong("PositionTicks"))
        assertFalse(negativeBody.getBoolean("IsPaused"))

        val stoppedTransport = RecordingTransport { JellyfinHttpResponse(200, "{}") }
        assertEquals(
            JellyfinOutcome.Success(Unit),
            JellyfinApi.reportPlaybackStopped(
                session = session(),
                itemId = "item-1",
                positionMs = Long.MAX_VALUE,
                transport = stoppedTransport
            )
        )
        val overflowBody = JSONObject(stoppedTransport.requests.single().body!!)
        val expectedMaxTicks = (Long.MAX_VALUE / 10_000L) * 10_000L
        assertEquals(expectedMaxTicks, overflowBody.getLong("PositionTicks"))
        assertTrue(overflowBody.getLong("PositionTicks") > 0L)
    }

    @Test
    fun `playback reports map http and network errors without leaking secrets`() = runBlocking {
        val cases = listOf(
            401 to SourceErrorCode.AUTH_REQUIRED,
            403 to SourceErrorCode.ACCESS_DENIED,
            500 to SourceErrorCode.HTTP_SERVER_ERROR
        )
        for ((status, expectedCode) in cases) {
            val progressTransport = RecordingTransport {
                JellyfinHttpResponse(status, "tok-123 jelly.example body")
            }
            val progressFailure = JellyfinApi.reportPlaybackProgress(
                session(), "item-1", 1_000L, transport = progressTransport
            ).requireFailure()
            assertEquals("progress status $status", expectedCode, progressFailure.code)
            assertEquals(status, progressFailure.httpStatus)
            assertFalse(progressFailure.message.contains("tok-123"))
            assertFalse(progressFailure.message.contains("jelly.example"))

            val stoppedTransport = RecordingTransport {
                JellyfinHttpResponse(status, "tok-123 jelly.example body")
            }
            val stoppedFailure = JellyfinApi.reportPlaybackStopped(
                session(), "item-1", 1_000L, transport = stoppedTransport
            ).requireFailure()
            assertEquals("stopped status $status", expectedCode, stoppedFailure.code)
            assertEquals(status, stoppedFailure.httpStatus)
            assertFalse(stoppedFailure.message.contains("tok-123"))
            assertFalse(stoppedFailure.message.contains("jelly.example"))
        }

        val progressIo = JellyfinApi.reportPlaybackProgress(
            session(),
            "item-1",
            1_000L,
            transport = RecordingTransport { throw IOException("failed http://jelly.example:8096 tok-123") }
        ).requireFailure()
        assertEquals(SourceErrorCode.NETWORK_UNAVAILABLE, progressIo.code)
        assertNull(progressIo.httpStatus)
        assertFalse(progressIo.message.contains("tok-123"))
        assertFalse(progressIo.message.contains("jelly.example"))

        val stoppedIo = JellyfinApi.reportPlaybackStopped(
            session(),
            "item-1",
            1_000L,
            transport = RecordingTransport { throw IOException("failed http://jelly.example:8096 tok-123") }
        ).requireFailure()
        assertEquals(SourceErrorCode.NETWORK_UNAVAILABLE, stoppedIo.code)
        assertNull(stoppedIo.httpStatus)
        assertFalse(stoppedIo.message.contains("tok-123"))
        assertFalse(stoppedIo.message.contains("jelly.example"))
    }

    @Test
    fun `playback reports reject blank item id and keep reverse proxy base url`() = runBlocking {
        val blankTransport = RecordingTransport { JellyfinHttpResponse(204, "") }
        val blankProgress = JellyfinApi.reportPlaybackProgress(
            session(), "   ", 1_000L, transport = blankTransport
        ).requireFailure()
        val blankStopped = JellyfinApi.reportPlaybackStopped(
            session(), "", 1_000L, transport = blankTransport
        ).requireFailure()
        assertEquals(SourceErrorCode.UNKNOWN, blankProgress.code)
        assertEquals(SourceErrorCode.UNKNOWN, blankStopped.code)
        assertNull(blankProgress.httpStatus)
        assertNull(blankStopped.httpStatus)
        assertTrue(blankTransport.requests.isEmpty())

        val proxyTransport = RecordingTransport { JellyfinHttpResponse(200, "") }
        assertEquals(
            JellyfinOutcome.Success(Unit),
            JellyfinApi.reportPlaybackProgress(
                session = session(baseUrl = "http://jelly.example:8096/jellyfin/"),
                itemId = "item-1",
                positionMs = 1_000L,
                transport = proxyTransport
            )
        )
        assertEquals(
            "http://jelly.example:8096/jellyfin/Sessions/Playing/Progress",
            proxyTransport.requests.single().url
        )
    }
}
