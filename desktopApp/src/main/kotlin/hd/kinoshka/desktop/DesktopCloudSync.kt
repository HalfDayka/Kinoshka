package hd.kinoshka.desktop

import hd.kinoshka.app.data.local.KinoPrefs
import java.net.HttpURLConnection
import java.net.URI
import java.util.Base64

data class DesktopCloudConfig(
    val url: String = "",
    val user: String = "",
    val password: String = "",
    val autoSync: Boolean = false,
)

/** Minimal WebDAV sync for the desktop library (same JSON as local backup). */
object DesktopCloudSync {
    private const val KEY_URL = "cloud.webdav.url"
    private const val KEY_USER = "cloud.webdav.user"
    private const val KEY_PASSWORD = "cloud.webdav.password"
    private const val KEY_AUTO = "cloud.webdav.auto"
    private const val FILE_NAME = "library_backup.json"

    fun load(prefs: KinoPrefs): DesktopCloudConfig = DesktopCloudConfig(
        url = prefs.getString(KEY_URL, "") ?: "",
        user = prefs.getString(KEY_USER, "") ?: "",
        password = prefs.getString(KEY_PASSWORD, "") ?: "",
        autoSync = prefs.getBoolean(KEY_AUTO, false),
    )

    fun save(prefs: KinoPrefs, config: DesktopCloudConfig) {
        prefs.putString(KEY_URL, config.url.trim().trimEnd('/'))
        prefs.putString(KEY_USER, config.user)
        prefs.putString(KEY_PASSWORD, config.password)
        prefs.putBoolean(KEY_AUTO, config.autoSync)
        prefs.apply()
    }

    fun upload(config: DesktopCloudConfig, json: String): Result<Unit> = runCatching {
        require(config.url.isNotBlank()) { "Не задан адрес WebDAV" }
        val base = config.url.trim().trimEnd('/')
        val file = "$base/$FILE_NAME"
        mkcol(config, base)
        val connection = request(config, file, "PUT")
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            check(connection.responseCode in 200..299) { "HTTP ${connection.responseCode}" }
        } finally {
            connection.disconnect()
        }
    }

    fun download(config: DesktopCloudConfig): Result<String> = runCatching {
        require(config.url.isNotBlank()) { "Не задан адрес WebDAV" }
        val file = "${config.url.trim().trimEnd('/')}/$FILE_NAME"
        val connection = request(config, file, "GET")
        try {
            if (connection.responseCode !in 200..299) {
                error("HTTP ${connection.responseCode}")
            }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun mkcol(config: DesktopCloudConfig, url: String) {
        runCatching {
            val connection = request(config, url, "MKCOL")
            connection.responseCode
            connection.disconnect()
        }
    }

    private fun request(config: DesktopCloudConfig, url: String, method: String): HttpURLConnection {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("User-Agent", "Kinoshka-Desktop/${DesktopBuildInfo.versionName}")
        if (config.user.isNotBlank() || config.password.isNotBlank()) {
            val raw = "${config.user}:${config.password}"
            val encoded = Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
            connection.setRequestProperty("Authorization", "Basic $encoded")
        }
        return connection
    }
}
