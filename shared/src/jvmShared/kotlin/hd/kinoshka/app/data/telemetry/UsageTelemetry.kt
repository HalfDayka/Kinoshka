package hd.kinoshka.app.data.telemetry

import hd.kinoshka.app.data.local.KinoPrefs
import hd.kinoshka.app.util.log.KLog
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Анонимная телеметрия запусков для админки.
 *
 * Отправляет `app_open` при каждом запуске приложения. Сервер сам схлопывает
 * повторные события за день (`UNIQUE(install_id, event, day)`), но обновляет
 * `users.app_version` на каждом запросе — поэтому новая версия появляется в
 * админке сразу после обновления, а не на следующий день.
 *
 * Идентификатор — случайный UUID установки; никаких аккаунтов, имён, e-mail
 * в полезной нагрузке нет. Сетевой сбой не влияет на приложение: запрос идёт
 * в фоновом daemon-потоке, таймауты короткие.
 */
object UsageTelemetry {
    private const val ENDPOINT = "https://kinoshka.tw1.su/kinoshka/api/v1/telemetry"
    // Должен совпадать с KINOSHKA_CLIENT_KEY на сервере. Это не секрет:
    // ключ лишь отсекает случайный мусор, а не защищает APK от реверса.
    private const val CLIENT_KEY = "kino-2026"

    private const val KEY_INSTALL_ID = "telemetry.install_id"
    private const val KEY_LAST_ATTEMPT = "telemetry.last_attempt_ms"
    // Защита только от серии быстрых перезапусков. Версию шлём на каждом старте:
    // сервер дедуплицирует событие за день, но версию установки обновляет всегда.
    private const val RETRY_AFTER_MS = 15_000L

    private val inFlight = AtomicBoolean(false)
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    // Тот же DoH-фолбэк, что у остальных запросов: сырой HttpURLConnection
    // ходил через системный DNS и на фильтрующих провайдерах молча падал.
    private val client by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    fun ping(prefs: KinoPrefs, appVersion: String, platform: String) {
        if (!inFlight.compareAndSet(false, true)) return
        try {
            val now = System.currentTimeMillis()
            if (now - prefs.getLong(KEY_LAST_ATTEMPT, 0L) < RETRY_AFTER_MS) return
            prefs.putLong(KEY_LAST_ATTEMPT, now).apply()

            val installId = prefs.getString(KEY_INSTALL_ID, null)
                ?: UUID.randomUUID().toString().also {
                    prefs.putString(KEY_INSTALL_ID, it).apply()
                }

            val safeVersion = appVersion.take(40).ifBlank { "unknown" }
            val safePlatform = platform.take(16).ifBlank { "unknown" }
            Thread {
                val ok = runCatching {
                    post(installId, safeVersion, safePlatform)
                }.onFailure { e ->
                    KLog.w("Telemetry", "app_open failed: ${e.message}")
                }.getOrDefault(false)
                if (ok) {
                    KLog.i("Telemetry", "app_open sent: version=$safeVersion platform=$safePlatform")
                }
            }.apply {
                name = "kino-telemetry"
                isDaemon = true
            }.start()
        } catch (e: Throwable) {
            // Телеметрия не должна ломать старт приложения ни при каких условиях.
            KLog.w("Telemetry", "ping skipped: ${e.message}")
        } finally {
            inFlight.set(false)
        }
    }

    private fun post(installId: String, appVersion: String, platform: String): Boolean {
        val body = buildString {
            append('{')
            append("\"install_id\":").append(jsonString(installId)).append(',')
            append("\"event\":\"app_open\",")
            append("\"app_version\":").append(jsonString(appVersion)).append(',')
            append("\"platform\":").append(jsonString(platform)).append(',')
            append("\"ts\":").append(System.currentTimeMillis())
            append('}')
        }
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("X-Kino-Key", CLIENT_KEY)
            .header("User-Agent", "Kinoshka/$appVersion")
            .post(body.toRequestBody(jsonType))
            .build()
        return client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val ok = response.isSuccessful &&
                text.contains("\"ok\"") &&
                text.contains("true")
            if (!ok) {
                KLog.w("Telemetry", "http ${response.code}: ${text.take(160)}")
            }
            ok
        }
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }
}
