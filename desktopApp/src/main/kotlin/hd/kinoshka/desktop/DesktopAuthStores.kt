package hd.kinoshka.desktop

import hd.kinoshka.app.data.local.AnixartAuthProvider
import hd.kinoshka.app.data.local.AnixartAuthState
import hd.kinoshka.app.data.local.KinoPrefs
import hd.kinoshka.app.data.local.ShikimoriAuthProvider
import hd.kinoshka.app.data.local.ShikimoriAuthState

/** Plaintext desktop credential stores over the shared KinoPrefs file. */
class DesktopShikimoriAuthStore(private val prefs: KinoPrefs) : ShikimoriAuthProvider {
    override fun getAuthState(): ShikimoriAuthState {
        val token = prefs.getString("auth.shikimori.access_token", null)
        return ShikimoriAuthState(
            isLoggedIn = !token.isNullOrBlank(),
            accessToken = token,
            refreshToken = prefs.getString("auth.shikimori.refresh_token", null),
            userId = prefs.getString("auth.shikimori.user_id", null)?.toIntOrNull() ?: 0,
            nickname = prefs.getString("auth.shikimori.nickname", null),
            avatarUrl = prefs.getString("auth.shikimori.avatar_url", null),
        )
    }

    override fun saveSession(
        token: String,
        refresh: String?,
        userId: Int,
        nickname: String?,
        avatarUrl: String?,
    ) {
        prefs.putString("auth.shikimori.access_token", token)
        prefs.putString("auth.shikimori.refresh_token", refresh)
        prefs.putString("auth.shikimori.user_id", userId.toString())
        prefs.putString("auth.shikimori.nickname", nickname)
        prefs.putString("auth.shikimori.avatar_url", avatarUrl)
        prefs.apply()
    }

    override fun clearSession() {
        prefs.remove("auth.shikimori.access_token")
        prefs.remove("auth.shikimori.refresh_token")
        prefs.remove("auth.shikimori.user_id")
        prefs.remove("auth.shikimori.nickname")
        prefs.remove("auth.shikimori.avatar_url")
        prefs.apply()
    }
}

class DesktopAnixartAuthStore(private val prefs: KinoPrefs) : AnixartAuthProvider {
    override fun getAuthState(): AnixartAuthState {
        val token = prefs.getString("auth.anixart.token", null)
        return AnixartAuthState(
            isLoggedIn = !token.isNullOrBlank(),
            token = token,
            userId = prefs.getString("auth.anixart.user_id", null)?.toIntOrNull() ?: 0,
            nickname = prefs.getString("auth.anixart.nickname", null),
        )
    }

    override fun saveSession(token: String, userId: Int, nickname: String?) {
        prefs.putString("auth.anixart.token", token)
        prefs.putString("auth.anixart.user_id", userId.toString())
        prefs.putString("auth.anixart.nickname", nickname)
        prefs.apply()
    }

    override fun clearSession() {
        prefs.remove("auth.anixart.token")
        prefs.remove("auth.anixart.user_id")
        prefs.remove("auth.anixart.nickname")
        prefs.apply()
    }
}
