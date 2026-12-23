package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureKeyStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val isHardwareBackedAvailable: Boolean
        get() = runCatching { getOrCreateSecretKey() != null }.getOrDefault(false)

    fun saveApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clearApiKey()
            return
        }
        val encrypted = encryptWithKeystore(trimmed)
        if (encrypted != null) {
            prefs.edit()
                .putString(KEY_API_CIPHERTEXT, encrypted)
                .remove(KEY_API_FALLBACK)
                .putBoolean(KEY_IS_ENCRYPTED, true)
                .apply()
        } else {
            // Fallback only for headless JVM/Robolectric tests without AndroidKeyStore
            prefs.edit()
                .putString(KEY_API_FALLBACK, Base64.encodeToString(trimmed.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                .remove(KEY_API_CIPHERTEXT)
                .putBoolean(KEY_IS_ENCRYPTED, false)
                .apply()
        }
    }

    fun getApiKey(): String {
        val isEncrypted = prefs.getBoolean(KEY_IS_ENCRYPTED, true)
        if (isEncrypted) {
            val encoded = prefs.getString(KEY_API_CIPHERTEXT, null) ?: return ""
            return decryptWithKeystore(encoded).orEmpty()
        }
        val fallback = prefs.getString(KEY_API_FALLBACK, null) ?: return ""
        return runCatching {
            String(Base64.decode(fallback, Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun clearApiKey() {
        prefs.edit()
            .remove(KEY_API_CIPHERTEXT)
            .remove(KEY_API_FALLBACK)
            .remove(KEY_IS_ENCRYPTED)
            .apply()
    }

    private fun getOrCreateSecretKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encryptWithKeystore(plainText: String): String? = runCatching {
        val key = getOrCreateSecretKey() ?: return@runCatching null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + cipherBytes.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
        Base64.encodeToString(combined, Base64.NO_WRAP)
    }.getOrNull()

    private fun decryptWithKeystore(encoded: String): String? = runCatching {
        val key = getOrCreateSecretKey() ?: return@runCatching null
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivSize = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivSize)
        val cipherBytes = combined.copyOfRange(1 + ivSize, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }.getOrNull()

    companion object {
        const val PREFS_NAME = "balasai_secure_prefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "balasai_api_key_master"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_API_CIPHERTEXT = "enc_api_key"
        private const val KEY_API_FALLBACK = "enc_api_key_fb"
        private const val KEY_IS_ENCRYPTED = "is_keystore_encrypted"
    }
}
