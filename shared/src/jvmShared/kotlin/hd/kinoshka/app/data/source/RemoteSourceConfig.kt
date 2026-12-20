package hd.kinoshka.app.data.source

import hd.kinoshka.app.util.log.KLog
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.math.BigInteger
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale

/**
 * Подписанная удалённая конфигурация источников (ограниченный эксперимент).
 *
 * Схема намеренно декларативная: только whitelisted-поля, никакого исполняемого кода,
 * шаблонов или произвольных URL. Все неизвестные ключи, неверные типы и значения
 * отклоняются целиком (конфиг применяется атомарно или не применяется вовсе).
 *
 * @property schemaVersion обязателен и равен [RemoteConfigVerifier.CURRENT_SCHEMA_VERSION].
 * @property generation монотонно растущий номер (анти-rollback, > 0).
 * @property issuedAtMs время выпуска (мс UTC), не в далёком будущем.
 * @property expiresAtMs опциональный срок действия (мс UTC); `nowMs > expiresAtMs` → отказ.
 * @property minAppVersionCode опциональный минимальный versionCode приложения.
 * @property disabledSources канонические id встроенных источников ([SourceRegistry]).
 * @property endpointOverrides whitelisted-ключи [SourceEndpointConfig] → нормализованный
 *   `https://` base URL с завершающим `/`.
 * @property healthTimeoutMs опциональный таймаут health-проверки 5_000..60_000 мс.
 */
data class RemoteSourceConfig(
    val schemaVersion: Int = 1,
    val generation: Long,
    val issuedAtMs: Long,
    val expiresAtMs: Long? = null,
    val minAppVersionCode: Int? = null,
    val disabledSources: Set<String> = emptySet(),
    val endpointOverrides: Map<String, String> = emptyMap(),
    val healthTimeoutMs: Long? = null
) {
    companion object {
        /** Built-in defaults: конфиг не применён (generation = 0). */
        val BUILT_IN_DEFAULTS: RemoteSourceConfig = RemoteSourceConfig(
            schemaVersion = RemoteConfigVerifier.CURRENT_SCHEMA_VERSION,
            generation = 0L,
            issuedAtMs = 0L
        )
    }
}

/** Результат проверки подписи и схемы payload. */
sealed class RemoteConfigResult {
    data class Valid(val config: RemoteSourceConfig) : RemoteConfigResult()
    data class Rejected(val reason: String) : RemoteConfigResult()
}

/** Результат применения envelope в [RemoteConfigStore]. */
sealed class RemoteConfigApplyResult {
    data class Applied(
        val config: RemoteSourceConfig,
        val persisted: Boolean = false
    ) : RemoteConfigApplyResult()

    data class Rejected(val reason: String) : RemoteConfigApplyResult()
}

/**
 * Проверка подписи и строгой схемы удалённой конфигурации.
 *
 * Формат payload — JSON-объект (UTF-8), подпись `SHA256withECDSA` (DER) в base64
 * над точными UTF-8 байтами строки payload. Публичный ключ — EC P-256 в PEM
 * (`-----BEGIN PUBLIC KEY-----`) или base64 DER X.509 SubjectPublicKeyInfo.
 *
 * Причины отказа ([RemoteConfigResult.Rejected.reason]) — короткие технические
 * коды без сырого payload и URL.
 */
object RemoteConfigVerifier {
    const val CURRENT_SCHEMA_VERSION = 1

    /** Максимальный размер payload (UTF-8 байты). */
    const val MAX_PAYLOAD_BYTES = 64 * 1024

    const val MAX_DISABLED_SOURCES = 32
    const val MAX_ENDPOINT_OVERRIDES = 8
    const val MIN_HEALTH_TIMEOUT_MS = 5_000L
    const val MAX_HEALTH_TIMEOUT_MS = 60_000L
    const val MAX_FUTURE_SKEW_MS = 5 * 60 * 1000L
    const val MAX_ENDPOINT_URL_LENGTH = 200
    const val MAX_SIGNATURE_BASE64_CHARS = 1024

    private val ALLOWED_KEYS: Set<String> = setOf(
        "schemaVersion",
        "generation",
        "issuedAtMs",
        "expiresAtMs",
        "minAppVersionCode",
        "disabledSources",
        "endpointOverrides",
        "healthTimeoutMs"
    )

