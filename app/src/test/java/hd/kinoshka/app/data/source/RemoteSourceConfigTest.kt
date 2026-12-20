package hd.kinoshka.app.data.source

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class RemoteSourceConfigTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun resetStore() {
        RemoteConfigStore.resetForTests()
    }

    @After
    fun cleanupStore() {
        RemoteConfigStore.resetForTests()
    }

    // ---- helpers ----

    private companion object {
        const val APP_VERSION_CODE = 106

        val keyPair: KeyPair by lazy { generateP256() }
        val otherKeyPair: KeyPair by lazy { generateP256() }

        val publicKeyPem: String by lazy { toPem(keyPair) }
        val publicKeyDerBase64: String by lazy {
            Base64.getEncoder().encodeToString(keyPair.public.encoded)
        }

        fun generateP256(): KeyPair =
            KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()

        fun toPem(pair: KeyPair): String {
            val encoded = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
                .encodeToString(pair.public.encoded)
            return "-----BEGIN PUBLIC KEY-----\n$encoded\n-----END PUBLIC KEY-----\n"
        }

        fun sign(payloadJson: String, privateKey: PrivateKey = keyPair.private): String {
            val signature = Signature.getInstance("SHA256withECDSA").apply {
                initSign(privateKey)
                update(payloadJson.toByteArray(Charsets.UTF_8))
            }
            return Base64.getEncoder().encodeToString(signature.sign())
        }

        fun envelope(payloadJson: String, privateKey: PrivateKey = keyPair.private): String =
            RemoteConfigVerifier.buildEnvelope(payloadJson, sign(payloadJson, privateKey))

        fun payloadJson(
            schemaVersion: Any? = 1,
            generation: Any? = 2L,
            issuedAtMs: Any? = System.currentTimeMillis() - 60_000L,
            expiresAtMs: Any? = System.currentTimeMillis() + 86_400_000L,
            minAppVersionCode: Any? = null,
            disabledSources: Any? = null,
            endpointOverrides: Any? = null,
            healthTimeoutMs: Any? = null,
            extra: Map<String, Any?> = emptyMap()
        ): String {
            val obj = JSONObject()
            if (schemaVersion != null) obj.put("schemaVersion", schemaVersion)
            if (generation != null) obj.put("generation", generation)
            if (issuedAtMs != null) obj.put("issuedAtMs", issuedAtMs)
            if (expiresAtMs != null) obj.put("expiresAtMs", expiresAtMs)
            if (minAppVersionCode != null) obj.put("minAppVersionCode", minAppVersionCode)
            if (disabledSources != null) obj.put("disabledSources", disabledSources)
            if (endpointOverrides != null) obj.put("endpointOverrides", endpointOverrides)
            if (healthTimeoutMs != null) obj.put("healthTimeoutMs", healthTimeoutMs)
            for ((key, value) in extra) obj.put(key, value)
            return obj.toString()
        }

        fun rejectReason(
            payload: String,
            nowMs: Long = System.currentTimeMillis(),
            appVersionCode: Int = APP_VERSION_CODE,
            currentGeneration: Long? = null,
            publicKey: String = publicKeyPem,
            signature: String = sign(payload)
        ): String {
            val result = RemoteConfigVerifier.verifySignedConfig(
                payloadJson = payload,
                signatureBase64 = signature,
                publicKeyPemOrDer = publicKey,
                nowMs = nowMs,
                appVersionCode = appVersionCode,
                currentGeneration = currentGeneration
            )
            assertTrue("expected rejection, got $result", result is RemoteConfigResult.Rejected)
            return (result as RemoteConfigResult.Rejected).reason
        }
    }

    private fun configureStore(
        key: String? = publicKeyPem,
        versionCode: Int = APP_VERSION_CODE
    ) {
        RemoteConfigStore.configureVerification(
            publicKeyProvider = { key },
            appVersionCodeProvider = { versionCode }
        )
    }

    // ---- verifier: happy path ----

    @Test
    fun `valid signed payload parses all fields`() {
        val now = System.currentTimeMillis()
        val payload = payloadJson(
            generation = 7L,
            issuedAtMs = now - 60_000L,
            expiresAtMs = now + 3_600_000L,
            minAppVersionCode = 100,
            disabledSources = JSONArray().put("kodik").put("VEOVEO").put("HENTAI_HENTFLIX"),
            endpointOverrides = JSONObject()
                .put("shikimori.api", "https://shiki-mirror.invalid/shiki")
                .put("shikimori.web", "https://web-mirror.invalid"),
            healthTimeoutMs = 15_000L
        )
        val result = verifySignedConfig(
            payloadJson = payload,
            signatureBase64 = sign(payload),
            publicKeyPemOrDer = publicKeyPem,
            nowMs = now,
            appVersionCode = APP_VERSION_CODE
        )
        assertTrue(result is RemoteConfigResult.Valid)
        val config = (result as RemoteConfigResult.Valid).config
        assertEquals(1, config.schemaVersion)
        assertEquals(7L, config.generation)
        assertEquals(now - 60_000L, config.issuedAtMs)
        assertEquals(now + 3_600_000L, config.expiresAtMs)
        assertEquals(100, config.minAppVersionCode)
        assertEquals(setOf("KODIK", "VEOVEO", "HENTAI_HENTFLIX"), config.disabledSources)
        assertEquals(
            "https://shiki-mirror.invalid/shiki/",
            config.endpointOverrides["shikimori.api"]
        )
        assertEquals("https://web-mirror.invalid/", config.endpointOverrides["shikimori.web"])
        assertEquals(15_000L, config.healthTimeoutMs)
    }

    @Test
    fun `minimal payload fills optional defaults and accepts DER public key`() {
        val now = System.currentTimeMillis()
        val payload = payloadJson(
            generation = 1L,
            issuedAtMs = now - 1_000L,
            expiresAtMs = null
        )
        val result = RemoteConfigVerifier.verifySignedConfig(
            payloadJson = payload,
            signatureBase64 = sign(payload),
            publicKeyPemOrDer = publicKeyDerBase64,
            nowMs = now,
            appVersionCode = APP_VERSION_CODE
        )
        assertTrue(result is RemoteConfigResult.Valid)
        val config = (result as RemoteConfigResult.Valid).config
        assertNull(config.expiresAtMs)
        assertNull(config.minAppVersionCode)
        assertTrue(config.disabledSources.isEmpty())
        assertTrue(config.endpointOverrides.isEmpty())
        assertNull(config.healthTimeoutMs)
    }

    @Test
    fun `min app version equal to current app version is accepted`() {
        val now = System.currentTimeMillis()
        val payload = payloadJson(
            issuedAtMs = now - 1_000L,
            minAppVersionCode = APP_VERSION_CODE
        )
        val result = verifySignedConfig(
            payloadJson = payload,
            signatureBase64 = sign(payload),
            publicKeyPemOrDer = publicKeyPem,
            nowMs = now,
            appVersionCode = APP_VERSION_CODE
        )
        assertTrue(result is RemoteConfigResult.Valid)
    }

    // ---- verifier: signature ----

    @Test
    fun `corrupted signature payload tampering and wrong key are rejected`() {
        val now = System.currentTimeMillis()
        val payload = payloadJson(issuedAtMs = now - 1_000L)
        val otherPayload = payloadJson(issuedAtMs = now - 1_000L, generation = 999L)
        val goodSignature = sign(payload)

        // Подпись от другого payload.
        assertEquals("bad signature", rejectReason(otherPayload, nowMs = now, signature = goodSignature))
        // Подпись чужим ключом.
        assertEquals("bad signature", rejectReason(payload, nowMs = now, signature = sign(payload, otherKeyPair.private)))
        // Чужой публичный ключ при валидной подписи.
        assertEquals("bad signature", rejectReason(payload, nowMs = now, publicKey = toPem(otherKeyPair)))
        // Битая base64 / пустая подпись.
        assertEquals("bad signature", rejectReason(payload, nowMs = now, signature = "!!!not-base64!!!"))
        assertEquals("bad signature", rejectReason(payload, nowMs = now, signature = ""))
        assertEquals("bad signature", rejectReason(payload, nowMs = now, signature = "AAAA"))
        // Битый/пустой ключ.
        assertEquals("missing public key", rejectReason(payload, nowMs = now, publicKey = ""))
        assertEquals("bad public key", rejectReason(payload, nowMs = now, publicKey = "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----"))
        assertEquals("bad public key", rejectReason(payload, nowMs = now, publicKey = "not a key"))
    }

    // ---- verifier: schema and value validation ----

    @Test
    fun `expired and invalid timestamps are rejected`() {
        val now = System.currentTimeMillis()
        val expired = payloadJson(
            issuedAtMs = now - 120_000L,
            expiresAtMs = now - 1L
        )
        assertEquals("expired", rejectReason(expired, nowMs = now))

        val badExpiry = payloadJson(
            issuedAtMs = now - 60_000L,
            expiresAtMs = now - 60_000L
        )
        assertEquals("invalid expiresAtMs", rejectReason(badExpiry, nowMs = now))

        val future = payloadJson(issuedAtMs = now + 6 * 60_000L, expiresAtMs = null)
        assertEquals("issuedAtMs in future", rejectReason(future, nowMs = now))

        val zeroGeneration = payloadJson(generation = 0L)
        assertEquals("invalid generation", rejectReason(zeroGeneration, nowMs = now))

        val stringGeneration = payloadJson(generation = "2")
        assertEquals("invalid generation", rejectReason(stringGeneration, nowMs = now))
    }

    @Test
    fun `schema version min app version and unknown keys are rejected`() {
        val now = System.currentTimeMillis()
        val v2 = payloadJson(schemaVersion = 2)
        assertEquals("unsupported schemaVersion", rejectReason(v2, nowMs = now))

        val v1String = payloadJson(schemaVersion = "1")
        assertEquals("invalid schemaVersion", rejectReason(v1String, nowMs = now))

        val missingSchema = payloadJson(schemaVersion = null)
        assertEquals("missing schemaVersion", rejectReason(missingSchema, nowMs = now))

        val futureApp = payloadJson(minAppVersionCode = APP_VERSION_CODE + 1)
        assertEquals("requires newer app version", rejectReason(futureApp, nowMs = now))

        val unknownKey = payloadJson(extra = mapOf("surprise" to true))
        assertEquals("unknown key", rejectReason(unknownKey, nowMs = now))

        val malformed = "not json at all"
        assertEquals("malformed payload", rejectReason(malformed, nowMs = now))

        val tooDeep = "{\"a\":{\"b\":{\"c\":{\"d\":{\"e\":1}}}}}"
        assertEquals("malformed payload", rejectReason(tooDeep, nowMs = now))
    }

    @Test
    fun `disabled sources accept only known built-in canonical ids`() {
        val now = System.currentTimeMillis()
        val unknown = payloadJson(disabledSources = JSONArray().put("NOPE"))
        assertEquals("unknown source id", rejectReason(unknown, nowMs = now))

        val custom = payloadJson(disabledSources = JSONArray().put("CUSTOM_FOO"))
        assertEquals("unknown source id", rejectReason(custom, nowMs = now))

        val blank = payloadJson(disabledSources = JSONArray().put("   "))
        assertEquals("unknown source id", rejectReason(blank, nowMs = now))

        val nonString = payloadJson(disabledSources = JSONArray().put(42))
        assertEquals("invalid disabledSources", rejectReason(nonString, nowMs = now))

        val tooMany = JSONArray()
        repeat(33) { tooMany.put("KODIK") }
        val tooManyPayload = payloadJson(disabledSources = tooMany)
        assertEquals("too many disabledSources", rejectReason(tooManyPayload, nowMs = now))
    }

    @Test
    fun `endpoint overrides are strictly validated`() {
        val now = System.currentTimeMillis()
        val badUrls = listOf(
            "http://mirror.invalid/",
            "https://127.0.0.1/",
            "https://[::1]/",
            "https://user:pass@mirror.invalid/",
            "https://mirror.invalid/path?token=1",
            "https://mirror.invalid/path#frag",
            "https://localhost/",
            "https://mirror/",
            "https://mirror.invalid/" + "a".repeat(200),
            "ftp://mirror.invalid/",
            " https://mirror.invalid/",
            "https://mirror.invalid/a b"
        )
        for (url in badUrls) {
            val payload = payloadJson(
                endpointOverrides = JSONObject().put(SourceEndpointConfig.SHIKIMORI_API, url)
            )
            assertEquals(
                "url=$url",
                "invalid endpoint override",
                rejectReason(payload, nowMs = now)
            )
        }

        val unknownKey = payloadJson(
            endpointOverrides = JSONObject().put("evil.endpoint", "https://mirror.invalid/")
        )
        assertEquals("unknown endpoint override key", rejectReason(unknownKey, nowMs = now))

        val tooMany = JSONObject()
        repeat(9) { tooMany.put("unknown$it", "https://mirror.invalid/") }
        val tooManyPayload = payloadJson(endpointOverrides = tooMany)
        assertEquals("too many endpointOverrides", rejectReason(tooManyPayload, nowMs = now))

        val nonString = payloadJson(
            endpointOverrides = JSONObject().put(SourceEndpointConfig.SHIKIMORI_API, 42)
        )
        assertEquals("invalid endpoint override", rejectReason(nonString, nowMs = now))
    }

    @Test
    fun `health timeout range and payload size limit are enforced`() {
        val now = System.currentTimeMillis()
        assertEquals(
            "healthTimeoutMs out of range",
            rejectReason(payloadJson(healthTimeoutMs = 4_999L), nowMs = now)
        )
        assertEquals(
            "healthTimeoutMs out of range",
            rejectReason(payloadJson(healthTimeoutMs = 60_001L), nowMs = now)
        )
        assertEquals(
            "invalid healthTimeoutMs",
            rejectReason(payloadJson(healthTimeoutMs = "15000"), nowMs = now)
        )
        val boundaryPayload = payloadJson(issuedAtMs = now - 1_000L, healthTimeoutMs = 5_000L)
        val boundary = verifySignedConfig(
            payloadJson = boundaryPayload,
            signatureBase64 = sign(boundaryPayload),
            publicKeyPemOrDer = publicKeyPem,
            nowMs = now,
            appVersionCode = APP_VERSION_CODE
        )
        assertTrue(boundary is RemoteConfigResult.Valid)
        assertEquals(5_000L, (boundary as RemoteConfigResult.Valid).config.healthTimeoutMs)
        assertEquals(
            "healthTimeoutMs out of range",
            rejectReason(payloadJson(healthTimeoutMs = 60_000L + 1L), nowMs = now)
        )

        val huge = payloadJson(issuedAtMs = now - 1_000L) + " ".repeat(65 * 1024)
        assertEquals("payload too large", rejectReason(huge, nowMs = now))
    }

    @Test
    fun `stale generation is rejected and newer generation passes`() {
        val now = System.currentTimeMillis()
        val gen5 = payloadJson(generation = 5L, issuedAtMs = now - 1_000L)
        assertEquals(
            "stale generation",
            rejectReason(gen5, nowMs = now, currentGeneration = 5L)
        )
        val gen4 = payloadJson(generation = 4L, issuedAtMs = now - 1_000L)
        assertEquals(
            "stale generation",
            rejectReason(gen4, nowMs = now, currentGeneration = 5L)
        )
        val gen6 = payloadJson(generation = 6L, issuedAtMs = now - 1_000L)
        val result = verifySignedConfig(
            payloadJson = gen6,
            signatureBase64 = sign(gen6),
            publicKeyPemOrDer = publicKeyPem,
            nowMs = now,
            appVersionCode = APP_VERSION_CODE,
            currentGeneration = 5L
        )
        assertTrue(result is RemoteConfigResult.Valid)
    }

    // ---- store: apply, last-known-good, cache, rollback ----

    @Test
    fun `store applies config and endpoint override reaches consumer`() {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("apply")
        configureStore()
        RemoteConfigStore.init(dir)

        assertEquals(
            SourceEndpointConfig.DEFAULT_SHIKIMORI_BASE_URL,
            SourceEndpointConfig.shikimoriApiBaseUrl()
        )
        assertEquals(
            SourceEndpointConfig.DEFAULT_SHIKIMORI_BASE_URL,
            SourceEndpointConfig.shikimoriWebBaseUrl()
        )
        assertEquals(
            SourceEndpointConfig.DEFAULT_SHIKIMORI_BASE_URL,
            ShikimoriVideoApi.REFERER
        )

        val payload = payloadJson(
            generation = 3L,
            issuedAtMs = now - 1_000L,
            expiresAtMs = now + 3_600_000L,
            disabledSources = JSONArray().put("KODIK").put("HENTAI_HENTFLIX"),
            endpointOverrides = JSONObject()
                .put("shikimori.api", "https://mirror.invalid/shiki")
                .put("shikimori.web", "https://web-mirror.invalid"),
            healthTimeoutMs = 12_000L
        )
        val result = RemoteConfigStore.applySigned(
            envelopeJson = envelope(payload),
            nowMs = now,
            appVersionCode = APP_VERSION_CODE
        )
        assertTrue(result is RemoteConfigApplyResult.Applied)
        assertTrue((result as RemoteConfigApplyResult.Applied).persisted)

        assertNotNull(RemoteConfigStore.currentOrNull())
        assertEquals(3L, RemoteConfigStore.current().generation)
        assertEquals(12_000L, RemoteConfigStore.healthTimeoutMs())
        assertEquals(
            "https://mirror.invalid/shiki/",
            SourceEndpointConfig.shikimoriApiBaseUrl()
        )
        assertEquals(
            "https://web-mirror.invalid/",
            SourceEndpointConfig.shikimoriWebBaseUrl()
        )
        assertEquals("https://web-mirror.invalid/", ShikimoriVideoApi.REFERER)

        RemoteConfigStore.rollbackToBuiltIns()
        assertNull(RemoteConfigStore.currentOrNull())
        assertEquals(0L, RemoteConfigStore.current().generation)
        assertEquals(
            SourceEndpointConfig.DEFAULT_SHIKIMORI_BASE_URL,
            SourceEndpointConfig.shikimoriApiBaseUrl()
        )
        assertEquals(
            SourceEndpointConfig.DEFAULT_SHIKIMORI_BASE_URL,
            ShikimoriVideoApi.REFERER
        )
        assertFalse(File(dir, RemoteConfigStore.CACHE_FILE_NAME).exists())
    }

    @Test
    fun `store keeps last known good on invalid apply and anti rollback`() {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("lkg")
        configureStore()
        RemoteConfigStore.init(dir)

        val gen5Payload = payloadJson(
            generation = 5L,
            issuedAtMs = now - 1_000L,
            disabledSources = JSONArray().put("KODIK")
        )
        val first = RemoteConfigStore.applySigned(envelope(gen5Payload), now, APP_VERSION_CODE)
        assertTrue(first is RemoteConfigApplyResult.Applied)
        val applied5 = RemoteConfigStore.currentOrNull()!!

        // Битый payload (подпись не совпадает) не затирает last-known-good.
        val broken = RemoteConfigStore.applySigned(
            RemoteConfigVerifier.buildEnvelope(
                payloadJson(generation = 6L, issuedAtMs = now - 1_000L),
                sign(gen5Payload)
            ),
            now,
            APP_VERSION_CODE
        )
        assertTrue(broken is RemoteConfigApplyResult.Rejected)
        assertEquals("bad signature", (broken as RemoteConfigApplyResult.Rejected).reason)
        assertEquals(applied5, RemoteConfigStore.currentOrNull())

        // Анти-rollback: та же или меньшая generation отклоняется.
        val same = RemoteConfigStore.applySigned(envelope(gen5Payload), now, APP_VERSION_CODE)
        assertTrue(same is RemoteConfigApplyResult.Rejected)
        assertEquals("stale generation", (same as RemoteConfigApplyResult.Rejected).reason)

        val olderPayload = payloadJson(generation = 4L, issuedAtMs = now - 1_000L)
        val older = RemoteConfigStore.applySigned(envelope(olderPayload), now, APP_VERSION_CODE)
        assertTrue(older is RemoteConfigApplyResult.Rejected)
        assertEquals("stale generation", (older as RemoteConfigApplyResult.Rejected).reason)
        assertEquals(applied5, RemoteConfigStore.currentOrNull())
        assertTrue(RemoteConfigStore.isSourceDisabled("KODIK"))

        // Следующая generation применяется и перезаписывает кэш.
        val gen6Payload = payloadJson(
            generation = 6L,
            issuedAtMs = now - 1_000L,
            disabledSources = JSONArray().put("SHIKIMORI")
        )
        val next = RemoteConfigStore.applySigned(envelope(gen6Payload), now, APP_VERSION_CODE)
        assertTrue(next is RemoteConfigApplyResult.Applied)
        assertEquals(6L, RemoteConfigStore.current().generation)
        assertFalse(RemoteConfigStore.isSourceDisabled("KODIK"))
        assertTrue(RemoteConfigStore.isSourceDisabled("SHIKIMORI"))
        val cacheText = File(dir, RemoteConfigStore.CACHE_FILE_NAME).readText(Charsets.UTF_8)
        assertEquals(gen6Payload, JSONObject(cacheText).getString("payload"))
    }

    @Test
    fun `cache survives restart and is reloaded by init`() {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("restart")
        configureStore()
        RemoteConfigStore.init(dir)

        val payload = payloadJson(
            generation = 9L,
            issuedAtMs = now - 1_000L,
            expiresAtMs = now + 3_600_000L,
            disabledSources = JSONArray().put("KODIK"),
            endpointOverrides = JSONObject().put("shikimori.api", "https://mirror.invalid/"),
            healthTimeoutMs = 20_000L
        )
        val applied = RemoteConfigStore.applySigned(envelope(payload), now, APP_VERSION_CODE)
        assertTrue(applied is RemoteConfigApplyResult.Applied)
        val cacheFile = File(dir, RemoteConfigStore.CACHE_FILE_NAME)
        assertTrue(cacheFile.isFile)

        // Эмуляция перезапуска: память и провайдеры сброшены, файл на месте.
        RemoteConfigStore.resetForTests()
        assertNull(RemoteConfigStore.currentOrNull())
        assertTrue(cacheFile.isFile)

        configureStore()
        RemoteConfigStore.init(dir)
        val loaded = RemoteConfigStore.currentOrNull()
        assertNotNull(loaded)
        assertEquals(9L, loaded!!.generation)
        assertEquals(setOf("KODIK"), loaded.disabledSources)
        assertEquals(setOf("KODIK"), RemoteConfigStore.current().disabledSources)
        assertEquals(
            "https://mirror.invalid/",
            SourceEndpointConfig.shikimoriApiBaseUrl()
        )
        assertEquals(20_000L, RemoteConfigStore.healthTimeoutMs())
        assertTrue(RemoteConfigStore.isSourceDisabled("KODIK"))
    }

    @Test
    fun `expired corrupt and foreign-key cache entries are not loaded`() {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("cache-reject")
        configureStore()
        RemoteConfigStore.init(dir)
        val cacheFile = File(dir, RemoteConfigStore.CACHE_FILE_NAME)

        // Истёкший, но валидно подписанный кэш.
        val expiredPayload = payloadJson(
            generation = 4L,
            issuedAtMs = now - 120_000L,
            expiresAtMs = now - 60_000L,
            disabledSources = JSONArray().put("KODIK")
        )
        cacheFile.writeText(envelope(expiredPayload), Charsets.UTF_8)
        RemoteConfigStore.resetForTests()
        configureStore()
        RemoteConfigStore.init(dir)
        assertNull(RemoteConfigStore.currentOrNull())
        assertFalse(RemoteConfigStore.isSourceDisabled("KODIK"))
        // После истёкшего кэша generation начинается заново.
        val freshPayload = payloadJson(generation = 1L, issuedAtMs = now - 1_000L)
        val fresh = RemoteConfigStore.applySigned(envelope(freshPayload), now, APP_VERSION_CODE)
        assertTrue(fresh is RemoteConfigApplyResult.Applied)

        // Мусор в кэше.
        cacheFile.writeText("{not valid json", Charsets.UTF_8)
        RemoteConfigStore.resetForTests()
        configureStore()
        RemoteConfigStore.init(dir)
        assertNull(RemoteConfigStore.currentOrNull())

        // Валидный envelope, подписанный чужим ключом.
        val foreignPayload = payloadJson(generation = 7L, issuedAtMs = now - 1_000L)
        cacheFile.writeText(envelope(foreignPayload, otherKeyPair.private), Charsets.UTF_8)
        RemoteConfigStore.resetForTests()
        configureStore()
        RemoteConfigStore.init(dir)
        assertNull(RemoteConfigStore.currentOrNull())

        // Нет файла — тихо остаёмся на built-in defaults.
        cacheFile.delete()
        RemoteConfigStore.resetForTests()
        configureStore()
        RemoteConfigStore.init(dir)
        assertNull(RemoteConfigStore.currentOrNull())
    }

    @Test
    fun `apply without configured key is rejected and init does not throw`() {
        val dir = tempFolder.newFolder("nokey")
        RemoteConfigStore.resetForTests()
        RemoteConfigStore.init(dir)
        assertNull(RemoteConfigStore.currentOrNull())

        val payload = payloadJson(generation = 1L)
        val result = RemoteConfigStore.applySigned(
            envelopeJson = envelope(payload),
            nowMs = System.currentTimeMillis(),
            appVersionCode = APP_VERSION_CODE
        )
        assertTrue(result is RemoteConfigApplyResult.Rejected)
        assertEquals("missing public key", (result as RemoteConfigApplyResult.Rejected).reason)
        assertNull(RemoteConfigStore.currentOrNull())

        // init с null-каталогом не падает.
        RemoteConfigStore.init(null)
        assertNull(RemoteConfigStore.currentOrNull())
    }

    @Test
    fun `rollback resets generation so explicit lower generation can be applied`() {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("rollback")
        configureStore()
        RemoteConfigStore.init(dir)

        val gen5 = payloadJson(generation = 5L, issuedAtMs = now - 1_000L)
        assertTrue(
            RemoteConfigStore.applySigned(envelope(gen5), now, APP_VERSION_CODE)
                is RemoteConfigApplyResult.Applied
        )
        assertEquals(5L, RemoteConfigStore.generation())

        RemoteConfigStore.rollbackToBuiltIns(clearCache = false)
        assertNull(RemoteConfigStore.currentOrNull())
        assertEquals(0L, RemoteConfigStore.generation())
        assertTrue(File(dir, RemoteConfigStore.CACHE_FILE_NAME).isFile)

        val gen1 = payloadJson(generation = 1L, issuedAtMs = now - 1_000L)
        val result = RemoteConfigStore.applySigned(envelope(gen1), now, APP_VERSION_CODE)
        assertTrue(result is RemoteConfigApplyResult.Applied)
        assertEquals(1L, RemoteConfigStore.current().generation)
    }

    @Test
    fun `envelope shape is strict`() {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("envelope")
        configureStore()
        RemoteConfigStore.init(dir)
        val payload = payloadJson(generation = 1L, issuedAtMs = now - 1_000L)

        // payload-объект вместо строки не принимается.
        val objectPayload = JSONObject()
            .put("payload", JSONObject(payload))
            .put("signature", sign(payload))
            .toString()
        val objResult = RemoteConfigStore.applySigned(objectPayload, now, APP_VERSION_CODE)
        assertTrue(objResult is RemoteConfigApplyResult.Rejected)
        assertEquals("invalid envelope", (objResult as RemoteConfigApplyResult.Rejected).reason)

        val unknownEnvelopeKey = JSONObject()
            .put("payload", payload)
            .put("signature", sign(payload))
            .put("extra", 1)
            .toString()
        val keyResult = RemoteConfigStore.applySigned(unknownEnvelopeKey, now, APP_VERSION_CODE)
        assertTrue(keyResult is RemoteConfigApplyResult.Rejected)
        assertEquals("unknown envelope key", (keyResult as RemoteConfigApplyResult.Rejected).reason)

        val hugeEnvelope = " ".repeat(RemoteConfigStore.MAX_ENVELOPE_BYTES + 1)
        val hugeResult = RemoteConfigStore.applySigned(hugeEnvelope, now, APP_VERSION_CODE)
        assertTrue(hugeResult is RemoteConfigApplyResult.Rejected)
        assertEquals("envelope too large", (hugeResult as RemoteConfigApplyResult.Rejected).reason)
    }

    // ---- store: source disabled semantics ----

    @Test
    fun `isSourceDisabled canonicalizes ids handles adult and unknown safely`() {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("disabled")
        configureStore()
        RemoteConfigStore.init(dir)

        assertFalse(RemoteConfigStore.isSourceDisabled("KODIK"))
        val payload = payloadJson(
            generation = 2L,
            issuedAtMs = now - 1_000L,
            disabledSources = JSONArray()
                .put("KODIK")
                .put("HENTAI_HENTFLIX")
                .put("VEOVEO")
        )
        assertTrue(
            RemoteConfigStore.applySigned(envelope(payload), now, APP_VERSION_CODE)
                is RemoteConfigApplyResult.Applied
        )
        assertTrue(RemoteConfigStore.isSourceDisabled("KODIK"))
        assertTrue(RemoteConfigStore.isSourceDisabled("kodik"))
        assertTrue(RemoteConfigStore.isSourceDisabled("  Kodik "))
        assertTrue(RemoteConfigStore.isSourceDisabled("HENTAI_HENTFLIX"))
        assertTrue(RemoteConfigStore.isSourceDisabled("VEOVEO"))
        assertFalse(RemoteConfigStore.isSourceDisabled("SHIKIMORI"))
        assertFalse(RemoteConfigStore.isSourceDisabled("UNKNOWN"))
        assertFalse(RemoteConfigStore.isSourceDisabled("CUSTOM_FOO"))
        assertFalse(RemoteConfigStore.isSourceDisabled(""))

        // resetForTests сбрасывает состояние и провайдеры.
        RemoteConfigStore.resetForTests()
        assertNull(RemoteConfigStore.currentOrNull())
        assertFalse(RemoteConfigStore.isSourceDisabled("KODIK"))
        val afterReset = RemoteConfigStore.applySigned(envelope(payload), now, APP_VERSION_CODE)
        assertTrue(afterReset is RemoteConfigApplyResult.Rejected)
        assertEquals("missing public key", (afterReset as RemoteConfigApplyResult.Rejected).reason)
    }
}
