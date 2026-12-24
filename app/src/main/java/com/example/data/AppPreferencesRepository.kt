package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.BuildConfig
import com.example.model.AiProvider
import com.example.model.AppSettings
import com.example.model.OwnerHandoffDefaults
import com.example.model.PromptPresets
import com.example.model.ReplyLength
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ApiKeySource {
    NONE,
    KEYSTORE,
    BUILD_CONFIG_FALLBACK
}

data class ApiKeyStatus(
    val isConfigured: Boolean = false,
    val source: ApiKeySource = ApiKeySource.NONE,
    val provider: AiProvider = AiProvider.UNKNOWN,
    val maskedKey: String = "",
    val isHardwareEncrypted: Boolean = false
)

class AppPreferencesRepository(
    context: Context,
    private val secureKeyStore: SecureKeyStore,
    private val fallbackApiKeyProvider: () -> String = { readBuildConfigGeminiKey() }
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _apiKeyStatus = MutableStateFlow(ApiKeyStatus())
    val apiKeyStatus: StateFlow<ApiKeyStatus> = _apiKeyStatus.asStateFlow()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val isKeystoreEncrypted: Boolean
        get() = secureKeyStore.isHardwareBackedAvailable

    fun getMaskedApiKey(): String = SecureKeyStore.maskApiKey(_settings.value.apiKey)

    private fun loadSettings(): AppSettings {
        val storedKey = SecureKeyStore.normalizeApiKey(secureKeyStore.getApiKey())
        val fallbackKey = if (storedKey.isEmpty()) resolveSafeFallbackKey() else ""
        val apiKey = storedKey.ifEmpty { fallbackKey }
        val keySource = when {
            storedKey.isNotEmpty() -> ApiKeySource.KEYSTORE
            fallbackKey.isNotEmpty() -> ApiKeySource.BUILD_CONFIG_FALLBACK
            else -> ApiKeySource.NONE
        }
        val detected = SecureKeyStore.resolveProvider(apiKey)
        val savedModel = prefs.getString(KEY_SELECTED_MODEL, null).orEmpty()
        val effectiveModel = if (savedModel.isNotBlank()) savedModel else detected.defaultFastModel
        val backupApiKey = SecureKeyStore.normalizeApiKey(secureKeyStore.getBackupApiKey())
        val backupProvider = AiProviderDetector.detectProvider(backupApiKey)
        val savedBackupModel = prefs.getString(KEY_BACKUP_MODEL, null).orEmpty()
        val effectiveBackupModel = if (savedBackupModel.isNotBlank()) {
            savedBackupModel
        } else {
            backupProvider.defaultFastModel
        }
        val lengthName = prefs.getString(KEY_REPLY_LENGTH, ReplyLength.NORMAL.name)
        val replyLength = ReplyLength.entries.firstOrNull { it.name == lengthName } ?: ReplyLength.NORMAL

        _apiKeyStatus.value = buildApiKeyStatus(
            apiKey = apiKey,
            source = keySource,
            provider = detected,
            modelId = effectiveModel
        )

        return AppSettings(
            isEnabled = prefs.getBoolean(KEY_ENABLED, false),
            apiKey = apiKey,
            detectedProvider = detected,
            selectedModel = effectiveModel,
            systemPrompt = prefs.getString(KEY_SYSTEM_PROMPT, PromptPresets.defaults.first().prompt)
                ?: PromptPresets.defaults.first().prompt,
            customRulesText = prefs.getString(KEY_CUSTOM_RULES_TEXT, "").orEmpty(),
            customRulesFileName = prefs.getString(KEY_CUSTOM_RULES_FILE_NAME, "").orEmpty(),
            customRulesFileContent = prefs.getString(KEY_CUSTOM_RULES_FILE_CONTENT, "").orEmpty(),
            customRulesFileUpdatedAt = prefs.getLong(KEY_CUSTOM_RULES_FILE_UPDATED_AT, 0L),
            customRulesFileEnabled = prefs.getBoolean(KEY_CUSTOM_RULES_FILE_ENABLED, true),
            waPersonalEnabled = prefs.getBoolean(KEY_WA_PERSONAL, true),
            waBusinessEnabled = prefs.getBoolean(KEY_WA_BUSINESS, true),
            ignoreGroups = prefs.getBoolean(KEY_IGNORE_GROUPS, true),
            antiLoopEnabled = prefs.getBoolean(KEY_ANTI_LOOP, true),
            replyDelaySeconds = prefs.getInt(KEY_REPLY_DELAY_SECONDS, 30).coerceIn(0, 300),
            cooldownSeconds = prefs.getInt(KEY_COOLDOWN_SECONDS, 30).coerceIn(5, 300),
            replyLength = replyLength,
            excludedContacts = prefs.getString(KEY_EXCLUDED_CONTACTS, "").orEmpty(),
            githubSourceEnabled = prefs.getBoolean(KEY_GITHUB_ENABLED, false),
            githubRepoUrl = prefs.getString(KEY_GITHUB_REPO_URL, "").orEmpty(),
            githubBranch = prefs.getString(KEY_GITHUB_BRANCH, "").orEmpty(),
            githubToken = secureKeyStore.getGitHubToken(),
            githubAutoIncludeNewFiles = prefs.getBoolean(KEY_GITHUB_AUTO_INCLUDE_NEW, true),
            githubSelectedPaths = prefs.getStringSet(KEY_GITHUB_SELECTED_PATHS, emptySet())?.toSet().orEmpty(),
            githubHasSyncedOnce = prefs.getBoolean(KEY_GITHUB_HAS_SYNCED_ONCE, false),
            backupApiKey = backupApiKey,
            backupProvider = backupProvider,
            backupModel = effectiveBackupModel,
            ownerHandoffEnabled = prefs.getBoolean(KEY_OWNER_HANDOFF_ENABLED, false),
            ownerHandoffPauseMinutes = prefs.getInt(
                KEY_OWNER_HANDOFF_PAUSE_MINUTES,
                OwnerHandoffDefaults.DEFAULT_PAUSE_MINUTES
            ).let { stored ->
                if (stored in OwnerHandoffDefaults.PAUSE_OPTIONS_MINUTES) stored
                else OwnerHandoffDefaults.DEFAULT_PAUSE_MINUTES
            },
            ownerHandoffPhrases = prefs.getString(
                KEY_OWNER_HANDOFF_PHRASES,
                OwnerHandoffDefaults.DEFAULT_TRIGGER_PHRASES
            ) ?: OwnerHandoffDefaults.DEFAULT_TRIGGER_PHRASES,
            ownerHandoffReplyText = prefs.getString(
                KEY_OWNER_HANDOFF_REPLY_TEXT,
                OwnerHandoffDefaults.DEFAULT_REPLY_TEXT
            )?.takeIf { it.isNotBlank() } ?: OwnerHandoffDefaults.DEFAULT_REPLY_TEXT
        )
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(isEnabled = enabled)
    }

    fun saveApiConfig(rawKey: String, modelId: String) {
        val validation = SecureKeyStore.validateApiKeyFormat(rawKey)
        if (validation !is ApiKeyValidationResult.Valid) {
            return
        }
        val trimmedKey = validation.normalizedKey
        val provider = validation.provider
        val cleanModel = modelId.trim().ifBlank { provider.defaultFastModel }
        secureKeyStore.saveApiKey(trimmedKey)
        prefs.edit()
            .putString(KEY_SELECTED_MODEL, cleanModel)
            .apply()
        _apiKeyStatus.value = buildApiKeyStatus(
            apiKey = trimmedKey,
            source = ApiKeySource.KEYSTORE,
            provider = provider,
            modelId = cleanModel
        )
        _settings.value = _settings.value.copy(
            apiKey = trimmedKey,
            detectedProvider = provider,
            selectedModel = cleanModel
        )
    }

    fun clearApiKey() {
        secureKeyStore.clearApiKey()
        prefs.edit()
            .remove(KEY_SELECTED_MODEL)
            .putBoolean(KEY_ENABLED, false)
            .apply()
        _apiKeyStatus.value = ApiKeyStatus(
            isConfigured = false,
            source = ApiKeySource.NONE,
            provider = AiProvider.UNKNOWN,
            maskedKey = "",
            isHardwareEncrypted = isKeystoreEncrypted
        )
        _settings.value = _settings.value.copy(
            isEnabled = false,
            apiKey = "",
            detectedProvider = AiProvider.UNKNOWN,
            selectedModel = ""
        )
    }

    fun saveBackupApiConfig(rawKey: String, modelId: String) {
        val validation = SecureKeyStore.validateApiKeyFormat(rawKey)
        if (validation !is ApiKeyValidationResult.Valid) {
            return
        }
        val trimmedKey = validation.normalizedKey
        val provider = AiProviderDetector.detectProvider(trimmedKey)
        if (provider == AiProvider.UNKNOWN) {
            return
        }
        val cleanModel = modelId.trim().ifBlank { provider.defaultFastModel }
        secureKeyStore.saveBackupApiKey(trimmedKey)
        prefs.edit()
            .putString(KEY_BACKUP_MODEL, cleanModel)
            .apply()
        _settings.value = _settings.value.copy(
            backupApiKey = trimmedKey,
            backupProvider = provider,
            backupModel = cleanModel
        )
    }

    fun clearBackupApiKey() {
        secureKeyStore.clearBackupApiKey()
        prefs.edit()
            .remove(KEY_BACKUP_MODEL)
            .apply()
        _settings.value = _settings.value.copy(
            backupApiKey = "",
            backupProvider = AiProvider.UNKNOWN,
            backupModel = ""
        )
    }

    private fun resolveSafeFallbackKey(): String {
        val candidate = runCatching { fallbackApiKeyProvider() }
            .getOrDefault("")
            .let(SecureKeyStore::normalizeApiKey)
        if (candidate.isEmpty() || isPlaceholderKey(candidate)) return ""
        return if (SecureKeyStore.validateApiKeyFormat(candidate).isValid) candidate else ""
    }

    private fun buildApiKeyStatus(
        apiKey: String,
        source: ApiKeySource,
        provider: AiProvider,
        modelId: String
    ): ApiKeyStatus = ApiKeyStatus(
        isConfigured = apiKey.isNotEmpty() && provider != AiProvider.UNKNOWN && modelId.isNotBlank(),
        source = source,
        provider = provider,
        maskedKey = SecureKeyStore.maskApiKey(apiKey),
        isHardwareEncrypted = source == ApiKeySource.KEYSTORE && isKeystoreEncrypted
    )

    fun setSystemPrompt(prompt: String) {
        val clean = prompt.trim().ifBlank { PromptPresets.defaults.first().prompt }
        prefs.edit().putString(KEY_SYSTEM_PROMPT, clean).apply()
        _settings.value = _settings.value.copy(systemPrompt = clean)
    }

    fun setCustomRulesText(rules: String) {
        val clean = rules.trim()
        prefs.edit().putString(KEY_CUSTOM_RULES_TEXT, clean).apply()
        _settings.value = _settings.value.copy(customRulesText = clean)
    }

    fun saveCustomRulesFile(fileName: String, content: String) {
        val now = System.currentTimeMillis()
        prefs.edit()
            .putString(KEY_CUSTOM_RULES_FILE_NAME, fileName.trim())
            .putString(KEY_CUSTOM_RULES_FILE_CONTENT, content)
            .putLong(KEY_CUSTOM_RULES_FILE_UPDATED_AT, now)
            .putBoolean(KEY_CUSTOM_RULES_FILE_ENABLED, true)
            .apply()
        _settings.value = _settings.value.copy(
            customRulesFileName = fileName.trim(),
            customRulesFileContent = content,
            customRulesFileUpdatedAt = now,
            customRulesFileEnabled = true
        )
    }

    fun setCustomRulesFileEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CUSTOM_RULES_FILE_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(customRulesFileEnabled = enabled)
    }

    fun clearCustomRulesFile() {
        prefs.edit()
            .remove(KEY_CUSTOM_RULES_FILE_NAME)
            .remove(KEY_CUSTOM_RULES_FILE_CONTENT)
            .remove(KEY_CUSTOM_RULES_FILE_UPDATED_AT)
            .putBoolean(KEY_CUSTOM_RULES_FILE_ENABLED, true)
            .apply()
        _settings.value = _settings.value.copy(
            customRulesFileName = "",
            customRulesFileContent = "",
            customRulesFileUpdatedAt = 0L,
            customRulesFileEnabled = true
        )
    }

    fun setWaPersonalEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WA_PERSONAL, enabled).apply()
        _settings.value = _settings.value.copy(waPersonalEnabled = enabled)
    }

    fun setWaBusinessEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WA_BUSINESS, enabled).apply()
        _settings.value = _settings.value.copy(waBusinessEnabled = enabled)
    }

    fun setIgnoreGroups(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_IGNORE_GROUPS, enabled).apply()
        _settings.value = _settings.value.copy(ignoreGroups = enabled)
    }

    fun setAntiLoopEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ANTI_LOOP, enabled).apply()
        _settings.value = _settings.value.copy(antiLoopEnabled = enabled)
    }

    fun setReplyDelaySeconds(seconds: Int) {
        val clamped = seconds.coerceIn(0, 300)
        prefs.edit().putInt(KEY_REPLY_DELAY_SECONDS, clamped).apply()
        _settings.value = _settings.value.copy(replyDelaySeconds = clamped)
    }

    fun setCooldownSeconds(seconds: Int) {
        val clamped = seconds.coerceIn(5, 300)
        prefs.edit().putInt(KEY_COOLDOWN_SECONDS, clamped).apply()
        _settings.value = _settings.value.copy(cooldownSeconds = clamped)
    }

    fun setReplyLength(length: ReplyLength) {
        prefs.edit().putString(KEY_REPLY_LENGTH, length.name).apply()
        _settings.value = _settings.value.copy(replyLength = length)
    }

    fun setExcludedContacts(raw: String) {
        prefs.edit().putString(KEY_EXCLUDED_CONTACTS, raw.trim()).apply()
        _settings.value = _settings.value.copy(excludedContacts = raw.trim())
    }

    fun setOwnerHandoffEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OWNER_HANDOFF_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(ownerHandoffEnabled = enabled)
    }

    fun setOwnerHandoffPauseMinutes(minutes: Int) {
        val valid = if (minutes in OwnerHandoffDefaults.PAUSE_OPTIONS_MINUTES) {
            minutes
        } else {
            OwnerHandoffDefaults.DEFAULT_PAUSE_MINUTES
        }
        prefs.edit().putInt(KEY_OWNER_HANDOFF_PAUSE_MINUTES, valid).apply()
        _settings.value = _settings.value.copy(ownerHandoffPauseMinutes = valid)
    }

    fun setOwnerHandoffPhrases(rawPhrases: String) {
        val clean = rawPhrases.trim()
        prefs.edit().putString(KEY_OWNER_HANDOFF_PHRASES, clean).apply()
        _settings.value = _settings.value.copy(ownerHandoffPhrases = clean)
    }

    fun setOwnerHandoffReplyText(rawReply: String) {
        val clean = rawReply.trim().ifBlank { OwnerHandoffDefaults.DEFAULT_REPLY_TEXT }
        prefs.edit().putString(KEY_OWNER_HANDOFF_REPLY_TEXT, clean).apply()
        _settings.value = _settings.value.copy(ownerHandoffReplyText = clean)
    }

    fun setGitHubSourceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GITHUB_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(githubSourceEnabled = enabled)
    }

    fun setGitHubAutoIncludeNewFiles(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GITHUB_AUTO_INCLUDE_NEW, enabled).apply()
        _settings.value = _settings.value.copy(githubAutoIncludeNewFiles = enabled)
    }

    fun saveGitHubConfig(repoUrl: String, branch: String, token: String) {
        val cleanUrl = repoUrl.trim()
        val cleanBranch = branch.trim()
        val cleanToken = token.trim()
        secureKeyStore.saveGitHubToken(cleanToken)
        prefs.edit()
            .putString(KEY_GITHUB_REPO_URL, cleanUrl)
            .putString(KEY_GITHUB_BRANCH, cleanBranch)
            .apply()
        _settings.value = _settings.value.copy(
            githubRepoUrl = cleanUrl,
            githubBranch = cleanBranch,
            githubToken = cleanToken
        )
    }

    fun saveGitHubSyncState(selectedPaths: Set<String>, hasSyncedOnce: Boolean = true) {
        val copy = selectedPaths.toSet()
        prefs.edit()
            .putStringSet(KEY_GITHUB_SELECTED_PATHS, copy)
            .putBoolean(KEY_GITHUB_HAS_SYNCED_ONCE, hasSyncedOnce)
            .apply()
        _settings.value = _settings.value.copy(
            githubSelectedPaths = copy,
            githubHasSyncedOnce = hasSyncedOnce
        )
    }

    fun setGitHubSelectedPaths(selectedPaths: Set<String>) {
        val copy = selectedPaths.toSet()
        prefs.edit().putStringSet(KEY_GITHUB_SELECTED_PATHS, copy).apply()
        _settings.value = _settings.value.copy(githubSelectedPaths = copy)
    }

    fun clearGitHubLocalState() {
        prefs.edit()
            .remove(KEY_GITHUB_SELECTED_PATHS)
            .putBoolean(KEY_GITHUB_HAS_SYNCED_ONCE, false)
            .apply()
        _settings.value = _settings.value.copy(
            githubSelectedPaths = emptySet(),
            githubHasSyncedOnce = false
        )
    }

    companion object {
        private const val PREFS_NAME = "balasai_settings"
        private const val KEY_ENABLED = "auto_reply_enabled"
        private const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_BACKUP_MODEL = "backup_selected_model"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_CUSTOM_RULES_TEXT = "custom_rules_text"
        private const val KEY_CUSTOM_RULES_FILE_NAME = "custom_rules_file_name"
        private const val KEY_CUSTOM_RULES_FILE_CONTENT = "custom_rules_file_content"
        private const val KEY_CUSTOM_RULES_FILE_UPDATED_AT = "custom_rules_file_updated_at"
        private const val KEY_CUSTOM_RULES_FILE_ENABLED = "custom_rules_file_enabled"
        private const val KEY_WA_PERSONAL = "wa_personal_enabled"
        private const val KEY_WA_BUSINESS = "wa_business_enabled"
        private const val KEY_IGNORE_GROUPS = "ignore_groups"
        private const val KEY_ANTI_LOOP = "anti_loop_enabled"
        private const val KEY_REPLY_DELAY_SECONDS = "reply_delay_seconds"
        private const val KEY_COOLDOWN_SECONDS = "cooldown_seconds"
        private const val KEY_REPLY_LENGTH = "reply_length"
        private const val KEY_EXCLUDED_CONTACTS = "excluded_contacts"
        private const val KEY_GITHUB_ENABLED = "github_source_enabled"
        private const val KEY_GITHUB_REPO_URL = "github_repo_url"
        private const val KEY_GITHUB_BRANCH = "github_branch"
        private const val KEY_GITHUB_AUTO_INCLUDE_NEW = "github_auto_include_new"
        private const val KEY_GITHUB_SELECTED_PATHS = "github_selected_paths"
        private const val KEY_GITHUB_HAS_SYNCED_ONCE = "github_has_synced_once"
        private const val KEY_OWNER_HANDOFF_ENABLED = "owner_handoff_enabled"
        private const val KEY_OWNER_HANDOFF_PAUSE_MINUTES = "owner_handoff_pause_minutes"
        private const val KEY_OWNER_HANDOFF_PHRASES = "owner_handoff_phrases"
        private const val KEY_OWNER_HANDOFF_REPLY_TEXT = "owner_handoff_reply_text"

        private fun readBuildConfigGeminiKey(): String = runCatching {
            val field = BuildConfig::class.java.getDeclaredField("GEMINI_API_KEY")
            (field.get(null) as? String)?.let(SecureKeyStore::normalizeApiKey).orEmpty()
        }.getOrDefault("")

        private fun isPlaceholderKey(key: String): Boolean {
            return key.equals("MY_GEMINI_API_KEY", ignoreCase = true) ||
                key.contains("YOUR_API_KEY", ignoreCase = true) ||
                key.equals("PLACEHOLDER", ignoreCase = true)
        }
    }
}