    /** Встроенные id реестра, включая legacy VEOVEO; custom-источники запрещены. */
    private val BUILT_IN_SOURCE_IDS: Set<String> =
        SourceRegistry.builtInDescriptors().map { it.id }.toSet()

    private val P256_P = BigInteger(
        "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff",
        16
    )
    private val P256_ORDER = BigInteger(
        "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551",
        16
    )

    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val DOMAIN_REGEX = Regex(
        "^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$"
    )

    /**
     * Проверяет подпись, затем строгую схему payload.
     *
     * @param currentGeneration если задано и `config.generation <= currentGeneration` →
     *   отказ `stale generation` (анти-rollback).
     */
    fun verifySignedConfig(
        payloadJson: String,
        signatureBase64: String,
        publicKeyPemOrDer: String,
        nowMs: Long,
        appVersionCode: Int,
        currentGeneration: Long? = null
    ): RemoteConfigResult {
        if (payloadJson.isEmpty()) return RemoteConfigResult.Rejected("empty payload")
        if (payloadJson.length > MAX_PAYLOAD_BYTES) {
            return RemoteConfigResult.Rejected("payload too large")
        }
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        if (payloadBytes.size > MAX_PAYLOAD_BYTES) {
            return RemoteConfigResult.Rejected("payload too large")
        }

        val publicKey = when (val parsed = parsePublicKey(publicKeyPemOrDer)) {
            is KeyParse.Ok -> parsed.key
            is KeyParse.Error -> return RemoteConfigResult.Rejected(parsed.reason)
        }

        if (signatureBase64.isBlank() || signatureBase64.length > MAX_SIGNATURE_BASE64_CHARS) {
            return RemoteConfigResult.Rejected("bad signature")
        }
        val signatureBytes = try {
            Base64.getDecoder().decode(signatureBase64.trim())
        } catch (_: IllegalArgumentException) {
            return RemoteConfigResult.Rejected("bad signature")
        }
        if (signatureBytes.isEmpty()) return RemoteConfigResult.Rejected("bad signature")

        val signatureOk = try {
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(payloadBytes)
            verifier.verify(signatureBytes)
        } catch (_: Exception) {
            false
        }
        if (!signatureOk) return RemoteConfigResult.Rejected("bad signature")

        if (jsonDepthExceeds(payloadJson, MAX_JSON_DEPTH)) {
            return RemoteConfigResult.Rejected("malformed payload")
        }
        val root = parseJsonObject(payloadJson)
            ?: return RemoteConfigResult.Rejected("malformed payload")
        return validatePayload(root, nowMs, appVersionCode, currentGeneration)
    }

    /**
     * Собирает envelope `{"payload":"<json string>","signature":"<base64>"}`.
     * Только упаковка; подпись считается отдельно (signer/тесты).
     */
    fun buildEnvelope(payloadJson: String, signatureBase64: String): String =
        JSONObject()
            .put("payload", payloadJson)
            .put("signature", signatureBase64)
            .toString()

    private fun validatePayload(
        root: JSONObject,
        nowMs: Long,
        appVersionCode: Int,
        currentGeneration: Long?
    ): RemoteConfigResult {
        val keys = root.keys()
        while (keys.hasNext()) {
            if (keys.next() !in ALLOWED_KEYS) return RemoteConfigResult.Rejected("unknown key")
        }

        val schemaVersion = when (val v = root.opt("schemaVersion")) {
            null -> return RemoteConfigResult.Rejected("missing schemaVersion")
            else -> asIntegralLong(v)
                ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
                ?.toInt()
                ?: return RemoteConfigResult.Rejected("invalid schemaVersion")
        }
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            return RemoteConfigResult.Rejected("unsupported schemaVersion")
        }

        if (!root.has("generation")) return RemoteConfigResult.Rejected("missing generation")
        val generation = asIntegralLong(root.opt("generation"))
            ?: return RemoteConfigResult.Rejected("invalid generation")
        if (generation <= 0L) return RemoteConfigResult.Rejected("invalid generation")

        if (!root.has("issuedAtMs")) return RemoteConfigResult.Rejected("missing issuedAtMs")
        val issuedAtMs = asIntegralLong(root.opt("issuedAtMs"))
            ?: return RemoteConfigResult.Rejected("invalid issuedAtMs")
        if (issuedAtMs <= 0L) return RemoteConfigResult.Rejected("invalid issuedAtMs")
        if (issuedAtMs > nowMs + MAX_FUTURE_SKEW_MS) {
            return RemoteConfigResult.Rejected("issuedAtMs in future")
        }

