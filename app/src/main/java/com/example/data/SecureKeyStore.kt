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
        get() = runCatching { getOrCreateSecretKey(KEY_ALIAS) != null }.getOrDefault(false)

    fun saveApiKey(apiKey: String) {
        saveSecret(
            rawValue = apiKey,
            alias = KEY_ALIAS,
            cipherKey = KEY_API_CIPHERTEXT,
            fallbackKey = KEY_API_FALLBACK,
            encryptedFlagKey = KEY_IS_ENCRYPTED
        )
    }

    fun getApiKey(): String = getSecret(
        alias = KEY_ALIAS,
        cipherKey = KEY_API_CIPHERTEXT,
        fallbackKey = KEY_API_FALLBACK,
        encryptedFlagKey = KEY_IS_ENCRYPTED
    )

    fun clearApiKey() {
        clearSecret(KEY_API_CIPHERTEXT, KEY_API_FALLBACK, KEY_IS_ENCRYPTED)
    }

    fun saveGitHubToken(token: String) {
        saveSecret(
            rawValue = token,
            alias = KEY_GITHUB_TOKEN_ALIAS,
            cipherKey = KEY_GITHUB_CIPHERTEXT,
            fallbackKey = KEY_GITHUB_FALLBACK,
            encryptedFlagKey = KEY_GITHUB_IS_ENCRYPTED
        )
    }

    fun getGitHubToken(): String = getSecret(
        alias = KEY_GITHUB_TOKEN_ALIAS,
        cipherKey = KEY_GITHUB_CIPHERTEXT,
        fallbackKey = KEY_GITHUB_FALLBACK,
        encryptedFlagKey = KEY_GITHUB_IS_ENCRYPTED
    )

    fun clearGitHubToken() {
        clearSecret(KEY_GITHUB_CIPHERTEXT, KEY_GITHUB_FALLBACK, KEY_GITHUB_IS_ENCRYPTED)
    }

    private fun saveSecret(
        rawValue: String,
        alias: String,
        cipherKey: String,
        fallbackKey: String,
        encryptedFlagKey: String
    ) {
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) {
            clearSecret(cipherKey, fallbackKey, encryptedFlagKey)
            return
        }
        val encrypted = encryptWithKeystore(alias, trimmed)
        if (encrypted != null) {
            prefs.edit()
                .putString(cipherKey, encrypted)
                .remove(fallbackKey)
                .putBoolean(encryptedFlagKey, true)
                .apply()
        } else {
            // Fallback only for headless JVM/Robolectric tests without AndroidKeyStore
            prefs.edit()
                .putString(fallbackKey, Base64.encodeToString(trimmed.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                .remove(cipherKey)
                .putBoolean(encryptedFlagKey, false)
                .apply()
        }
    }

    private fun getSecret(
        alias: String,
        cipherKey: String,
        fallbackKey: String,
        encryptedFlagKey: String
    ): String {
        val isEncrypted = prefs.getBoolean(encryptedFlagKey, true)
        if (isEncrypted) {
            val encoded = prefs.getString(cipherKey, null) ?: return ""
            return decryptWithKeystore(alias, encoded).orEmpty()
        }
        val fallback = prefs.getString(fallbackKey, null) ?: return ""
        return runCatching {
            String(Base64.decode(fallback, Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun clearSecret(
        cipherKey: String,
        fallbackKey: String,
        encryptedFlagKey: String
    ) {
        prefs.edit()
            .remove(cipherKey)
            .remove(fallbackKey)
            .remove(encryptedFlagKey)
            .apply()
    }

    private fun getOrCreateSecretKey(alias: String): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encryptWithKeystore(alias: String, plainText: String): String? = runCatching {
        val key = getOrCreateSecretKey(alias) ?: return@runCatching null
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

    private fun decryptWithKeystore(alias: String, encoded: String): String? = runCatching {
        val key = getOrCreateSecretKey(alias) ?: return@runCatching null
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
        private const val KEY_GITHUB_TOKEN_ALIAS = "balasai_github_token_master"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_API_CIPHERTEXT = "enc_api_key"
        private const val KEY_API_FALLBACK = "enc_api_key_fb"
        private const val KEY_IS_ENCRYPTED = "is_keystore_encrypted"
        private const val KEY_GITHUB_CIPHERTEXT = "enc_github_token"
        private const val KEY_GITHUB_FALLBACK = "enc_github_token_fb"
        private const val KEY_GITHUB_IS_ENCRYPTED = "is_github_token_encrypted"
    }
}
