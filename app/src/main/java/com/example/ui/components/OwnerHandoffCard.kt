package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.model.AppSettings
import com.example.model.OwnerHandoffDefaults

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OwnerHandoffCard(
    settings: AppSettings,
    onToggleEnabled: (Boolean) -> Unit,
    onSelectPauseMinutes: (Int) -> Unit,
    onSaveConfig: (phrases: String, replyText: String) -> Unit,
    modifier: Modifier = Modifier
) {
    var draftPhrases by rememberSaveable(settings.ownerHandoffPhrases) {
        mutableStateOf(settings.ownerHandoffPhrases)
    }
    var draftReply by rememberSaveable(settings.ownerHandoffReplyText) {
        mutableStateOf(settings.ownerHandoffReplyText)
    }

    SectionCard(modifier = modifier) {
        SectionHeader(
            title = "Serahkan ke owner",
            icon = Icons.Filled.Person
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Serahkan ke owner",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Bot berhenti membalas pelanggan yang mencari owner",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = settings.ownerHandoffEnabled,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier.testTag("switch_owner_handoff_enabled")
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Lama jeda per pengirim",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OwnerHandoffDefaults.PAUSE_OPTIONS_MINUTES.forEach { minutes ->
                    FilterChip(
                        selected = settings.ownerHandoffPauseMinutes == minutes,
                        onClick = { onSelectPauseMinutes(minutes) },
                        label = { Text(formatPauseLabel(minutes)) },
                        modifier = Modifier.testTag("owner_handoff_pause_$minutes")
                    )
                }
            }
        }

        OutlinedTextField(
            value = draftPhrases,
            onValueChange = { draftPhrases = it },
            label = { Text("Frasa pemicu (pisahkan dengan koma)") },
            placeholder = { Text(OwnerHandoffDefaults.DEFAULT_TRIGGER_PHRASES) },
            minLines = 2,
            maxLines = 4,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("owner_handoff_phrases_input")
        )

        OutlinedTextField(
            value = draftReply,
            onValueChange = { draftReply = it },
            label = { Text("Balasan tetap saat diserahkan ke owner") },
            placeholder = { Text(OwnerHandoffDefaults.DEFAULT_REPLY_TEXT) },
            minLines = 2,
            maxLines = 4,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("owner_handoff_reply_input")
        )

        Button(
            onClick = { onSaveConfig(draftPhrases, draftReply) },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("save_owner_handoff_button"),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("Simpan Pengaturan Owner")
        }

        Text(
            text = "Frasa dicocokkan sebagai kata utuh (juga cadangan saat AI gagal). Jeda otomatis berlaku untuk frasa pemicu, KOMPLAIN, dan CARI_ADMIN. Pencatatan Chat Penting tetap jalan walau sakelar OFF; saat OFF semua jeda aktif dihapus.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun formatPauseLabel(minutes: Int): String = when (minutes) {
    30 -> "30 menit"
    60 -> "1 jam"
    120 -> "2 jam"
    360 -> "6 jam"
    else -> "$minutes menit"
}
