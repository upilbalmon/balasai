package com.example.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class QueuedReplyTask<T>(
    val senderKey: String,
    val packageName: String,
    val senderName: String,
    val appLabel: String,
    val mergedMessage: String,
    val messageCount: Int,
    val payload: T?,
    val delaySeconds: Int,
    val enqueuedAtMs: Long,
    val scheduledAtMs: Long,
    val dispatchedAtMs: Long,
    val logRowId: Long = 0L,
    val token: Long,
    val latestMessage: String = "",
    val latestTimestamp: Long = 0L
) {
    val actualWaitedMs: Long
        get() = (dispatchedAtMs - enqueuedAtMs).coerceAtLeast(0L)
}

data class PendingQueueItem(
    val senderKey: String,
    val packageName: String,
    val senderName: String,
    val appLabel: String,
    val latestMessage: String,
    val mergedMessage: String,
    val messageCount: Int,
    val delaySeconds: Int,
    val enqueuedAtMs: Long,
    val scheduledAtMs: Long,
    val logRowId: Long = 0L
) {
    fun remainingSeconds(nowMs: Long): Int {
        val remainMs = (scheduledAtMs - nowMs).coerceAtLeast(0L)
        return ((remainMs + 999L) / 1000L).toInt()
    }
}

sealed class EnqueueResult {
    data class Scheduled(
        val senderKey: String,
        val scheduledAtMs: Long,
        val delaySeconds: Int,
        val mergedMessage: String,
        val messageCount: Int,
        val wasReset: Boolean,
        val previousLogRowId: Long = 0L
    ) : EnqueueResult()

    data class IgnoredDuplicate(
        val senderKey: String,
        val reason: String
    ) : EnqueueResult()
}

/**
 * Thread-safe per-sender/thread debounce & delay queue.
 *
 * Guarantees:
 * - Only ONE active countdown timer exists per senderKey.
 * - Identical notification re-posts from WhatsApp do NOT duplicate or reset an active timer.
 * - New distinct messages from the same sender cancel the old timer, merge text, and reset delay.
 * - Dispatch strictly verifies monotonic remaining time <= 0 AND matching token so a reply
 *   cannot fire prematurely when a timer is replaced or races with notification updates.
 */
