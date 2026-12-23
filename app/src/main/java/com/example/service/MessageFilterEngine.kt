package com.example.service

import com.example.model.AppSettings
import java.util.concurrent.ConcurrentHashMap

data class IncomingMessageCandidate(
    val packageName: String,
    val senderName: String,
    val messageText: String,
    val isGroupConversation: Boolean,
    val isSummaryNotification: Boolean,
    val isSelfSent: Boolean = false,
    val messageTimestamp: Long = 0L
)

sealed class FilterDecision {
    data object Allow : FilterDecision()
    data class Skip(
        val reason: String,
        val shouldLog: Boolean = true,
        val code: String = "SKIP"
    ) : FilterDecision()
}

/**
 * Pure thread-safe filter engine preventing group spam, duplicate echoes,
 * and rapid consecutive replies per contact.
 *
 * IMPORTANT: evaluate() is side-effect free (does NOT lock recentIncomingHashes).
 * Call recordIncomingProcessed() only AFTER a reply has been dispatched, and let
 * ReplyQueueScheduler handle active in-flight deduplication and RemoteInput refreshes.
 */
class MessageFilterEngine(
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lastReplyBySender = ConcurrentHashMap<String, Long>()
    private val recentIncomingHashes = ConcurrentHashMap<String, Long>()
    private val recentSentHashes = ConcurrentHashMap<String, Long>()
    private val recentBurstTimestamps = ConcurrentHashMap<String, MutableList<Long>>()

    fun evaluate(candidate: IncomingMessageCandidate, settings: AppSettings): FilterDecision {
        if (!settings.isEnabled) {
            return FilterDecision.Skip("Auto-responder nonaktif", shouldLog = false, code = "AUTO_OFF")
        }

        val isTargetWa = when (candidate.packageName) {
            PKG_WHATSAPP -> settings.waPersonalEnabled
            PKG_WHATSAPP_BUSINESS -> settings.waBusinessEnabled
            else -> false
        }
        if (!isTargetWa) {
            return FilterDecision.Skip("Aplikasi sumber dinonaktifkan", shouldLog = false, code = "APP_DISABLED")
        }

        if (candidate.isSummaryNotification || candidate.isSelfSent) {
            return FilterDecision.Skip("Notifikasi ringkasan / pesan sendiri", shouldLog = false, code = "SUMMARY_OR_SELF")
        }

        val sender = cleanSenderName(candidate.senderName)
        val message = candidate.messageText.trim()
        if (sender.isEmpty() || message.isEmpty()) {
            return FilterDecision.Skip("Isi pesan kosong", shouldLog = false, code = "EMPTY")
        }

        if (isGenericSummaryText(message)) {
            return FilterDecision.Skip("Teks ringkasan sistem WhatsApp", shouldLog = false, code = "GENERIC_SUMMARY")
        }

        if (!settings.isConfigured) {
            return FilterDecision.Skip("API Key atau model belum dikonfigurasi", shouldLog = true, code = "UNCONFIGURED")
        }

        // Excluded contacts check
        val excludedTokens = settings.excludedContacts
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        if (excludedTokens.isNotEmpty()) {
            val senderLower = sender.lowercase()
            if (excludedTokens.any { senderLower.contains(it) }) {
                return FilterDecision.Skip("Kontak dikecualikan", shouldLog = true, code = "EXCLUDED")
            }
        }

        // Group chat filter
        if (settings.ignoreGroups && candidate.isGroupConversation) {
            return FilterDecision.Skip("Pesan grup diabaikan", shouldLog = true, code = "GROUP")
        }

        val now = clock()
        pruneOldEntries(now)

        val senderKey = "${candidate.packageName}|${normalize(sender)}"
        val msgHash = "$senderKey|${normalize(message)}"
        val dedupeHash = incomingHash(senderKey, message, candidate.messageTimestamp)

        // Anti-looping checks (side-effect free)
        if (settings.antiLoopEnabled) {
            val lastSentSame = recentSentHashes[msgHash]
            if (lastSentSame != null && (now - lastSentSame) < ECHO_WINDOW_MS) {
                return FilterDecision.Skip(
                    "Anti-loop: pantulan balasan sendiri",
                    shouldLog = true,
                    code = "ANTI_LOOP_ECHO"
                )
            }

            val lastIncomingSame = recentIncomingHashes[dedupeHash]
            if (lastIncomingSame != null && (now - lastIncomingSame) < DUPLICATE_WINDOW_MS) {
                return FilterDecision.Skip(
                    "Anti-loop: pesan identik sudah dibalas baru-baru ini",
                    shouldLog = true,
                    code = "ANTI_LOOP_DUP"
                )
            }

            val burst = recentBurstTimestamps[senderKey].orEmpty()
                .filter { (now - it) < BURST_WINDOW_MS }
            if (burst.size >= MAX_REPLIES_PER_BURST_WINDOW) {
                return FilterDecision.Skip(
                    "Anti-loop: batas balasan beruntun tercapai",
                    shouldLog = true,
                    code = "ANTI_LOOP_BURST"
                )
            }
        }

        return FilterDecision.Allow
    }

    /**
     * Menghitung sisa waktu cooldown per pengirim (detik) agar pesan susulan
     * ditunda di antrean, bukan langsung dibuang.
     */
    fun cooldownRemainingSeconds(
        packageName: String,
        senderName: String,
        cooldownSeconds: Int
    ): Int {
        val senderKey = "${packageName}|${normalize(cleanSenderName(senderName))}"
        val lastReplyAt = lastReplyBySender[senderKey] ?: return 0
        val cooldownMs = cooldownSeconds.coerceAtLeast(5) * 1000L
        val elapsed = clock() - lastReplyAt
        if (elapsed >= cooldownMs) return 0
        return (((cooldownMs - elapsed) + 999L) / 1000L).toInt()
    }

    /**
     * Marks an incoming message as already replied so WhatsApp re-posting the
     * same notification later won't trigger a duplicate reply loop.
     */
    fun recordIncomingProcessed(
        packageName: String,
        senderName: String,
        messageText: String,
        messageTimestamp: Long = 0L
    ) {
        val now = clock()
        val senderKey = "${packageName}|${normalize(cleanSenderName(senderName))}"
        val msgHash = incomingHash(senderKey, messageText, messageTimestamp)
        recentIncomingHashes[msgHash] = now
    }

    fun recordReplySent(packageName: String, senderName: String, replyText: String) {
        val now = clock()
        val senderKey = "${packageName}|${normalize(cleanSenderName(senderName))}"
        val replyHash = "$senderKey|${normalize(replyText)}"

        lastReplyBySender[senderKey] = now
        recentSentHashes[replyHash] = now

        val list = recentBurstTimestamps.getOrPut(senderKey) { mutableListOf() }
        synchronized(list) {
            list.removeAll { (now - it) >= BURST_WINDOW_MS }
            list.add(now)
        }
    }

    fun releaseIncomingLock(
        packageName: String,
        senderName: String,
        messageText: String,
        messageTimestamp: Long = 0L
    ) {
        val senderKey = "${packageName}|${normalize(cleanSenderName(senderName))}"
        val msgHash = incomingHash(senderKey, messageText, messageTimestamp)
        recentIncomingHashes.remove(msgHash)
    }

    /**
     * Strips unread counters like "Andi (2 pesan)" or "Budi (3 messages)" so
     * sender keys remain consistent across consecutive WhatsApp notifications.
     */
    fun cleanSenderName(raw: String): String {
        return raw.trim()
            .replace(UNREAD_SUFFIX_REGEX, "")
            .trim()
    }

    /**
     * Conservative group-title detection that avoids false positives on 1-on-1
     * personal chats showing unread counters like "Andi (2 pesan)".
     */
    fun looksLikeGroupTitle(title: String, conversationTitle: String?): Boolean {
        val cleanTitle = cleanSenderName(title)
        val cleanConversation = conversationTitle?.let { cleanSenderName(it) }.orEmpty()

        if (cleanConversation.isNotBlank() &&
            !cleanConversation.equals(cleanTitle, ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    fun normalize(input: String): String =
        input.lowercase().replace(Regex("\\s+"), " ").trim()

    private fun incomingHash(senderKey: String, messageText: String, messageTimestamp: Long): String {
        val base = "$senderKey|${normalize(messageText)}"
        return if (messageTimestamp > 0L) "$base@$messageTimestamp" else base
    }

    private fun isGenericSummaryText(text: String): Boolean {
        val lower = text.lowercase().trim()
        return Regex("^\\d+\\s+(new\\s+)?(messages?|pesan)(\\s+from|\\s+dari)?.*$").matches(lower) ||
            lower == "checking for new messages" ||
            lower == "memeriksa pesan baru" ||
            lower == "whatsapp web is currently active" ||
            lower == "whatsapp web sedang aktif" ||
            lower == "pesan ini telah dihapus" ||
            lower == "this message was deleted"
    }

    private fun pruneOldEntries(now: Long) {
        recentIncomingHashes.entries.removeIf { (now - it.value) > DUPLICATE_WINDOW_MS * 2 }
        recentSentHashes.entries.removeIf { (now - it.value) > ECHO_WINDOW_MS * 2 }
        lastReplyBySender.entries.removeIf { (now - it.value) > 10 * 60_000L }
    }

    companion object {
        const val PKG_WHATSAPP = "com.whatsapp"
        const val PKG_WHATSAPP_BUSINESS = "com.whatsapp.w4b"

        const val DUPLICATE_WINDOW_MS = 5 * 60_000L // 5 minutes
        const val ECHO_WINDOW_MS = 10 * 60_000L     // 10 minutes
        const val BURST_WINDOW_MS = 10 * 60_000L    // 10 minutes
        const val MAX_REPLIES_PER_BURST_WINDOW = 20

        private val UNREAD_SUFFIX_REGEX =
            Regex("\\s*\\(\\d+\\s+(?:new\\s+)?(?:messages?|pesan)\\)\\s*$", RegexOption.IGNORE_CASE)

        fun appLabelFor(packageName: String): String = when (packageName) {
            PKG_WHATSAPP -> "WhatsApp"
            PKG_WHATSAPP_BUSINESS -> "WhatsApp Business"
            else -> packageName
        }
    }
}