        var expiresAtMs: Long? = null
        if (root.has("expiresAtMs")) {
            val value = asIntegralLong(root.opt("expiresAtMs"))
                ?: return RemoteConfigResult.Rejected("invalid expiresAtMs")
            if (value <= issuedAtMs) return RemoteConfigResult.Rejected("invalid expiresAtMs")
            if (nowMs > value) return RemoteConfigResult.Rejected("expired")
            expiresAtMs = value
        }

        var minAppVersionCode: Int? = null
        if (root.has("minAppVersionCode")) {
            val value = asIntegralLong(root.opt("minAppVersionCode"))
                ?.takeIf { it in 1..Int.MAX_VALUE }
                ?.toInt()
                ?: return RemoteConfigResult.Rejected("invalid minAppVersionCode")
            if (value > appVersionCode) {
                return RemoteConfigResult.Rejected("requires newer app version")
            }
            minAppVersionCode = value
        }

        val disabledSources = LinkedHashSet<String>()
        if (root.has("disabledSources")) {
            val arr = root.opt("disabledSources") as? JSONArray
                ?: return RemoteConfigResult.Rejected("invalid disabledSources")
            if (arr.length() > MAX_DISABLED_SOURCES) {
                return RemoteConfigResult.Rejected("too many disabledSources")
            }
            for (i in 0 until arr.length()) {
                val raw = arr.opt(i) as? String
                    ?: return RemoteConfigResult.Rejected("invalid disabledSources")
                val canonical = PlaybackSources.canonical(raw)
                if (canonical.isEmpty() || canonical !in BUILT_IN_SOURCE_IDS) {
                    return RemoteConfigResult.Rejected("unknown source id")
                }
                disabledSources += canonical
            }
        }

        val endpointOverrides = LinkedHashMap<String, String>()
        if (root.has("endpointOverrides")) {
            val obj = root.opt("endpointOverrides") as? JSONObject
                ?: return RemoteConfigResult.Rejected("invalid endpointOverrides")
            if (obj.length() > MAX_ENDPOINT_OVERRIDES) {
                return RemoteConfigResult.Rejected("too many endpointOverrides")
            }
            val iterator = obj.keys()
            while (iterator.hasNext()) {
                val key = iterator.next()
                if (key !in SourceEndpointConfig.ALLOWED_OVERRIDE_KEYS) {
                    return RemoteConfigResult.Rejected("unknown endpoint override key")
                }
                val rawUrl = obj.opt(key) as? String
                    ?: return RemoteConfigResult.Rejected("invalid endpoint override")
                val normalized = normalizeEndpointUrl(rawUrl)
                    ?: return RemoteConfigResult.Rejected("invalid endpoint override")
                endpointOverrides[key] = normalized
            }
        }

        var healthTimeoutMs: Long? = null
        if (root.has("healthTimeoutMs")) {
            val value = asIntegralLong(root.opt("healthTimeoutMs"))
                ?: return RemoteConfigResult.Rejected("invalid healthTimeoutMs")
            if (value < MIN_HEALTH_TIMEOUT_MS || value > MAX_HEALTH_TIMEOUT_MS) {
                return RemoteConfigResult.Rejected("healthTimeoutMs out of range")
            }
            healthTimeoutMs = value
        }

        if (currentGeneration != null && generation <= currentGeneration) {
            return RemoteConfigResult.Rejected("stale generation")
        }

