@file:Suppress("DEPRECATION")
// Токен Filmix хранится в EncryptedSharedPreferences (как Anixart/Shikimori).
// deviceId постоянный и переживает отвязку аккаунта (clearSession его не трогает).
package hd.kinoshka.app.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.security.SecureRandom

class FilmixAuthStore(context: Context) : FilmixAuthProvider {
    private val prefs: SharedPreferences = createEncryptedPrefs(context)

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                "filmix_auth_encrypted_prefs",
                masterKeyAlias,
                context,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            context.getSharedPreferences("filmix_auth_prefs", Context.MODE_PRIVATE)
        }
    }

    override fun getAuthState(): FilmixAuthState {
        val token = prefs.getString(KEY_TOKEN, null)
        return FilmixAuthState(
            isLoggedIn = !token.isNullOrBlank(),
            token = token,
            login = prefs.getString(KEY_LOGIN, null),
            isPro = prefs.getBoolean(KEY_IS_PRO, false),
            isProPlus = prefs.getBoolean(KEY_IS_PRO_PLUS, false),
            proDate = prefs.getString(KEY_PRO_DATE, null)
        )
    }

    override fun deviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim()
        if (!existing.isNullOrEmpty() && existing.length == DEVICE_ID_LENGTH) return existing
        val generated = generateDeviceId()
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    override fun saveSession(
        token: String,
        login: String?,
        isPro: Boolean,
        isProPlus: Boolean,
        proDate: String?
    ) {
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_LOGIN, login)
            .putBoolean(KEY_IS_PRO, isPro)
            .putBoolean(KEY_IS_PRO_PLUS, isProPlus)
            .putString(KEY_PRO_DATE, proDate)
            .apply()
    }

    override fun clearSession() {
        prefs.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_LOGIN)
            .remove(KEY_IS_PRO)
            .remove(KEY_IS_PRO_PLUS)
            .remove(KEY_PRO_DATE)
            .apply()
    }

    private companion object {
        const val KEY_TOKEN = "token"
        const val KEY_LOGIN = "login"
        const val KEY_IS_PRO = "is_pro"
        const val KEY_IS_PRO_PLUS = "is_pro_plus"
        const val KEY_PRO_DATE = "pro_date"
        const val KEY_DEVICE_ID = "device_id"
        const val DEVICE_ID_LENGTH = 16

        fun generateDeviceId(): String {
            val random = SecureRandom()
            val alphabet = "0123456789abcdef"
            return buildString(DEVICE_ID_LENGTH) {
                repeat(DEVICE_ID_LENGTH) { append(alphabet[random.nextInt(alphabet.length)]) }
            }
        }
    }
}
