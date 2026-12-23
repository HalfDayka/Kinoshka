package hd.kinoshka.desktop

import hd.kinoshka.app.data.local.AnixartAuthProvider
import hd.kinoshka.app.data.local.AnixartAuthState
import hd.kinoshka.app.data.local.FilmixAuthProvider
import hd.kinoshka.app.data.local.FilmixAuthState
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

/** Filmix device-code token store on desktop (KinoPrefs, plaintext like other desktop auth). */
class DesktopFilmixAuthStore(private val prefs: KinoPrefs) : FilmixAuthProvider {
    override fun getAuthState(): FilmixAuthState {
        val token = prefs.getString("auth.filmix.token", null)
        return FilmixAuthState(
            isLoggedIn = !token.isNullOrBlank(),
            token = token,
            login = prefs.getString("auth.filmix.login", null),
            isPro = prefs.getBoolean("auth.filmix.is_pro", false),
            isProPlus = prefs.getBoolean("auth.filmix.is_pro_plus", false),
            proDate = prefs.getString("auth.filmix.pro_date", null),
        )
    }

    override fun deviceId(): String {
        val existing = prefs.getString("auth.filmix.device_id", null)?.trim()
        if (!existing.isNullOrEmpty() && existing.length == 16) return existing
        val generated = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        prefs.putString("auth.filmix.device_id", generated).apply()
        return generated
    }

    override fun saveSession(
        token: String,
        login: String?,
        isPro: Boolean,
        isProPlus: Boolean,
        proDate: String?,
    ) {
        prefs.putString("auth.filmix.token", token)
        prefs.putString("auth.filmix.login", login)
        prefs.putBoolean("auth.filmix.is_pro", isPro)
        prefs.putBoolean("auth.filmix.is_pro_plus", isProPlus)
        prefs.putString("auth.filmix.pro_date", proDate)
        prefs.apply()
    }

    override fun clearSession() {
        prefs.remove("auth.filmix.token")
        prefs.remove("auth.filmix.login")
        prefs.remove("auth.filmix.is_pro")
        prefs.remove("auth.filmix.is_pro_plus")
        prefs.remove("auth.filmix.pro_date")
        prefs.apply()
    }
}