        return RemoteConfigResult.Valid(
            RemoteSourceConfig(
                schemaVersion = schemaVersion,
                generation = generation,
                issuedAtMs = issuedAtMs,
                expiresAtMs = expiresAtMs,
                minAppVersionCode = minAppVersionCode,
                disabledSources = disabledSources,
                endpointOverrides = endpointOverrides,
                healthTimeoutMs = healthTimeoutMs
            )
        )
    }

    /**
     * Абсолютный `https://` base URL без userinfo/query/fragment, с доменным именем
     * (не IP-литерал), длиной <= 200; путь нормализуется с завершающим `/`.
     * Возвращает `null` для невалидного URL (без логирования самого URL).
     */
    private fun normalizeEndpointUrl(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_ENDPOINT_URL_LENGTH) return null
        if (raw != raw.trim()) return null
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null
        if (!raw.startsWith("https://", ignoreCase = true)) return null
        if (raw.contains('?') || raw.contains('#') || raw.contains('@')) return null

        val uri = runCatching { raw.toHttpUrlOrNull() }.getOrNull() ?: return null
        if (!uri.isHttps) return null
        if (uri.username.isNotEmpty() || uri.password.isNotEmpty()) return null
        if (uri.query != null || uri.fragment != null) return null

        val host = uri.host.lowercase(Locale.ROOT)
        if (!isValidHost(host)) return null

        val portPart = if (uri.port == 443) "" else ":${uri.port}"
        var path = uri.encodedPath
        if (!path.startsWith("/")) path = "/$path"
        if (!path.endsWith("/")) path = "$path/"

        val normalized = "https://$host$portPart$path"
        return normalized.takeIf { it.length <= MAX_ENDPOINT_URL_LENGTH }
    }

    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.contains(':')) return false // IPv6 literal
        if (IPV4_REGEX.matches(host)) return false
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) return false
        if (!DOMAIN_REGEX.matches(host)) return false
        val tld = host.substringAfterLast('.')
        return tld.isNotEmpty() && !tld.all { it.isDigit() }
    }

    private sealed class KeyParse {
        data class Ok(val key: PublicKey) : KeyParse()
        data class Error(val reason: String) : KeyParse()
    }

    private fun parsePublicKey(raw: String): KeyParse {
        if (raw.isBlank()) return KeyParse.Error("missing public key")
        val trimmed = raw.trim()
        val body = if (trimmed.contains("-----BEGIN PUBLIC KEY-----")) {
            val start = trimmed.indexOf("-----BEGIN PUBLIC KEY-----")
            val end = trimmed.indexOf("-----END PUBLIC KEY-----")
            if (end <= start) return KeyParse.Error("bad public key")
            trimmed.substring(start + "-----BEGIN PUBLIC KEY-----".length, end)
        } else if (trimmed.startsWith("-----BEGIN")) {
            return KeyParse.Error("bad public key")
        } else {
            trimmed
        }
        val cleaned = body.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return KeyParse.Error("bad public key")
        val der = try {
            Base64.getDecoder().decode(cleaned)
        } catch (_: IllegalArgumentException) {
            return KeyParse.Error("bad public key")
        }
        if (der.isEmpty() || der.size > 4096) return KeyParse.Error("bad public key")

        val key = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        } catch (_: Exception) {
            return KeyParse.Error("bad public key")
        }
        val ec = key as? ECPublicKey ?: return KeyParse.Error("bad public key")
        val params = ec.params
        val p = (params.curve.field as? ECFieldFp)?.p ?: return KeyParse.Error("bad public key")
        // Принимаем только P-256 (secp256r1): совпадение поля и порядка кривой.
        if (p != P256_P || params.order != P256_ORDER || params.cofactor != 1) {
            return KeyParse.Error("unsupported public key curve")
        }
        return KeyParse.Ok(key)
    }
}

/** Удобная обёртка над [RemoteConfigVerifier.verifySignedConfig]. */
fun verifySignedConfig(
    payloadJson: String,
    signatureBase64: String,
    publicKeyPemOrDer: String,
    nowMs: Long,
    appVersionCode: Int,
    currentGeneration: Long? = null
): RemoteConfigResult = RemoteConfigVerifier.verifySignedConfig(
    payloadJson = payloadJson,
    signatureBase64 = signatureBase64,
    publicKeyPemOrDer = publicKeyPemOrDer,
    nowMs = nowMs,
    appVersionCode = appVersionCode,
    currentGeneration = currentGeneration
)

/**
 * Хранилище last-known-good удалённой конфигурации.
 *
 * Envelope (файл кэша `remote-config.envelope.json` и вход [applySigned]) — строгий
 * JSON-объект ровно с двумя строковыми полями: `payload` (строка JSON-конфига, байты
 * которой подписаны) и `signature` (base64 DER ECDSA P-256 SHA-256). Объект в `payload`
 * не принимается.
 *
 * Состояние в памяти применяется атомарно только после успешной проверки подписи,
 * схемы и anti-rollback (`generation > текущей`). Кэш пишется через tmp + atomic move;
 * ошибка записи кэша логируется, но конфигурация в памяти остаётся применённой.
 * [rollbackToBuiltIns] сбрасывает и конфигурацию, и счётчик generation (0), поэтому
 * после явного отката можно применить подписанный конфиг с меньшей generation.
 */
