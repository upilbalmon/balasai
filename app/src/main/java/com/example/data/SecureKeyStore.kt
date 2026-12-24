package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.model.AiProvider
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ApiKeyInvalidReason {
    EMPTY,
    CONTAINS_WHITESPACE,
    CONTAINS_INVALID_CHARS,
    TOO_SHORT,
    UNRECOGNIZED_FORMAT
}

sealed interface ApiKeyValidationResult {
    data class Valid(
        val normalizedKey: String,
        val provider: AiProvider
    ) : ApiKeyValidationResult

    data class Invalid(
        val reason: ApiKeyInvalidReason,
        val message: String
    ) : ApiKeyValidationResult

    val isValid: Boolean
        get() = this is Valid
}

class SecureKeyStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val isHardwareBackedAvailable: Boolean
        get() = runCatching { getOrCreateSecretKey(KEY_ALIAS) != null }.getOrDefault(false)

    fun saveApiKey(apiKey: String) {
        saveSecret(
            rawValue = normalizeApiKey(apiKey),
            alias = KEY_ALIAS,
            cipherKey = KEY_API_CIPHERTEXT,
            fallbackKey = KEY_API_FALLBACK,
            encryptedFlagKey = KEY_IS_ENCRYPTED
        )
    }

    fun saveValidatedApiKey(rawKey: String): ApiKeyValidationResult {
        val result = validateApiKeyFormat(rawKey)
        if (result is ApiKeyValidationResult.Valid) {
            saveApiKey(result.normalizedKey)
        }
        return result
    }

    fun getApiKey(): String = normalizeApiKey(
        getSecret(
            alias = KEY_ALIAS,
            cipherKey = KEY_API_CIPHERTEXT,
            fallbackKey = KEY_API_FALLBACK,
            encryptedFlagKey = KEY_IS_ENCRYPTED
        )
    )

    fun hasApiKey(): Boolean = getApiKey().isNotEmpty()

    fun getMaskedApiKey(): String = maskApiKey(getApiKey())

    fun clearApiKey() {
        clearSecret(KEY_API_CIPHERTEXT, KEY_API_FALLBACK, KEY_IS_ENCRYPTED)
    }

    fun saveBackupApiKey(apiKey: String) {
        saveSecret(
            rawValue = normalizeApiKey(apiKey),
            alias = KEY_BACKUP_ALIAS,
            cipherKey = KEY_BACKUP_CIPHERTEXT,
            fallbackKey = KEY_BACKUP_FALLBACK,
            encryptedFlagKey = KEY_BACKUP_IS_ENCRYPTED
        )
    }

    fun saveValidatedBackupApiKey(rawKey: String): ApiKeyValidationResult {
        val result = validateApiKeyFormat(rawKey)
        if (result is ApiKeyValidationResult.Valid) {
            saveBackupApiKey(result.normalizedKey)
        }
        return result
    }

    fun getBackupApiKey(): String = normalizeApiKey(
        getSecret(
            alias = KEY_BACKUP_ALIAS,
            cipherKey = KEY_BACKUP_CIPHERTEXT,
            fallbackKey = KEY_BACKUP_FALLBACK,
            encryptedFlagKey = KEY_BACKUP_IS_ENCRYPTED
        )
    )

    fun hasBackupApiKey(): Boolean = getBackupApiKey().isNotEmpty()

    fun getMaskedBackupApiKey(): String = maskApiKey(getBackupApiKey())

    fun clearBackupApiKey() {
        clearSecret(KEY_BACKUP_CIPHERTEXT, KEY_BACKUP_FALLBACK, KEY_BACKUP_IS_ENCRYPTED)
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
        const val FULL_MASK = "••••••••••••••••"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "balasai_api_key_master"
        private const val KEY_BACKUP_ALIAS = "balasai_backup_api_key_master"
        private const val KEY_GITHUB_TOKEN_ALIAS = "balasai_github_token_master"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_API_CIPHERTEXT = "enc_api_key"
        private const val KEY_API_FALLBACK = "enc_api_key_fb"
        private const val KEY_IS_ENCRYPTED = "is_keystore_encrypted"
        private const val KEY_BACKUP_CIPHERTEXT = "enc_backup_api_key"
        private const val KEY_BACKUP_FALLBACK = "enc_backup_api_key_fb"
        private const val KEY_BACKUP_IS_ENCRYPTED = "is_backup_keystore_encrypted"
        private const val KEY_GITHUB_CIPHERTEXT = "enc_github_token"
        private const val KEY_GITHUB_FALLBACK = "enc_github_token_fb"
        private const val KEY_GITHUB_IS_ENCRYPTED = "is_github_token_encrypted"

        private const val GEMINI_AQ_PREFIX = "AQ."
        private const val MIN_GEMINI_AQ_KEY_LENGTH = 12
        private const val MIN_GENERAL_KEY_LENGTH = 10
        private val ALLOWED_KEY_CHARS_REGEX = Regex("^[A-Za-z0-9._~+-]+$")

        fun normalizeApiKey(rawKey: String): String = rawKey.trim()

        fun maskApiKey(rawKey: String): String {
            return if (normalizeApiKey(rawKey).isEmpty()) "" else FULL_MASK
        }

        fun isGeminiAqKey(rawKey: String): Boolean {
            val key = normalizeApiKey(rawKey)
            return key.startsWith(GEMINI_AQ_PREFIX) &&
                key.length >= MIN_GEMINI_AQ_KEY_LENGTH &&
                !key.any { it.isWhitespace() } &&
                ALLOWED_KEY_CHARS_REGEX.matches(key)
        }

        fun resolveProvider(rawKey: String): AiProvider {
            val key = normalizeApiKey(rawKey)
            if (key.isEmpty()) return AiProvider.UNKNOWN
            return if (key.startsWith(GEMINI_AQ_PREFIX)) {
                AiProvider.GOOGLE_GEMINI
            } else {
                AiProviderDetector.detectProvider(key)
            }
        }

        fun validateApiKeyFormat(rawKey: String): ApiKeyValidationResult {
            val trimmed = normalizeApiKey(rawKey)
            if (trimmed.isEmpty()) {
                return ApiKeyValidationResult.Invalid(
                    reason = ApiKeyInvalidReason.EMPTY,
                    message = "API Key tidak boleh kosong."
                )
            }
            if (trimmed.any { it.isWhitespace() }) {
                return ApiKeyValidationResult.Invalid(
                    reason = ApiKeyInvalidReason.CONTAINS_WHITESPACE,
                    message = "API Key tidak boleh mengandung spasi atau baris baru."
                )
            }
            if (!ALLOWED_KEY_CHARS_REGEX.matches(trimmed)) {
                return ApiKeyValidationResult.Invalid(
                    reason = ApiKeyInvalidReason.CONTAINS_INVALID_CHARS,
                    message = "API Key mengandung karakter yang tidak valid."
                )
            }
            if (trimmed.startsWith(GEMINI_AQ_PREFIX)) {
                return if (trimmed.length < MIN_GEMINI_AQ_KEY_LENGTH) {
                    ApiKeyValidationResult.Invalid(
                        reason = ApiKeyInvalidReason.TOO_SHORT,
                        message = "Format API Key Gemini berawalan AQ. terlalu pendek."
                    )
                } else {
                    ApiKeyValidationResult.Valid(trimmed, AiProvider.GOOGLE_GEMINI)
                }
            }
            val provider = AiProviderDetector.detectProvider(trimmed)
            if (provider == AiProvider.UNKNOWN) {
                return ApiKeyValidationResult.Invalid(
                    reason = ApiKeyInvalidReason.UNRECOGNIZED_FORMAT,
                    message = "Format API Key belum dikenali. Gunakan awalan AIza…, AQ.…, sk-…, gsk_…, xai-…, atau sk-ant-…."
                )
            }
            if (trimmed.length < MIN_GENERAL_KEY_LENGTH) {
                return ApiKeyValidationResult.Invalid(
                    reason = ApiKeyInvalidReason.TOO_SHORT,
                    message = "API Key terlalu pendek. Periksa kembali kunci Anda."
                )
            }
            return ApiKeyValidationResult.Valid(trimmed, provider)
        }
    }
}
