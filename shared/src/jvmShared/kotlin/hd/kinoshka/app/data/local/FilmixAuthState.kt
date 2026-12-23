package hd.kinoshka.app.data.local

/**
 * Состояние привязки аккаунта Filmix. [token] — `user_dev_token` (будущий
 * `code` из `token_request`); никогда не попадает в toString/логи.
 */
data class FilmixAuthState(
    val isLoggedIn: Boolean = false,
    val token: String? = null,
    val login: String? = null,
    val isPro: Boolean = false,
    val isProPlus: Boolean = false,
    val proDate: String? = null
) {
    val displayName: String
        get() = login?.trim()?.takeIf { it.isNotEmpty() } ?: "аккаунт Filmix"

    val planLabel: String?
        get() = when {
            isProPlus -> "PRO+"
            isPro -> "PRO"
            else -> null
        }

    override fun toString(): String =
        "FilmixAuthState(isLoggedIn=$isLoggedIn, token=${if (token.isNullOrBlank()) "null" else "<redacted>"}, " +
            "login=$login, isPro=$isPro, isProPlus=$isProPlus, proDate=$proDate)"
}

/**
 * Платформенное хранилище привязки Filmix. Android-реализация
 * ([hd.kinoshka.app.data.local.FilmixAuthStore]) использует EncryptedSharedPreferences
 * с fallback на обычные prefs; desktop — [hd.kinoshka.desktop.DesktopFilmixAuthStore]
 * поверх KinoPrefs. deviceId постоянный (переживает unlink).
 */
interface FilmixAuthProvider {
    fun getAuthState(): FilmixAuthState
    fun deviceId(): String
    fun saveSession(
        token: String,
        login: String?,
        isPro: Boolean,
        isProPlus: Boolean,
        proDate: String?
    )
    fun clearSession()
}

/**
 * Глобальная точка доступа к хранилищу Filmix для [FilmixApi],
 * SourceHealthChecker и общего UI. Если провайдер не установлен — состояние
 * «не привязан», resolve возвращает null, health — AUTH_REQUIRED (без падений).
 */
object FilmixAuthRuntime {
    @Volatile
    var provider: FilmixAuthProvider? = null

    fun install(newProvider: FilmixAuthProvider?) {
        provider = newProvider
    }

    /** Только для тестов: сбрасывает провайдер в состояние «не инициализирован». */
    fun resetForTests() {
        provider = null
    }

    fun state(): FilmixAuthState =
        provider?.let { runCatching { it.getAuthState() }.getOrNull() } ?: FilmixAuthState()

    fun isLinked(): Boolean {
        val current = state()
        return current.isLoggedIn && !current.token.isNullOrBlank()
    }

    fun token(): String? = state().token?.trim()?.takeIf { it.isNotEmpty() }

    fun deviceId(): String? =
        provider?.let { runCatching { it.deviceId() }.getOrNull() }?.trim()?.takeIf { it.isNotEmpty() }

    fun saveSession(
        token: String,
        login: String?,
        isPro: Boolean,
        isProPlus: Boolean,
        proDate: String?
    ) {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) return
        provider?.saveSession(cleanToken, login, isPro, isProPlus, proDate)
    }

    fun clearSession() {
        provider?.clearSession()
    }
}