object RemoteConfigStore {
    private const val TAG = "RemoteConfigStore"
    const val CACHE_FILE_NAME = "remote-config.envelope.json"
    const val MAX_ENVELOPE_BYTES = 128 * 1024

    private val ENVELOPE_KEYS: Set<String> = setOf("payload", "signature")

    @Volatile
    private var currentConfig: RemoteSourceConfig? = null

    @Volatile
    private var currentGeneration: Long = 0L

    @Volatile
    private var cacheDir: File? = null

    @Volatile
    private var publicKeyProvider: () -> String? = { null }

    @Volatile
    private var appVersionCodeProvider: () -> Int = { 0 }

    /**
     * Настраивает провайдеры публичного ключа (PEM/base64 DER) и versionCode приложения.
     * Без ключа (null/blank) применение отклоняется с причиной `missing public key`.
     */
    @Synchronized
    fun configureVerification(
        publicKeyProvider: () -> String?,
        appVersionCodeProvider: () -> Int
    ) {
        this.publicKeyProvider = publicKeyProvider
        this.appVersionCodeProvider = appVersionCodeProvider
    }

    /**
     * Запоминает каталог кэша и пытается загрузить last-known-good envelope.
     * Отсутствие файла/прав или невалидный/истёкший кэш не роняют приложение:
     * остаются built-in defaults. Кэш не перезаписывается при загрузке.
     */
    @Synchronized
    fun init(cacheDir: File?) {
        this.cacheDir = cacheDir
        val dir = cacheDir ?: return
        val file = File(dir, CACHE_FILE_NAME)
        if (!file.isFile) return

        val envelope = runCatching {
            if (file.length() > MAX_ENVELOPE_BYTES.toLong()) return@runCatching null
            file.readText(Charsets.UTF_8)
        }.onFailure {
            KLog.w(TAG, "cache read failed: ${it.javaClass.simpleName}")
        }.getOrNull()
        if (envelope.isNullOrEmpty()) {
            KLog.w(TAG, "cache ignored: unreadable, empty or too large")
            return
        }

        when (
            val result = applyEnvelopeLocked(
                envelopeJson = envelope,
                nowMs = System.currentTimeMillis(),
                appVersionCode = appVersionCodeProvider(),
                persist = false
            )
        ) {
            is RemoteConfigApplyResult.Applied ->
                KLog.i(TAG, "cache loaded generation=${result.config.generation}")
            is RemoteConfigApplyResult.Rejected ->
                KLog.w(TAG, "cache rejected: ${result.reason}")
        }
    }

    /**
     * Проверяет и применяет подписанный envelope. Проверка и обновление состояния
     * сериализованы; при ошибке прежний last-known-good остаётся нетронутым.
     */
    @Synchronized
    fun applySigned(
        envelopeJson: String,
        nowMs: Long = System.currentTimeMillis(),
        appVersionCode: Int = appVersionCodeProvider()
    ): RemoteConfigApplyResult = applyEnvelopeLocked(
        envelopeJson = envelopeJson,
        nowMs = nowMs,
        appVersionCode = appVersionCode,
        persist = true
    )

    /**
     * То же, что [applySigned], но с явным публичным ключом (PEM или base64 DER) —
     * без чтения провайдера [configureVerification] и без изменения глобальной
     * конфигурации. Используется сетевым updater'ом, чтобы не мутировать store
     * ради передачи ключа.
     */
    @Synchronized
    fun applySignedWithKey(
        envelopeJson: String,
        publicKey: String,
        nowMs: Long = System.currentTimeMillis(),
        appVersionCode: Int = appVersionCodeProvider()
    ): RemoteConfigApplyResult = applyEnvelopeLocked(
        envelopeJson = envelopeJson,
        nowMs = nowMs,
        appVersionCode = appVersionCode,
        persist = true,
        publicKeyOverride = publicKey
    )

    /** Текущая конфигурация; built-in defaults, если подписанный конфиг не применён. */
    fun current(): RemoteSourceConfig = currentConfig ?: RemoteSourceConfig.BUILT_IN_DEFAULTS

