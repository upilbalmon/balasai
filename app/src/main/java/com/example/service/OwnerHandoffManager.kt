package com.example.service

import android.content.Context
import android.content.SharedPreferences

/**
 * Mengelola pencocokan frasa pemicu "Serahkan ke owner" dan jeda balasan otomatis
 * per pengirim secara permanen di SharedPreferences agar bertahan setelah restart.
 */
class OwnerHandoffManager(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun isPaused(senderKey: String): Boolean {
        val resumeAtMs = prefs.getLong(senderKey, 0L)
        if (resumeAtMs <= 0L) return false
        if (clock() >= resumeAtMs) {
            prefs.edit().remove(senderKey).apply()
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
        return resumeAtMs
    }

    @Synchronized
    fun resumeSender(senderKey: String) {
        prefs.edit().remove(senderKey).apply()
    }

    @Synchronized
    fun clearAllPauses() {
        prefs.edit().clear().apply()
    }

    @Synchronized
    fun activePauseCount(): Int {
        val now = clock()
        val all = prefs.all
        val expiredKeys = mutableListOf<String>()
        var count = 0
        for ((key, value) in all) {
            val resumeAtMs = value as? Long ?: continue
            if (resumeAtMs > now) {
                count++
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
        return count
    }

    companion object {
        const val PREFS_NAME = "balasai_owner_handoff"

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
         * Mengembalikan frasa pemicu yang cocok pertama kali (case-insensitive),
         * atau null jika tidak ada frasa yang cocok.
         */
        fun findMatchingPhrase(messageText: String, rawPhrases: String): String? {
            val normalizedMessage = normalizeText(messageText)
            if (normalizedMessage.isEmpty()) return null
            val phrases = parsePhrases(rawPhrases)
            return phrases.firstOrNull { normalizedMessage.contains(it) }
        }

        private fun normalizeText(input: String): String =
            input.lowercase().replace(Regex("\\s+"), " ").trim()
    }
}
