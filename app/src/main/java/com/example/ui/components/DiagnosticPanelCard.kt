package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.service.DiagnosticCounters
import com.example.service.DiagnosticEvent
import com.example.service.DiagnosticStage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DiagnosticPanelCard(
    isListenerConnected: Boolean,
    counters: DiagnosticCounters,
    events: List<DiagnosticEvent>,
    onRebindListener: () -> Unit,
    onRefreshStatus: () -> Unit,
    onClearLogs: () -> Unit,
    onCopyLogs: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showLogs by rememberSaveable { mutableStateOf(false) }
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    SectionCard(modifier = modifier) {
        SectionHeader(
            title = stringResource(R.string.diag_section_title),
            icon = Icons.Filled.BugReport,
            trailing = {
                IconButton(
                    onClick = onRefreshStatus,
                    modifier = Modifier.testTag("diag_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.action_refresh),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        )

        // Connection status badge + last event summary
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(
                        if (isListenerConnected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isListenerConnected) {
                        stringResource(R.string.diag_connected)
                    } else {
                        stringResource(R.string.diag_disconnected)
                    },
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (isListenerConnected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
                val lastMeta = buildString {
                    if (counters.lastNotificationAtMs > 0L) {
                        append("Notif terakhir ${timeFormatter.format(Date(counters.lastNotificationAtMs))}")
                        if (counters.lastPackageDetected.isNotBlank()) {
                            append(" (${counters.lastPackageDetected})")
                        }
                    } else if (counters.lastConnectedAtMs > 0L) {
                        append("Terhubung sejak ${timeFormatter.format(Date(counters.lastConnectedAtMs))}")
                    } else {
                        append("Menunggu event dari com.whatsapp / com.whatsapp.w4b")
                    }
                }
                Text(
                    text = lastMeta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Mini Counters
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DiagMiniCounter(
                label = stringResource(R.string.diag_stat_detected),
                value = counters.detectedCount.toString(),
                modifier = Modifier.weight(1f)
            )
            DiagMiniCounter(
                label = stringResource(R.string.diag_stat_queued),
                value = counters.queuedCount.toString(),
                modifier = Modifier.weight(1f)
            )
            DiagMiniCounter(
                label = stringResource(R.string.diag_stat_skipped),
                value = counters.skippedCount.toString(),
                modifier = Modifier.weight(1f)
            )
        }

        // Rebind & Expand Raw Logs Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onRebindListener,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("diag_rebind_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Sync,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.diag_rebind_button),
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = { showLogs = !showLogs },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("diag_toggle_logs_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = if (showLogs) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (showLogs) {
                        stringResource(R.string.diag_hide_logs)
                    } else {
                        "${stringResource(R.string.diag_show_logs)} (${events.size})"
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        AnimatedVisibility(visible = showLogs) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    if (events.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = {
                                    val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
                                    val text = events.joinToString("\n") { ev ->
                                        val t = sdf.format(Date(ev.timestampMs))
                                        val p = if (ev.packageName.isNotBlank()) " [${ev.packageName}]" else ""
                                        val w = if (ev.sender.isNotBlank()) " (${ev.sender})" else ""
                                        "$t ${ev.stage.shortTag}$p$w: ${ev.detail}"
                                    }
                                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cb?.setPrimaryClip(ClipData.newPlainText("BalasAI Diagnostics", text))
                                    onCopyLogs(text)
                                },
                                modifier = Modifier.testTag("diag_copy_logs_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.diag_copy_logs))
                            }
                            TextButton(
                                onClick = onClearLogs,
                                modifier = Modifier.testTag("diag_clear_logs_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.DeleteOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.diag_clear_logs),
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }

                    if (events.isEmpty()) {
                        Text(
                            text = stringResource(R.string.diag_empty_logs),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp)
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            events.forEach { ev ->
                                DiagnosticEventRow(ev = ev, timeFormatter = timeFormatter)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagMiniCounter(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun DiagnosticEventRow(
    ev: DiagnosticEvent,
    timeFormatter: SimpleDateFormat
) {
    val (bg, fg) = when (ev.stage) {
        DiagnosticStage.CONNECTED, DiagnosticStage.SENT ->
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        DiagnosticStage.QUEUED, DiagnosticStage.RECEIVED, DiagnosticStage.REBIND ->
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        DiagnosticStage.FILTER_SKIP, DiagnosticStage.DEDUPED, DiagnosticStage.FGS ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        DiagnosticStage.DISCONNECTED, DiagnosticStage.ERROR, DiagnosticStage.NO_ACTION ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Top
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = bg
        ) {
            Text(
                text = ev.stage.shortTag,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = fg,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            val header = buildString {
                append(timeFormatter.format(Date(ev.timestampMs)))
                if (ev.sender.isNotBlank()) append(" · ${ev.sender}")
                if (ev.packageName.isNotBlank()) {
                    append(" · ")
                    append(if (ev.packageName == "com.whatsapp.w4b") "W4B" else "WA")
                }
            }
            Text(
                text = header,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = ev.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