    /** Текущая конфигурация или `null` (built-in defaults). */
    fun currentOrNull(): RemoteSourceConfig? = currentConfig

    /** Текущая generation (0, если конфиг не применён). */
    fun generation(): Long = currentGeneration

    /** `true`, если канонический id встроенного источника отключён активным конфигом. */
    fun isSourceDisabled(id: String): Boolean {
        val canonical = PlaybackSources.canonical(id)
        if (canonical.isEmpty()) return false
        return currentConfig?.disabledSources?.contains(canonical) == true
    }

    /** Нормализованный override для whitelisted-ключа или `null`. */
    fun endpointOverride(key: String): String? =
        currentConfig?.endpointOverrides?.get(key)

    fun healthTimeoutMs(): Long? = currentConfig?.healthTimeoutMs

    /**
     * Безопасный диагностический снимок текущей конфигурации (JSON-объект строкой):
     * без подписи, payload, значений URL и токенов. 18+-источники в `disabledSources`
     * маскируются как `18+`; для `endpointOverrides` перечисляются только whitelisted-
     * ключи. Параметры `nowMs`/`config`/`cachePresent` позволяют тестировать
     * функцию без изменения состояния store. При отсутствии конфигурации
     * `active = false`, поля `null`/пустые массивы.
     */
    fun statusJson(
        nowMs: Long = System.currentTimeMillis(),
        config: RemoteSourceConfig? = currentConfig,
        cachePresent: Boolean = hasCacheFile()
    ): String {
        val disabledSources = JSONArray()
        config?.disabledSources?.forEach { sourceId ->
            disabledSources.put(if (SourceRegistry.isAdult(sourceId)) "18+" else sourceId)
        }
        val endpointOverrideKeys = JSONArray()
        config?.endpointOverrides?.keys?.sorted()?.forEach { endpointOverrideKeys.put(it) }
        val expiresAtMs = config?.expiresAtMs
        val expiresInMs: Any = if (expiresAtMs != null) {
            (expiresAtMs - nowMs).coerceAtLeast(0L)
        } else {
            JSONObject.NULL
        }
        return JSONObject().apply {
            put("active", config != null)
            put("generation", config?.generation ?: JSONObject.NULL)
            put("issuedAtMs", config?.issuedAtMs ?: JSONObject.NULL)
            put("expiresAtMs", expiresAtMs ?: JSONObject.NULL)
            put("minAppVersionCode", config?.minAppVersionCode ?: JSONObject.NULL)
            put("disabledSources", disabledSources)
            put("endpointOverrideKeys", endpointOverrideKeys)
            put("healthTimeoutMs", config?.healthTimeoutMs ?: JSONObject.NULL)
            put("expiresInMs", expiresInMs)
            put("hasCachedFile", cachePresent)
        }.toString()
    }

    private fun hasCacheFile(): Boolean {
        val dir = cacheDir ?: return false
        return File(dir, CACHE_FILE_NAME).isFile
    }

    /**
     * Явный откат к built-in defaults: сбрасывает конфигурацию и generation (анти-rollback
     * начинается заново с 0). При [clearCache] удаляет файл кэша и tmp-файл.
     */
    @Synchronized
    fun rollbackToBuiltIns(clearCache: Boolean = true) {
        currentConfig = null
        currentGeneration = 0L
        if (clearCache) {
            val dir = cacheDir
            if (dir != null) {
                runCatching {
                    File(dir, CACHE_FILE_NAME).takeIf { it.isFile }?.delete()
                    File(dir, "$CACHE_FILE_NAME.tmp").takeIf { it.isFile }?.delete()
                }.onFailure {
                    KLog.w(TAG, "cache clear failed: ${it.javaClass.simpleName}")
                }
            }
        }
        KLog.i(TAG, "rolled back to built-in defaults (clearCache=$clearCache)")
    }

    /**
     * Сброс только состояния в памяти (провайдеры, generation, текущий конфиг, каталог).
     * Файл кэша на диске не удаляется — используется для эмуляции перезапуска в тестах.
     */
    @Synchronized
    fun resetForTests() {
        currentConfig = null
        currentGeneration = 0L
        cacheDir = null
        publicKeyProvider = { null }
        appVersionCodeProvider = { 0 }
    }

