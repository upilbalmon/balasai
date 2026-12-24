package com.example.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.example.BalasAiApplication
import com.example.data.ReplyLogEntity
import com.example.data.ServiceTicketRepository
import com.example.model.ImportantCategory
import com.example.model.LogStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Strictly decoupled NotificationListenerService:
 * - Captures WhatsApp & WhatsApp Business notifications immediately.
 * - Never blocks on or crashes from Foreground Service startup/stop state.
 * - Logs every lifecycle and pipeline stage into ListenerDiagnosticsTracker.
 * - Routes allowed events straight into the app-scoped ReplyQueueScheduler.
 */
class WhatsAppNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        val container = (application as? BalasAiApplication)?.container
        container?.diagnosticsTracker?.record(
            DiagnosticStage.CONNECTED,
            "NotificationListenerService terhubung ke sistem"
        )
        if (container != null && container.preferencesRepository.settings.value.isEnabled) {
            AutoReplyForegroundService.startSafely(applicationContext, container.diagnosticsTracker)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isConnected.value = false
        (application as? BalasAiApplication)?.container?.diagnosticsTracker?.record(
            DiagnosticStage.DISCONNECTED,
            "Koneksi listener terputus; mencoba rebind otomatis"
        )
        // Safely request OS rebind when transiently disconnected
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                requestRebind(ComponentName(this, WhatsAppNotificationListenerService::class.java))
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        _isConnected.value = false
        serviceScope.cancel()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBarNotification = sbn ?: return
        val pkg = statusBarNotification.packageName ?: return
        if (pkg != MessageFilterEngine.PKG_WHATSAPP && pkg != MessageFilterEngine.PKG_WHATSAPP_BUSINESS) {
            return
        }

        val container = (application as? BalasAiApplication)?.container ?: return
        val diag = container.diagnosticsTracker
        val notification = statusBarNotification.notification ?: return
        val settings = container.preferencesRepository.settings.value

        val isSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        val replyAction = findReplyAction(notification)
        val extracted = extractMessage(notification, pkg, container.filterEngine)

        if (isSummary) {
            diag.record(
                DiagnosticStage.FILTER_SKIP,
                "Ringkasan grup (FLAG_GROUP_SUMMARY) dilewati",
                packageName = pkg,
                sender = extracted?.senderName.orEmpty()
            )
            return
        }

        if (extracted == null) {
            diag.record(
                DiagnosticStage.FILTER_SKIP,
                "Ekstraksi kosong (title/text tidak terbaca)",
                packageName = pkg
            )
            return
        }

        // Always log RECEIVED before filter decisions so users know OS delivered the event
        val preview = extracted.messageText.take(40)
        diag.record(
            DiagnosticStage.RECEIVED,
            "\"$preview\" | grp=${extracted.isGroupConversation} | reply=${replyAction != null}",
            packageName = pkg,
            sender = extracted.senderName
        )

        val decision = container.filterEngine.evaluate(extracted, settings)
        when (decision) {
            is FilterDecision.Skip -> {
                diag.record(
                    DiagnosticStage.FILTER_SKIP,
                    "[${decision.code}] ${decision.reason}",
                    packageName = pkg,
                    sender = extracted.senderName
                )
                if (decision.shouldLog) {
                    serviceScope.launch {
                        container.replyLogRepository.insert(
                            ReplyLogEntity(
                                packageName = pkg,
                                appLabel = MessageFilterEngine.appLabelFor(pkg),
                                senderName = extracted.senderName,
                                incomingMessage = extracted.messageText,
                                status = LogStatus.SKIPPED.name,
                                reason = decision.reason,
                                providerName = settings.detectedProvider.shortName,
                                modelId = settings.selectedModel
                            )
                        )
                    }
                }
                return
            }

            FilterDecision.Allow -> Unit
        }

        if (settings.ownerHandoffEnabled) {
            val handoffKey = OwnerHandoffManager.buildSenderKey(pkg, extracted.senderName)
            if (container.ownerHandoffManager.isPaused(handoffKey)) {
                val remMin = container.ownerHandoffManager.remainingMinutes(handoffKey)
                val reason = "Auto-reply dijeda (diserahkan ke owner, sisa $remMin mnt)"
                diag.record(
                    DiagnosticStage.FILTER_SKIP,
                    "[OWNER_PAUSE] $reason",
                    packageName = pkg,
                    sender = extracted.senderName
                )
                serviceScope.launch {
                    val followUpMatch = OwnerHandoffManager.findMatchingPhraseWithCategory(
                        messageText = extracted.messageText,
                        rawPhrases = settings.ownerHandoffPhrases
                    )
                    val upsert = container.importantChatRepository.recordOrMerge(
                        senderKey = handoffKey,
                        senderName = extracted.senderName,
                        packageName = pkg,
                        appLabel = MessageFilterEngine.appLabelFor(pkg),
                        category = followUpMatch?.category ?: ImportantCategory.CARI_ADMIN,
                        summary = followUpMatch?.let { "Pesan lanjutan · frasa: ${it.phrase}" } ?: "",
                        incomingMessage = extracted.messageText,
                        botReply = ""
                    )
                    OwnerAlertNotifier.notifyOwnerHandoff(
                        context = applicationContext,
                        senderKey = handoffKey,
                        senderName = extracted.senderName,
                        incomingMessage = extracted.messageText,
                        pauseMinutes = remMin.coerceAtLeast(1),
                        category = upsert.mergedCategory,
                        chatId = upsert.id,
                        isPaused = true,
                        messageCount = upsert.messageCount,
                        summary = upsert.summary
                    )
                    container.replyLogRepository.insert(
                        ReplyLogEntity(
                            packageName = pkg,
                            appLabel = MessageFilterEngine.appLabelFor(pkg),
                            senderName = extracted.senderName,
                            incomingMessage = extracted.messageText,
                            status = LogStatus.SKIPPED.name,
                            reason = reason,
                            providerName = settings.detectedProvider.shortName,
                            modelId = settings.selectedModel
                        )
                    )
                }
                return
            }

            val rawPhraseMatch = OwnerHandoffManager.findMatchingPhraseWithCategory(
                messageText = extracted.messageText,
                rawPhrases = settings.ownerHandoffPhrases
            )
            val hasServiceCode = ServiceTicketRepository.extractServiceCodes(extracted.messageText).isNotEmpty()
            val phraseMatch = if (hasServiceCode && rawPhraseMatch?.category == ImportantCategory.CEK_STATUS) {
                null
            } else {
                rawPhraseMatch
            }
            if (phraseMatch != null) {
                val matchedPhrase = phraseMatch.phrase
                val matchedCategory = phraseMatch.category
                val pauseMinutes = settings.ownerHandoffPauseMinutes
                val fixedReply = settings.ownerHandoffReplyText
                container.ownerHandoffManager.pauseSender(handoffKey, pauseMinutes)

                // Batalkan balasan pengirim ini yang masih ada di antrean
                val queueKey = container.replyQueueScheduler.buildSenderKey(pkg, extracted.senderName)
                val cancelled = container.replyQueueScheduler.cancel(queueKey)
                if (cancelled != null && cancelled.logRowId > 0L) {
                    serviceScope.launch {
                        container.replyLogRepository.getById(cancelled.logRowId)?.let { existing ->
                            container.replyLogRepository.update(
                                existing.copy(
                                    status = LogStatus.SKIPPED.name,
                                    reason = "Dibatalkan karena pengirim diserahkan ke owner."
                                )
                            )
                        }
                    }
                }

                val sent = if (replyAction != null) {
                    container.sendRemoteInput(applicationContext, replyAction, fixedReply)
                } else {
                    false
                }

                if (sent) {
                    container.filterEngine.recordReplySent(pkg, extracted.senderName, fixedReply)
                    container.filterEngine.recordIncomingProcessed(
                        pkg,
                        extracted.senderName,
                        extracted.messageText,
                        extracted.messageTimestamp
                    )
                    diag.record(
                        DiagnosticStage.SENT,
                        "Serahkan ke owner [${matchedCategory.name}] (frasa: \"$matchedPhrase\", jeda $pauseMinutes mnt)",
                        packageName = pkg,
                        sender = extracted.senderName
                    )
                } else {
                    diag.record(
                        if (replyAction == null) DiagnosticStage.NO_ACTION else DiagnosticStage.ERROR,
                        "Serahkan ke owner: balasan tetap gagal dikirim (frasa: \"$matchedPhrase\")",
                        packageName = pkg,
                        sender = extracted.senderName
                    )
                }

                serviceScope.launch {
                    val upsert = container.importantChatRepository.recordOrMerge(
                        senderKey = handoffKey,
                        senderName = extracted.senderName,
                        packageName = pkg,
                        appLabel = MessageFilterEngine.appLabelFor(pkg),
                        category = matchedCategory,
                        summary = "Frasa pemicu: $matchedPhrase",
                        incomingMessage = extracted.messageText,
                        botReply = if (sent) fixedReply else ""
                    )
                    OwnerAlertNotifier.notifyOwnerHandoff(
                        context = applicationContext,
                        senderKey = handoffKey,
                        senderName = extracted.senderName,
                        incomingMessage = extracted.messageText,
                        pauseMinutes = pauseMinutes,
                        category = upsert.mergedCategory,
                        chatId = upsert.id,
                        isPaused = true,
                        messageCount = upsert.messageCount,
                        summary = upsert.summary
                    )
                    container.replyLogRepository.insert(
                        ReplyLogEntity(
                            packageName = pkg,
                            appLabel = MessageFilterEngine.appLabelFor(pkg),
                            senderName = extracted.senderName,
                            incomingMessage = extracted.messageText,
                            replyMessage = if (sent) fixedReply else "",
                            status = if (sent) LogStatus.SENT.name else LogStatus.FAILED.name,
                            reason = if (sent) {
                                "Serahkan ke owner (frasa: $matchedPhrase · jeda $pauseMinutes mnt)"
                            } else {
                                "Serahkan ke owner gagal kirim RemoteInput (frasa: $matchedPhrase)"
                            },
                            providerName = "Owner",
                            modelId = "handoff"
                        )
                    )
                }
                return
            }
        }

        if (replyAction == null) {
            diag.record(
                DiagnosticStage.NO_ACTION,
                "Tidak ada aksi balas RemoteInput pada notifikasi",
                packageName = pkg,
                sender = extracted.senderName
            )
            serviceScope.launch {
                container.replyLogRepository.insert(
                    ReplyLogEntity(
                        packageName = pkg,
                        appLabel = MessageFilterEngine.appLabelFor(pkg),
                        senderName = extracted.senderName,
                        incomingMessage = extracted.messageText,
                        status = LogStatus.FAILED.name,
                        reason = "Aksi balas cepat (RemoteInput) tidak tersedia pada notifikasi.",
                        providerName = settings.detectedProvider.shortName,
                        modelId = settings.selectedModel
                    )
                )
            }
            return
        }

        // Enqueue immediately FIRST — never gate notification queuing on FGS startup!
        val cooldownLeft = container.filterEngine.cooldownRemainingSeconds(
            pkg,
            extracted.senderName,
            settings.cooldownSeconds
        )
        val effectiveDelaySeconds = maxOf(settings.replyDelaySeconds, cooldownLeft)
        val enqueueResult = container.replyQueueScheduler.enqueue(
            packageName = pkg,
            senderName = extracted.senderName,
            appLabel = MessageFilterEngine.appLabelFor(pkg),
            messageText = extracted.messageText,
            delaySeconds = effectiveDelaySeconds,
            payload = replyAction,
            messageTimestamp = extracted.messageTimestamp
        )

        when (enqueueResult) {
            is EnqueueResult.IgnoredDuplicate -> {
                diag.record(
                    DiagnosticStage.DEDUPED,
                    "${enqueueResult.reason} (RemoteInput disegarkan)",
                    packageName = pkg,
                    sender = extracted.senderName
                )
                return
            }

            is EnqueueResult.Scheduled -> {
                ReplyAlarmReceiver.schedule(
                    applicationContext, enqueueResult.senderKey, enqueueResult.scheduledAtMs
                )
                diag.record(
                    DiagnosticStage.QUEUED,
                    if (enqueueResult.wasReset) {
                        "Timer direset → ${enqueueResult.delaySeconds} dtk (${enqueueResult.messageCount} pesan)"
                    } else {
                        "Masuk antrean → kirim dalam ${enqueueResult.delaySeconds} dtk"
                    },
                    packageName = pkg,
                    sender = extracted.senderName
                )

                // Best-effort FGS start AFTER event is safely queued (never blocks/drops)
                if (settings.isEnabled && !AutoReplyForegroundService.isRunning.value) {
                    AutoReplyForegroundService.startSafely(applicationContext, diag)
                }

                serviceScope.launch {
                    val pendingReason = if (enqueueResult.wasReset) {
                        "Timer direset · menunggu ${enqueueResult.delaySeconds} dtk (${enqueueResult.messageCount} pesan)"
                    } else if (enqueueResult.delaySeconds > 0) {
                        "Menunggu ${enqueueResult.delaySeconds} dtk sebelum dikirim"
                    } else {
                        "Memproses balasan instan…"
                    }

                    if (enqueueResult.wasReset && enqueueResult.previousLogRowId > 0L) {
                        val existing = container.replyLogRepository.getById(enqueueResult.previousLogRowId)
                        if (existing != null) {
                            container.replyLogRepository.update(
                                existing.copy(
                                    incomingMessage = enqueueResult.mergedMessage,
                                    status = LogStatus.PENDING.name,
                                    reason = pendingReason,
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                            return@launch
                        }
                    }

                    val rowId = container.replyLogRepository.insert(
                        ReplyLogEntity(
                            packageName = pkg,
                            appLabel = MessageFilterEngine.appLabelFor(pkg),
                            senderName = extracted.senderName,
                            incomingMessage = enqueueResult.mergedMessage,
                            status = LogStatus.PENDING.name,
                            reason = pendingReason,
                            providerName = settings.detectedProvider.shortName,
                            modelId = settings.selectedModel
                        )
                    )
                    container.replyQueueScheduler.attachLogRowId(enqueueResult.senderKey, rowId)
                }
            }
        }
    }

    private fun extractMessage(
        notification: Notification,
        packageName: String,
        filterEngine: MessageFilterEngine
    ): IncomingMessageCandidate? {
        val extras = notification.extras ?: return null

        val messagingStyle = runCatching {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        }.getOrNull()

        if (messagingStyle != null && messagingStyle.messages.isNotEmpty()) {
            val latest = messagingStyle.messages.last()
            val text = latest.text?.toString()?.trim().orEmpty()
            val person = latest.person
            val selfUser = messagingStyle.user
            val selfName = selfUser.name?.toString()?.trim()
            val personName = person?.name?.toString()?.trim()
            val isSelf = person == null || (
                !personName.isNullOrBlank() &&
                !selfName.isNullOrBlank() &&
                personName.equals(selfName, ignoreCase = true)
            )

            val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val rawSender = personName?.takeIf { it.isNotBlank() } ?: rawTitle
            val sender = filterEngine.cleanSenderName(rawSender)
            val conversationTitle = messagingStyle.conversationTitle?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            val isGroupFlag = messagingStyle.isGroupConversation ||
                extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)

            if (text.isNotEmpty() && sender.isNotEmpty()) {
                return IncomingMessageCandidate(
                    packageName = packageName,
                    senderName = sender,
                    messageText = text,
                    isGroupConversation = isGroupFlag || filterEngine.looksLikeGroupTitle(rawSender, conversationTitle),
                    isSummaryNotification = false,
                    isSelfSent = isSelf,
                    messageTimestamp = latest.timestamp
                )
            }
        }

        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val sender = filterEngine.cleanSenderName(rawTitle)
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val directText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val textLinesLast = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.lastOrNull()?.toString()?.trim()
        val text = bigText?.takeIf { it.isNotEmpty() }
            ?: directText?.takeIf { it.isNotEmpty() }
            ?: textLinesLast.orEmpty()
        val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val isGroupExtra = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)

        if (sender.isEmpty() || text.isEmpty()) return null

        return IncomingMessageCandidate(
            packageName = packageName,
            senderName = sender,
            messageText = text,
            isGroupConversation = isGroupExtra || filterEngine.looksLikeGroupTitle(rawTitle, conversationTitle),
            isSummaryNotification = false
        )
    }

    private fun findReplyAction(notification: Notification): Notification.Action? {
        val actions = notification.actions
        if (!actions.isNullOrEmpty()) {
            actions.firstOrNull { action ->
                action.actionIntent != null && !action.remoteInputs.isNullOrEmpty()
            }?.let { return it }
        }

        val wearableExtender = Notification.WearableExtender(notification)
        return wearableExtender.actions.firstOrNull { action ->
            action.actionIntent != null && !action.remoteInputs.isNullOrEmpty()
        }
    }

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        fun isNotificationAccessGranted(context: Context): Boolean {
            val enabledListeners = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            val componentName = ComponentName(context, WhatsAppNotificationListenerService::class.java)
            return enabledListeners.contains(componentName.flattenToString()) ||
                enabledListeners.contains(componentName.flattenToShortString())
        }

        fun requestRebindService(
            context: Context,
            diagnostics: ListenerDiagnosticsTracker? = null
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val componentName = ComponentName(context, WhatsAppNotificationListenerService::class.java)
                val ok = runCatching {
                    if (!_isConnected.value) {
                        val pm = context.packageManager
                        pm.setComponentEnabledSetting(
                            componentName,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                            PackageManager.DONT_KILL_APP
                        )
                        pm.setComponentEnabledSetting(
                            componentName,
                            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                            PackageManager.DONT_KILL_APP
                        )
                    }
                    requestRebind(componentName)
                    true
                }.getOrDefault(false)
                diagnostics?.record(
                    DiagnosticStage.REBIND,
                    if (ok) "Permintaan rebind dikirim ke Android" else "Gagal mengirim permintaan rebind"
                )
            }
        }

        fun openNotificationAccessSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
