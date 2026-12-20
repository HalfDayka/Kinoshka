package hd.kinoshka.app.data.jellyfin

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/**
 * MVP-хранилище сессии Jellyfin в приватных SharedPreferences приложения.
 *
 * Токен не логируется и не покидает хранилище/модель сессии; [JellyfinSession.toString]
 * маскирует его. `access_token` шифруется через Android Keystore (AES/GCM,
 * [JellyfinSecretCipher]); старый plaintext-токен читается для обратной
 * совместимости и мигрирует при следующем [save]. При ошибке Keystore
 * приложение не падает: [save] откатывается к прежнему поведению.
 * [deviceId] генерируется один раз и переживает [clear] — иначе каждый
 * выход из аккаунта создавал бы новое устройство на сервере Jellyfin.
 */
class JellyfinSessionStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Возвращает сохранённую сессию или null, если обязательные поля пусты/повреждены. */
    @Synchronized
    fun load(): JellyfinSession? {
        val rawBaseUrl = prefs.getString(KEY_BASE_URL, null)?.trim().orEmpty()
        val serverId = prefs.getString(KEY_SERVER_ID, null)?.trim().orEmpty()
        val serverName = prefs.getString(KEY_SERVER_NAME, null)?.trim().orEmpty()
        val userId = prefs.getString(KEY_USER_ID, null)?.trim().orEmpty()
        val userName = prefs.getString(KEY_USER_NAME, null)?.trim().orEmpty()
        val rawToken = prefs.getString(KEY_ACCESS_TOKEN, null)?.trim().orEmpty()
        if (rawBaseUrl.isEmpty() || userId.isEmpty() || rawToken.isEmpty()) return null
        val accessToken = if (JellyfinSecretCipher.isEncrypted(rawToken)) {
            JellyfinSecretCipher.decrypt(rawToken)?.trim().orEmpty()
        } else {
            rawToken
        }
        if (accessToken.isEmpty()) return null
        val baseUrl = JellyfinApi.normalizeServerUrl(rawBaseUrl) ?: return null
        return JellyfinSession(
            baseUrl = baseUrl,
            serverId = serverId,
            serverName = serverName,
            userId = userId,
            userName = userName,
            accessToken = accessToken
        )
    }

    @Synchronized
    fun save(session: JellyfinSession) {
        val storedToken = JellyfinSecretCipher.encrypt(session.accessToken) ?: session.accessToken
        prefs.edit()
            .putString(KEY_BASE_URL, session.baseUrl.trim().trimEnd('/'))
            .putString(KEY_SERVER_ID, session.serverId)
            .putString(KEY_SERVER_NAME, session.serverName)
            .putString(KEY_USER_ID, session.userId)
            .putString(KEY_USER_NAME, session.userName)
            .putString(KEY_ACCESS_TOKEN, storedToken)
            .apply()
    }

    /** Удаляет только данные сессии; стабильный deviceId остаётся. */
    @Synchronized
    fun clear() {
        prefs.edit()
            .remove(KEY_BASE_URL)
            .remove(KEY_SERVER_ID)
            .remove(KEY_SERVER_NAME)
            .remove(KEY_USER_ID)
            .remove(KEY_USER_NAME)
            .remove(KEY_ACCESS_TOKEN)
            .apply()
    }

    /** Стабильный UUID устройства для Jellyfin; создаётся и сохраняется при первом вызове. */
    @Synchronized
    fun deviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim().orEmpty()
        if (existing.isNotEmpty()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    private companion object {
        const val PREFS_NAME = "jellyfin_session"
        const val KEY_BASE_URL = "base_url"
        const val KEY_SERVER_ID = "server_id"
        const val KEY_SERVER_NAME = "server_name"
        const val KEY_USER_ID = "user_id"
        const val KEY_USER_NAME = "user_name"
        const val KEY_ACCESS_TOKEN = "access_token"
        const val KEY_DEVICE_ID = "device_id"
    }
}
