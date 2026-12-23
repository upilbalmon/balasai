package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.model.AiProvider
import com.example.model.AppSettings
import com.example.model.PromptPresets
import com.example.model.ReplyLength
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AppPreferencesRepository(
    context: Context,
    private val secureKeyStore: SecureKeyStore
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val isKeystoreEncrypted: Boolean
        get() = secureKeyStore.isHardwareBackedAvailable

    private fun loadSettings(): AppSettings {
        val apiKey = secureKeyStore.getApiKey()
        val detected = AiProviderDetector.detectProvider(apiKey)
        val savedModel = prefs.getString(KEY_SELECTED_MODEL, null).orEmpty()
        val effectiveModel = if (savedModel.isNotBlank()) savedModel else detected.defaultFastModel
        val lengthName = prefs.getString(KEY_REPLY_LENGTH, ReplyLength.NORMAL.name)
        val replyLength = ReplyLength.entries.firstOrNull { it.name == lengthName } ?: ReplyLength.NORMAL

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
            excludedContacts = prefs.getString(KEY_EXCLUDED_CONTACTS, "").orEmpty()
        )
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(isEnabled = enabled)
    }

    fun saveApiConfig(rawKey: String, modelId: String) {
        val trimmedKey = rawKey.trim()
        val provider = AiProviderDetector.detectProvider(trimmedKey)
        val cleanModel = modelId.trim().ifBlank { provider.defaultFastModel }
        secureKeyStore.saveApiKey(trimmedKey)
        prefs.edit()
            .putString(KEY_SELECTED_MODEL, cleanModel)
            .apply()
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
        _settings.value = _settings.value.copy(
            isEnabled = false,
            apiKey = "",
            detectedProvider = AiProvider.UNKNOWN,
            selectedModel = ""
        )
    }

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

    companion object {
        private const val PREFS_NAME = "balasai_settings"
        private const val KEY_ENABLED = "auto_reply_enabled"
        private const val KEY_SELECTED_MODEL = "selected_model"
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
    }
}
