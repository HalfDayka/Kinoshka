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
}
