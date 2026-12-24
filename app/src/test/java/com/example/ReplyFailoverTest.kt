package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.AiReplyResult
import com.example.data.AppPreferencesRepository
import com.example.data.SecureKeyStore
import com.example.model.AiProvider
import com.example.service.AiEndpointConfig
import com.example.service.DiagnosticStage
import com.example.service.FailoverOutcome
import com.example.service.FallbackStatus
import com.example.service.ReplyFailoverExecutor
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReplyFailoverTest {

    private val primary = AiEndpointConfig(
        apiKey = "AIza" + "PrimaryDummyKey123456",
        provider = AiProvider.GOOGLE_GEMINI,
        modelId = "gemini-2.5-flash"
    )
    private val backup = AiEndpointConfig(
        apiKey = "sk-proj-" + "BackupDummyKey654321",
        provider = AiProvider.OPENAI,
        modelId = "gpt-4o-mini"
    )

    @Test
    fun retryAndQuotaRules_classifyErrorsAccurately() {
        assertTrue(ReplyFailoverExecutor.shouldRetry("Koneksi gagal ke Gemini: timeout"))
        assertTrue(ReplyFailoverExecutor.shouldRetry("Model mengembalikan balasan kosong."))
        assertTrue(ReplyFailoverExecutor.shouldRetry("Error Gemini (HTTP 408)"))
        assertTrue(ReplyFailoverExecutor.shouldRetry("Batas kuota/rate limit tercapai di Gemini (HTTP 429)"))
        assertTrue(ReplyFailoverExecutor.shouldRetry("Error OpenAI (HTTP 500)"))
        assertTrue(ReplyFailoverExecutor.shouldRetry("Error OpenAI (HTTP 503)"))

        assertFalse(ReplyFailoverExecutor.shouldRetry("Error Gemini (HTTP 400): bad request"))
        assertFalse(ReplyFailoverExecutor.shouldRetry("API Key ditolak oleh Gemini (HTTP 401)"))
        assertFalse(ReplyFailoverExecutor.shouldRetry("Error OpenAI (HTTP 402)"))
        assertFalse(ReplyFailoverExecutor.shouldRetry("API Key ditolak oleh Gemini (HTTP 403)"))
        assertFalse(ReplyFailoverExecutor.shouldRetry("Model tidak ditemukan (HTTP 404)"))
        assertFalse(ReplyFailoverExecutor.shouldRetry("You exceeded your current quota (HTTP 429)"))
        assertFalse(ReplyFailoverExecutor.shouldRetry("Insufficient credit balance"))

        assertTrue(ReplyFailoverExecutor.isKeyOrQuotaError("API Key ditolak (HTTP 401)"))
        assertTrue(ReplyFailoverExecutor.isKeyOrQuotaError("HTTP 429 rate limit"))
        assertTrue(ReplyFailoverExecutor.isKeyOrQuotaError("quota exceeded"))
        assertTrue(ReplyFailoverExecutor.isKeyOrQuotaError("credit habis"))
        assertFalse(ReplyFailoverExecutor.isKeyOrQuotaError("Koneksi gagal ke Gemini: timeout"))
    }

    @Test
    fun sanitizeErrorSummary_redactsKeysAndPatterns() {
        val raw = "Gagal dengan ${primary.apiKey} dan ${backup.apiKey} serta AQ.SomeSecretToken12345"
        val safe = ReplyFailoverExecutor.sanitizeErrorSummary(raw, listOf(primary.apiKey, backup.apiKey))
        assertFalse(safe.contains("PrimaryDummyKey"))
        assertFalse(safe.contains("BackupDummyKey"))
        assertFalse(safe.contains("SomeSecretToken"))
        assertTrue(safe.contains("[REDACTED]"))
    }

    @Test
    fun execute_withoutBackup_primarySucceedsNormally() = runTest {
        val delays = mutableListOf<Long>()
        val executor = ReplyFailoverExecutor(sleeper = { delays.add(it) })
        var calls = 0

        val outcome = executor.execute(
            senderKey = "com.whatsapp|Andi",
            primary = primary,
            backup = null,
            isAutoReplyEnabled = { true },
            invokeAi = {
                calls++
                Result.success(AiReplyResult("Halo Andi", 120L, primary.provider, primary.modelId))
            },
            sendFallbackToCustomer = { error("Fallback must not be sent on success") },
            onDiagnostic = { _, _ -> }
        )

        assertTrue(outcome is FailoverOutcome.Success)
        val ok = outcome as FailoverOutcome.Success
        assertFalse(ok.usedBackup)
        assertEquals(1, calls)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun execute_primaryInvalidKey_switchesImmediatelyToBackupAndSucceeds() = runTest {
        val delays = mutableListOf<Long>()
        val diags = mutableListOf<Pair<DiagnosticStage, String>>()
        val executor = ReplyFailoverExecutor(sleeper = { delays.add(it) })
        val calledProviders = mutableListOf<AiProvider>()

        val outcome = executor.execute(
            senderKey = "com.whatsapp|Budi",
            primary = primary,
            backup = backup,
            isAutoReplyEnabled = { true },
            invokeAi = { ep ->
                calledProviders.add(ep.provider)
                if (ep.provider == primary.provider) {
                    Result.failure(IOException("API Key ditolak oleh Google Gemini (HTTP 401): ${ep.apiKey}"))
                } else {
                    Result.success(AiReplyResult("Halo dari cadangan", 200L, ep.provider, ep.modelId))
                }
            },
            sendFallbackToCustomer = { error("Fallback must not be sent when backup succeeds") },
            onDiagnostic = { stage, detail -> diags.add(stage to detail) }
        )

        assertTrue(outcome is FailoverOutcome.Success)
        val ok = outcome as FailoverOutcome.Success
        assertTrue(ok.usedBackup)
        assertTrue(ok.primaryKeyOrQuotaIssue)
        assertEquals(listOf(AiProvider.GOOGLE_GEMINI, AiProvider.OPENAI), calledProviders)
        assertTrue("No retry delay on HTTP 401", delays.isEmpty())
        assertTrue(diags.any { it.second.contains("Beralih dari key utama") })
        assertTrue(diags.none { it.second.contains("PrimaryDummyKey") || it.second.contains("BackupDummyKey") })
    }

    @Test
    fun execute_bothKeysFail_retriesProperlyAndRateLimitsFallback() = runTest {
        var now = 1_000_000L
        val delays = mutableListOf<Long>()
        val executor = ReplyFailoverExecutor(clock = { now }, sleeper = { delays.add(it) })
        val calls = mutableListOf<AiProvider>()
        var fallbackCalls = 0

        val first = executor.execute(
            senderKey = "com.whatsapp|Siti",
            primary = primary,
            backup = backup,
            isAutoReplyEnabled = { true },
            invokeAi = { ep ->
                calls.add(ep.provider)
                if (ep.provider == primary.provider) {
                    Result.failure(IOException("Koneksi gagal ke Gemini: timeout"))
                } else {
                    Result.failure(IOException("Error OpenAI (HTTP 503): unavailable"))
                }
            },
            sendFallbackToCustomer = {
                fallbackCalls++
                true
            },
            onDiagnostic = { _, _ -> }
        )

        assertTrue(first is FailoverOutcome.AllFailed)
        val f1 = first as FailoverOutcome.AllFailed
        assertEquals(FallbackStatus.SENT, f1.fallbackStatus)
        assertEquals(1, fallbackCalls)
        assertEquals(
            listOf(
                AiProvider.GOOGLE_GEMINI,
                AiProvider.GOOGLE_GEMINI,
                AiProvider.GOOGLE_GEMINI,
                AiProvider.OPENAI,
                AiProvider.OPENAI
            ),
            calls
        )
        assertEquals(listOf(3_000L, 10_000L, 3_000L), delays)

        // Within 30 min -> fallback is rate-limited
        now += 10 * 60_000L
        val second = executor.execute(
            senderKey = "com.whatsapp|Siti",
            primary = primary,
            backup = null,
            isAutoReplyEnabled = { true },
            invokeAi = { Result.failure(IOException("API Key ditolak (HTTP 401)")) },
            sendFallbackToCustomer = {
                fallbackCalls++
                true
            },
            onDiagnostic = { _, _ -> }
        )
        assertEquals(FallbackStatus.RATE_LIMITED, (second as FailoverOutcome.AllFailed).fallbackStatus)
        assertTrue(second.isKeyOrQuotaIssue)
        assertEquals(1, fallbackCalls)

        // After 30 min -> fallback allowed again
        now += 25 * 60_000L
        val third = executor.execute(
            senderKey = "com.whatsapp|Siti",
            primary = primary,
            backup = null,
            isAutoReplyEnabled = { true },
            invokeAi = { Result.failure(IOException("API Key ditolak (HTTP 401)")) },
            sendFallbackToCustomer = {
                fallbackCalls++
                true
            },
            onDiagnostic = { _, _ -> }
        )
        assertEquals(FallbackStatus.SENT, (third as FailoverOutcome.AllFailed).fallbackStatus)
        assertEquals(2, fallbackCalls)
    }

    @Test
    fun execute_cancelledWhenAutoReplyDisabledDuringWait() = runTest {
        var enabled = true
        val executor = ReplyFailoverExecutor(
            sleeper = { enabled = false }
        )
        var backupCalled = false
        var fallbackSent = false

        val outcome = executor.execute(
            senderKey = "com.whatsapp|Rina",
            primary = primary,
            backup = backup,
            isAutoReplyEnabled = { enabled },
            invokeAi = { ep ->
                if (ep.provider == backup.provider) backupCalled = true
                Result.failure(IOException("Koneksi gagal ke Gemini"))
            },
            sendFallbackToCustomer = {
                fallbackSent = true
                true
            },
            onDiagnostic = { _, _ -> }
        )

        assertEquals(FailoverOutcome.CancelledByUser, outcome)
        assertFalse(backupCalled)
        assertFalse(fallbackSent)
    }

    @Test
    fun backupKeyStorage_isSeparateFromPrimaryKey() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences(SecureKeyStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("balasai_settings", Context.MODE_PRIVATE).edit().clear().commit()

        val keyStore = SecureKeyStore(context)
        val repo = AppPreferencesRepository(context, keyStore, fallbackApiKeyProvider = { "" })

        repo.saveApiConfig(primary.apiKey, primary.modelId)
        repo.saveBackupApiConfig(backup.apiKey, backup.modelId)

        assertEquals(primary.apiKey, keyStore.getApiKey())
        assertEquals(backup.apiKey, keyStore.getBackupApiKey())
        assertTrue(repo.settings.value.hasBackupConfigured)
        assertEquals(AiProvider.OPENAI, repo.settings.value.backupProvider)
        assertEquals(backup.modelId, repo.settings.value.backupModel)

        // Clearing backup keeps primary intact
        repo.clearBackupApiKey()
        assertEquals(primary.apiKey, keyStore.getApiKey())
        assertEquals("", keyStore.getBackupApiKey())
        assertFalse(repo.settings.value.hasBackupConfigured)
    }
}