    private fun applyEnvelopeLocked(
        envelopeJson: String,
        nowMs: Long,
        appVersionCode: Int,
        persist: Boolean,
        publicKeyOverride: String? = null
    ): RemoteConfigApplyResult {
        if (envelopeJson.isEmpty()) {
            return RemoteConfigApplyResult.Rejected("invalid envelope")
        }
        if (envelopeJson.length > MAX_ENVELOPE_BYTES) {
            return RemoteConfigApplyResult.Rejected("envelope too large")
        }
        if (envelopeJson.toByteArray(Charsets.UTF_8).size > MAX_ENVELOPE_BYTES) {
            return RemoteConfigApplyResult.Rejected("envelope too large")
        }
        if (jsonDepthExceeds(envelopeJson, MAX_JSON_DEPTH)) {
            return RemoteConfigApplyResult.Rejected("invalid envelope")
        }

        val publicKey = publicKeyOverride ?: publicKeyProvider()
        if (publicKey.isNullOrBlank()) {
            return RemoteConfigApplyResult.Rejected("missing public key")
        }

        val root = parseJsonObject(envelopeJson)
            ?: return RemoteConfigApplyResult.Rejected("invalid envelope")
        val keys = root.keys()
        while (keys.hasNext()) {
            if (keys.next() !in ENVELOPE_KEYS) {
                return RemoteConfigApplyResult.Rejected("unknown envelope key")
            }
        }
        val payload = root.opt("payload") as? String
            ?: return RemoteConfigApplyResult.Rejected("invalid envelope")
        val signature = root.opt("signature") as? String
            ?: return RemoteConfigApplyResult.Rejected("invalid envelope")
        if (payload.isEmpty()) {
            return RemoteConfigApplyResult.Rejected("empty payload")
        }

        val currentForVerify = currentGeneration.takeIf { it > 0L }
        return when (
            val result = RemoteConfigVerifier.verifySignedConfig(
                payloadJson = payload,
                signatureBase64 = signature,
                publicKeyPemOrDer = publicKey,
                nowMs = nowMs,
                appVersionCode = appVersionCode,
                currentGeneration = currentForVerify
            )
        ) {
            is RemoteConfigResult.Rejected ->
                RemoteConfigApplyResult.Rejected(result.reason)

            is RemoteConfigResult.Valid -> {
                val config = result.config
                if (config.generation <= currentGeneration) {
                    return RemoteConfigApplyResult.Rejected("stale generation")
                }
                currentConfig = config
                currentGeneration = config.generation
                val persisted = if (persist) writeCache(envelopeJson) else false
                KLog.i(TAG, "applied generation=${config.generation} persisted=$persisted")
                RemoteConfigApplyResult.Applied(config, persisted)
            }
        }
    }

    private fun writeCache(envelopeJson: String): Boolean {
        val dir = cacheDir ?: return false
        if (envelopeJson.toByteArray(Charsets.UTF_8).size > MAX_ENVELOPE_BYTES) return false
        val tmp = File(dir, "$CACHE_FILE_NAME.tmp")
        return runCatching {
            dir.mkdirs()
            tmp.writeText(envelopeJson, Charsets.UTF_8)
            val target = File(dir, CACHE_FILE_NAME)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            true
        }.onFailure {
            KLog.w(TAG, "cache write failed: ${it.javaClass.simpleName}")
            runCatching { tmp.delete() }
        }.getOrDefault(false)
    }
}

private const val MAX_JSON_DEPTH = 4

private fun parseJsonObject(json: String): JSONObject? = try {
    val tokener = JSONTokener(json)
    val value = tokener.nextValue()
    if (value !is JSONObject) {
        null
    } else {
        val trailing = tokener.nextClean()
        if (trailing != '\u0000') null else value
    }
} catch (_: Exception) {
    null
}

/**
 * Предварительная проверка глубины JSON (вне строк) — защита от stack overflow
 * на рекурсивном парсере org.json. Для схемы достаточно глубины 2.
 */
private fun jsonDepthExceeds(json: String, maxDepth: Int): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in json) {
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
        } else {
            when (c) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > maxDepth) return true
                }
                '}', ']' -> if (depth > 0) depth--
            }
        }
    }
    return false
}

/** Строгая проверка целочисленных JSON-значений (без строк/дробных). */
private fun asIntegralLong(value: Any?): Long? = when (value) {
    is Int -> value.toLong()
    is Long -> value
    is Short -> value.toLong()
    is Byte -> value.toLong()
    else -> null
}
