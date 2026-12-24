package com.example.ui.screens

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.MarkChatUnread
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PriceChange
import androidx.compose.material.icons.filled.PriorityHigh
import androidx.compose.material.icons.filled.ReportProblem
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.ImportantChatEntity
import com.example.model.ImportantCategory
import com.example.model.ImportantChatStatus
import com.example.ui.components.StatusPill
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportantChatScreen(
    chats: List<ImportantChatEntity>,
    allChats: List<ImportantChatEntity>,
    unresolvedCount: Int,
    pausedSenderKeys: Set<String>,
    selectedStatus: ImportantChatStatus?,
    selectedCategory: ImportantCategory?,
    pendingOpenChatId: Long?,
    onSelectStatus: (ImportantChatStatus?) -> Unit,
    onSelectCategory: (ImportantCategory?) -> Unit,
    onUpdateStatus: (Long, ImportantChatStatus) -> Unit,
    onDelete: (Long) -> Unit,
    onResumeBot: (senderKey: String, senderName: String) -> Unit,
    onConsumePendingOpenChat: () -> Unit,
    onInfoMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var activeChatId by remember { mutableStateOf<Long?>(null) }
    var deleteConfirmId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(pendingOpenChatId, allChats) {
        val targetId = pendingOpenChatId ?: return@LaunchedEffect
        if (allChats.any { it.id == targetId }) {
            activeChatId = targetId
            onConsumePendingOpenChat()
        }
    }

    val activeChat = remember(activeChatId, allChats) {
        activeChatId?.let { id -> allChats.firstOrNull { it.id == id } }
    }

    if (deleteConfirmId != null) {
        val idToDelete = deleteConfirmId!!
        AlertDialog(
            onDismissRequest = { deleteConfirmId = null },
            title = { Text("Hapus Chat Penting?") },
            text = { Text("Catatan ini akan dihapus permanen dari perangkat.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDelete(idToDelete)
                        if (activeChatId == idToDelete) activeChatId = null
                        deleteConfirmId = null
                    },
                    modifier = Modifier.testTag("confirm_delete_important_chat")
                ) {
                    Text("Hapus", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmId = null }) {
                    Text("Batal")
                }
            }
        )
    }

    if (activeChat != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val isPaused = activeChat.senderKey in pausedSenderKeys
        ModalBottomSheet(
            onDismissRequest = { activeChatId = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            ImportantChatDetailContent(
                item = activeChat,
                isPaused = isPaused,
                onOpenWhatsApp = { openWhatsApp(context, activeChat.packageName, onInfoMessage) },
                onMarkProcessing = { onUpdateStatus(activeChat.id, ImportantChatStatus.DIPROSES) },
                onMarkDone = {
                    onUpdateStatus(activeChat.id, ImportantChatStatus.SELESAI)
                    activeChatId = null
                },
                onResumeBot = { onResumeBot(activeChat.senderKey, activeChat.senderName) },
                onRequestDelete = { deleteConfirmId = activeChat.id }
            )
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Chat Penting",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "$unresolvedCount belum selesai · ${allChats.size} tersimpan di HP",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (unresolvedCount > 0) {
                StatusPill(
                    text = "$unresolvedCount aktif",
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    leadingIcon = Icons.Filled.MarkChatUnread
                )
            }
        }

        // Filter Status
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = selectedStatus == null,
                onClick = { onSelectStatus(null) },
                label = { Text("Semua") },
                modifier = Modifier.testTag("important_status_all")
            )
            ImportantChatStatus.entries.forEach { status ->
                FilterChip(
                    selected = selectedStatus == status,
                    onClick = { onSelectStatus(status) },
                    label = { Text(status.label) },
                    modifier = Modifier.testTag("important_status_${status.name.lowercase()}")
                )
            }
        }

        // Filter Kategori
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = selectedCategory == null,
                onClick = { onSelectCategory(null) },
                label = { Text("Semua Kategori") },
                modifier = Modifier.testTag("important_cat_all")
            )
            ImportantCategory.entries.forEach { category ->
                FilterChip(
                    selected = selectedCategory == category,
                    onClick = { onSelectCategory(category) },
                    label = { Text(category.label) },
                    modifier = Modifier.testTag("important_cat_${category.name.lowercase()}")
                )
            }
        }

        if (chats.isEmpty()) {
            EmptyImportantChatsState(
                isFiltered = allChats.isNotEmpty(),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp)
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(chats, key = { it.id }) { item ->
                    ImportantChatCard(
                        item = item,
                        isPaused = item.senderKey in pausedSenderKeys,
                        onClick = { activeChatId = item.id }
                    )
                }
                item { Spacer(Modifier.height(12.dp)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImportantChatCard(
    item: ImportantChatEntity,
    isPaused: Boolean,
    onClick: () -> Unit
) {
    val category = ImportantCategory.fromName(item.category)
    val status = ImportantChatStatus.fromString(item.status)
    val (catBg, catFg, catIcon) = categoryVisuals(category)
    val (statusBg, statusFg) = statusVisuals(status)
    val isUrgent = category == ImportantCategory.MENDESAK || category == ImportantCategory.KOMPLAIN
    val borderColor = if (isUrgent && status != ImportantChatStatus.SELESAI) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("important_chat_card_${item.id}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = if (isUrgent && status != ImportantChatStatus.SELESAI) 2.dp else 1.dp,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusPill(
                    text = category.label,
                    containerColor = catBg,
                    contentColor = catFg,
                    leadingIcon = catIcon
                )
                StatusPill(
                    text = status.label,
                    containerColor = statusBg,
                    contentColor = statusFg
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.senderName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = item.appLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatTimestamp(item.timestamp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (item.summary.isNotBlank()) {
                Text(
                    text = item.summary,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Text(
                text = item.originalMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (item.messageCount > 1 || isPaused) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (item.messageCount > 1) {
                        StatusPill(
                            text = "${item.messageCount} pesan",
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isPaused) {
                        StatusPill(
                            text = "Bot dijeda",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            leadingIcon = Icons.Filled.PauseCircle
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImportantChatDetailContent(
    item: ImportantChatEntity,
    isPaused: Boolean,
    onOpenWhatsApp: () -> Unit,
    onMarkProcessing: () -> Unit,
    onMarkDone: () -> Unit,
    onResumeBot: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val category = ImportantCategory.fromName(item.category)
    val status = ImportantChatStatus.fromString(item.status)
    val (catBg, catFg, catIcon) = categoryVisuals(category)
    val (statusBg, statusFg) = statusVisuals(status)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StatusPill(
                text = category.label,
                containerColor = catBg,
                contentColor = catFg,
                leadingIcon = catIcon
            )
            StatusPill(
                text = status.label,
                containerColor = statusBg,
                contentColor = statusFg
            )
            if (isPaused) {
                StatusPill(
                    text = "Bot dijeda",
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    leadingIcon = Icons.Filled.PauseCircle
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = item.senderName,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "${item.appLabel} · ${formatTimestamp(item.timestamp)} · ${item.messageCount} pesan",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (item.summary.isNotBlank()) {
            DetailSection(
                label = "Ringkasan",
                content = item.summary,
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            )
        }

        DetailSection(
            label = "Pesan Pelanggan",
            content = item.originalMessage.ifBlank { "—" },
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )

        if (item.botReply.isNotBlank()) {
            DetailSection(
                label = "Balasan Terakhir Bot",
                content = item.botReply,
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Button(
            onClick = onOpenWhatsApp,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("important_action_open_wa"),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("Buka WhatsApp")
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onMarkProcessing,
                enabled = status != ImportantChatStatus.DIPROSES,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("important_action_process"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.HourglassTop,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Diproses")
            }
            Button(
                onClick = onMarkDone,
                enabled = status != ImportantChatStatus.SELESAI,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("important_action_done"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Selesai")
            }
        }

        if (isPaused) {
            Button(
                onClick = onResumeBot,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.tertiary,
                    contentColor = MaterialTheme.colorScheme.onTertiary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("important_action_resume_bot"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("Aktifkan bot lagi")
            }
        }

        OutlinedButton(
            onClick = onRequestDelete,
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("important_action_delete"),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("Hapus")
        }
    }
}

@Composable
private fun DetailSection(
    label: String,
    content: String,
    containerColor: Color
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = containerColor
        ) {
            Text(
                text = content,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(14.dp)
            )
        }
    }
}

@Composable
private fun EmptyImportantChatsState(
    isFiltered: Boolean,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Forum,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                modifier = Modifier.size(56.dp)
            )
            Text(
                text = if (isFiltered) "Tidak Ada Chat yang Cocok" else "Belum Ada Chat Penting",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center
            )
            Text(
                text = if (isFiltered) {
                    "Coba ubah filter status atau kategori di atas."
                } else {
                    "Pesan mendesak, komplain, pencarian owner, atau permintaan yang butuh konfirmasi admin akan otomatis masuk ke sini."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun categoryVisuals(category: ImportantCategory): Triple<Color, Color, ImageVector> =
    when (category) {
        ImportantCategory.MENDESAK -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            Icons.Filled.PriorityHigh
        )
        ImportantCategory.KOMPLAIN -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            Icons.Filled.ReportProblem
        )
        ImportantCategory.UNIT_DI_KONTER -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            Icons.Filled.Storefront
        )
        ImportantCategory.CARI_ADMIN -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            Icons.Filled.Person
        )
        ImportantCategory.CEK_STATUS -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            Icons.Filled.HourglassTop
        )
        ImportantCategory.CEK_HARGA -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Filled.PriceChange
        )
        ImportantCategory.INDEN_DP -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Filled.Build
        )
        ImportantCategory.PERSETUJUAN -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            Icons.Filled.ThumbUp
        )
        ImportantCategory.ANTAR_JEMPUT -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Filled.LocalShipping
        )
        ImportantCategory.LAINNYA -> Triple(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            Icons.AutoMirrored.Outlined.HelpOutline
        )
    }

@Composable
private fun statusVisuals(status: ImportantChatStatus): Pair<Color, Color> = when (status) {
    ImportantChatStatus.BARU ->
        MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    ImportantChatStatus.DIPROSES ->
        MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
    ImportantChatStatus.SELESAI ->
        MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
}

private fun formatTimestamp(timestampMs: Long): String {
    val sdf = SimpleDateFormat("dd MMM, HH:mm", Locale.forLanguageTag("id-ID"))
    return sdf.format(Date(timestampMs))
}

private fun openWhatsApp(
    context: Context,
    packageName: String,
    onInfoMessage: (String) -> Unit
) {
    val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        ?: context.packageManager.getLaunchIntentForPackage("com.whatsapp")
        ?: context.packageManager.getLaunchIntentForPackage("com.whatsapp.w4b")
    if (launchIntent != null) {
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
        if (!ok) {
            onInfoMessage("Gagal membuka WhatsApp di perangkat ini.")
        }
    } else {
        onInfoMessage("Aplikasi WhatsApp tidak ditemukan.")
    }
}
