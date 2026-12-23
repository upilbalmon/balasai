package com.example.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class DiagnosticStage(val shortTag: String) {
    CONNECTED("CONN"),
    DISCONNECTED("DISC"),
    REBIND("BIND"),
    FGS("FGS"),
    RECEIVED("RECV"),
    FILTER_SKIP("SKIP"),
    NO_ACTION("ACT!"),
    QUEUED("QUEUE"),
    DEDUPED("DEDUP"),
    SENT("SENT"),
    ERROR("ERR")
}

data class DiagnosticEvent(
    val id: Long,
    val timestampMs: Long,
    val stage: DiagnosticStage,
    val packageName: String = "",
    val sender: String = "",
    val detail: String
)

data class DiagnosticCounters(
    val detectedCount: Int = 0,
    val queuedCount: Int = 0,
    val skippedCount: Int = 0,
    val sentCount: Int = 0,
    val errorCount: Int = 0,
    val lastConnectedAtMs: Long = 0L,
    val lastDisconnectedAtMs: Long = 0L,
    val lastNotificationAtMs: Long = 0L,
    val lastPackageDetected: String = ""
)

/**
 * Lightweight in-memory ring-buffered diagnostic log allowing users to tell
 * immediately whether a notification stopped at Listener binding, Filter,
 * RemoteInput extraction, Delay Queue, or Foreground Service startup.
 * Never stores API keys or authorization tokens.
 */
class ListenerDiagnosticsTracker(
    private val maxEntries: Int = 60,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private var nextId = 1L

    private val _events = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val events: StateFlow<List<DiagnosticEvent>> = _events.asStateFlow()

    private val _counters = MutableStateFlow(DiagnosticCounters())
    val counters: StateFlow<DiagnosticCounters> = _counters.asStateFlow()

    @Synchronized
    fun record(
        stage: DiagnosticStage,
        detail: String,
        packageName: String = "",
        sender: String = ""
    ) {
        val now = clock()
        val safeDetail = detail.replace(Regex("[\\r\\n]+"), " ").take(200)
        val entry = DiagnosticEvent(
            id = nextId++,
            timestampMs = now,
            stage = stage,
            packageName = packageName,
            sender = sender.take(60),
            detail = safeDetail
        )
        _events.update { current ->
            (listOf(entry) + current).take(maxEntries)
        }
        _counters.update { c ->
            when (stage) {
                DiagnosticStage.CONNECTED -> c.copy(lastConnectedAtMs = now)
                DiagnosticStage.DISCONNECTED -> c.copy(lastDisconnectedAtMs = now)
                DiagnosticStage.RECEIVED -> c.copy(
                    detectedCount = c.detectedCount + 1,
                    lastNotificationAtMs = now,
                    lastPackageDetected = packageName.ifBlank { c.lastPackageDetected }
                )
                DiagnosticStage.QUEUED -> c.copy(queuedCount = c.queuedCount + 1)
                DiagnosticStage.FILTER_SKIP, DiagnosticStage.DEDUPED -> c.copy(skippedCount = c.skippedCount + 1)
                DiagnosticStage.SENT -> c.copy(sentCount = c.sentCount + 1)
                DiagnosticStage.ERROR, DiagnosticStage.NO_ACTION -> c.copy(errorCount = c.errorCount + 1)
                DiagnosticStage.REBIND, DiagnosticStage.FGS -> c
            }
        }
    }

    @Synchronized
    fun clear() {
        _events.value = emptyList()
        _counters.update { current ->
            DiagnosticCounters(
                lastConnectedAtMs = current.lastConnectedAtMs,
                lastDisconnectedAtMs = current.lastDisconnectedAtMs
            )
        }
    }

    fun formatAsPlainText(): String {
        val sdf = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        return _events.value.joinToString("\n") { ev ->
            val time = sdf.format(java.util.Date(ev.timestampMs))
            val pkg = if (ev.packageName.isNotBlank()) " [${ev.packageName}]" else ""
            val who = if (ev.sender.isNotBlank()) " (${ev.sender})" else ""
            "$time ${ev.stage.shortTag}$pkg$who: ${ev.detail}"
        }
    }
}
