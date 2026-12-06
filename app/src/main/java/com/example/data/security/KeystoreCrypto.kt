package com.example.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val TAG = "KeystoreCrypto"
private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val KEY_ALIAS = "humera_api_credentials_aes_gcm_v1"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val GCM_TAG_BITS = 128
private const val GCM_IV_BYTES = 12

interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String
}

/**
 * Hardware-backed Android Keystore AES-256-GCM encryption for locally stored API credentials.
 *
 * Security Disclosure:
 * Encrypting API keys inside Android Keystore protects credentials against casual filesystem access,
 * cloud backups (excluded via backup_rules.xml), and unprivileged apps. However, no client-side
 * mobile secret is impossible to extract on a compromised/rooted device with runtime instrumentation.
 * For high-volume or shared production deployments, configure Humera's Backend Proxy provider mode.
 */
class AndroidKeyStoreCipher(
    private val alias: String = KEY_ALIAS
) : SecretCipher {

    companion object {
        const val CLIENT_SECURITY_DISCLOSURE =
            "API keys are encrypted locally using Android Keystore AES-256-GCM and excluded from Android backups. " +
                "However, client-side secrets on a mobile device cannot be made 100% impossible to extract on a rooted or compromised device. " +
                "For shared or production deployments, use a Backend Proxy endpoint."

        fun maskApiKey(rawKey: String): String {
            val trimmed = rawKey.trim()
            if (trimmed.length <= 8) return "••••••••"
            val prefix = trimmed.take(4)
            val suffix = trimmed.takeLast(4)
            return "$prefix••••••••$suffix"
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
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

    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return "ks1:" + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): String {
        val payload = ciphertext.removePrefix("ks1:")
        val combined = Base64.decode(payload, Base64.NO_WRAP)
        require(combined.size > GCM_IV_BYTES) { "Corrupted encrypted credential payload." }
        val iv = combined.copyOfRange(0, GCM_IV_BYTES)
        val encrypted = combined.copyOfRange(GCM_IV_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }
}

/**
 * Fallback AES-GCM cipher strictly for JVM/Robolectric unit tests where the hardware AndroidKeyStore
 * provider is unavailable. Never used silently on real Android devices unless AndroidKeyStore throws.
 */
class SoftwareAesGcmCipher(keyBytes: ByteArray = ByteArray(32) { (it * 7 + 13).toByte() }) : SecretCipher {
    private val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes.copyOf(32), "AES")
    private val random = SecureRandom()

    override fun encrypt(plaintext: String): String {
        val iv = ByteArray(GCM_IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return "sw1:" + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): String {
        val payload = ciphertext.removePrefix("sw1:")
        val combined = Base64.decode(payload, Base64.NO_WRAP)
        require(combined.size > GCM_IV_BYTES) { "Corrupted encrypted credential payload." }
        val iv = combined.copyOfRange(0, GCM_IV_BYTES)
        val encrypted = combined.copyOfRange(GCM_IV_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }
}

object SecretCipherFactory {
    fun createDefault(): SecretCipher {
        return try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            AndroidKeyStoreCipher()
        } catch (e: Exception) {
            Log.w(TAG, "AndroidKeyStore unavailable in this runtime; falling back to JVM AES-GCM cipher", e)
            SoftwareAesGcmCipher()
        }
    }
}