class ReplyQueueScheduler<T>(
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onReadyToSend: suspend (QueuedReplyTask<T>) -> Unit
) {
    private data class ActiveEntry<T>(
        val senderKey: String,
        val packageName: String,
        val senderName: String,
        val appLabel: String,
        val bufferedMessages: MutableList<String>,
        var latestNormalizedText: String,
        var payload: T?,
        var delaySeconds: Int,
        val enqueuedAtMs: Long,
        var scheduledAtMs: Long,
        var logRowId: Long,
        var token: Long,
        var timerJob: Job? = null,
        var latestTimestamp: Long = 0L
    )

    private val lock = Any()
    private val activeEntries = LinkedHashMap<String, ActiveEntry<T>>()
    private val lastDispatchedSignatureBySender = HashMap<String, Pair<String, Long>>()
    private var nextToken = 1L

    private val _activeQueue = MutableStateFlow<List<PendingQueueItem>>(emptyList())
    val activeQueue: StateFlow<List<PendingQueueItem>> = _activeQueue.asStateFlow()

    fun buildSenderKey(packageName: String, senderName: String): String =
        "${packageName}|${normalize(senderName)}"

    fun hasActiveTask(senderKey: String): Boolean = synchronized(lock) {
        activeEntries.containsKey(senderKey)
    }

    fun attachLogRowId(senderKey: String, logRowId: Long) {
        synchronized(lock) {
            val entry = activeEntries[senderKey] ?: return
            entry.logRowId = logRowId
            publishQueueLocked()
        }
    }

    fun enqueue(
        packageName: String,
        senderName: String,
        appLabel: String,
        messageText: String,
        delaySeconds: Int,
        payload: T?,
        messageTimestamp: Long = 0L
    ): EnqueueResult {
        val cleanText = messageText.trim()
        val normalized = normalize(cleanText)
        val clampedDelaySec = delaySeconds.coerceIn(0, MAX_DELAY_SECONDS)
        val delayMs = clampedDelaySec * 1000L
        val senderKey = buildSenderKey(packageName, senderName)

        val result: EnqueueResult
        val entryToken: Long
        val scheduledAt: Long
        val shouldStartTimer: Boolean

        synchronized(lock) {
            val now = clock()
            val existing = activeEntries[senderKey]

            if (existing != null) {
                // Notification re-post / badge refresh with identical latest message -> ignore!
                if (existing.latestNormalizedText == normalized) {
                    if (payload != null) {
                        // Refresh RemoteInput action reference without resetting countdown
                        existing.payload = payload
                    }
                    return EnqueueResult.IgnoredDuplicate(
                        senderKey = senderKey,
                        reason = "Notifikasi duplikat pada antrean aktif diabaikan"
                    )
                }

                // New follow-up message before timer expired -> cancel old timer, merge, reset countdown
                existing.timerJob?.cancel()
                existing.bufferedMessages.add(cleanText)
                existing.latestNormalizedText = normalized
                existing.latestTimestamp = messageTimestamp
                if (payload != null) existing.payload = payload
                existing.delaySeconds = clampedDelaySec
                existing.scheduledAtMs = now + delayMs
                existing.token = nextToken++
                entryToken = existing.token
                scheduledAt = existing.scheduledAtMs
                shouldStartTimer = true

                result = EnqueueResult.Scheduled(
                    senderKey = senderKey,
                    scheduledAtMs = scheduledAt,
                    delaySeconds = clampedDelaySec,
                    mergedMessage = existing.bufferedMessages.joinToString("\n"),
                    messageCount = existing.bufferedMessages.size,
                    wasReset = true,
                    previousLogRowId = existing.logRowId
                )
            } else {
                // Guard against instant duplicate re-post right after a reply was dispatched
                val dispatchSignature = "$normalized@$messageTimestamp"
                val lastSent = lastDispatchedSignatureBySender[senderKey]
                if (lastSent != null && lastSent.first == dispatchSignature && (now - lastSent.second) < RECENT_DISPATCH_DEDUPE_MS) {
                    return EnqueueResult.IgnoredDuplicate(
                        senderKey = senderKey,
                        reason = "Pesan identik baru saja selesai diproses"
                    )
                }

                val newToken = nextToken++
                val newScheduled = now + delayMs
                val newEntry = ActiveEntry(
                    senderKey = senderKey,
                    packageName = packageName,
                    senderName = senderName.trim(),
                    appLabel = appLabel,
                    bufferedMessages = mutableListOf(cleanText),
                    latestNormalizedText = normalized,
                    payload = payload,
                    delaySeconds = clampedDelaySec,
                    enqueuedAtMs = now,
                    scheduledAtMs = newScheduled,
                    logRowId = 0L,
                    token = newToken,
                    latestTimestamp = messageTimestamp
                )
                activeEntries[senderKey] = newEntry
                entryToken = newToken
                scheduledAt = newScheduled
                shouldStartTimer = true

                result = EnqueueResult.Scheduled(
                    senderKey = senderKey,
                    scheduledAtMs = scheduledAt,
                    delaySeconds = clampedDelaySec,
                    mergedMessage = cleanText,
                    messageCount = 1,
                    wasReset = false
                )
            }

            publishQueueLocked()
        }

        if (shouldStartTimer) {
            val job = scope.launch {
                runTimerAndDispatch(senderKey = senderKey, expectedToken = entryToken)
            }
            synchronized(lock) {
                val entry = activeEntries[senderKey]
                if (entry != null && entry.token == entryToken) {
                    entry.timerJob = job
                } else {
                    job.cancel()
                }
            }
        }

        return result
    }

    fun cancel(senderKey: String): PendingQueueItem? {
        synchronized(lock) {
            val removed = activeEntries.remove(senderKey) ?: return null
            removed.timerJob?.cancel()
            publishQueueLocked()
            return removed.toPendingItem()
        }
    }

    fun cancelAll(): List<PendingQueueItem> {
        synchronized(lock) {
            val items = activeEntries.values.map {
                it.timerJob?.cancel()
                it.toPendingItem()
            }
            activeEntries.clear()
            publishQueueLocked()
            return items
        }
    }

    /** Kirim segera semua antrean yang waktunya sudah lewat (dipanggil dari alarm). */
    fun dispatchDue() {
        synchronized(lock) {
            val now = clock()
            activeEntries.values.filter { it.scheduledAtMs <= now }.forEach { entry ->
                entry.timerJob?.cancel()
                val key = entry.senderKey
                val token = entry.token
                entry.timerJob = scope.launch { runTimerAndDispatch(key, token) }
            }
        }
    }

    private suspend fun runTimerAndDispatch(senderKey: String, expectedToken: Long) {
        try {
            // Strict remaining-time loop prevents premature firing caused by timer jitter or stale wakeups
            while (true) {
                val targetMs = synchronized(lock) {
                    val entry = activeEntries[senderKey]
                    if (entry == null || entry.token != expectedToken) return
                    entry.scheduledAtMs
                }
                val remainingMs = targetMs - clock()
                if (remainingMs <= 0L) break
                delay(remainingMs)
            }

            val taskToRun: QueuedReplyTask<T> = synchronized(lock) {
                val entry = activeEntries[senderKey] ?: return
                if (entry.token != expectedToken) return
                val now = clock()
                if (now < entry.scheduledAtMs) return
                activeEntries.remove(senderKey)
                lastDispatchedSignatureBySender[senderKey] = "${entry.latestNormalizedText}@${entry.latestTimestamp}" to now
                pruneRecentSignaturesLocked(now)
                publishQueueLocked()

                QueuedReplyTask(
                    senderKey = entry.senderKey,
                    packageName = entry.packageName,
                    senderName = entry.senderName,
                    appLabel = entry.appLabel,
                    mergedMessage = entry.bufferedMessages.joinToString("\n"),
                    messageCount = entry.bufferedMessages.size,
                    payload = entry.payload,
                    delaySeconds = entry.delaySeconds,
                    enqueuedAtMs = entry.enqueuedAtMs,
                    scheduledAtMs = entry.scheduledAtMs,
                    dispatchedAtMs = now,
                    logRowId = entry.logRowId,
                    token = entry.token,
                    latestMessage = entry.bufferedMessages.last(),
                    latestTimestamp = entry.latestTimestamp
                )
            }

            onReadyToSend(taskToRun)
        } catch (cancel: CancellationException) {
            throw cancel
        }
    }

    private fun pruneRecentSignaturesLocked(now: Long) {
        lastDispatchedSignatureBySender.entries.removeIf { (_, pair) ->
            (now - pair.second) > RECENT_DISPATCH_DEDUPE_MS * 2
        }
    }

    private fun publishQueueLocked() {
        _activeQueue.value = activeEntries.values
            .map { it.toPendingItem() }
            .sortedBy { it.scheduledAtMs }
    }

    private fun ActiveEntry<T>.toPendingItem() = PendingQueueItem(
        senderKey = senderKey,
        packageName = packageName,
        senderName = senderName,
        appLabel = appLabel,
        latestMessage = bufferedMessages.lastOrNull().orEmpty(),
        mergedMessage = bufferedMessages.joinToString("\n"),
        messageCount = bufferedMessages.size,
        delaySeconds = delaySeconds,
        enqueuedAtMs = enqueuedAtMs,
        scheduledAtMs = scheduledAtMs,
        logRowId = logRowId
    )

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("\\s+"), " ").trim()

    companion object {
        const val MAX_DELAY_SECONDS = 300
        const val RECENT_DISPATCH_DEDUPE_MS = 10_000L
    }
}
