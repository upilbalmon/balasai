package com.example.service

import com.example.data.AiReplyResult
import com.example.model.AiProvider
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap

enum class FallbackStatus {
    SENT,
    RATE_LIMITED,
    SEND_FAILED
}

data class AiEndpointConfig(
    val apiKey: String,
    val provider: AiProvider,
    val modelId: String
)

sealed interface FailoverOutcome {
    data class Success(
        val reply: AiReplyResult,
        val usedBackup: Boolean,
        val primaryErrorSummary: String? = null,
        val primaryKeyOrQuotaIssue: Boolean = false
    ) : FailoverOutcome

    data object CancelledByUser : FailoverOutcome

    data class AllFailed(
        val primaryErrorSummary: String,
        val finalErrorSummary: String,
        val isKeyOrQuotaIssue: Boolean,
        val fallbackStatus: FallbackStatus
    ) : FailoverOutcome
}

/**
 * Menangani percobaan ulang key utama (3x: jeda 3 dtk, 10 dtk), perpindahan ke key cadangan
 * (2x: jeda 3 dtk), serta balasan cadangan ke pelanggan (maks. 1x per pengirim tiap 30 menit).
 */
class ReplyFailoverExecutor(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { delay(it) }
) {
    private val lastFallbackSentBySender = ConcurrentHashMap<String, Long>()

    suspend fun execute(
        senderKey: String,
        primary: AiEndpointConfig,
        backup: AiEndpointConfig?,
        isAutoReplyEnabled: () -> Boolean,
        invokeAi: suspend (AiEndpointConfig) -> Result<AiReplyResult>,
        sendFallbackToCustomer: () -> Boolean,
        onDiagnostic: (DiagnosticStage, String) -> Unit
    ): FailoverOutcome {
        val secrets = listOfNotNull(primary.apiKey, backup?.apiKey)
            .filter { it.length >= 4 }

        // 1. Key utama: maksimal 3 percobaan, jeda 3 detik lalu 10 detik
        var primaryError = "Gagal menghubungi penyedia AI."
        var primaryKeyOrQuota = false
        val primaryDelays = PRIMARY_RETRY_DELAYS_MS
        val primaryMaxAttempts = primaryDelays.size + 1

        for (attempt in 1..primaryMaxAttempts) {
            if (!isAutoReplyEnabled()) {
                onDiagnostic(DiagnosticStage.FILTER_SKIP, "Dibatalkan sebelum percobaan utama $attempt/$primaryMaxAttempts: auto-reply nonaktif")
                return FailoverOutcome.CancelledByUser
            }
            val result = invokeAi(primary)
            val reply = result.getOrNull()
            if (reply != null) {
                onDiagnostic(
                    DiagnosticStage.FGS,
                    "AI utama berhasil (${primary.provider.shortName}, percobaan $attempt/$primaryMaxAttempts)"
                )
                return FailoverOutcome.Success(
                    reply = reply,
                    usedBackup = false
                )
            }

            primaryError = sanitizeErrorSummary(result.exceptionOrNull()?.message, secrets)
            primaryKeyOrQuota = primaryKeyOrQuota || isKeyOrQuotaError(primaryError)
            val canRetry = attempt < primaryMaxAttempts && shouldRetry(primaryError)
            onDiagnostic(
                DiagnosticStage.ERROR,
                "Percobaan utama $attempt/$primaryMaxAttempts gagal (${primary.provider.shortName}, retry=$canRetry): $primaryError"
            )
            if (!canRetry) break

            val waitMs = primaryDelays[attempt - 1]
            onDiagnostic(
                DiagnosticStage.FGS,
                "Menunggu ${waitMs / 1000L} dtk sebelum percobaan utama ${attempt + 1}/$primaryMaxAttempts"
            )
            sleeper(waitMs)
            if (!isAutoReplyEnabled()) {
                onDiagnostic(DiagnosticStage.FILTER_SKIP, "Dibatalkan saat menunggu percobaan utama: auto-reply nonaktif")
                return FailoverOutcome.CancelledByUser
            }
        }

        // 2. Key cadangan (opsional): maksimal 2 percobaan, jeda 3 detik
        var finalError = primaryError
        var anyKeyOrQuota = primaryKeyOrQuota
        if (backup != null && backup.apiKey.isNotBlank() && backup.provider != AiProvider.UNKNOWN && backup.modelId.isNotBlank()) {
            if (!isAutoReplyEnabled()) {
                onDiagnostic(DiagnosticStage.FILTER_SKIP, "Dibatalkan sebelum beralih ke key cadangan: auto-reply nonaktif")
                return FailoverOutcome.CancelledByUser
            }
            onDiagnostic(
                DiagnosticStage.FGS,
                "Beralih dari key utama (${primary.provider.shortName}) ke key cadangan (${backup.provider.shortName})"
            )

            val backupDelays = BACKUP_RETRY_DELAYS_MS
            val backupMaxAttempts = backupDelays.size + 1

            for (attempt in 1..backupMaxAttempts) {
                if (!isAutoReplyEnabled()) {
                    onDiagnostic(DiagnosticStage.FILTER_SKIP, "Dibatalkan sebelum percobaan cadangan $attempt/$backupMaxAttempts: auto-reply nonaktif")
                    return FailoverOutcome.CancelledByUser
                }
                val result = invokeAi(backup)
                val reply = result.getOrNull()
                if (reply != null) {
                    onDiagnostic(
                        DiagnosticStage.FGS,
                        "AI cadangan berhasil (${backup.provider.shortName}, percobaan $attempt/$backupMaxAttempts)"
                    )
                    return FailoverOutcome.Success(
                        reply = reply,
                        usedBackup = true,
                        primaryErrorSummary = primaryError,
                        primaryKeyOrQuotaIssue = primaryKeyOrQuota
                    )
                }

                finalError = sanitizeErrorSummary(result.exceptionOrNull()?.message, secrets)
                anyKeyOrQuota = anyKeyOrQuota || isKeyOrQuotaError(finalError)
                val canRetry = attempt < backupMaxAttempts && shouldRetry(finalError)
                onDiagnostic(
                    DiagnosticStage.ERROR,
                    "Percobaan cadangan $attempt/$backupMaxAttempts gagal (${backup.provider.shortName}, retry=$canRetry): $finalError"
                )
                if (!canRetry) break

                val waitMs = backupDelays[attempt - 1]
                onDiagnostic(
                    DiagnosticStage.FGS,
                    "Menunggu ${waitMs / 1000L} dtk sebelum percobaan cadangan ${attempt + 1}/$backupMaxAttempts"
                )
                sleeper(waitMs)
                if (!isAutoReplyEnabled()) {
                    onDiagnostic(DiagnosticStage.FILTER_SKIP, "Dibatalkan saat menunggu percobaan cadangan: auto-reply nonaktif")
                    return FailoverOutcome.CancelledByUser
                }
            }
        }

        // 3. Balasan cadangan ke pelanggan (maks. 1x per pengirim tiap 30 menit)
        if (!isAutoReplyEnabled()) {
            onDiagnostic(DiagnosticStage.FILTER_SKIP, "Dibatalkan sebelum mengirim balasan cadangan: auto-reply nonaktif")
            return FailoverOutcome.CancelledByUser
        }

        val fallbackStatus = if (canSendFallback(senderKey)) {
            val sent = runCatching { sendFallbackToCustomer() }.getOrDefault(false)
            if (sent) {
                recordFallbackSent(senderKey)
                onDiagnostic(DiagnosticStage.FGS, "Balasan cadangan terkirim ke pelanggan")
                FallbackStatus.SENT
            } else {
                onDiagnostic(DiagnosticStage.ERROR, "Balasan cadangan gagal dikirim lewat RemoteInput")
                FallbackStatus.SEND_FAILED
            }
        } else {
            onDiagnostic(DiagnosticStage.FILTER_SKIP, "Balasan cadangan dilewati (batas 1x per 30 menit per pengirim)")
            FallbackStatus.RATE_LIMITED
        }

        return FailoverOutcome.AllFailed(
            primaryErrorSummary = primaryError,
            finalErrorSummary = finalError,
            isKeyOrQuotaIssue = anyKeyOrQuota,
            fallbackStatus = fallbackStatus
        )
    }

    fun canSendFallback(senderKey: String): Boolean {
        val last = lastFallbackSentBySender[senderKey] ?: return true
        return (clock() - last) >= FALLBACK_COOLDOWN_MS
    }

    fun recordFallbackSent(senderKey: String) {
        lastFallbackSentBySender[senderKey] = clock()
    }

    companion object {
        const val FALLBACK_REPLY_TEXT =
            "Mohon maaf Kak, pesannya sudah kami terima. Admin akan segera membalas."
        const val FALLBACK_COOLDOWN_MS = 30 * 60 * 1000L
        val PRIMARY_RETRY_DELAYS_MS: List<Long> = listOf(3_000L, 10_000L)
        val BACKUP_RETRY_DELAYS_MS: List<Long> = listOf(3_000L)

        private val NON_RETRYABLE_HTTP_REGEX =
            Regex("""\bHTTP\s+(400|401|402|403|404)\b""", RegexOption.IGNORE_CASE)
        private val RETRYABLE_HTTP_REGEX =
            Regex("""\bHTTP\s+(408|429|5\d{2})\b""", RegexOption.IGNORE_CASE)
        private val KEY_OR_QUOTA_HTTP_REGEX =
            Regex("""\bHTTP\s+(401|402|403|429)\b""", RegexOption.IGNORE_CASE)
        private val SECRET_PATTERN_REGEX = Regex(
            """(AIza[A-Za-z0-9_-]{8,}|AQ\.[A-Za-z0-9._~+-]{8,}|sk-(?:ant-|proj-|svcacct-)?[A-Za-z0-9_-]{8,}|gsk_[A-Za-z0-9_-]{8,}|xai-[A-Za-z0-9_-]{8,})"""
        )

        fun shouldRetry(errorMessage: String): Boolean {
            if (errorMessage.isBlank()) return false
            val lower = errorMessage.lowercase()
            if (NON_RETRYABLE_HTTP_REGEX.containsMatchIn(errorMessage)) return false
            if (lower.contains("quota") || lower.contains("credit")) return false
            if (lower.contains("koneksi gagal") || lower.contains("balasan kosong")) return true
            return RETRYABLE_HTTP_REGEX.containsMatchIn(errorMessage)
        }

        fun isKeyOrQuotaError(errorMessage: String): Boolean {
            if (errorMessage.isBlank()) return false
            val lower = errorMessage.lowercase()
            if (KEY_OR_QUOTA_HTTP_REGEX.containsMatchIn(errorMessage)) return true
            return listOf(
                "quota",
                "kuota",
                "credit",
                "api key ditolak",
                "invalid api key",
                "unauthorized",
                "forbidden",
                "billing"
            ).any { lower.contains(it) }
        }

        fun sanitizeErrorSummary(
            rawMessage: String?,
            secrets: List<String> = emptyList(),
            maxLength: Int = 140
        ): String {
            var cleaned = rawMessage.orEmpty()
                .replace(Regex("[\\r\\n]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            secrets.filter { it.length >= 4 }.forEach { secret ->
                cleaned = cleaned.replace(secret, "[REDACTED]")
            }
            cleaned = cleaned.replace(SECRET_PATTERN_REGEX, "[REDACTED]")
            if (cleaned.isEmpty()) return "Gagal menghubungi penyedia AI."
            return if (cleaned.length <= maxLength) cleaned else cleaned.take(maxLength).trimEnd() + "…"
        }
    }
}
