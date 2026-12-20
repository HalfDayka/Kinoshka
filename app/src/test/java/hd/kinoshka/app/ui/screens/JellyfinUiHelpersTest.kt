package hd.kinoshka.app.ui.screens

import hd.kinoshka.app.data.jellyfin.JellyfinOutcome
import hd.kinoshka.app.data.jellyfin.JellyfinSession
import hd.kinoshka.app.data.source.SourceErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinUiHelpersTest {

    private fun failure(
        code: SourceErrorCode,
        httpStatus: Int? = null,
        message: String = "safe"
    ) = JellyfinOutcome.Failure(code = code, httpStatus = httpStatus, message = message)

    @Test
    fun `auth 401 maps to wrong credentials without leaking details`() {
        val text = jellyfinErrorMessage(
            failure(SourceErrorCode.AUTH_REQUIRED, 401, "HTTP 401"),
            isAuth = true
        )
        assertEquals("Неверный логин или пароль", text)
    }

    @Test
    fun `auth network failures get understandable messages`() {
        val timeout = jellyfinErrorMessage(
            failure(SourceErrorCode.CONNECTION_TIMEOUT, message = "Request failed: CONNECTION_TIMEOUT"),
            isAuth = true
        )
        val dns = jellyfinErrorMessage(failure(SourceErrorCode.DNS_FAILURE), isAuth = true)
        val server = jellyfinErrorMessage(failure(SourceErrorCode.HTTP_SERVER_ERROR, 502), isAuth = true)
        assertTrue(timeout.contains("не отвечает", ignoreCase = true))
        assertTrue(dns.contains("найти сервер", ignoreCase = true))
        assertTrue(server.contains("сервера", ignoreCase = true))
        listOf(timeout, dns, server).forEach { text ->
            assertFalse(text.contains("http://", ignoreCase = true))
            assertFalse(text.contains("https://", ignoreCase = true))
        }
    }

    @Test
    fun `catalog auth error tells user to re-login`() {
        val text = jellyfinErrorMessage(failure(SourceErrorCode.AUTH_REQUIRED, 401), isAuth = false)
        assertTrue(text.contains("Сессия истекла", ignoreCase = true))
        assertTrue(text.contains("войдите", ignoreCase = true))
    }

    @Test
    fun `episode code is zero padded`() {
        assertEquals("S01E02", formatEpisodeCode(1, 2))
        assertEquals("S12E105", formatEpisodeCode(12, 105))
    }

    @Test
    fun `runtime ticks convert to rounded minutes`() {
        assertEquals("45 мин", formatRuntimeMinutes(45L * 60L * 10_000_000L))
        assertEquals("1 мин", formatRuntimeMinutes(31L * 10_000_000L))
        assertEquals("2 мин", formatRuntimeMinutes(90L * 10_000_000L))
        assertNull(formatRuntimeMinutes(null))
        assertNull(formatRuntimeMinutes(0L))
        assertNull(formatRuntimeMinutes(5L))
    }

    @Test
    fun `server user label falls back to base url and hides empty user`() {
        val session = JellyfinSession(
            baseUrl = "http://192.168.1.10:8096",
            serverId = "srv",
            serverName = "",
            userId = "u1",
            userName = "alice",
            accessToken = "secret-token"
        )
        assertEquals("http://192.168.1.10:8096 · alice", jellyfinServerUserLabel(session))
        val noUser = session.copy(serverName = "Home", userName = "")
        assertEquals("Home", jellyfinServerUserLabel(noUser))
        assertFalse(jellyfinServerUserLabel(session).contains("secret-token"))
    }

    @Test
    fun `pagination has more uses total count or last page size`() {
        assertTrue(jellyfinHasMore(loadedCount = 60, totalCount = 120, lastPageSize = 60))
        assertTrue(jellyfinHasMore(loadedCount = 100, totalCount = 120, lastPageSize = 40))
        assertFalse(jellyfinHasMore(loadedCount = 120, totalCount = 120, lastPageSize = 60))
        assertFalse(jellyfinHasMore(loadedCount = 50, totalCount = 40, lastPageSize = 50))
        assertFalse(jellyfinHasMore(loadedCount = 0, totalCount = 0, lastPageSize = 0))
        assertTrue(jellyfinHasMore(loadedCount = 60, totalCount = null, lastPageSize = 60, limit = 60))
        assertTrue(jellyfinHasMore(loadedCount = 120, totalCount = null, lastPageSize = 60, limit = 60))
        assertFalse(jellyfinHasMore(loadedCount = 59, totalCount = null, lastPageSize = 59, limit = 60))
        assertFalse(jellyfinHasMore(loadedCount = 60, totalCount = 100, lastPageSize = 0, limit = 60))
    }

    @Test
    fun `progress label shows watched progress or nothing`() {
        assertEquals("Просмотрено", jellyfinProgressLabel(played = true, fraction = 1f, positionText = null))
        assertEquals("Просмотрено", jellyfinProgressLabel(played = true, fraction = null, positionText = "12:34"))
        assertNull(jellyfinProgressLabel(played = false, fraction = null, positionText = null))
        assertNull(jellyfinProgressLabel(played = false, fraction = 0f, positionText = "0:00"))
        assertEquals(
            "Прогресс 25% · 12:34 / 24:00",
            jellyfinProgressLabel(played = false, fraction = 0.25f, positionText = "12:34 / 24:00")
        )
        assertEquals(
            "Прогресс 33%",
            jellyfinProgressLabel(played = false, fraction = 1f / 3f, positionText = null)
        )
        assertEquals(
            "Прогресс 100%",
            jellyfinProgressLabel(played = false, fraction = 1f, positionText = null)
        )
    }
}
