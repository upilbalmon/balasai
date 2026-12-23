package com.example.data

import com.example.model.AiModelOption
import com.example.model.AiProvider

object AiProviderDetector {

    private val VALID_MODEL_ID_REGEX = Regex("^[a-zA-Z0-9._:/-]+$")

    fun detectProvider(rawKey: String): AiProvider {
        val key = rawKey.trim()
        if (key.isEmpty()) return AiProvider.UNKNOWN
        return when {
            key.startsWith("AIza") && key.length >= 20 -> AiProvider.GOOGLE_GEMINI
            key.startsWith("AIza") -> AiProvider.GOOGLE_GEMINI
            key.startsWith("AQ.") -> AiProvider.GOOGLE_GEMINI
            key.startsWith("sk-ant-") -> AiProvider.ANTHROPIC
            key.startsWith("gsk_") -> AiProvider.GROQ
            key.startsWith("xai-") -> AiProvider.XAI_GROK
            key.startsWith("sk-proj-") || key.startsWith("sk-svcacct-") || key.startsWith("sk-") ->
                AiProvider.OPENAI
            else -> AiProvider.UNKNOWN
        }
    }

    fun isValidModelId(modelId: String): Boolean {
        val trimmed = modelId.trim()
        return trimmed.isNotEmpty() &&
            trimmed.length <= 120 &&
            !trimmed.contains("..") &&
            VALID_MODEL_ID_REGEX.matches(trimmed)
    }

    fun defaultModelsFor(provider: AiProvider): List<AiModelOption> = when (provider) {
        AiProvider.GOOGLE_GEMINI -> listOf(
            AiModelOption("gemini-2.5-flash", "Gemini 2.5 Flash", isRecommendedFast = true),
            AiModelOption("gemini-2.5-flash-lite", "Gemini 2.5 Flash-Lite", isRecommendedFast = true),
            AiModelOption("gemini-2.0-flash", "Gemini 2.0 Flash", isRecommendedFast = true),
            AiModelOption("gemini-2.5-pro", "Gemini 2.5 Pro", isRecommendedFast = false)
        )
        AiProvider.OPENAI -> listOf(
            AiModelOption("gpt-4o-mini", "GPT-4o mini", isRecommendedFast = true),
            AiModelOption("gpt-4.1-mini", "GPT-4.1 mini", isRecommendedFast = true),
            AiModelOption("gpt-4.1-nano", "GPT-4.1 nano", isRecommendedFast = true),
            AiModelOption("gpt-4o", "GPT-4o", isRecommendedFast = false)
        )
        AiProvider.GROQ -> listOf(
            AiModelOption("llama-3.3-70b-versatile", "Llama 3.3 70B Versatile", isRecommendedFast = true),
            AiModelOption("llama-3.1-8b-instant", "Llama 3.1 8B Instant", isRecommendedFast = true),
            AiModelOption("gemma2-9b-it", "Gemma 2 9B IT", isRecommendedFast = true),
            AiModelOption("mixtral-8x7b-32768", "Mixtral 8x7B", isRecommendedFast = false)
        )
        AiProvider.XAI_GROK -> listOf(
            AiModelOption("grok-3-mini-fast", "Grok 3 Mini Fast", isRecommendedFast = true),
            AiModelOption("grok-3-mini", "Grok 3 Mini", isRecommendedFast = true),
            AiModelOption("grok-2-latest", "Grok 2 Latest", isRecommendedFast = false),
            AiModelOption("grok-3", "Grok 3", isRecommendedFast = false)
        )
        AiProvider.ANTHROPIC -> listOf(
            AiModelOption("claude-haiku-4-5-20251001", "Claude Haiku 4.5", isRecommendedFast = true),
            AiModelOption("claude-haiku-4-5", "Claude Haiku 4.5", isRecommendedFast = true),
            AiModelOption("claude-sonnet-4-0", "Claude Sonnet 4", isRecommendedFast = false),
            AiModelOption("claude-3-7-sonnet-latest", "Claude 3.7 Sonnet", isRecommendedFast = false)
        )
        AiProvider.UNKNOWN -> emptyList()
    }

    fun isFastModelId(modelId: String): Boolean {
        val lower = modelId.lowercase()
        return listOf("flash", "mini", "nano", "haiku", "instant", "lite", "fast", "8b").any {
            lower.contains(it)
        }
    }

    fun sortAndMarkModels(ids: List<String>, defaultModel: String): List<AiModelOption> {
        return ids.distinct()
            .filter { isValidModelId(it) }
            .map { id ->
                AiModelOption(
                    id = id,
                    displayName = prettifyModelName(id),
                    isRecommendedFast = id == defaultModel || isFastModelId(id)
                )
            }
            .sortedWith(
                compareByDescending<AiModelOption> { it.id == defaultModel }
                    .thenByDescending { it.isRecommendedFast }
                    .thenBy { it.id }
            )
    }

    private fun prettifyModelName(id: String): String {
        return id.removePrefix("models/")
    }
}
