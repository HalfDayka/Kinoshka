package hd.kinoshka.app.data.source

import hd.kinoshka.app.BuildConfig
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Результат фонового обновления подписанной удалённой конфигурации.
 * Причины/поля не содержат URL, подписи, payload или ключей.
 */
sealed class RemoteConfigRefreshResult {
    data class Applied(
        val generation: Long,
        val persisted: Boolean,
        val disabledCount: Int,
        val overrideKeys: Int
    ) : RemoteConfigRefreshResult()

    data class Skipped(val reason: String) : RemoteConfigRefreshResult()

    data class Failed(val reason: String) : RemoteConfigRefreshResult()
}

/**
 * Сетевая доставка подписанной remote-конфигурации (без исполняемого кода).
 *
 * Скачивает envelope `{"payload":"<json>","signature":"<base64>"}` по HTTPS и
 * применяет его через [RemoteConfigStore.applySignedWithKey] с явным публичным
 * ключом (глобальная конфигурация store не мутируется). Пустой ключ — доставка
 * выключена: сеть не используется. В логи не попадают тело, подпись, payload,
 * ключ и URL.
 */
object RemoteConfigUpdater {
    private const val TAG = "RemoteConfigUpdater"

    /** Максимальный размер тела ответа (байты UTF-8), 160 KiB. */
    const val MAX_BODY_BYTES = 160 * 1024

    private const val MAX_URL_LENGTH = 2048
    private const val CONNECT_TIMEOUT_SECONDS = 6L
    private const val READ_TIMEOUT_SECONDS = 10L

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            // Не следуем редиректам HTTPS -> HTTP.
            .followSslRedirects(false)
            .build()
    }

    /**
     * Скачивает и применяет подписанный envelope.
     *
     * @param publicKey публичный ключ P-256 (PEM или base64 DER SubjectPublicKeyInfo);
     *   пустой/blank → [RemoteConfigRefreshResult.Skipped] без сети.
     * @param url только `https://`; невалидный/небезопасный → Skipped без сети.
     * @param fetch инжектируемый загрузчик (тесты); по умолчанию OkHttp.
     */
    suspend fun refresh(
        publicKey: String,
        appVersionCode: Int,
        url: String = BuildConfig.REMOTE_CONFIG_URL,
        fetch: suspend (String) -> String? = { defaultFetch(it) }
    ): RemoteConfigRefreshResult {
        if (publicKey.isBlank()) {
            return RemoteConfigRefreshResult.Skipped("no public key")
        }
        if (url.isBlank()) {
            return RemoteConfigRefreshResult.Skipped("no url")
        }
        if (!isValidHttpsUrl(url)) {
            return RemoteConfigRefreshResult.Skipped("invalid url")
        }

        val body: String? = try {
            fetch(url)
        } catch (e: BodyTooLargeException) {
            return RemoteConfigRefreshResult.Failed("too large")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KLog.w(TAG, "fetch failed: ${e.javaClass.simpleName}")
            return RemoteConfigRefreshResult.Failed("fetch failed")
        }
        if (body.isNullOrEmpty()) {
            KLog.w(TAG, "fetch failed: empty body")
            return RemoteConfigRefreshResult.Failed("fetch failed")
        }
        if (body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
            return RemoteConfigRefreshResult.Failed("too large")
        }

        return when (
            val result = RemoteConfigStore.applySignedWithKey(
                envelopeJson = body,
                publicKey = publicKey,
                nowMs = System.currentTimeMillis(),
                appVersionCode = appVersionCode
            )
        ) {
            is RemoteConfigApplyResult.Applied -> RemoteConfigRefreshResult.Applied(
                generation = result.config.generation,
                persisted = result.persisted,
                disabledCount = result.config.disabledSources.size,
                overrideKeys = result.config.endpointOverrides.size
            )

            is RemoteConfigApplyResult.Rejected -> {
                KLog.w(TAG, "rejected: ${result.reason}")
                RemoteConfigRefreshResult.Failed(result.reason)
            }
        }
    }

    /**
     * Запускает [refresh] в фоне на IO с конфигурацией из BuildConfig. При пустом
     * ключе или URL — no-op без сети (возвращает `null`). Ошибки/исключения
     * логируются коротко и не роняют приложение.
     */
    fun refreshInBackground(
        scope: CoroutineScope,
        publicKey: String = BuildConfig.REMOTE_CONFIG_PUBLIC_KEY,
        appVersionCode: Int = BuildConfig.VERSION_CODE,
        url: String = BuildConfig.REMOTE_CONFIG_URL
    ): Job? {
        if (publicKey.isBlank() || url.isBlank()) return null
        return scope.launch(Dispatchers.IO) {
            try {
                when (
                    val result = refresh(
                        publicKey = publicKey,
                        appVersionCode = appVersionCode,
                        url = url
                    )
                ) {
                    is RemoteConfigRefreshResult.Applied -> KLog.i(
                        TAG,
                        "applied generation=${result.generation} persisted=${result.persisted} " +
                            "disabled=${result.disabledCount} overrides=${result.overrideKeys}"
                    )

                    is RemoteConfigRefreshResult.Skipped ->
                        KLog.i(TAG, "skipped: ${result.reason}")

                    is RemoteConfigRefreshResult.Failed ->
                        KLog.w(TAG, "failed: ${result.reason}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KLog.w(TAG, "refresh error: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun isValidHttpsUrl(url: String): Boolean {
        if (url.isEmpty() || url.length > MAX_URL_LENGTH) return false
        if (url != url.trim()) return false
        if (url.any { it.isWhitespace() || it.isISOControl() }) return false
        if (!url.startsWith("https://", ignoreCase = true)) return false
        val parsed = runCatching { url.toHttpUrlOrNull() }.getOrNull() ?: return false
        if (!parsed.isHttps) return false
        if (parsed.host.isEmpty()) return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        return true
    }

    private suspend fun defaultFetch(url: String): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Kinoshka/${BuildConfig.VERSION_NAME}")
            .header("Cache-Control", "no-cache")
            .build()
        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    KLog.w(TAG, "http ${response.code}")
                    return@withContext null
                }
                val body = response.body
                val contentLength = body.contentLength()
                if (contentLength > MAX_BODY_BYTES.toLong()) {
                    throw BodyTooLargeException()
                }
                val bytes = body.byteStream().use { input ->
                    readBounded(input, MAX_BODY_BYTES) ?: throw BodyTooLargeException()
                }
                if (bytes.isEmpty()) return@withContext null
                String(bytes, Charsets.UTF_8)
            }
        } catch (e: BodyTooLargeException) {
            throw e
        } catch (e: Exception) {
            KLog.w(TAG, "fetch error: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

/** Внутренний сигнал превышения лимита тела из defaultFetch (не для инжектируемого fetch). */
private class BodyTooLargeException : Exception()
