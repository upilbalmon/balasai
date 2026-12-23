package com.example

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import com.example.data.AiApiClient
import com.example.data.AppDatabase
import com.example.data.AppPreferencesRepository
import com.example.data.CustomRulesManager
import com.example.data.GitHubSourceRepository
import com.example.data.PromptContextSelector
import com.example.data.ReplyLogEntity
import com.example.data.ReplyLogRepository
import com.example.data.SecureKeyStore
import com.example.model.AppSettings
import com.example.model.LogStatus
import com.example.service.AutoReplyForegroundService
import com.example.service.DiagnosticStage
import com.example.service.ListenerDiagnosticsTracker
import com.example.service.MessageFilterEngine
import com.example.service.QueuedReplyTask
import com.example.service.ReplyQueueScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val DISPATCH_WAKE_LOCK_MS = 90_000L

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val secureKeyStore = SecureKeyStore(appContext)
    val preferencesRepository = AppPreferencesRepository(appContext, secureKeyStore)
    private val database = AppDatabase.getInstance(appContext)
    val replyLogRepository = ReplyLogRepository(database.replyLogDao())
    val gitHubSourceRepository = GitHubSourceRepository(appContext)
    val aiApiClient = AiApiClient()
    val filterEngine = MessageFilterEngine()
    val diagnosticsTracker = ListenerDiagnosticsTracker()

    /**
     * Menyusun system prompt akhir menggunakan data GitHub lokal (offline) bila diaktifkan
     * serta memori percakapan singkat per pengirim.
     */
    fun buildComposedPrompt(
        settings: AppSettings,
        incomingMessage: String,
        recentSentLogs: List<ReplyLogEntity> = emptyList()
    ): String {
        val conversationHistory = PromptContextSelector.formatConversationHistory(recentSentLogs)
        if (!settings.githubSourceEnabled) {
            return CustomRulesManager.composeFromSettings(
                settings = settings,
                conversationHistory = conversationHistory
            )
        }
        val manifest = gitHubSourceRepository.loadManifest()
        val documents = gitHubSourceRepository.loadDocuments(manifest)
        val enabledPaths = if (settings.githubHasSyncedOnce) {
            settings.githubSelectedPaths
        } else {
            emptySet()
        }
        val keywordQuery = PromptContextSelector.buildKeywordMatchingText(
            currentMessage = incomingMessage,
            recentLogs = recentSentLogs
        )
        val selected = PromptContextSelector.selectContext(
            incomingMessage = keywordQuery,
            documents = documents,
            enabledPaths = enabledPaths
        )
        return CustomRulesManager.composeFromSettings(
            settings = settings,
            githubContext = if (selected.hasAnyContent) selected else null,
            conversationHistory = conversationHistory
        )
    }

    /**
     * Application-scoped scheduler so pending per-sender delay timers survive
     * NotificationListenerService rebinds and stay independent from FGS lifecycle.
     */
    val replyQueueScheduler: ReplyQueueScheduler<Notification.Action> = ReplyQueueScheduler(
        scope = appScope,
        onReadyToSend = { task -> dispatchQueuedReply(task) }
    )

    private suspend fun dispatchQueuedReply(task: QueuedReplyTask<Notification.Action>) {
        // Jaga CPU tetap hidup sampai panggilan AI dan pengiriman selesai (layar mati).
        val wakeLock = (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BalasAI::DispatchWakeLock")
        wakeLock.acquire(DISPATCH_WAKE_LOCK_MS)
        try {
            sendQueuedReply(task)
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private suspend fun sendQueuedReply(task: QueuedReplyTask<Notification.Action>) {
        val settings = preferencesRepository.settings.value
        val waitedSec = (task.actualWaitedMs / 1000L).toInt()
        val waitedLabel = if (task.delaySeconds > 0) " · jeda ${waitedSec} dtk" else ""

        if (!settings.isEnabled) {
            finalizeTaskLog(
                task = task,
                status = LogStatus.SKIPPED,
                reason = "Dibatalkan karena auto-responder dimatikan sebelum waktu kirim."
            )
            diagnosticsTracker.record(
                DiagnosticStage.FILTER_SKIP,
                "Dibatalkan saat kirim: auto-responder nonaktif",
                packageName = task.packageName,
                sender = task.senderName
            )
            return
        }

        if (!settings.isConfigured) {
            finalizeTaskLog(
                task = task,
                status = LogStatus.FAILED,
                reason = "API Key atau model belum dikonfigurasi saat waktu kirim tiba."
            )
            diagnosticsTracker.record(
                DiagnosticStage.ERROR,
                "API Key/model belum lengkap saat kirim",
                packageName = task.packageName,
                sender = task.senderName
            )
            return
        }

        val replyAction = task.payload
        if (replyAction == null) {
            finalizeTaskLog(
                task = task,
                status = LogStatus.FAILED,
                reason = "Aksi balas cepat (RemoteInput) tidak tersedia."
            )
            diagnosticsTracker.record(
                DiagnosticStage.NO_ACTION,
                "RemoteInput hilang saat timer selesai",
                packageName = task.packageName,
                sender = task.senderName
            )
            return
        }

        val recentSentLogs = replyLogRepository.getRecentSentForSender(
            senderName = task.senderName,
            packageName = task.packageName
        )
        val composedPrompt = buildComposedPrompt(
            settings = settings,
            incomingMessage = task.mergedMessage,
            recentSentLogs = recentSentLogs
        )
        val result = aiApiClient.generateReply(
            rawApiKey = settings.apiKey,
            provider = settings.detectedProvider,
            modelId = settings.selectedModel,
            systemPrompt = composedPrompt,
            senderName = task.senderName,
            incomingMessage = task.mergedMessage,
            replyLength = settings.replyLength,
            systemPromptAlreadyComposed = true
        )

        result.onSuccess { aiReply ->
            // Record both sent reply (echo shield) AND processed incoming text AFTER actual reply generation
            filterEngine.recordReplySent(task.packageName, task.senderName, aiReply.replyText)
            filterEngine.recordIncomingProcessed(task.packageName, task.senderName, task.latestMessage, task.latestTimestamp)
            val sent = sendRemoteInput(appContext, replyAction, aiReply.replyText)
            val msgPrefix = if (task.messageCount > 1) {
                "Gabungan ${task.messageCount} pesan$waitedLabel"
            } else {
                waitedLabel.removePrefix(" · ")
            }
            if (sent) {
                diagnosticsTracker.record(
                    DiagnosticStage.SENT,
                    "Terkirim via ${aiReply.provider.shortName} (${aiReply.latencyMs} ms$waitedLabel)",
                    packageName = task.packageName,
                    sender = task.senderName
                )
                finalizeTaskLog(
                    task = task,
                    status = LogStatus.SENT,
                    replyMessage = aiReply.replyText,
                    providerName = aiReply.provider.shortName,
                    modelId = aiReply.modelId,
                    latencyMs = aiReply.latencyMs,
                    reason = msgPrefix
                )
            } else {
                diagnosticsTracker.record(
                    DiagnosticStage.ERROR,
                    "PendingIntent RemoteInput gagal terkirim",
                    packageName = task.packageName,
                    sender = task.senderName
                )
                finalizeTaskLog(
                    task = task,
                    status = LogStatus.FAILED,
                    replyMessage = aiReply.replyText,
                    providerName = aiReply.provider.shortName,
                    modelId = aiReply.modelId,
                    latencyMs = aiReply.latencyMs,
                    reason = "Gagal mengirim balasan melalui PendingIntent RemoteInput."
                )
            }
        }.onFailure { err ->
            val errMsg = err.message ?: "Gagal menghubungi penyedia AI."
            diagnosticsTracker.record(
                DiagnosticStage.ERROR,
                "Gagal AI: $errMsg",
                packageName = task.packageName,
                sender = task.senderName
            )
            finalizeTaskLog(
                task = task,
                status = LogStatus.FAILED,
                providerName = settings.detectedProvider.shortName,
                modelId = settings.selectedModel,
                reason = errMsg
            )
        }
    }

    suspend fun cancelPendingReply(senderKey: String) {
        val removed = replyQueueScheduler.cancel(senderKey) ?: return
        diagnosticsTracker.record(
            DiagnosticStage.FILTER_SKIP,
            "Antrean dibatalkan manual oleh pengguna",
            packageName = removed.packageName,
            sender = removed.senderName
        )
        if (removed.logRowId > 0L) {
            val existing = replyLogRepository.getById(removed.logRowId)
            if (existing != null) {
                replyLogRepository.update(
                    existing.copy(
                        status = LogStatus.SKIPPED.name,
                        reason = "Dibatalkan manual oleh pengguna sebelum waktu kirim."
                    )
                )
            }
        }
    }

    private suspend fun finalizeTaskLog(
        task: QueuedReplyTask<Notification.Action>,
        status: LogStatus,
        replyMessage: String = "",
        providerName: String = "",
        modelId: String = "",
        latencyMs: Long = 0L,
        reason: String = ""
    ) {
        val existing = if (task.logRowId > 0L) replyLogRepository.getById(task.logRowId) else null
        if (existing != null) {
            replyLogRepository.update(
                existing.copy(
                    incomingMessage = task.mergedMessage,
                    replyMessage = replyMessage,
                    providerName = providerName.ifBlank { existing.providerName },
                    modelId = modelId.ifBlank { existing.modelId },
                    status = status.name,
                    reason = reason,
                    latencyMs = latencyMs,
                    timestamp = System.currentTimeMillis()
                )
            )
        } else {
            replyLogRepository.insert(
                ReplyLogEntity(
                    packageName = task.packageName,
                    appLabel = task.appLabel,
                    senderName = task.senderName,
                    incomingMessage = task.mergedMessage,
                    replyMessage = replyMessage,
                    providerName = providerName,
                    modelId = modelId,
                    status = status.name,
                    reason = reason,
                    latencyMs = latencyMs,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
    }

    private fun sendRemoteInput(
        context: Context,
        action: Notification.Action,
        replyText: String
    ): Boolean {
        val remoteInputs = action.remoteInputs ?: return false
        val pendingIntent = action.actionIntent ?: return false
        return try {
            val fillInIntent = Intent()
            val bundle = Bundle()
            for (input: RemoteInput in remoteInputs) {
                bundle.putCharSequence(input.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(remoteInputs, fillInIntent, bundle)
            pendingIntent.send(context, 0, fillInIntent)
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun syncForegroundServiceState() {
        appScope.launch(Dispatchers.Main) {
            if (preferencesRepository.settings.value.isEnabled) {
                AutoReplyForegroundService.startSafely(appContext, diagnosticsTracker)
            } else {
                AutoReplyForegroundService.stop(appContext)
            }
        }
    }
}

class BalasAiApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // NOTE: Do NOT call startForegroundService() from Application.onCreate(),
        // because Android 12–16 throws ForegroundServiceStartNotAllowedException when
        // the OS wakes the process in the background to bind NotificationListenerService.
    }
}
