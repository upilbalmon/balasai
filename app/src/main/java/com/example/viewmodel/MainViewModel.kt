package com.example.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BalasAiApplication
import com.example.data.AiProviderDetector
import com.example.data.CustomRulesManager
import com.example.data.ImportantChatEntity
import com.example.data.ReplyLogEntity
import com.example.data.ServiceTicketDecision
import com.example.model.AiModelOption
import com.example.model.AiProvider
import com.example.model.AppSettings
import com.example.model.GitHubSourceCategory
import com.example.model.GitHubSourceManifest
import com.example.model.GitHubSyncUiState
import com.example.model.ImportantCategory
import com.example.model.ImportantChatStatus
import com.example.model.LogStatus
import com.example.model.ReplyLength
import com.example.service.AutoReplyForegroundService
import com.example.service.BatteryOptimizationHelper
import com.example.service.DiagnosticCounters
import com.example.service.DiagnosticEvent
import com.example.service.DiagnosticStage
import com.example.service.MessageFilterEngine
import com.example.service.OwnerAlertNotifier
import com.example.service.OwnerHandoffManager
import com.example.service.PendingQueueItem
import com.example.service.ReplyFailoverExecutor
import com.example.service.WhatsAppNotificationListenerService
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

data class TodayStats(
    val sentCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val pendingCount: Int = 0,
    val avgLatencyMs: Long = 0L
)

enum class LogFilter(val status: LogStatus?) {
    ALL(null),
    PENDING(LogStatus.PENDING),
    SENT(LogStatus.SENT),
    SKIPPED(LogStatus.SKIPPED),
    FAILED(LogStatus.FAILED)
}

sealed interface SimulatorUiState {
    data object Idle : SimulatorUiState
    data class Loading(val providerName: String) : SimulatorUiState
    data class Success(val reply: String, val latencyMs: Long, val modelId: String) : SimulatorUiState
    data class Error(val message: String) : SimulatorUiState
}

data class ModelFetchUiState(
    val provider: AiProvider = AiProvider.UNKNOWN,
    val isLoading: Boolean = false,
    val models: List<AiModelOption> = emptyList(),
    val message: String? = null,
    val isError: Boolean = false
)

