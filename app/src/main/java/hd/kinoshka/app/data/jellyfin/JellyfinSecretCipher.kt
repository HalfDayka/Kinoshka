package hd.kinoshka.app.data.jellyfin

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Шифрует секреты Jellyfin (access token) ключом Android Keystore.
 *
 * Ключ AES-256 создаётся при первом использовании под алиасом
 * [KEY_ALIAS] и не покидает Keystore. Каждое шифрование использует случайный
 * IV (12 байт), формат хранения: `enc:v1:` + Base64(iv || ciphertext || tag).
 * При любой ошибке Keystore методы возвращают null (исключения не выходят
 * наружу), чтобы вызывающий код мог откатиться на прежнее поведение.
 */
internal object JellyfinSecretCipher {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "kinoshka_jellyfin_session"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val FORMAT_PREFIX = "enc:v1:"

    fun isEncrypted(stored: String): Boolean = stored.startsWith(FORMAT_PREFIX)

    /** Шифрует [plain]; возвращает строку с префиксом формата или null при ошибке. */
    fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        require(iv != null && iv.size == IV_BYTES)
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val payload = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, payload, 0, iv.size)
        System.arraycopy(ciphertext, 0, payload, iv.size, ciphertext.size)
        FORMAT_PREFIX + Base64.encodeToString(payload, Base64.NO_WRAP)
    }.getOrNull()

    /** Расшифровывает значение, созданное [encrypt]; null при ошибке/отсутствии ключа. */
    fun decrypt(stored: String): String? {
        if (!isEncrypted(stored)) return null
        return runCatching {
            val payload = Base64.decode(stored.removePrefix(FORMAT_PREFIX), Base64.NO_WRAP)
            if (payload.size <= IV_BYTES) return@runCatching null
            val key = existingKey() ?: return@runCatching null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = payload.copyOfRange(0, IV_BYTES)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            val plain = cipher.doFinal(payload, IV_BYTES, payload.size - IV_BYTES)
            String(plain, Charsets.UTF_8)
        }.getOrNull()
    }

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    private fun existingKey(): SecretKey? = runCatching {
        (keyStore().getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }.getOrNull()

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
