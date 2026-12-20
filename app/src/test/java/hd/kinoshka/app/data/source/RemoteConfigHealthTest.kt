package hd.kinoshka.app.data.source

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Связка подписанной удалённой конфигурации с health-проверками и диагностикой:
 * `disabledSources`, `healthTimeoutMs`, `statusJson`. Тесты не ходят в сеть.
 */
class RemoteConfigHealthTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        RemoteConfigStore.resetForTests()
        SourceCircuitBreaker.resetAll()
        SourcePassiveHealth.resetForTests()
        HostCooldown.reset()
    }

    @After
    fun tearDown() {
        RemoteConfigStore.resetForTests()
        SourceCircuitBreaker.resetAll()
        SourcePassiveHealth.resetForTests()
        HostCooldown.reset()
    }

    private companion object {
        const val APP_VERSION_CODE = 106

        val keyPair: KeyPair by lazy { generateP256() }
        val publicKeyPem: String by lazy { toPem(keyPair) }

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

        fun envelope(payloadJson: String): String =
            RemoteConfigVerifier.buildEnvelope(payloadJson, sign(payloadJson))

        fun payloadJson(
            generation: Long = 2L,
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
    }

    private fun applyConfig(dir: File, payload: String, nowMs: Long) {
        RemoteConfigStore.configureVerification(
            publicKeyProvider = { publicKeyPem },
            appVersionCodeProvider = { APP_VERSION_CODE }
        )
        RemoteConfigStore.init(dir)
        val result = RemoteConfigStore.applySigned(envelope(payload), nowMs, APP_VERSION_CODE)
        assertTrue("expected applied config, got $result", result is RemoteConfigApplyResult.Applied)
    }

    // ---- healthTimeoutMs -> effectiveTimeoutMs ----

    @Test
    fun `effective timeout defaults to 20s follows config and resets on rollback`() {
        assertEquals(20_000L, SourceHealthChecker.DEFAULT_TIMEOUT_MS)
        assertEquals(20_000L, SourceHealthChecker.effectiveTimeoutMs())
        assertTrue(runBlocking { SourceHealthChecker.checkAll(emptyList()) }.isEmpty())

        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("effective-timeout")
        applyConfig(
            dir,
            payloadJson(
                generation = 2L,
                issuedAtMs = now - 1_000L,
                expiresAtMs = now + 3_600_000L,
                healthTimeoutMs = 12_000L
            ),
            now
        )
        assertEquals(12_000L, RemoteConfigStore.healthTimeoutMs())
        assertEquals(12_000L, SourceHealthChecker.effectiveTimeoutMs())
        // Дефолтный параметр checkAll вычисляется из активного конфига.
        assertTrue(runBlocking { SourceHealthChecker.checkAll(emptyList()) }.isEmpty())

        RemoteConfigStore.rollbackToBuiltIns()
        assertEquals(20_000L, SourceHealthChecker.effectiveTimeoutMs())
    }

    // ---- disabledSources -> SourceHealthChecker ----

    @Test
    fun `configured disabled source returns disabled without network or breaker reset`() = runBlocking {
        val now = System.currentTimeMillis()
        val dir = tempFolder.newFolder("disabled-source")
        applyConfig(
            dir,
            payloadJson(
                generation = 3L,
                issuedAtMs = now - 1_000L,
                expiresAtMs = now + 3_600_000L,
                disabledSources = listOf("KODIK")
            ),
            now
        )

        assertTrue(RemoteConfigStore.isSourceDisabled("KODIK"))
        assertFalse(RemoteConfigStore.isSourceDisabled("SHIKIMORI"))

        // Открываем предохранитель KODIK: disabled-проверка не должна его сбрасывать.
        repeat(SourceCircuitBreaker.FAILURE_THRESHOLD) {
            SourceCircuitBreaker.recordFailure(
                "KODIK",
                CircuitScope.CATALOG,
                SourceErrorCode.NETWORK_UNAVAILABLE
            )
        }
        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state("KODIK", CircuitScope.CATALOG))

        val health = SourceHealthChecker.check("kodik", timeoutMs = 1_000L, deep = true)
        assertFalse(health.ok)
        assertEquals("KODIK", health.id)
        assertEquals(SourceHealthStatus.DISABLED, health.status)
        assertEquals("Источник отключён конфигурацией", health.message)
        assertFalse(health.isProblem)
        assertEquals(0L, health.latencyMs)
        assertTrue(health.lastCheckedAtMs > 0L)
        assertNull(health.lastSuccessAtMs)
        assertTrue(health.deep)
        assertTrue(health.stages.isNotEmpty())
        assertTrue(health.stages.all { it.status == SourceStageStatus.SKIPPED })

        assertEquals(CircuitState.OPEN, SourceCircuitBreaker.state("KODIK", CircuitScope.CATALOG))

        // Массовая проверка тоже возвращает DISABLED без сети.
        val all = SourceHealthChecker.checkAll(listOf("KODIK", "kodik"))
        assertEquals(setOf("KODIK"), all.keys)
        val fromAll = all.getValue("KODIK")
        assertFalse(fromAll.ok)
        assertEquals(SourceHealthStatus.DISABLED, fromAll.status)
        assertEquals("Источник отключён конфигурацией", fromAll.message)

        // VEOVEO остаётся отключённым всегда, со своим сообщением.
        val veoveo = SourceHealthChecker.check(PlaybackSources.VEOVEO)
        assertEquals(SourceHealthStatus.DISABLED, veoveo.status)
        assertEquals("Источник отключён", veoveo.message)
    }

    // ---- RemoteConfigStore.statusJson ----

    @Test
    fun `status json without config is inactive and safe`() {
        val raw = RemoteConfigStore.statusJson(nowMs = 1_700_000_000_000L)
        val obj = JSONObject(raw)

        assertFalse(obj.getBoolean("active"))
        val keys = mutableSetOf<String>()
        val iterator = obj.keys()
        while (iterator.hasNext()) keys.add(iterator.next())
        assertEquals(
            setOf(
                "active",
                "generation",
                "issuedAtMs",
                "expiresAtMs",
                "minAppVersionCode",
                "disabledSources",
                "endpointOverrideKeys",
                "healthTimeoutMs",
                "expiresInMs",
                "hasCachedFile"
            ),
            keys
        )
        assertTrue(obj.isNull("generation"))
        assertTrue(obj.isNull("issuedAtMs"))
        assertTrue(obj.isNull("expiresAtMs"))
        assertTrue(obj.isNull("minAppVersionCode"))
        assertTrue(obj.isNull("healthTimeoutMs"))
        assertTrue(obj.isNull("expiresInMs"))
        assertEquals(0, obj.getJSONArray("disabledSources").length())
        assertEquals(0, obj.getJSONArray("endpointOverrideKeys").length())
        assertFalse(obj.getBoolean("hasCachedFile"))
        assertFalse(raw.contains("signature"))
        assertFalse(raw.contains("payload"))
    }

    @Test
    fun `status json reports applied config with masked adult and no urls`() {
        val now = 1_700_000_000_000L
        val expiresAt = now + 600_000L
        val dir = tempFolder.newFolder("status-active")
        applyConfig(
            dir,
            payloadJson(
                generation = 7L,
                issuedAtMs = now - 60_000L,
                expiresAtMs = expiresAt,
                minAppVersionCode = 100,
                disabledSources = listOf("KODIK", "HENTAI_HENTFLIX"),
                endpointOverrides = linkedMapOf(
                    "shikimori.api" to "https://mirror.invalid/shiki",
                    "shikimori.web" to "https://web-mirror.invalid"
                ),
                healthTimeoutMs = 15_000L
            ),
            now
        )

        val raw = RemoteConfigStore.statusJson(nowMs = now + 100_000L)
        val obj = JSONObject(raw)
        assertTrue(obj.getBoolean("active"))
        assertEquals(7L, obj.getLong("generation"))
        assertEquals(now - 60_000L, obj.getLong("issuedAtMs"))
        assertEquals(expiresAt, obj.getLong("expiresAtMs"))
        assertEquals(100, obj.getInt("minAppVersionCode"))
        val disabled = obj.getJSONArray("disabledSources")
        assertEquals(
            listOf("KODIK", "18+"),
            (0 until disabled.length()).map { disabled.getString(it) }
        )
        val overrideKeys = obj.getJSONArray("endpointOverrideKeys")
        assertEquals(
            listOf("shikimori.api", "shikimori.web"),
            (0 until overrideKeys.length()).map { overrideKeys.getString(it) }
        )
        assertEquals(15_000L, obj.getLong("healthTimeoutMs"))
        assertEquals(500_000L, obj.getLong("expiresInMs"))
        assertTrue(obj.getBoolean("hasCachedFile"))
        assertFalse(raw.contains("signature"))
        assertFalse(raw.contains("payload"))
        assertFalse(raw.contains("mirror.invalid"))
        assertFalse(raw.contains("https://"))

        // Истёкший срок не уходит в минус.
        val expired = JSONObject(RemoteConfigStore.statusJson(nowMs = expiresAt + 5_000L))
        assertEquals(0L, expired.getLong("expiresInMs"))

        // После отката конфиг не активен, кэш удалён.
        RemoteConfigStore.rollbackToBuiltIns()
        val rolledBack = JSONObject(RemoteConfigStore.statusJson(nowMs = now))
        assertFalse(rolledBack.getBoolean("active"))
        assertTrue(rolledBack.isNull("generation"))
        assertEquals(0, rolledBack.getJSONArray("disabledSources").length())
        assertEquals(0, rolledBack.getJSONArray("endpointOverrideKeys").length())
        assertFalse(rolledBack.getBoolean("hasCachedFile"))
    }

    @Test
    fun `status json supports pure rendering with explicit config`() {
        val config = RemoteSourceConfig(
            generation = 2L,
            issuedAtMs = 1_000L,
            expiresAtMs = 2_000L,
            disabledSources = linkedSetOf("VEOVEO", "HENTAI_OPPAI"),
            endpointOverrides = mapOf("shikimori.web" to "https://hidden.invalid/"),
            healthTimeoutMs = 5_000L
        )

        val raw = RemoteConfigStore.statusJson(nowMs = 1_500L, config = config, cachePresent = false)
        val obj = JSONObject(raw)
        assertTrue(obj.getBoolean("active"))
        assertEquals(2L, obj.getLong("generation"))
        assertEquals(500L, obj.getLong("expiresInMs"))
        val disabled = obj.getJSONArray("disabledSources")
        assertEquals(
            listOf("VEOVEO", "18+"),
            (0 until disabled.length()).map { disabled.getString(it) }
        )
        val overrideKeys = obj.getJSONArray("endpointOverrideKeys")
        assertEquals(
            listOf("shikimori.web"),
            (0 until overrideKeys.length()).map { overrideKeys.getString(it) }
        )
        assertFalse(obj.getBoolean("hasCachedFile"))
        assertFalse(raw.contains("hidden.invalid"))
    }
}
