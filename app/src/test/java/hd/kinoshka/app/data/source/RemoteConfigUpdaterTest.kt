package hd.kinoshka.app.data.source

import kotlinx.coroutines.runBlocking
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

/**
 * Сетевая доставка подписанной remote-конфигурации: [RemoteConfigUpdater] без сети
 * (fetch инжектируется), явный ключ, last-known-good, лимиты и пропуски.
 */
class RemoteConfigUpdaterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        RemoteConfigStore.resetForTests()
    }

    @After
    fun tearDown() {
        RemoteConfigStore.resetForTests()
    }

    private companion object {
        const val APP_VERSION_CODE = 108
        const val TEST_URL = "https://example.invalid/kinoshka/remote-config.json"

        val keyPair: KeyPair by lazy { generateP256() }
        val otherKeyPair: KeyPair by lazy { generateP256() }

        val publicKeyPem: String by lazy { toPem(keyPair) }
        val publicKeyDerBase64: String by lazy {
            Base64.getEncoder().encodeToString(keyPair.public.encoded)
        }
        val otherPublicKeyDerBase64: String by lazy {
            Base64.getEncoder().encodeToString(otherKeyPair.public.encoded)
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
            generation: Long = 1L,
            issuedAtMs: Long = System.currentTimeMillis() - 60_000L,
            expiresAtMs: Long? = System.currentTimeMillis() + 3_600_000L,
            minAppVersionCode: Int? = null,
            disabledSources: List<String>? = null,
            endpointOverrides: Map<String, String>? = null,
            healthTimeoutMs: Long? = null
        ): String {
            val obj = JSONObject()
            obj.put("schemaVersion", 1)
            obj.put("generation", generation)
            obj.put("issuedAtMs", issuedAtMs)
            if (expiresAtMs != null) obj.put("expiresAtMs", expiresAtMs)
            if (minAppVersionCode != null) obj.put("minAppVersionCode", minAppVersionCode)
            if (disabledSources != null) {
                obj.put("disabledSources", JSONArray().apply {
                    disabledSources.forEach { put(it) }
                })
            }
            if (endpointOverrides != null) {
                obj.put("endpointOverrides", JSONObject().apply {
                    for ((key, value) in endpointOverrides) put(key, value)
                })
            }
            if (healthTimeoutMs != null) obj.put("healthTimeoutMs", healthTimeoutMs)
            return obj.toString()
        }

        fun validEnvelope(
            generation: Long = 1L,
            issuedAtMs: Long = System.currentTimeMillis() - 60_000L,
            expiresAtMs: Long? = System.currentTimeMillis() + 3_600_000L,
            minAppVersionCode: Int? = null
        ): String = envelope(
            payloadJson(
                generation = generation,
                issuedAtMs = issuedAtMs,
                expiresAtMs = expiresAtMs,
                minAppVersionCode = minAppVersionCode,
                disabledSources = listOf("KODIK", "HENTAI_HENTFLIX"),
                endpointOverrides = mapOf(
                    "shikimori.api" to "https://mirror.invalid/shiki"
                ),
                healthTimeoutMs = 15_000L
            )
        )
    }

    // ---- happy path / persistence ----

    @Test
    fun `refresh applies valid signed config with explicit key and persists`() = runBlocking {
        val dir = tempFolder.newFolder("apply")
        RemoteConfigStore.init(dir)
        assertFalse(JSONObject(RemoteConfigStore.statusJson()).getBoolean("active"))

        var fetchedUrl: String? = null
        val body = validEnvelope(generation = 1L)
        val result = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { requestedUrl ->
                fetchedUrl = requestedUrl
                body
            }
        )

        assertTrue("expected Applied, got $result", result is RemoteConfigRefreshResult.Applied)
        val applied = result as RemoteConfigRefreshResult.Applied
        assertEquals(1L, applied.generation)
        assertTrue(applied.persisted)
        assertEquals(2, applied.disabledCount)
        assertEquals(1, applied.overrideKeys)
        assertEquals(TEST_URL, fetchedUrl)

        val config = RemoteConfigStore.currentOrNull()
        assertNotNull(config)
        assertEquals(1L, config!!.generation)
        assertEquals(setOf("KODIK", "HENTAI_HENTFLIX"), config.disabledSources)
        assertEquals(
            "https://mirror.invalid/shiki/",
            config.endpointOverrides["shikimori.api"]
        )
        assertEquals(15_000L, config.healthTimeoutMs)
        assertTrue(RemoteConfigStore.isSourceDisabled("KODIK"))
        assertTrue(File(dir, RemoteConfigStore.CACHE_FILE_NAME).isFile)

        val status = JSONObject(RemoteConfigStore.statusJson())
        assertTrue(status.getBoolean("active"))
        assertEquals(1L, status.getLong("generation"))
        assertTrue(status.getBoolean("hasCachedFile"))
    }

    @Test
    fun `refresh accepts PEM public key`() = runBlocking {
        val dir = tempFolder.newFolder("pem")
        RemoteConfigStore.init(dir)
        val result = RemoteConfigUpdater.refresh(
            publicKey = publicKeyPem,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { validEnvelope(generation = 1L) }
        )
        assertTrue("expected Applied, got $result", result is RemoteConfigRefreshResult.Applied)
        assertTrue((result as RemoteConfigRefreshResult.Applied).persisted)
        assertEquals(1L, RemoteConfigStore.currentOrNull()?.generation)
    }

    @Test
    fun `refresh works without cache dir and reports persisted false`() = runBlocking {
        val result = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { validEnvelope(generation = 1L) }
        )
        assertTrue(result is RemoteConfigRefreshResult.Applied)
        val applied = result as RemoteConfigRefreshResult.Applied
        assertFalse(applied.persisted)
        assertEquals(1L, applied.generation)
        assertEquals(1L, RemoteConfigStore.currentOrNull()?.generation)
        val status = JSONObject(RemoteConfigStore.statusJson())
        assertTrue(status.getBoolean("active"))
        assertFalse(status.getBoolean("hasCachedFile"))
    }

    // ---- explicit key does not touch global verification config ----

    @Test
    fun `refresh with explicit key neither needs nor mutates store verification provider`() =
        runBlocking {
            val dir = tempFolder.newFolder("explicit-key")
            RemoteConfigStore.init(dir)
            val firstEnvelope = validEnvelope(generation = 1L)

            // Без configureVerification обычный applySigned отклоняется.
            val before = RemoteConfigStore.applySigned(
                envelopeJson = firstEnvelope,
                nowMs = System.currentTimeMillis(),
                appVersionCode = APP_VERSION_CODE
            )
            assertTrue(before is RemoteConfigApplyResult.Rejected)
            assertEquals("missing public key", (before as RemoteConfigApplyResult.Rejected).reason)

            val refreshed = RemoteConfigUpdater.refresh(
                publicKey = publicKeyDerBase64,
                appVersionCode = APP_VERSION_CODE,
                url = TEST_URL,
                fetch = { firstEnvelope }
            )
            assertTrue(refreshed is RemoteConfigRefreshResult.Applied)
            assertEquals(1L, RemoteConfigStore.currentOrNull()?.generation)

            // Провайдер store остался пустым: refresh не мутировал глобальную конфигурацию.
            val after = RemoteConfigStore.applySigned(
                envelopeJson = validEnvelope(generation = 2L),
                nowMs = System.currentTimeMillis(),
                appVersionCode = APP_VERSION_CODE
            )
            assertTrue(after is RemoteConfigApplyResult.Rejected)
            assertEquals("missing public key", (after as RemoteConfigApplyResult.Rejected).reason)
            assertEquals(1L, RemoteConfigStore.currentOrNull()?.generation)
        }

    // ---- anti-rollback / last-known-good ----

    @Test
    fun `repeated generation is rejected as stale and keeps last known good`() = runBlocking {
        val dir = tempFolder.newFolder("stale")
        RemoteConfigStore.init(dir)
        val firstEnvelope = validEnvelope(generation = 1L)
        val first = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { firstEnvelope }
        )
        assertTrue(first is RemoteConfigRefreshResult.Applied)
        val appliedConfig = RemoteConfigStore.currentOrNull()!!

        val same = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { firstEnvelope }
        )
        assertTrue(same is RemoteConfigRefreshResult.Failed)
        assertEquals("stale generation", (same as RemoteConfigRefreshResult.Failed).reason)
        assertEquals(appliedConfig, RemoteConfigStore.currentOrNull())

        val next = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { validEnvelope(generation = 2L) }
        )
        assertTrue(next is RemoteConfigRefreshResult.Applied)
        assertEquals(2L, (next as RemoteConfigRefreshResult.Applied).generation)
        assertEquals(2L, RemoteConfigStore.currentOrNull()?.generation)
    }

    @Test
    fun `invalid signature broken envelope and wrong key keep last known good`() = runBlocking {
        val dir = tempFolder.newFolder("lkg")
        RemoteConfigStore.init(dir)
        val good = validEnvelope(generation = 1L)
        val first = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { good }
        )
        assertTrue(first is RemoteConfigRefreshResult.Applied)
        val appliedConfig = RemoteConfigStore.currentOrNull()!!

        // Подпись чужим ключом.
        val badSignatureEnvelope = envelope(
            payloadJson(
                generation = 2L,
                issuedAtMs = System.currentTimeMillis() - 1_000L,
                disabledSources = listOf("SHIKIMORI")
            ),
            otherKeyPair.private
        )
        val badSignature = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { badSignatureEnvelope }
        )
        assertTrue(badSignature is RemoteConfigRefreshResult.Failed)
        assertEquals("bad signature", (badSignature as RemoteConfigRefreshResult.Failed).reason)
        assertEquals(appliedConfig, RemoteConfigStore.currentOrNull())
        assertTrue(RemoteConfigStore.isSourceDisabled("KODIK"))

        // Битый envelope.
        val broken = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { "{not valid json" }
        )
        assertTrue(broken is RemoteConfigRefreshResult.Failed)
        assertEquals("invalid envelope", (broken as RemoteConfigRefreshResult.Failed).reason)
        assertEquals(appliedConfig, RemoteConfigStore.currentOrNull())

        // Валидный envelope, но передан не тот публичный ключ.
        val wrongKey = RemoteConfigUpdater.refresh(
            publicKey = otherPublicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { validEnvelope(generation = 2L) }
        )
        assertTrue(wrongKey is RemoteConfigRefreshResult.Failed)
        assertEquals("bad signature", (wrongKey as RemoteConfigRefreshResult.Failed).reason)
        assertEquals(appliedConfig, RemoteConfigStore.currentOrNull())
        assertEquals(1L, RemoteConfigStore.generation())
    }

    @Test
    fun `expired payload and too new min app version are rejected`() = runBlocking {
        val dir = tempFolder.newFolder("expired")
        RemoteConfigStore.init(dir)

        val expired = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { validEnvelope(generation = 1L, expiresAtMs = System.currentTimeMillis() - 1_000L) }
        )
        assertTrue(expired is RemoteConfigRefreshResult.Failed)
        assertEquals("expired", (expired as RemoteConfigRefreshResult.Failed).reason)
        assertNull(RemoteConfigStore.currentOrNull())

        val newerApp = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { validEnvelope(generation = 1L, minAppVersionCode = APP_VERSION_CODE + 1) }
        )
        assertTrue(newerApp is RemoteConfigRefreshResult.Failed)
        assertEquals(
            "requires newer app version",
            (newerApp as RemoteConfigRefreshResult.Failed).reason
        )
        assertNull(RemoteConfigStore.currentOrNull())
    }

    // ---- fetch failures / size limit ----

    @Test
    fun `fetch null exception and empty body fail and keep state`() = runBlocking {
        val dir = tempFolder.newFolder("fetch-fail")
        RemoteConfigStore.init(dir)
        val first = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { validEnvelope(generation = 1L) }
        )
        assertTrue(first is RemoteConfigRefreshResult.Applied)
        val appliedConfig = RemoteConfigStore.currentOrNull()!!

        val nullResult = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { null }
        )
        assertTrue(nullResult is RemoteConfigRefreshResult.Failed)
        assertEquals("fetch failed", (nullResult as RemoteConfigRefreshResult.Failed).reason)

        val thrownResult = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { throw IllegalStateException("boom") }
        )
        assertTrue(thrownResult is RemoteConfigRefreshResult.Failed)
        assertEquals("fetch failed", (thrownResult as RemoteConfigRefreshResult.Failed).reason)

        val emptyResult = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { "" }
        )
        assertTrue(emptyResult is RemoteConfigRefreshResult.Failed)
        assertEquals("fetch failed", (emptyResult as RemoteConfigRefreshResult.Failed).reason)

        assertEquals(appliedConfig, RemoteConfigStore.currentOrNull())
    }

    @Test
    fun `oversize body is rejected before parsing`() = runBlocking {
        val dir = tempFolder.newFolder("too-large")
        RemoteConfigStore.init(dir)

        val asciiTooLarge = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { "x".repeat(RemoteConfigUpdater.MAX_BODY_BYTES + 1) }
        )
        assertTrue(asciiTooLarge is RemoteConfigRefreshResult.Failed)
        assertEquals("too large", (asciiTooLarge as RemoteConfigRefreshResult.Failed).reason)

        // Многобайтный UTF-8: символов меньше лимита, байтов — больше.
        val utf8TooLarge = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = { "я".repeat(RemoteConfigUpdater.MAX_BODY_BYTES / 2 + 1) }
        )
        assertTrue(utf8TooLarge is RemoteConfigRefreshResult.Failed)
        assertEquals("too large", (utf8TooLarge as RemoteConfigRefreshResult.Failed).reason)
        assertNull(RemoteConfigStore.currentOrNull())
    }

    // ---- skips without network ----

    @Test
    fun `blank key blank url and non https urls are skipped without fetch`() = runBlocking {
        var fetchCalls = 0
        val fetch: suspend (String) -> String? = {
            fetchCalls++
            validEnvelope(generation = 1L)
        }

        val noKey = RemoteConfigUpdater.refresh(
            publicKey = "   ",
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = fetch
        )
        assertTrue(noKey is RemoteConfigRefreshResult.Skipped)
        assertEquals("no public key", (noKey as RemoteConfigRefreshResult.Skipped).reason)
        assertEquals(0, fetchCalls)

        val noUrl = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = "   ",
            fetch = fetch
        )
        assertTrue(noUrl is RemoteConfigRefreshResult.Skipped)
        assertEquals("no url", (noUrl as RemoteConfigRefreshResult.Skipped).reason)
        assertEquals(0, fetchCalls)

        val badUrls = listOf(
            "http://example.invalid/remote-config.json",
            "ftp://example.invalid/remote-config.json",
            "https://",
            "not-a-url",
            " https://example.invalid/remote-config.json",
            "https://user:pass@example.invalid/remote-config.json",
            "https://example.invalid/remote config.json"
        )
        for (url in badUrls) {
            val result = RemoteConfigUpdater.refresh(
                publicKey = publicKeyDerBase64,
                appVersionCode = APP_VERSION_CODE,
                url = url,
                fetch = fetch
            )
            assertTrue("url=$url result=$result", result is RemoteConfigRefreshResult.Skipped)
            assertEquals("invalid url", (result as RemoteConfigRefreshResult.Skipped).reason)
        }
        assertEquals(0, fetchCalls)
        assertNull(RemoteConfigStore.currentOrNull())

        // Валидный https-URL доходит до fetch.
        val ok = RemoteConfigUpdater.refresh(
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL,
            fetch = fetch
        )
        assertTrue(ok is RemoteConfigRefreshResult.Applied)
        assertEquals(1, fetchCalls)
    }

    @Test
    fun `background refresh is no op without key or url`() = runBlocking {
        val noKeyJob = RemoteConfigUpdater.refreshInBackground(
            scope = this,
            publicKey = "",
            appVersionCode = APP_VERSION_CODE,
            url = TEST_URL
        )
        assertNull(noKeyJob)
        assertNull(RemoteConfigStore.currentOrNull())

        val noUrlJob = RemoteConfigUpdater.refreshInBackground(
            scope = this,
            publicKey = publicKeyDerBase64,
            appVersionCode = APP_VERSION_CODE,
            url = "  "
        )
        assertNull(noUrlJob)
        assertNull(RemoteConfigStore.currentOrNull())
    }
}
