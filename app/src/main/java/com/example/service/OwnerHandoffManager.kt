package com.example.service

import android.content.Context
import android.content.SharedPreferences
import com.example.model.ImportantCategory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PhraseMatch(
    val phrase: String,
    val category: ImportantCategory
)

data class AdminTagDetection(
    val category: ImportantCategory,
    val summary: String
)

data class ParsedAdminReply(
    val cleanReply: String,
    val detection: AdminTagDetection?
)

/**
 * Mengelola pencocokan frasa pemicu (kata utuh), pembersihan & ekstraksi tag AI
 * `[ADMIN|kategori|ringkasan]`, serta jeda balasan otomatis per pengirim secara
 * permanen di SharedPreferences agar bertahan setelah restart.
 */
class OwnerHandoffManager(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _pausedKeysFlow = MutableStateFlow(readActivePausedKeys())
    val pausedKeysFlow: StateFlow<Set<String>> = _pausedKeysFlow.asStateFlow()

    @Synchronized
    fun isPaused(senderKey: String): Boolean {
        val resumeAtMs = prefs.getLong(senderKey, 0L)
        if (resumeAtMs <= 0L) return false
        if (clock() >= resumeAtMs) {
            prefs.edit().remove(senderKey).apply()
            _pausedKeysFlow.value = readActivePausedKeys()
            return false
        }
        return true
    }

    @Synchronized
    fun remainingMinutes(senderKey: String): Int {
        val resumeAtMs = prefs.getLong(senderKey, 0L)
        val remainingMs = resumeAtMs - clock()
        if (remainingMs <= 0L) return 0
        return ((remainingMs + 59_999L) / 60_000L).toInt()
    }

    @Synchronized
    fun pauseSender(senderKey: String, durationMinutes: Int): Long {
        val safeMinutes = durationMinutes.coerceAtLeast(1)
        val resumeAtMs = clock() + (safeMinutes * 60_000L)
        prefs.edit().putLong(senderKey, resumeAtMs).apply()
        _pausedKeysFlow.value = readActivePausedKeys()
        return resumeAtMs
    }

    @Synchronized
    fun resumeSender(senderKey: String) {
        prefs.edit().remove(senderKey).apply()
        _pausedKeysFlow.value = readActivePausedKeys()
    }

    @Synchronized
    fun clearAllPauses() {
        prefs.edit().clear().apply()
        _pausedKeysFlow.value = emptySet()
    }

    @Synchronized
    fun pausedSenderKeys(): Set<String> {
        val active = readActivePausedKeys()
        if (_pausedKeysFlow.value != active) {
            _pausedKeysFlow.value = active
        }
        return active
    }

    private fun readActivePausedKeys(): Set<String> {
        val now = clock()
        val all = prefs.all
        val expiredKeys = mutableListOf<String>()
        val active = mutableSetOf<String>()
        for ((key, value) in all) {
            val resumeAtMs = value as? Long ?: continue
            if (resumeAtMs > now) {
                active.add(key)
            } else {
                expiredKeys.add(key)
            }
        }
        if (expiredKeys.isNotEmpty()) {
            prefs.edit().apply {
                expiredKeys.forEach { remove(it) }
                apply()
            }
        }
        return active
    }

    @Synchronized
    fun activePauseCount(): Int = pausedSenderKeys().size

    companion object {
        const val PREFS_NAME = "balasai_owner_handoff"

        // Tag lengkap: [ADMIN|KATEGORI|ringkasan] atau [ADMIN|KATEGORI]
        private val COMPLETE_ADMIN_TAG_REGEX = Regex(
            """\[\s*ADMIN\s*(?:\|\s*([^|\]\r\n]*))?(?:\|\s*([^\]\r\n]*))?\s*\]""",
            RegexOption.IGNORE_CASE
        )

        // Tag rusak atau terpotong: mulai dari "[ADMIN" diikuti "|" atau "]" atau akhir teks/baris
        private val BROKEN_ADMIN_TAG_REGEX = Regex(
            """\[\s*ADMIN(?:\s*\|[^\r\n\]]*|\s*\][^\r\n]*|\s*$)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )

        // Sisa kurung siku tunggal terpotong di baris terakhir mis. "[ADM" atau "[ADMI"
        private val TRUNCATED_OPEN_TAG_SUFFIX_REGEX = Regex(
            """(?:\r?\n|\s)*\[\s*A(?:D(?:M(?:I(?:N)?)?)?)?\s*$""",
            RegexOption.IGNORE_CASE
        )

        fun buildSenderKey(packageName: String, senderName: String): String {
            val clean = senderName.lowercase().replace(Regex("\\s+"), " ").trim()
            return "$packageName|$clean"
        }

        fun parsePhrases(rawPhrases: String): List<String> =
            rawPhrases.split(",")
                .map { normalizeText(it) }
                .filter { it.isNotEmpty() }
                .distinct()

        /**
         * Mencocokkan frasa pemicu sebagai KATA UTUH (bukan substring/contains).
         * Jika beberapa frasa cocok, pilih yang kategorinya berprioritas paling tinggi.
         */
        fun findMatchingPhraseWithCategory(messageText: String, rawPhrases: String): PhraseMatch? {
            val normalizedMessage = normalizeText(messageText)
            if (normalizedMessage.isEmpty()) return null
            val phrases = parsePhrases(rawPhrases)
            return phrases
                .filter { containsWholePhrase(normalizedMessage, it) }
                .map { PhraseMatch(phrase = it, category = inferCategoryForPhrase(it)) }
                .minByOrNull { it.category.priority }
        }

        fun findMatchingPhrase(messageText: String, rawPhrases: String): String? =
            findMatchingPhraseWithCategory(messageText, rawPhrases)?.phrase

        fun containsWholePhrase(normalizedMessage: String, normalizedPhrase: String): Boolean {
            if (normalizedPhrase.isEmpty() || normalizedMessage.isEmpty()) return false
            val phrasePattern = normalizedPhrase
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .joinToString(separator = "\\s+") { Regex.escape(it) }
            if (phrasePattern.isEmpty()) return false
            val regex = Regex(
                """(?<![\p{L}\p{N}])$phrasePattern(?![\p{L}\p{N}])""",
                RegexOption.IGNORE_CASE
            )
            return regex.containsMatchIn(normalizedMessage)
        }

        fun inferCategoryForPhrase(phrase: String): ImportantCategory {
            val p = normalizeText(phrase)
            return when {
                containsAnyWhole(p, listOf("kecemplung", "kena air", "kembung", "mendesak", "urgent", "darurat", "didahulukan")) ->
                    ImportantCategory.MENDESAK
                containsAnyWhole(p, listOf("komplain", "garansi", "refund", "data hilang", "kecewa")) ->
                    ImportantCategory.KOMPLAIN
                containsAnyWhole(
                    p,
                    listOf("anak buah", "anake sampean", "sampean", "mpun dibeto", "sudah saya bawa", "sudah diantar", "di konter")
                ) -> ImportantCategory.UNIT_DI_KONTER
                containsAnyWhole(p, listOf("owner", "pemilik", "bos", "admin", "janji")) ->
                    ImportantCategory.CARI_ADMIN
                containsAnyWhole(p, listOf("jadi po dreng", "sudah jadi", "tlng cekno", "cek status", "belum jadi")) ->
                    ImportantCategory.CEK_STATUS
                containsAnyWhole(p, listOf("harga", "stok")) ->
                    ImportantCategory.CEK_HARGA
                containsAnyWhole(p, listOf("inden", "dp", "sparepart")) ->
                    ImportantCategory.INDEN_DP
                containsAnyWhole(p, listOf("setuju", "batal", "nego")) ->
                    ImportantCategory.PERSETUJUAN
                containsAnyWhole(p, listOf("jemput", "antar")) ->
                    ImportantCategory.ANTAR_JEMPUT
                else -> ImportantCategory.CARI_ADMIN
            }
        }

        /**
         * Memisahkan tag `[ADMIN|kategori|ringkasan]` dari balasan AI dan menghapus
         * seluruh tag lengkap maupun rusak/terpotong sebelum dikirim atau disimpan.
         */
        fun parseAndStripAiReply(rawAiReply: String): ParsedAdminReply {
            if (rawAiReply.isBlank()) {
                return ParsedAdminReply(cleanReply = "", detection = null)
            }

            var bestDetection: AdminTagDetection? = null
            COMPLETE_ADMIN_TAG_REGEX.findAll(rawAiReply).forEach { match ->
                val rawCat = match.groupValues.getOrNull(1)?.trim().orEmpty()
                val rawSummary = match.groupValues.getOrNull(2)?.trim().orEmpty()
                val category = ImportantCategory.fromName(rawCat)
                val summary = rawSummary.replace(Regex("\\s+"), " ").trim().take(200)
                val candidate = AdminTagDetection(category = category, summary = summary)
                bestDetection = when (val current = bestDetection) {
                    null -> candidate
                    else -> if (candidate.category.priority < current.category.priority) candidate else current
                }
            }

            // Jika tag terpotong tetapi sempat menyebut kategori valid, tetap catat dengan aman
            if (bestDetection == null) {
                val brokenMatch = Regex("""\[\s*ADMIN\s*\|\s*([A-Za-z_ -]+)""", RegexOption.IGNORE_CASE)
                    .find(rawAiReply)
                if (brokenMatch != null) {
                    val rawCat = brokenMatch.groupValues[1].trim()
                    val category = ImportantCategory.fromName(rawCat)
                    val trailingSummary = rawAiReply.substring(brokenMatch.range.last + 1)
                        .trimStart('|', ' ')
                        .substringBefore('\n')
                        .substringBefore(']')
                        .trim()
                        .take(200)
                    bestDetection = AdminTagDetection(category = category, summary = trailingSummary)
                }
            }

            val cleaned = stripAdminTagsOnly(rawAiReply)
            return ParsedAdminReply(cleanReply = cleaned, detection = bestDetection)
        }

        /**
         * Menghapus semua tag `[ADMIN|...]` termasuk tag rusak/terpotong tanpa menyisakan fragmen.
         */
        fun stripAdminTagsOnly(rawText: String): String {
            var cleaned = rawText
                .replace(COMPLETE_ADMIN_TAG_REGEX, "")
                .replace(BROKEN_ADMIN_TAG_REGEX, "")
                .replace(TRUNCATED_OPEN_TAG_SUFFIX_REGEX, "")
                .replace(Regex("[ \\t]+\\n"), "\n")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()

            // Pengamanan berlapis jika baris terakhir masih memuat "[admin"
            val lines = cleaned.lines().toMutableList()
            while (lines.isNotEmpty() && lines.last().trim().lowercase().startsWith("[admin")) {
                lines.removeAt(lines.lastIndex)
            }
            cleaned = lines.joinToString("\n").trim()
            return cleaned
        }

        private fun containsAnyWhole(text: String, keywords: List<String>): Boolean =
            keywords.any { containsWholePhrase(text, it) }

        private fun normalizeText(input: String): String =
            input.lowercase().replace(Regex("\\s+"), " ").trim()
    }
}