data class BackupKeyTestUiState(
    val isTesting: Boolean = false,
    val message: String? = null,
    val isSuccess: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as BalasAiApplication).container
    private val prefsRepo = container.preferencesRepository
    private val logRepo = container.replyLogRepository
    private val importantChatRepo = container.importantChatRepository
    private val aiClient = container.aiApiClient
    private val gitHubRepo = container.gitHubSourceRepository

    val settings: StateFlow<AppSettings> = prefsRepo.settings
    val isKeystoreEncrypted: Boolean = prefsRepo.isKeystoreEncrypted

    val isServiceConnected: StateFlow<Boolean> = WhatsAppNotificationListenerService.isConnected
    val isForegroundServiceRunning: StateFlow<Boolean> = AutoReplyForegroundService.isRunning
    val activeQueue: StateFlow<List<PendingQueueItem>> = container.replyQueueScheduler.activeQueue
    val diagnosticEvents: StateFlow<List<DiagnosticEvent>> = container.diagnosticsTracker.events
    val diagnosticCounters: StateFlow<DiagnosticCounters> = container.diagnosticsTracker.counters

    private val _isNotificationAccessGranted = MutableStateFlow(
        WhatsAppNotificationListenerService.isNotificationAccessGranted(application)
    )
    val isNotificationAccessGranted: StateFlow<Boolean> = _isNotificationAccessGranted.asStateFlow()

    private val _isIgnoringBatteryOptimizations = MutableStateFlow(
        BatteryOptimizationHelper.isIgnoringBatteryOptimizations(application)
    )
    val isIgnoringBatteryOptimizations: StateFlow<Boolean> = _isIgnoringBatteryOptimizations.asStateFlow()

    val allLogs: StateFlow<List<ReplyLogEntity>> = logRepo.allLogs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val todayStats: StateFlow<TodayStats> = combine(allLogs, activeQueue) { logs, queue ->
        computeTodayStats(logs, queue.size)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TodayStats())

    private val _logFilter = MutableStateFlow(LogFilter.ALL)
    val logFilter: StateFlow<LogFilter> = _logFilter.asStateFlow()

    private val _logSearchQuery = MutableStateFlow("")
    val logSearchQuery: StateFlow<String> = _logSearchQuery.asStateFlow()

    val filteredLogs: StateFlow<List<ReplyLogEntity>> = combine(
        allLogs,
        _logFilter,
        _logSearchQuery
    ) { logs, filter, query ->
        val q = query.trim().lowercase()
        logs.filter { log ->
            val matchesFilter = filter.status == null || LogStatus.fromString(log.status) == filter.status
            val matchesQuery = q.isEmpty() ||
                log.senderName.lowercase().contains(q) ||
                log.incomingMessage.lowercase().contains(q) ||
                log.replyMessage.lowercase().contains(q) ||
                log.reason.lowercase().contains(q)
            matchesFilter && matchesQuery
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allImportantChats: StateFlow<List<ImportantChatEntity>> = importantChatRepo.allChats
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val unresolvedImportantCount: StateFlow<Int> = importantChatRepo.unresolvedCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val pausedSenderKeys: StateFlow<Set<String>> = container.ownerHandoffManager.pausedKeysFlow

    private val _importantStatusFilter = MutableStateFlow<ImportantChatStatus?>(null)
    val importantStatusFilter: StateFlow<ImportantChatStatus?> = _importantStatusFilter.asStateFlow()

    private val _importantCategoryFilter = MutableStateFlow<ImportantCategory?>(null)
    val importantCategoryFilter: StateFlow<ImportantCategory?> = _importantCategoryFilter.asStateFlow()

    val filteredImportantChats: StateFlow<List<ImportantChatEntity>> = combine(
        allImportantChats,
        _importantStatusFilter,
        _importantCategoryFilter
    ) { chats, statusFilter, categoryFilter ->
        chats.filter { chat ->
            val matchesStatus = statusFilter == null ||
                ImportantChatStatus.fromString(chat.status) == statusFilter
            val matchesCategory = categoryFilter == null ||
                ImportantCategory.fromName(chat.category) == categoryFilter
            matchesStatus && matchesCategory
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _pendingOpenImportantChatId = MutableStateFlow<Long?>(null)
    val pendingOpenImportantChatId: StateFlow<Long?> = _pendingOpenImportantChatId.asStateFlow()

    private val _modelFetchState = MutableStateFlow(ModelFetchUiState())
    val modelFetchState: StateFlow<ModelFetchUiState> = _modelFetchState.asStateFlow()

    private val _backupModelFetchState = MutableStateFlow(ModelFetchUiState())
    val backupModelFetchState: StateFlow<ModelFetchUiState> = _backupModelFetchState.asStateFlow()

    private val _backupTestState = MutableStateFlow(BackupKeyTestUiState())
    val backupTestState: StateFlow<BackupKeyTestUiState> = _backupTestState.asStateFlow()

    private val _simulatorState = MutableStateFlow<SimulatorUiState>(SimulatorUiState.Idle)
    val simulatorState: StateFlow<SimulatorUiState> = _simulatorState.asStateFlow()

    private val _rulesError = MutableStateFlow<String?>(null)
    val rulesError: StateFlow<String?> = _rulesError.asStateFlow()

    private val _githubManifest = MutableStateFlow<GitHubSourceManifest?>(gitHubRepo.loadManifest())
    val githubManifest: StateFlow<GitHubSourceManifest?> = _githubManifest.asStateFlow()

    private val _githubSyncState = MutableStateFlow(GitHubSyncUiState())
    val githubSyncState: StateFlow<GitHubSyncUiState> = _githubSyncState.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    fun refreshSystemStatuses() {
        val app = getApplication<Application>()
        _isNotificationAccessGranted.value =
            WhatsAppNotificationListenerService.isNotificationAccessGranted(app)
        _isIgnoringBatteryOptimizations.value =
            BatteryOptimizationHelper.isIgnoringBatteryOptimizations(app)
    }

    fun onAppResumed() {
        refreshSystemStatuses()
        container.ownerHandoffManager.pausedSenderKeys()
        if (_isNotificationAccessGranted.value && !isServiceConnected.value) {
            WhatsAppNotificationListenerService.requestRebindService(
                getApplication(),
                container.diagnosticsTracker
            )
        }
        container.syncForegroundServiceState()
    }

    fun refreshNotificationAccessStatus() = refreshSystemStatuses()

    fun requestRebindListener() {
        WhatsAppNotificationListenerService.requestRebindService(
            getApplication(),
            container.diagnosticsTracker
        )
        refreshSystemStatuses()
        _toastMessage.value = "Permintaan rebind listener dikirim ke sistem."
    }

    fun clearDiagnosticLogs() {
        container.diagnosticsTracker.clear()
        _toastMessage.value = "Log diagnostik dibersihkan."
    }

    fun showInfoToast(message: String) {
        _toastMessage.value = message
    }

    fun consumeToast() {
        _toastMessage.value = null
    }

    fun clearRulesError() {
        _rulesError.value = null
    }

    fun setAutoReplyEnabled(enabled: Boolean) {
        if (enabled && !settings.value.isConfigured) {
            _toastMessage.value = "Lengkapi API Key dan model terlebih dahulu di Pengaturan."
            return
        }
        prefsRepo.setEnabled(enabled)
        if (!enabled) {
            viewModelScope.launch {
                val cancelled = container.replyQueueScheduler.cancelAll()
                cancelled.forEach { item ->
                    if (item.logRowId > 0L) {
                        logRepo.getById(item.logRowId)?.let { existing ->
                            logRepo.update(
                                existing.copy(
                                    status = LogStatus.SKIPPED.name,
                                    reason = "Dibatalkan karena auto-responder dinonaktifkan."
                                )
                            )
                        }
                    }
                }
            }
        }
        container.syncForegroundServiceState()
    }

    fun cancelPendingReply(senderKey: String) {
        viewModelScope.launch {
            container.cancelPendingReply(senderKey)
            _toastMessage.value = "Balasan tertunda dibatalkan."
        }
    }

    fun saveApiKeyAndModel(rawKey: String, modelId: String) {
        val detected = AiProviderDetector.detectProvider(rawKey)
        if (rawKey.trim().isNotEmpty() && detected == AiProvider.UNKNOWN) {
            _toastMessage.value = "Prefix API Key belum dikenali. Periksa kembali format kunci Anda."
            return
        }
        if (rawKey.trim().isEmpty()) {
            prefsRepo.clearApiKey()
            container.syncForegroundServiceState()
            _modelFetchState.value = ModelFetchUiState()
            _toastMessage.value = "API Key berhasil dihapus."
            return
        }
        val cleanModel = modelId.trim().ifBlank { detected.defaultFastModel }
        if (!AiProviderDetector.isValidModelId(cleanModel)) {
            _toastMessage.value = "Format ID model tidak valid."
            return
        }
        prefsRepo.saveApiConfig(rawKey, cleanModel)
        _toastMessage.value = "Tersimpan (${detected.displayName} · $cleanModel)"
    }

    fun clearApiKey() {
        prefsRepo.clearApiKey()
        container.syncForegroundServiceState()
        _modelFetchState.value = ModelFetchUiState()
        _toastMessage.value = "API Key berhasil dihapus."
    }

    fun fetchModels(rawKey: String) {
        val provider = AiProviderDetector.detectProvider(rawKey)
        if (provider == AiProvider.UNKNOWN) {
            _modelFetchState.value = ModelFetchUiState(
                provider = provider,
                isLoading = false,
                models = emptyList(),
                message = "Masukkan API Key dengan prefix valid (AIza…, AQ.…, sk-…, gsk_…, xai-…, sk-ant-…).",
                isError = true
            )
            return
        }

        viewModelScope.launch {
            _modelFetchState.value = ModelFetchUiState(provider = provider, isLoading = true)
            val result = aiClient.fetchAvailableModels(rawKey, provider)
            result.onSuccess { list ->
                _modelFetchState.value = ModelFetchUiState(
                    provider = provider,
                    isLoading = false,
                    models = list,
                    message = "${list.size} model tersedia dari ${provider.displayName}",
                    isError = false
                )
            }.onFailure { err ->
                _modelFetchState.value = ModelFetchUiState(
                    provider = provider,
                    isLoading = false,
                    models = AiProviderDetector.defaultModelsFor(provider),
                    message = err.message ?: "Gagal mengambil daftar model. Menampilkan default cepat.",
                    isError = true
                )
            }
        }
    }

    fun saveBackupApiKeyAndModel(rawKey: String, modelId: String) {
        val trimmedKey = rawKey.trim()
        val detected = AiProviderDetector.detectProvider(trimmedKey)
        if (trimmedKey.isEmpty()) {
            clearBackupApiKey()
            return
        }
        if (detected == AiProvider.UNKNOWN) {
            _toastMessage.value = "Prefix API key cadangan belum dikenali."
            return
        }
        val cleanModel = modelId.trim().ifBlank { detected.defaultFastModel }
        if (!AiProviderDetector.isValidModelId(cleanModel)) {
            _toastMessage.value = "Format ID model cadangan tidak valid."
            return
        }
        prefsRepo.saveBackupApiConfig(trimmedKey, cleanModel)
        _backupTestState.value = BackupKeyTestUiState()
        _toastMessage.value = "Key cadangan tersimpan (${detected.displayName} · $cleanModel)"
    }

    fun clearBackupApiKey() {
        prefsRepo.clearBackupApiKey()
        _backupModelFetchState.value = ModelFetchUiState()
        _backupTestState.value = BackupKeyTestUiState()
        _toastMessage.value = "API key cadangan berhasil dihapus."
    }

    fun fetchBackupModels(rawKey: String) {
        val provider = AiProviderDetector.detectProvider(rawKey)
        if (provider == AiProvider.UNKNOWN) {
            _backupModelFetchState.value = ModelFetchUiState(
                provider = provider,
                isLoading = false,
                models = emptyList(),
                message = "Masukkan API key cadangan dengan prefix valid (AIza…, AQ.…, sk-…, gsk_…, xai-…, sk-ant-…).",
                isError = true
            )
            return
        }

        viewModelScope.launch {
            _backupModelFetchState.value = ModelFetchUiState(provider = provider, isLoading = true)
            val result = aiClient.fetchAvailableModels(rawKey, provider)
            result.onSuccess { list ->
                _backupModelFetchState.value = ModelFetchUiState(
                    provider = provider,
                    isLoading = false,
                    models = list,
                    message = "${list.size} model tersedia dari ${provider.displayName}",
                    isError = false
                )
            }.onFailure { err ->
                val safeMsg = ReplyFailoverExecutor.sanitizeErrorSummary(err.message, listOf(rawKey))
                _backupModelFetchState.value = ModelFetchUiState(
                    provider = provider,
                    isLoading = false,
                    models = AiProviderDetector.defaultModelsFor(provider),
                    message = safeMsg,
                    isError = true
                )
            }
        }
    }

    fun testBackupApiKey(rawKey: String, modelId: String) {
        val effectiveKey = rawKey.trim()
        val provider = AiProviderDetector.detectProvider(effectiveKey)
        val cleanModel = modelId.trim().ifBlank { provider.defaultFastModel }
        if (effectiveKey.isEmpty() || provider == AiProvider.UNKNOWN) {
            _backupTestState.value = BackupKeyTestUiState(
                isTesting = false,
                message = "Masukkan API key cadangan yang valid terlebih dahulu.",
                isSuccess = false
            )
            return
        }
        if (!AiProviderDetector.isValidModelId(cleanModel)) {
            _backupTestState.value = BackupKeyTestUiState(
                isTesting = false,
                message = "Format ID model cadangan tidak valid.",
                isSuccess = false
            )
            return
        }

        viewModelScope.launch {
            _backupTestState.value = BackupKeyTestUiState(isTesting = true)
            val result = aiClient.generateReply(
                rawApiKey = effectiveKey,
                provider = provider,
                modelId = cleanModel,
                systemPrompt = "Balas singkat saja.",
                senderName = "Tes",
                incomingMessage = "Tes koneksi singkat. Balas dengan kata: OK",
                replyLength = ReplyLength.SHORT,
                systemPromptAlreadyComposed = true
            )
            result.onSuccess { res ->
                _backupTestState.value = BackupKeyTestUiState(
                    isTesting = false,
                    message = "Berhasil terhubung ke ${res.provider.displayName} (${res.modelId}, ${res.latencyMs} ms).",
                    isSuccess = true
                )
            }.onFailure { err ->
                val safeMsg = ReplyFailoverExecutor.sanitizeErrorSummary(err.message, listOf(effectiveKey))
                _backupTestState.value = BackupKeyTestUiState(
                    isTesting = false,
                    message = "Tes gagal: $safeMsg",
                    isSuccess = false
                )
            }
        }
    }

    fun setSystemPrompt(prompt: String) {
        prefsRepo.setSystemPrompt(prompt)
        _toastMessage.value = "System prompt diperbarui."
    }

    fun setCustomRulesText(rules: String) {
        prefsRepo.setCustomRulesText(rules)
        _toastMessage.value = "Aturan teks kustom disimpan."
    }

    fun importCustomRulesFile(uri: Uri) {
        viewModelScope.launch {
            _rulesError.value = null
            val result = withContext(Dispatchers.IO) {
                CustomRulesManager.importFromUri(getApplication(), uri)
            }
            result.onSuccess { parsed ->
                prefsRepo.saveCustomRulesFile(parsed.fileName, parsed.content)
                val truncNote = if (parsed.wasTruncated) " (dipotong otomatis ke ${CustomRulesManager.MAX_CHARS_IN_PROMPT} karakter)" else ""
                _toastMessage.value = "Berhasil impor ${parsed.fileName} (${parsed.wordCount} kata)$truncNote"
            }.onFailure { err ->
                _rulesError.value = err.message ?: "Gagal mengimpor file aturan."
            }
        }
    }

    fun setCustomRulesFileEnabled(enabled: Boolean) {
        prefsRepo.setCustomRulesFileEnabled(enabled)
    }

    fun clearCustomRulesFile() {
        prefsRepo.clearCustomRulesFile()
        _rulesError.value = null
        _toastMessage.value = "File aturan kustom dihapus."
    }

    fun setGitHubSourceEnabled(enabled: Boolean) {
        prefsRepo.setGitHubSourceEnabled(enabled)
    }

    fun setGitHubAutoIncludeNewFiles(enabled: Boolean) {
        prefsRepo.setGitHubAutoIncludeNewFiles(enabled)
    }

    fun saveGitHubConfig(repoUrl: String, branch: String, token: String) {
        prefsRepo.saveGitHubConfig(repoUrl, branch, token)
    }

    fun dismissGitHubMessages() {
        _githubSyncState.value = _githubSyncState.value.copy(
            errorMessage = null,
            warningMessage = null,
            infoMessage = null
        )
    }

    fun syncGitHubSource(repoUrl: String, branch: String, token: String) {
        val cleanUrl = repoUrl.trim()
        val cleanBranch = branch.trim()
        val cleanToken = token.trim()
        prefsRepo.saveGitHubConfig(cleanUrl, cleanBranch, cleanToken)

        val currentSettings = settings.value
        val previousManifest = _githubManifest.value

        viewModelScope.launch {
            _githubSyncState.value = GitHubSyncUiState(isSyncing = true)
            val result = gitHubRepo.sync(
                rawRepoUrl = cleanUrl,
                rawBranch = cleanBranch,
                rawToken = cleanToken,
                previousManifest = previousManifest,
                previousSelectedPaths = currentSettings.githubSelectedPaths,
                hasSyncedOnce = currentSettings.githubHasSyncedOnce && previousManifest != null,
                autoIncludeNewFiles = currentSettings.githubAutoIncludeNewFiles
            )
            result.onSuccess { syncRes ->
                _githubManifest.value = syncRes.manifest
                prefsRepo.saveGitHubSyncState(syncRes.mergedSelectedPaths, hasSyncedOnce = true)
                val warningText = syncRes.manifest.truncatedWarnings
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString("\n")
                val info = "Sinkron selesai: ${syncRes.manifest.rulesCount} rules, ${syncRes.manifest.skillsCount} skills, ${syncRes.manifest.knowledgeCount} knowledge."
                _githubSyncState.value = GitHubSyncUiState(
                    isSyncing = false,
                    warningMessage = warningText,
                    infoMessage = info
                )
                _toastMessage.value = info
            }.onFailure { err ->
                val safeMsg = err.message ?: "Gagal menyinkronkan repositori GitHub."
                _githubSyncState.value = GitHubSyncUiState(
                    isSyncing = false,
                    errorMessage = safeMsg
                )
            }
        }
    }

    fun toggleGitHubFileSelection(path: String, selected: Boolean) {
        val updated = settings.value.githubSelectedPaths.toMutableSet()
        if (selected) updated.add(path) else updated.remove(path)
        prefsRepo.setGitHubSelectedPaths(updated)
    }

    fun selectAllGitHubCategory(category: GitHubSourceCategory, selected: Boolean) {
        val manifest = _githubManifest.value ?: return
        val categoryPaths = manifest.filesFor(category).map { it.path }.toSet()
        val updated = settings.value.githubSelectedPaths.toMutableSet()
        if (selected) updated.addAll(categoryPaths) else updated.removeAll(categoryPaths)
        prefsRepo.setGitHubSelectedPaths(updated)
    }

    fun clearGitHubLocalData() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                gitHubRepo.clearLocalData()
            }
            _githubManifest.value = null
            prefsRepo.clearGitHubLocalState()
            _githubSyncState.value = GitHubSyncUiState(
                infoMessage = "Data lokal GitHub berhasil dihapus."
            )
            _toastMessage.value = "Data lokal GitHub berhasil dihapus."
        }
    }

    fun setWaPersonalEnabled(enabled: Boolean) = prefsRepo.setWaPersonalEnabled(enabled)
    fun setWaBusinessEnabled(enabled: Boolean) = prefsRepo.setWaBusinessEnabled(enabled)
    fun setIgnoreGroups(enabled: Boolean) = prefsRepo.setIgnoreGroups(enabled)
    fun setAntiLoopEnabled(enabled: Boolean) = prefsRepo.setAntiLoopEnabled(enabled)
    fun setReplyDelaySeconds(seconds: Int) = prefsRepo.setReplyDelaySeconds(seconds)
    fun setCooldownSeconds(seconds: Int) = prefsRepo.setCooldownSeconds(seconds)
    fun setReplyLength(length: ReplyLength) = prefsRepo.setReplyLength(length)
    fun setExcludedContacts(raw: String) = prefsRepo.setExcludedContacts(raw)

    fun setOwnerHandoffEnabled(enabled: Boolean) {
        prefsRepo.setOwnerHandoffEnabled(enabled)
        if (!enabled) {
            container.ownerHandoffManager.clearAllPauses()
            container.diagnosticsTracker.record(
                com.example.service.DiagnosticStage.FGS,
                "Serahkan ke owner OFF: semua jeda owner aktif dihapus"
            )
            _toastMessage.value = "Serahkan ke owner dinonaktifkan. Semua jeda owner dihapus."
        } else {
            _toastMessage.value = "Serahkan ke owner diaktifkan."
        }
    }

    fun setOwnerHandoffPauseMinutes(minutes: Int) {
        prefsRepo.setOwnerHandoffPauseMinutes(minutes)
    }

    fun saveOwnerHandoffConfig(phrases: String, replyText: String) {
        prefsRepo.setOwnerHandoffPhrases(phrases)
        prefsRepo.setOwnerHandoffReplyText(replyText)
        _toastMessage.value = "Pengaturan Serahkan ke owner disimpan."
    }

    fun setImportantStatusFilter(status: ImportantChatStatus?) {
        _importantStatusFilter.value = status
    }

    fun setImportantCategoryFilter(category: ImportantCategory?) {
        _importantCategoryFilter.value = category
    }

    fun updateImportantChatStatus(id: Long, status: ImportantChatStatus) {
        viewModelScope.launch {
            importantChatRepo.updateStatus(id, status)
            _toastMessage.value = "Status diubah menjadi ${status.label}."
        }
    }

    fun deleteImportantChat(id: Long) {
        viewModelScope.launch {
            importantChatRepo.deleteById(id)
            _toastMessage.value = "Chat penting dihapus."
        }
    }

    fun resumeBotForSender(senderKey: String, senderName: String = "") {
        container.ownerHandoffManager.resumeSender(senderKey)
        val notifId = OwnerAlertNotifier.notificationIdForSender(senderKey)
        val manager = getApplication<Application>()
            .getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(notifId)
        container.diagnosticsTracker.record(
            DiagnosticStage.FGS,
            "Bot diaktifkan lagi dari halaman Chat Penting",
            sender = senderName.ifBlank { senderKey.substringAfter('|', "") }
        )
        _toastMessage.value = "Bot diaktifkan lagi untuk pengirim ini."
    }

    fun requestOpenImportantChat(chatId: Long) {
        if (chatId > 0L) {
            _pendingOpenImportantChatId.value = chatId
        }
    }

    fun consumePendingOpenImportantChat() {
        _pendingOpenImportantChatId.value = null
    }

    fun setLogFilter(filter: LogFilter) {
        _logFilter.value = filter
    }

    fun setLogSearchQuery(query: String) {
        _logSearchQuery.value = query
    }

    fun deleteLog(id: Long) {
        viewModelScope.launch { logRepo.deleteById(id) }
    }

    fun clearAllLogs() {
        viewModelScope.launch {
            logRepo.clearAll()
            _toastMessage.value = "Seluruh riwayat berhasil dihapus."
        }
    }

    fun resetSimulator() {
        _simulatorState.value = SimulatorUiState.Idle
    }

    fun runSimulator(senderName: String, message: String) {
        val current = settings.value
        if (!current.isConfigured) {
            _simulatorState.value = SimulatorUiState.Error(
                "Atur API Key terlebih dahulu di halaman Pengaturan sebelum menjalankan simulasi."
            )
            return
        }
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty()) {
            _simulatorState.value = SimulatorUiState.Error("Tuliskan pesan uji terlebih dahulu.")
            return
        }
        val cleanSender = senderName.trim().ifBlank { "Budi Santoso" }

        viewModelScope.launch {
            _simulatorState.value = SimulatorUiState.Loading(current.detectedProvider.displayName)
            val ticketDecision = container.serviceTicketRepository.evaluateMessage(cleanMsg)
            if (ticketDecision is ServiceTicketDecision.EscalateNoStatus) {
                _simulatorState.value = SimulatorUiState.Success(
                    reply = ticketDecision.replyText,
                    latencyMs = 1L,
                    modelId = "tickets.json"
                )
                logRepo.insert(
                    ReplyLogEntity(
                        packageName = MessageFilterEngine.PKG_WHATSAPP,
                        appLabel = "Simulasi WA",
                        senderName = cleanSender,
                        incomingMessage = cleanMsg,
                        replyMessage = ticketDecision.replyText,
                        providerName = "Tiket",
                        modelId = "tickets.json",
                        status = LogStatus.SENT.name,
                        reason = ticketDecision.logReason,
                        latencyMs = 1L,
                        isSimulated = true
                    )
                )
                return@launch
            }
            val ticketPrompt = when (ticketDecision) {
                is ServiceTicketDecision.Found -> ticketDecision.promptSection
                is ServiceTicketDecision.AskCode -> ticketDecision.promptSection
                else -> ""
            }
            val composedPrompt = withContext(Dispatchers.IO) {
                container.buildComposedPrompt(
                    settings = current,
                    incomingMessage = cleanMsg,
                    serviceTicketContext = ticketPrompt
                )
            }
            val result = aiClient.generateReply(
                rawApiKey = current.apiKey,
                provider = current.detectedProvider,
                modelId = current.selectedModel,
                systemPrompt = composedPrompt,
                senderName = cleanSender,
                incomingMessage = cleanMsg,
                replyLength = current.replyLength,
                systemPromptAlreadyComposed = true
            )
            result.onSuccess { res ->
                var cleanSimReply = OwnerHandoffManager.parseAndStripAiReply(res.replyText)
                    .cleanReply
                    .ifBlank { current.ownerHandoffReplyText }
                    .let(OwnerHandoffManager::stripAdminTagsOnly)
                if (ticketDecision is ServiceTicketDecision.Found &&
                    !cleanSimReply.contains(ticketDecision.trackingUrl, ignoreCase = true)
                ) {
                    cleanSimReply = "$cleanSimReply\n\nCek status servis: ${ticketDecision.trackingUrl}"
                }
                _simulatorState.value = SimulatorUiState.Success(
                    reply = cleanSimReply,
                    latencyMs = res.latencyMs,
                    modelId = res.modelId
                )
                logRepo.insert(
                    ReplyLogEntity(
                        packageName = MessageFilterEngine.PKG_WHATSAPP,
                        appLabel = "Simulasi WA",
                        senderName = cleanSender,
                        incomingMessage = cleanMsg,
                        replyMessage = cleanSimReply,
                        providerName = res.provider.shortName,
                        modelId = res.modelId,
                        status = LogStatus.SENT.name,
                        latencyMs = res.latencyMs,
                        isSimulated = true
                    )
                )
            }.onFailure { err ->
                val errMsg = err.message ?: "Gagal menghubungi AI."
                _simulatorState.value = SimulatorUiState.Error(errMsg)
                logRepo.insert(
                    ReplyLogEntity(
                        packageName = MessageFilterEngine.PKG_WHATSAPP,
                        appLabel = "Simulasi WA",
                        senderName = cleanSender,
                        incomingMessage = cleanMsg,
                        providerName = current.detectedProvider.shortName,
                        modelId = current.selectedModel,
                        status = LogStatus.FAILED.name,
                        reason = errMsg,
                        isSimulated = true
                    )
                )
            }
        }
    }

    private fun computeTodayStats(logs: List<ReplyLogEntity>, activeQueueCount: Int): TodayStats {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val startOfDay = cal.timeInMillis
        val todayLogs = logs.filter { it.timestamp >= startOfDay }
        val sent = todayLogs.filter { LogStatus.fromString(it.status) == LogStatus.SENT }
        val skipped = todayLogs.count { LogStatus.fromString(it.status) == LogStatus.SKIPPED }
        val failed = todayLogs.count { LogStatus.fromString(it.status) == LogStatus.FAILED }
        val latencies = sent.map { it.latencyMs }.filter { it > 0L }
        val avg = if (latencies.isNotEmpty()) latencies.average().toLong() else 0L
        return TodayStats(
            sentCount = sent.size,
            skippedCount = skipped,
            failedCount = failed,
            pendingCount = activeQueueCount,
            avgLatencyMs = avg
        )
    }
}
