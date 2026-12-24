package com.example.model

enum class AiProvider(
    val id: String,
    val displayName: String,
    val shortName: String,
    val prefixHint: String,
    val defaultFastModel: String,
    val baseUrl: String
) {
    GOOGLE_GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        shortName = "Gemini",
        prefixHint = "AIza… / AQ.…",
        defaultFastModel = "gemini-2.5-flash",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta"
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        shortName = "OpenAI",
        prefixHint = "sk-proj-… / sk-…",
        defaultFastModel = "gpt-4o-mini",
        baseUrl = "https://api.openai.com/v1"
    ),
    GROQ(
        id = "groq",
        displayName = "Groq",
        shortName = "Groq",
        prefixHint = "gsk_…",
        defaultFastModel = "llama-3.3-70b-versatile",
        baseUrl = "https://api.groq.com/openai/v1"
    ),
    XAI_GROK(
        id = "xai",
        displayName = "xAI Grok",
        shortName = "Grok",
        prefixHint = "xai-…",
        defaultFastModel = "grok-3-mini-fast",
        baseUrl = "https://api.x.ai/v1"
    ),
    ANTHROPIC(
        id = "anthropic",
        displayName = "Anthropic Claude",
        shortName = "Claude",
        prefixHint = "sk-ant-…",
        defaultFastModel = "claude-haiku-4-5-20251001",
        baseUrl = "https://api.anthropic.com/v1"
    ),
    UNKNOWN(
        id = "unknown",
        displayName = "Tidak Dikenali",
        shortName = "—",
        prefixHint = "?",
        defaultFastModel = "",
        baseUrl = ""
    );

    companion object {
        fun fromId(id: String): AiProvider = entries.firstOrNull { it.id == id } ?: UNKNOWN
    }
}

data class AiModelOption(
    val id: String,
    val displayName: String,
    val isRecommendedFast: Boolean = false
)

enum class ReplyLength(val maxTokens: Int, val promptHint: String) {
    SHORT(160, "Jawab sangat singkat, padat, dan natural maksimal 1-2 kalimat."),
    NORMAL(320, "Jawab jelas, hangat, dan ringkas dalam 2-4 kalimat."),
    DETAILED(640, "Jawab lengkap dan informatif tetapi tetap rapi seperti pesan WhatsApp.")
}

data class PromptPreset(
    val id: String,
    val title: String,
    val prompt: String
)

object PromptPresets {
    val defaults = listOf(
        PromptPreset(
            id = "friendly",
            title = "Asisten Ramah",
            prompt = "Kamu adalah asisten pribadi yang ramah, sopan, dan natural berbahasa Indonesia. Balas pesan WhatsApp dengan hangat, ringkas, dan membantu seperti manusia. Jangan mengaku sebagai bot kecuali ditanya langsung."
        ),
        PromptPreset(
            id = "cs_store",
            title = "CS Toko Online",
            prompt = "Kamu adalah customer service toko online yang ramah, cepat, dan solutif. Jawab pertanyaan pelanggan dengan bahasa Indonesia yang santai-sopan, sapa nama pengirim bila tersedia, dan beri tahu bahwa tim akan segera menindaklanjuti pesanan."
        ),
        PromptPreset(
            id = "busy",
            title = "Sedang Rapat",
            prompt = "Saya sedang rapat atau sibuk sehingga belum bisa membaca pesan langsung. Balas pesan masuk dengan sopan, sampaikan saya akan segera merespons kembali setelah selesai, dan tanyakan jika ada hal mendesak."
        ),
        PromptPreset(
            id = "formal",
            title = "Profesional",
            prompt = "Balas pesan WhatsApp dengan nada profesional, santun, jelas, dan to-the-point menggunakan bahasa Indonesia baku yang tetap nyaman dibaca."
        )
    )
}

enum class LogStatus {
    PENDING,
    SENT,
    SKIPPED,
    FAILED;

    companion object {
        fun fromString(value: String): LogStatus =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: FAILED
    }
}

