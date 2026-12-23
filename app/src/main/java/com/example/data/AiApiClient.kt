package com.example.data

import com.example.model.AiModelOption
import com.example.model.AiProvider
import com.example.model.ReplyLength
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class AiReplyResult(
    val replyText: String,
    val latencyMs: Long,
    val provider: AiProvider,
    val modelId: String
)

class AiApiClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun fetchAvailableModels(
        rawApiKey: String,
        provider: AiProvider = AiProviderDetector.detectProvider(rawApiKey)
    ): Result<List<AiModelOption>> = withContext(Dispatchers.IO) {
        val apiKey = rawApiKey.trim()
        if (apiKey.isEmpty() || provider == AiProvider.UNKNOWN) {
            return@withContext Result.failure(
                IllegalArgumentException("Format API Key belum dikenali. Gunakan Gemini, OpenAI, Groq, xAI, atau Anthropic.")
            )
        }

        try {
            val request = when (provider) {
                AiProvider.GOOGLE_GEMINI -> Request.Builder()
                    .url("${provider.baseUrl}/models")
                    .header("x-goog-api-key", apiKey)
                    .get()
                    .build()

                AiProvider.ANTHROPIC -> Request.Builder()
                    .url("${provider.baseUrl}/models")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .get()
                    .build()

                AiProvider.OPENAI, AiProvider.GROQ, AiProvider.XAI_GROK -> Request.Builder()
                    .url("${provider.baseUrl}/models")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()

                AiProvider.UNKNOWN -> error("Unsupported provider")
            }

            client.newCall(request).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IOException(parseApiError(response.code, bodyString, provider))
                    )
                }

                val parsedIds = when (provider) {
                    AiProvider.GOOGLE_GEMINI -> parseGeminiModels(bodyString)
                    AiProvider.ANTHROPIC -> parseOpenAiStyleModels(bodyString, filterChatOnly = false)
                    AiProvider.OPENAI, AiProvider.GROQ, AiProvider.XAI_GROK ->
                        parseOpenAiStyleModels(bodyString, filterChatOnly = true)
                    AiProvider.UNKNOWN -> emptyList()
                }

                if (parsedIds.isEmpty()) {
                    Result.success(AiProviderDetector.defaultModelsFor(provider))
                } else {
                    Result.success(
                        AiProviderDetector.sortAndMarkModels(parsedIds, provider.defaultFastModel)
                    )
                }
            }
        } catch (e: IOException) {
            Result.failure(IOException("Gagal terhubung ke ${provider.displayName}: ${sanitizeMessage(e.message, apiKey)}"))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Respons model tidak valid: ${sanitizeMessage(e.message, apiKey)}"))
        }
    }

    suspend fun generateReply(
        rawApiKey: String,
        provider: AiProvider,
        modelId: String,
        systemPrompt: String,
        senderName: String,
        incomingMessage: String,
        replyLength: ReplyLength,
        systemPromptAlreadyComposed: Boolean = false
    ): Result<AiReplyResult> = withContext(Dispatchers.IO) {
        val apiKey = rawApiKey.trim()
        val cleanModel = modelId.trim().removePrefix("models/")

        if (apiKey.isEmpty() || provider == AiProvider.UNKNOWN) {
            return@withContext Result.failure(
                IllegalArgumentException("API Key belum diatur atau formatnya tidak dikenali.")
            )
        }
        if (!AiProviderDetector.isValidModelId(cleanModel)) {
            return@withContext Result.failure(
                IllegalArgumentException("ID model tidak valid.")
            )
        }

        val combinedSystemPrompt = if (systemPromptAlreadyComposed) {
            systemPrompt.trim()
        } else {
            buildString {
                append(systemPrompt.trim())
                append("\n\nAturan tambahan: ")
                append(replyLength.promptHint)
                append(" Kembalikan hanya teks balasan siap kirim tanpa tanda kutip pembuka/penutup.")
            }
        }

        val trimmedSender = senderName.trim()
        val safeSenderName = if (
            trimmedSender.isEmpty() ||
            trimmedSender.all { it.isDigit() || it.isWhitespace() || it in "+-()" }
        ) {
            "Kak"
        } else {
            trimmedSender
        }

        val userPrompt = buildString {
            append("Nama pengirim: ")
            append(safeSenderName)
            append("\nPesan masuk:\n")
            append(incomingMessage.trim())
        }

        val startTime = System.currentTimeMillis()
        try {
            val request = when (provider) {
                AiProvider.GOOGLE_GEMINI -> {
                    val payload = JSONObject().apply {
                        put(
                            "system_instruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", combinedSystemPrompt))
                            )
                        )
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put(
                                        "parts",
                                        JSONArray().put(JSONObject().put("text", userPrompt))
                                    )
                            )
                        )
                        val generationConfig = JSONObject()
                            .put("maxOutputTokens", replyLength.maxTokens)
                            .put("temperature", 0.7)
                        if (cleanModel.startsWith("gemini-2.5-flash")) {
                            generationConfig.put(
                                "thinkingConfig",
                                JSONObject().put("thinkingBudget", 0)
                            )
                        }
                        put("generationConfig", generationConfig)
                    }
                    Request.Builder()
                        .url("${provider.baseUrl}/models/$cleanModel:generateContent")
                        .header("x-goog-api-key", apiKey)
                        .post(payload.toString().toRequestBody(jsonMediaType))
                        .build()
                }

                AiProvider.ANTHROPIC -> {
                    val payload = JSONObject().apply {
                        put("model", cleanModel)
                        put("max_tokens", replyLength.maxTokens)
                        put("system", combinedSystemPrompt)
                        put(
                            "messages",
                            JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("content", userPrompt)
                            )
                        )
                    }
                    Request.Builder()
                        .url("${provider.baseUrl}/messages")
                        .header("x-api-key", apiKey)
                        .header("anthropic-version", ANTHROPIC_VERSION)
                        .post(payload.toString().toRequestBody(jsonMediaType))
                        .build()
                }

                AiProvider.OPENAI, AiProvider.GROQ, AiProvider.XAI_GROK -> {
                    val isReasoningModel = provider == AiProvider.OPENAI &&
                        (cleanModel.startsWith("o1") ||
                            cleanModel.startsWith("o3") ||
                            cleanModel.startsWith("o4") ||
                            cleanModel.startsWith("gpt-5"))
                    val payload = JSONObject().apply {
                        put("model", cleanModel)
                        put(
                            "messages",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("role", "system")
                                        .put("content", combinedSystemPrompt)
                                )
                                .put(
                                    JSONObject()
                                        .put("role", "user")
                                        .put("content", userPrompt)
                                )
                        )
                        if (isReasoningModel) {
                            put("max_completion_tokens", replyLength.maxTokens)
                        } else {
                            put("max_tokens", replyLength.maxTokens)
                            put("temperature", 0.7)
                        }
                    }
                    Request.Builder()
                        .url("${provider.baseUrl}/chat/completions")
                        .header("Authorization", "Bearer $apiKey")
                        .post(payload.toString().toRequestBody(jsonMediaType))
                        .build()
                }

                AiProvider.UNKNOWN -> error("Unsupported provider")
            }

            client.newCall(request).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                val latencyMs = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)

                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IOException(parseApiError(response.code, bodyString, provider))
                    )
                }

                val text = when (provider) {
                    AiProvider.GOOGLE_GEMINI -> parseGeminiReply(bodyString)
                    AiProvider.ANTHROPIC -> parseAnthropicReply(bodyString)
                    AiProvider.OPENAI, AiProvider.GROQ, AiProvider.XAI_GROK ->
                        parseOpenAiReply(bodyString)
                    AiProvider.UNKNOWN -> ""
                }.trim()

                if (text.isEmpty()) {
                    Result.failure(IOException("Model mengembalikan balasan kosong."))
                } else {
                    Result.success(
                        AiReplyResult(
                            replyText = text,
                            latencyMs = latencyMs,
                            provider = provider,
                            modelId = cleanModel
                        )
                    )
                }
            }
        } catch (e: IOException) {
            Result.failure(IOException("Koneksi gagal ke ${provider.shortName}: ${sanitizeMessage(e.message, apiKey)}"))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Gagal memproses respons AI: ${sanitizeMessage(e.message, apiKey)}"))
        }
    }

    private fun parseGeminiModels(body: String): List<String> {
        val root = JSONObject(body)
        val models = root.optJSONArray("models") ?: return emptyList()
        val results = mutableListOf<String>()
        for (i in 0 until models.length()) {
            val item = models.optJSONObject(i) ?: continue
            val methods = item.optJSONArray("supportedGenerationMethods")
            var supportsGenerate = false
            if (methods != null) {
                for (m in 0 until methods.length()) {
                    if (methods.optString(m) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
            }
            if (!supportsGenerate) continue
            val name = item.optString("name").removePrefix("models/")
            if (name.isNotBlank() && !name.contains("embedding") && !name.contains("imagen")) {
                results.add(name)
            }
        }
        return results
    }

    private fun parseOpenAiStyleModels(body: String, filterChatOnly: Boolean): List<String> {
        val root = JSONObject(body)
        val data = root.optJSONArray("data") ?: return emptyList()
        val excludedTerms = listOf(
            "embedding", "whisper", "tts", "dall-e", "moderation",
            "transcribe", "audio", "realtime", "sora", "babbage", "davinci", "guard"
        )
        val results = mutableListOf<String>()
        for (i in 0 until data.length()) {
            val id = data.optJSONObject(i)?.optString("id").orEmpty()
            if (id.isBlank()) continue
            val lower = id.lowercase()
            if (filterChatOnly && excludedTerms.any { lower.contains(it) }) continue
            results.add(id)
        }
        return results
    }

    private fun parseGeminiReply(body: String): String {
        val root = JSONObject(body)
        val candidates = root.optJSONArray("candidates") ?: return ""
        val parts = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val text = parts.optJSONObject(i)?.optString("text").orEmpty()
            if (text.isNotEmpty()) sb.append(text)
        }
        return sb.toString()
    }

    private fun parseOpenAiReply(body: String): String {
        val root = JSONObject(body)
        return root.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
    }

    private fun parseAnthropicReply(body: String): String {
        val root = JSONObject(body)
        val content = root.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") == "text") {
                sb.append(block.optString("text"))
            }
        }
        return sb.toString()
    }

    private fun parseApiError(code: Int, body: String, provider: AiProvider): String {
        val extracted = runCatching {
            val obj = JSONObject(body)
            val errObj = obj.optJSONObject("error")
            errObj?.optString("message")?.takeIf { it.isNotBlank() }
                ?: obj.optString("message").takeIf { it.isNotBlank() }
                ?: obj.optString("error").takeIf { it.isNotBlank() }
        }.getOrNull()

        val friendlyPrefix = when (code) {
            401, 403 -> "API Key ditolak oleh ${provider.displayName} (HTTP $code)"
            404 -> "Model tidak ditemukan di ${provider.displayName} (HTTP 404)"
            429 -> "Batas kuota/rate limit tercapai di ${provider.displayName} (HTTP 429)"
            else -> "Error ${provider.displayName} (HTTP $code)"
        }
        return if (!extracted.isNullOrBlank()) "$friendlyPrefix: $extracted" else friendlyPrefix
    }

    private fun sanitizeMessage(message: String?, apiKey: String): String {
        val raw = message ?: "Terjadi kesalahan jaringan."
        return if (apiKey.isNotEmpty()) raw.replace(apiKey, "[REDACTED]") else raw
    }

    companion object {
        private const val ANTHROPIC_VERSION = "2023-06-01"
    }
}
