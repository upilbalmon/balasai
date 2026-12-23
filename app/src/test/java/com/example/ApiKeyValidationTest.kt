package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ApiKeyInvalidReason
import com.example.data.ApiKeySource
import com.example.data.ApiKeyValidationResult
import com.example.data.AppPreferencesRepository
import com.example.data.SecureKeyStore
import com.example.model.AiProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApiKeyValidationTest {

    private lateinit var context: Context
    private lateinit var keyStore: SecureKeyStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SecureKeyStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("balasai_settings", Context.MODE_PRIVATE).edit().clear().commit()
        keyStore = SecureKeyStore(context)
    }

    @Test
    fun validateApiKeyFormat_rejectsEmptyAndWhitespaceOnly() {
        val emptyResult = SecureKeyStore.validateApiKeyFormat("")
        assertTrue(emptyResult is ApiKeyValidationResult.Invalid)
        assertEquals(ApiKeyInvalidReason.EMPTY, (emptyResult as ApiKeyValidationResult.Invalid).reason)

        val spaceResult = SecureKeyStore.validateApiKeyFormat("   \t\n  ")
        assertTrue(spaceResult is ApiKeyValidationResult.Invalid)
        assertEquals(ApiKeyInvalidReason.EMPTY, (spaceResult as ApiKeyValidationResult.Invalid).reason)
    }

    @Test
    fun validateApiKeyFormat_acceptsTrimmedGeminiAqAndOtherValidPrefixes() {
        val aqDummy = "AQ." + "sample_Token-123456"
        val aqResult = SecureKeyStore.validateApiKeyFormat("  $aqDummy  ")
        assertTrue(aqResult is ApiKeyValidationResult.Valid)
        val validAq = aqResult as ApiKeyValidationResult.Valid
        assertEquals(aqDummy, validAq.normalizedKey)
        assertEquals(AiProvider.GOOGLE_GEMINI, validAq.provider)
        assertTrue(SecureKeyStore.isGeminiAqKey("  $aqDummy  "))

        val validSamples = mapOf(
            ("AIza" + "demo12345678901234567890") to AiProvider.GOOGLE_GEMINI,
            ("sk-proj-" + "demo1234567890") to AiProvider.OPENAI,
            ("sk-" + "demo1234567890") to AiProvider.OPENAI,
            ("gsk_" + "demo1234567890") to AiProvider.GROQ,
            ("xai-" + "demo1234567890") to AiProvider.XAI_GROK,
            ("sk-ant-" + "demo1234567890") to AiProvider.ANTHROPIC
        )
        validSamples.forEach { (key, expectedProvider) ->
            val result = SecureKeyStore.validateApiKeyFormat(key)
            assertTrue("Expected valid for $expectedProvider", result is ApiKeyValidationResult.Valid)
            assertEquals(expectedProvider, (result as ApiKeyValidationResult.Valid).provider)
        }
    }

    @Test
    fun validateApiKeyFormat_rejectsInvalidFormatsWithoutEchoingKey() {
        val internalSpace = "AQ.part1 part2_123456"
        val spaceRes = SecureKeyStore.validateApiKeyFormat(internalSpace) as ApiKeyValidationResult.Invalid
        assertEquals(ApiKeyInvalidReason.CONTAINS_WHITESPACE, spaceRes.reason)
        assertFalse(spaceRes.message.contains("part1"))

        val badChars = "AQ.bad?key=secret_12345"
        val charRes = SecureKeyStore.validateApiKeyFormat(badChars) as ApiKeyValidationResult.Invalid
        assertEquals(ApiKeyInvalidReason.CONTAINS_INVALID_CHARS, charRes.reason)
        assertFalse(charRes.message.contains("secret"))

        val shortAq = "AQ.short"
        val shortRes = SecureKeyStore.validateApiKeyFormat(shortAq) as ApiKeyValidationResult.Invalid
        assertEquals(ApiKeyInvalidReason.TOO_SHORT, shortRes.reason)
        assertFalse(shortRes.message.contains("short"))

        val unknownPrefix = "zz_unknown_key_123456789"
        val unknownRes = SecureKeyStore.validateApiKeyFormat(unknownPrefix) as ApiKeyValidationResult.Invalid
        assertEquals(ApiKeyInvalidReason.UNRECOGNIZED_FORMAT, unknownRes.reason)
        assertFalse(unknownRes.message.contains("zz_unknown"))
    }

    @Test
    fun maskApiKey_fullyMasksAndNeverLeaksPrefixOrContent() {
        assertEquals("", SecureKeyStore.maskApiKey(""))
        assertEquals("", SecureKeyStore.maskApiKey("   "))

        val aqDummy = "AQ." + "SecretValue_987654321"
        val maskedAq = SecureKeyStore.maskApiKey(aqDummy)
        assertEquals(SecureKeyStore.FULL_MASK, maskedAq)
        assertFalse(maskedAq.contains("AQ"))
        assertFalse(maskedAq.contains("Secret"))
        assertFalse(maskedAq.contains("4321"))

        val otherDummy = "AIza" + "AnotherDummyKey_11223344"
        assertEquals(maskedAq, SecureKeyStore.maskApiKey(otherDummy))
    }

    @Test
    fun secureKeyStore_saveReadClearAndRejectInvalidWithoutOverwrite() {
        val aqDummy = "AQ." + "StoredTest_12345678"
        val saveOk = keyStore.saveValidatedApiKey("  $aqDummy  ")
        assertTrue(saveOk.isValid)
        assertTrue(keyStore.hasApiKey())
        assertEquals(aqDummy, keyStore.getApiKey())
        assertEquals(SecureKeyStore.FULL_MASK, keyStore.getMaskedApiKey())

        // Invalid save must NOT overwrite existing valid key
        val saveBad = keyStore.saveValidatedApiKey("bad key format")
        assertFalse(saveBad.isValid)
        assertEquals(aqDummy, keyStore.getApiKey())

        // Whitespace save via saveApiKey clears safely instead of storing spaces
        keyStore.saveApiKey("   ")
        assertFalse(keyStore.hasApiKey())
        assertEquals("", keyStore.getApiKey())
        assertEquals("", keyStore.getMaskedApiKey())

        // Explicit clearApiKey
        keyStore.saveApiKey(aqDummy)
        keyStore.clearApiKey()
        assertFalse(keyStore.hasApiKey())
        assertEquals("", keyStore.getApiKey())
    }

    @Test
    fun preferencesRepository_usesSafeFallbackOnlyWhenEmptyAndMasksStatus() {
        val fallbackAq = "AQ." + "FallbackDummy_123456"
        val storedAq = "AQ." + "StoredDummy_87654321"

        // Empty Keystore + valid fallback -> fallback active with masked status
        val repoWithFallback = AppPreferencesRepository(
            context = context,
            secureKeyStore = keyStore,
            fallbackApiKeyProvider = { "  $fallbackAq  " }
        )
        assertEquals(ApiKeySource.BUILD_CONFIG_FALLBACK, repoWithFallback.apiKeyStatus.value.source)
        assertTrue(repoWithFallback.apiKeyStatus.value.isConfigured)
        assertEquals(AiProvider.GOOGLE_GEMINI, repoWithFallback.apiKeyStatus.value.provider)
        assertEquals(SecureKeyStore.FULL_MASK, repoWithFallback.apiKeyStatus.value.maskedKey)
        assertEquals(SecureKeyStore.FULL_MASK, repoWithFallback.getMaskedApiKey())
        assertEquals(fallbackAq, repoWithFallback.settings.value.apiKey)

        // Saving valid key switches source to KEYSTORE
        repoWithFallback.saveApiConfig("  $storedAq  ", "gemini-2.5-flash")
        assertEquals(ApiKeySource.KEYSTORE, repoWithFallback.apiKeyStatus.value.source)
        assertEquals(storedAq, repoWithFallback.settings.value.apiKey)
        assertEquals(SecureKeyStore.FULL_MASK, repoWithFallback.apiKeyStatus.value.maskedKey)

        // Invalid saveConfig does not overwrite stored key
        repoWithFallback.saveApiConfig("invalid_key", "gemini-2.5-flash")
        assertEquals(storedAq, repoWithFallback.settings.value.apiKey)

        // Clear resets status and masks cleanly
        repoWithFallback.clearApiKey()
        assertEquals(ApiKeySource.NONE, repoWithFallback.apiKeyStatus.value.source)
        assertFalse(repoWithFallback.apiKeyStatus.value.isConfigured)
        assertEquals("", repoWithFallback.apiKeyStatus.value.maskedKey)

        // Placeholder fallback is ignored safely
        val repoWithPlaceholder = AppPreferencesRepository(
            context = context,
            secureKeyStore = keyStore,
            fallbackApiKeyProvider = { "MY_GEMINI_API_KEY" }
        )
        assertEquals(ApiKeySource.NONE, repoWithPlaceholder.apiKeyStatus.value.source)
        assertFalse(repoWithPlaceholder.apiKeyStatus.value.isConfigured)
        assertEquals("", repoWithPlaceholder.settings.value.apiKey)
    }
}