data class AppSettings(
    val isEnabled: Boolean = false,
    val apiKey: String = "",
    val detectedProvider: AiProvider = AiProvider.UNKNOWN,
    val selectedModel: String = "",
    val systemPrompt: String = PromptPresets.defaults.first().prompt,
    val customRulesText: String = "",
    val customRulesFileName: String = "",
    val customRulesFileContent: String = "",
    val customRulesFileUpdatedAt: Long = 0L,
    val customRulesFileEnabled: Boolean = true,
    val waPersonalEnabled: Boolean = true,
    val waBusinessEnabled: Boolean = true,
    val ignoreGroups: Boolean = true,
    val antiLoopEnabled: Boolean = true,
    val replyDelaySeconds: Int = 30,
    val cooldownSeconds: Int = 30,
    val replyLength: ReplyLength = ReplyLength.NORMAL,
    val excludedContacts: String = "",
    val githubSourceEnabled: Boolean = false,
    val githubRepoUrl: String = "",
    val githubBranch: String = "",
    val githubToken: String = "",
    val githubAutoIncludeNewFiles: Boolean = true,
    val githubSelectedPaths: Set<String> = emptySet(),
    val githubHasSyncedOnce: Boolean = false,
    val backupApiKey: String = "",
    val backupProvider: AiProvider = AiProvider.UNKNOWN,
    val backupModel: String = "",
    val ownerHandoffEnabled: Boolean = false,
    val ownerHandoffPauseMinutes: Int = OwnerHandoffDefaults.DEFAULT_PAUSE_MINUTES,
    val ownerHandoffPhrases: String = OwnerHandoffDefaults.DEFAULT_TRIGGER_PHRASES,
    val ownerHandoffReplyText: String = OwnerHandoffDefaults.DEFAULT_REPLY_TEXT
) {
    val isConfigured: Boolean
        get() = apiKey.isNotBlank() &&
            detectedProvider != AiProvider.UNKNOWN &&
            selectedModel.isNotBlank()

    val hasBackupConfigured: Boolean
        get() = backupApiKey.isNotBlank() &&
            backupProvider != AiProvider.UNKNOWN &&
            backupModel.isNotBlank()

    val hasActiveFileRules: Boolean
        get() = customRulesFileEnabled && customRulesFileContent.isNotBlank()

    val hasActiveTextRules: Boolean
        get() = customRulesText.isNotBlank()
}

object OwnerHandoffDefaults {
    const val DEFAULT_PAUSE_MINUTES = 120
    val PAUSE_OPTIONS_MINUTES: List<Int> = listOf(30, 60, 120, 360)
    const val DEFAULT_TRIGGER_PHRASES =
        "anak buah, anake sampean, sampean, owner, mpun dibeto, sudah saya bawa, sudah diantar, jadi po dreng, sudah jadi, tlng cekno, kecemplung, kena air"
    const val DEFAULT_REPLY_TEXT =
        "Baik Kak, pesannya kami teruskan ke admin, nanti dikonfirmasi langsung."
}

enum class ImportantCategory(
    val priority: Int,
    val label: String,
    val description: String,
    val soundAlert: Boolean,
    val pausesBotWhenEnabled: Boolean
) {
    MENDESAK(
        priority = 1,
        label = "Mendesak",
        description = "kena air, baterai kembung, mati total yang mendesak, minta didahulukan",
        soundAlert = true,
        pausesBotWhenEnabled = false
    ),
    KOMPLAIN(
        priority = 2,
        label = "Komplain",
        description = "komplain berat, garansi, refund, data hilang",
        soundAlert = true,
        pausesBotWhenEnabled = true
    ),
    UNIT_DI_KONTER(
        priority = 3,
        label = "Unit di Konter",
        description = "HP sudah diantar atau diterima karyawan",
        soundAlert = false,
        pausesBotWhenEnabled = false
    ),
    CARI_ADMIN(
        priority = 4,
        label = "Cari Admin",
        description = "mencari owner atau menagih janji",
        soundAlert = false,
        pausesBotWhenEnabled = true
    ),
    CEK_STATUS(
        priority = 5,
        label = "Cek Status",
        description = "tanya HP sudah jadi atau belum",
        soundAlert = false,
        pausesBotWhenEnabled = false
    ),
    CEK_HARGA(
        priority = 6,
        label = "Cek Harga",
        description = "harga atau stok tidak ada di data",
        soundAlert = false,
        pausesBotWhenEnabled = false
    ),
    INDEN_DP(
        priority = 7,
        label = "Inden / DP",
        description = "pesan sparepart, inden, DP",
        soundAlert = false,
        pausesBotWhenEnabled = false
    ),
    PERSETUJUAN(
        priority = 8,
        label = "Persetujuan",
        description = "setuju, batal, atau nego",
        soundAlert = false,
        pausesBotWhenEnabled = false
    ),
    ANTAR_JEMPUT(
        priority = 9,
        label = "Antar / Jemput",
        description = "minta dijemput atau diantar",
        soundAlert = false,
        pausesBotWhenEnabled = false
    ),
    LAINNYA(
        priority = 10,
        label = "Lainnya",
        description = "bot tidak yakin",
        soundAlert = false,
        pausesBotWhenEnabled = false
    );

    companion object {
        fun fromName(raw: String?): ImportantCategory {
            val clean = raw.orEmpty().trim().uppercase().replace(' ', '_').replace('-', '_')
            return entries.firstOrNull { it.name == clean } ?: LAINNYA
        }

        fun higherPriority(first: ImportantCategory, second: ImportantCategory): ImportantCategory =
            if (first.priority <= second.priority) first else second
    }
}

enum class ImportantChatStatus(val label: String) {
    BARU("Baru"),
    DIPROSES("Diproses"),
    SELESAI("Selesai");

    companion object {
        fun fromString(raw: String?): ImportantChatStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: BARU
    }
}

