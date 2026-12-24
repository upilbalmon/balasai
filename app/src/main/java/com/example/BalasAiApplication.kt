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
import com.example.data.ImportantChatRepository
import com.example.data.PromptContextSelector
import com.example.data.ReplyLogEntity
import com.example.data.ReplyLogRepository
import com.example.data.SecureKeyStore
import com.example.data.ServiceTicketDecision
import com.example.data.ServiceTicketRepository
import com.example.model.AppSettings
import com.example.model.ImportantCategory
import com.example.model.LogStatus
import com.example.service.AiEndpointConfig
import com.example.service.AutoReplyForegroundService
import com.example.service.DiagnosticStage
import com.example.service.FailoverOutcome
import com.example.service.FallbackStatus
import com.example.service.ListenerDiagnosticsTracker
import com.example.service.MessageFilterEngine
import com.example.service.OwnerAlertNotifier
import com.example.service.OwnerHandoffManager
import com.example.service.QueuedReplyTask
import com.example.service.ReplyFailoverExecutor
import com.example.service.ReplyQueueScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val DISPATCH_WAKE_LOCK_MS = 300_000L

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val secureKeyStore = SecureKeyStore(appContext)
    val preferencesRepository = AppPreferencesRepository(appContext, secureKeyStore)
    private val database = AppDatabase.getInstance(appContext)
    val replyLogRepository = ReplyLogRepository(database.replyLogDao())
    val importantChatRepository = ImportantChatRepository(database.importantChatDao())
    val gitHubSourceRepository = GitHubSourceRepository(appContext)
    val aiApiClient = AiApiClient()
    val filterEngine = MessageFilterEngine()
    val diagnosticsTracker = ListenerDiagnosticsTracker()
    val failoverExecutor = ReplyFailoverExecutor()
    val ownerHandoffManager = OwnerHandoffManager(appContext)
    val serviceTicketRepository = ServiceTicketRepository(appContext)

    /**
     * Menyusun system prompt akhir menggunakan data GitHub lokal (offline) bila diaktifkan,
     * memori percakapan singkat per pengirim, dan konteks status servis terverifikasi bila ada.
     */
    fun buildComposedPrompt(
        settings: AppSettings,
        incomingMessage: String,
        recentSentLogs: List<ReplyLogEntity> = emptyList(),
        serviceTicketContext: String = ""
    ): String {
        val conversationHistory = PromptContextSelector.formatConversationHistory(recentSentLogs)
        if (!settings.githubSourceEnabled) {
            return CustomRulesManager.composeFromSettings(
                settings = settings,
                conversationHistory = conversationHistory,
                serviceTicketContext = serviceTicketContext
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
            conversationHistory = conversationHistory,
            serviceTicketContext = serviceTicketContext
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

        val handoffKey = OwnerHandoffManager.buildSenderKey(task.packageName, task.senderName)
        if (settings.ownerHandoffEnabled && ownerHandoffManager.isPaused(handoffKey)) {
            finalizeTaskLog(
                task = task,
                status = LogStatus.SKIPPED,
                reason = "Dibatalkan karena pengirim diserahkan ke owner."
            )
            diagnosticsTracker.record(
                DiagnosticStage.FILTER_SKIP,
                "Dibatalkan saat kirim: pengirim dijeda untuk owner",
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

        // Periksa kode servis SRV-... dari tickets.json sebelum memanggil AI
        val ticketDecision = serviceTicketRepository.evaluateMessage(task.mergedMessage)
        if (ticketDecision is ServiceTicketDecision.EscalateNoStatus) {
            val safeText = ticketDecision.replyText
            val sent = sendRemoteInput(appContext, replyAction, safeText)
            if (sent) {
                filterEngine.recordReplySent(task.packageName, task.senderName, safeText)
                filterEngine.recordIncomingProcessed(task.packageName, task.senderName, task.latestMessage, task.latestTimestamp)
            }
            val upsert = importantChatRepository.recordOrMerge(
                senderKey = handoffKey,
                senderName = task.senderName,
                packageName = task.packageName,
                appLabel = task.appLabel,
                category = ImportantCategory.CEK_STATUS,
                summary = ticketDecision.summary,
                incomingMessage = task.mergedMessage,
                botReply = if (sent) safeText else ""
            )
            OwnerAlertNotifier.notifyOwnerHandoff(
                context = appContext,
                senderKey = handoffKey,
                senderName = task.senderName,
                incomingMessage = task.mergedMessage,
                pauseMinutes = settings.ownerHandoffPauseMinutes,
                category = upsert.mergedCategory,
                chatId = upsert.id,
                isPaused = ownerHandoffManager.isPaused(handoffKey),
                messageCount = upsert.messageCount,
                summary = upsert.summary
            )
            finalizeTaskLog(
                task = task,
                status = if (sent) LogStatus.SENT else LogStatus.FAILED,
                replyMessage = if (sent) safeText else "",
                providerName = "Tiket",
                modelId = "tickets.json",
                reason = ticketDecision.logReason
            )
            diagnosticsTracker.record(
                stage = if (sent) DiagnosticStage.SENT else DiagnosticStage.ERROR,
                detail = "${ticketDecision.logReason} (dicatat ke Chat Penting)",
                packageName = task.packageName,
                sender = task.senderName
            )
            return
        }

        val ticketPromptSection = when (ticketDecision) {
            is ServiceTicketDecision.Found -> ticketDecision.promptSection
            is ServiceTicketDecision.AskCode -> ticketDecision.promptSection
            else -> ""
        }

        val recentSentLogs = replyLogRepository.getRecentSentForSender(
            senderName = task.senderName,
            packageName = task.packageName
        )
        val composedPrompt = buildComposedPrompt(
            settings = settings,
            incomingMessage = task.mergedMessage,
            recentSentLogs = recentSentLogs,
            serviceTicketContext = ticketPromptSection
        )
        val primaryEndpoint = AiEndpointConfig(
            apiKey = settings.apiKey,
            provider = settings.detectedProvider,
            modelId = settings.selectedModel
        )
        val backupEndpoint = if (settings.hasBackupConfigured) {
            AiEndpointConfig(
                apiKey = settings.backupApiKey,
                provider = settings.backupProvider,
                modelId = settings.backupModel
            )
        } else {
            null
        }
        val senderKey = "${task.packageName}|${task.senderName}"

        val outcome = failoverExecutor.execute(
            senderKey = senderKey,
            primary = primaryEndpoint,
            backup = backupEndpoint,
            isAutoReplyEnabled = { preferencesRepository.settings.value.isEnabled },
            invokeAi = { endpoint ->
                aiApiClient.generateReply(
                    rawApiKey = endpoint.apiKey,
                    provider = endpoint.provider,
                    modelId = endpoint.modelId,
                    systemPrompt = composedPrompt,
                    senderName = task.senderName,
                    incomingMessage = task.mergedMessage,
                    replyLength = settings.replyLength,
                    systemPromptAlreadyComposed = true
                )
            },
            sendFallbackToCustomer = {
                val sentFallback = sendRemoteInput(
                    appContext,
                    replyAction,
                    ReplyFailoverExecutor.FALLBACK_REPLY_TEXT
                )
                if (sentFallback) {
                    filterEngine.recordReplySent(
                        task.packageName,
                        task.senderName,
                        ReplyFailoverExecutor.FALLBACK_REPLY_TEXT
                    )
                }
                sentFallback
            },
            onDiagnostic = { stage, detail ->
                diagnosticsTracker.record(
                    stage = stage,
                    detail = detail,
                    packageName = task.packageName,
                    sender = task.senderName
                )
            }
        )

        when (outcome) {
            is FailoverOutcome.Success -> {
                val aiReply = outcome.reply
                val parsed = OwnerHandoffManager.parseAndStripAiReply(aiReply.replyText)
                var safeReplyText = parsed.cleanReply
                    .ifBlank { settings.ownerHandoffReplyText }
                    .let(OwnerHandoffManager::stripAdminTagsOnly)
                    .ifBlank { settings.ownerHandoffReplyText }
                if (ticketDecision is ServiceTicketDecision.Found &&
                    !safeReplyText.contains(ticketDecision.trackingUrl, ignoreCase = true)
                ) {
                    safeReplyText = "$safeReplyText\n\nCek status servis: ${ticketDecision.trackingUrl}"
                }

                // Record both sent reply (echo shield) AND processed incoming text AFTER actual reply generation
                filterEngine.recordReplySent(task.packageName, task.senderName, safeReplyText)
                filterEngine.recordIncomingProcessed(task.packageName, task.senderName, task.latestMessage, task.latestTimestamp)
                val sent = sendRemoteInput(appContext, replyAction, safeReplyText)
                val msgPrefix = if (task.messageCount > 1) {
                    "Gabungan ${task.messageCount} pesan$waitedLabel"
                } else {
                    waitedLabel.removePrefix(" · ")
                }
                val backupNote = if (outcome.usedBackup) " · via cadangan" else ""
                val fullReason = (msgPrefix + backupNote).trim()

                // Pencatatan Chat Penting tetap berjalan walaupun sakelar jeda OFF
                val phraseMatch = OwnerHandoffManager.findMatchingPhraseWithCategory(
                    messageText = task.mergedMessage,
                    rawPhrases = settings.ownerHandoffPhrases
                )
                val aiDetection = parsed.detection
                val detectedCategory: ImportantCategory? = when {
                    aiDetection != null && phraseMatch != null ->
                        ImportantCategory.higherPriority(aiDetection.category, phraseMatch.category)
                    aiDetection != null -> aiDetection.category
                    phraseMatch != null -> phraseMatch.category
                    else -> null
                }
                if (detectedCategory != null) {
                    val summary = aiDetection?.summary?.takeIf { it.isNotBlank() }
                        ?: phraseMatch?.let { "Frasa pemicu: ${it.phrase}" }
                        ?: ""
                    val shouldPause = settings.ownerHandoffEnabled &&
                        (phraseMatch != null || detectedCategory.pausesBotWhenEnabled)
                    if (shouldPause) {
                        ownerHandoffManager.pauseSender(handoffKey, settings.ownerHandoffPauseMinutes)
                    }
                    val upsert = importantChatRepository.recordOrMerge(
                        senderKey = handoffKey,
                        senderName = task.senderName,
                        packageName = task.packageName,
                        appLabel = task.appLabel,
                        category = detectedCategory,
                        summary = summary,
                        incomingMessage = task.mergedMessage,
                        botReply = if (sent) safeReplyText else ""
                    )
                    OwnerAlertNotifier.notifyOwnerHandoff(
                        context = appContext,
                        senderKey = handoffKey,
                        senderName = task.senderName,
                        incomingMessage = task.mergedMessage,
                        pauseMinutes = settings.ownerHandoffPauseMinutes,
                        category = upsert.mergedCategory,
                        chatId = upsert.id,
                        isPaused = shouldPause || ownerHandoffManager.isPaused(handoffKey),
                        messageCount = upsert.messageCount,
                        summary = upsert.summary
                    )
                }

                if (sent) {
                    diagnosticsTracker.record(
                        DiagnosticStage.SENT,
                        "Terkirim via ${aiReply.provider.shortName} (${aiReply.latencyMs} ms$waitedLabel$backupNote)",
                        packageName = task.packageName,
                        sender = task.senderName
                    )
                    finalizeTaskLog(
                        task = task,
                        status = LogStatus.SENT,
                        replyMessage = safeReplyText,
                        providerName = aiReply.provider.shortName,
                        modelId = aiReply.modelId,
                        latencyMs = aiReply.latencyMs,
                        reason = fullReason
                    )
                    if (outcome.usedBackup && backupEndpoint != null) {
                        OwnerAlertNotifier.notifyBackupUsed(
                            context = appContext,
                            senderName = task.senderName,
                            primaryProvider = primaryEndpoint.provider,
                            backupProvider = backupEndpoint.provider,
                            isKeyOrQuotaIssue = outcome.primaryKeyOrQuotaIssue
                        )
                    }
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
                        replyMessage = safeReplyText,
                        providerName = aiReply.provider.shortName,
                        modelId = aiReply.modelId,
                        latencyMs = aiReply.latencyMs,
                        reason = "Gagal mengirim balasan melalui PendingIntent RemoteInput."
                    )
                }
            }

            FailoverOutcome.CancelledByUser -> {
                finalizeTaskLog(
                    task = task,
                    status = LogStatus.SKIPPED,
                    reason = "Dibatalkan karena auto-responder dimatikan saat menunggu percobaan ulang."
                )
            }

            is FailoverOutcome.AllFailed -> {
                val failProvider = backupEndpoint?.provider ?: primaryEndpoint.provider
                val failModel = backupEndpoint?.modelId ?: primaryEndpoint.modelId
                val fallbackNote = when (outcome.fallbackStatus) {
                    FallbackStatus.SENT -> " (balasan cadangan terkirim)"
                    FallbackStatus.RATE_LIMITED -> " (balasan cadangan dilewati: batas 30 mnt)"
                    FallbackStatus.SEND_FAILED -> " (balasan cadangan gagal dikirim)"
                }
                finalizeTaskLog(
                    task = task,
                    status = LogStatus.FAILED,
                    providerName = failProvider.shortName,
                    modelId = failModel,
                    reason = outcome.finalErrorSummary + fallbackNote
                )

                // Cadangan deteksi frasa pemicu saat AI gagal
                val phraseMatch = OwnerHandoffManager.findMatchingPhraseWithCategory(
                    messageText = task.mergedMessage,
                    rawPhrases = settings.ownerHandoffPhrases
                )
                if (phraseMatch != null) {
                    val shouldPause = settings.ownerHandoffEnabled
                    if (shouldPause) {
                        ownerHandoffManager.pauseSender(handoffKey, settings.ownerHandoffPauseMinutes)
                    }
                    val upsert = importantChatRepository.recordOrMerge(
                        senderKey = handoffKey,
                        senderName = task.senderName,
                        packageName = task.packageName,
                        appLabel = task.appLabel,
                        category = phraseMatch.category,
                        summary = "AI gagal membalas · frasa: ${phraseMatch.phrase}",
                        incomingMessage = task.mergedMessage,
                        botReply = if (outcome.fallbackStatus == FallbackStatus.SENT) {
                            ReplyFailoverExecutor.FALLBACK_REPLY_TEXT
                        } else {
                            ""
                        }
                    )
                    OwnerAlertNotifier.notifyOwnerHandoff(
                        context = appContext,
                        senderKey = handoffKey,
                        senderName = task.senderName,
                        incomingMessage = task.mergedMessage,
                        pauseMinutes = settings.ownerHandoffPauseMinutes,
                        category = upsert.mergedCategory,
                        chatId = upsert.id,
                        isPaused = shouldPause || ownerHandoffManager.isPaused(handoffKey),
                        messageCount = upsert.messageCount,
                        summary = upsert.summary
                    )
                } else {
                    OwnerAlertNotifier.notifyAllFailed(
                        context = appContext,
                        senderName = task.senderName,
                        errorSummary = outcome.finalErrorSummary,
                        isKeyOrQuotaIssue = outcome.isKeyOrQuotaIssue
                    )
                }
            }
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

    internal fun sendRemoteInput(
        context: Context,
        action: Notification.Action,
        replyText: String
    ): Boolean {
        val sanitized = OwnerHandoffManager.stripAdminTagsOnly(replyText)
        if (sanitized.isBlank()) return false
        val remoteInputs = action.remoteInputs ?: return false
        val pendingIntent = action.actionIntent ?: return false
        return try {
            val fillInIntent = Intent()
            val bundle = Bundle()
            for (input: RemoteInput in remoteInputs) {
                bundle.putCharSequence(input.resultKey, sanitized)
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
