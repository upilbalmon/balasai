package com.example.ui.components

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AiProviderDetector
import com.example.data.ApiKeyValidationResult
import com.example.data.SecureKeyStore
import com.example.model.AiModelOption
import com.example.model.AiProvider
import com.example.model.AppSettings
import com.example.viewmodel.BackupKeyTestUiState
import com.example.viewmodel.ModelFetchUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupApiKeyCard(
    settings: AppSettings,
    modelFetchState: ModelFetchUiState,
    testState: BackupKeyTestUiState,
    isKeystoreEncrypted: Boolean,
    onSaveBackupConfig: (apiKey: String, modelId: String) -> Unit,
    onClearBackupKey: () -> Unit,
    onFetchBackupModels: (apiKey: String) -> Unit,
    onTestBackupKey: (apiKey: String, modelId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var draftKey by rememberSaveable { mutableStateOf("") }
    var showKey by rememberSaveable { mutableStateOf(false) }
    var draftModel by rememberSaveable(settings.backupModel) { mutableStateOf(settings.backupModel) }
    var showModelPicker by remember { mutableStateOf(false) }

    val hasSavedBackup = settings.hasBackupConfigured
    val savedMaskedKey = remember(settings.backupApiKey) {
        SecureKeyStore.maskApiKey(settings.backupApiKey)
    }
    val normalizedDraftKey = remember(draftKey) { SecureKeyStore.normalizeApiKey(draftKey) }
    val keyValidation = remember(draftKey) { SecureKeyStore.validateApiKeyFormat(draftKey) }
    val isDraftWhitespaceOnly = draftKey.isNotEmpty() && normalizedDraftKey.isEmpty()
    val isDraftInvalid = normalizedDraftKey.isNotEmpty() && !keyValidation.isValid
    val detectedProvider = remember(normalizedDraftKey, settings.backupApiKey) {
        if (normalizedDraftKey.isNotEmpty()) {
            AiProviderDetector.detectProvider(normalizedDraftKey)
        } else {
            AiProviderDetector.detectProvider(settings.backupApiKey)
        }
    }
    val availableModels = remember(detectedProvider, modelFetchState.models, modelFetchState.provider) {
        if (modelFetchState.models.isNotEmpty() && modelFetchState.provider == detectedProvider) {
            modelFetchState.models
        } else {
            AiProviderDetector.defaultModelsFor(detectedProvider)
        }
    }
    val effectiveTestKey = normalizedDraftKey.ifEmpty { settings.backupApiKey }
    val canTestOrFetch = detectedProvider != AiProvider.UNKNOWN &&
        (keyValidation.isValid || (normalizedDraftKey.isEmpty() && hasSavedBackup))

    LaunchedEffect(settings.backupApiKey) {
        if (settings.backupApiKey.isNotBlank() && normalizedDraftKey == settings.backupApiKey) {
            draftKey = ""
            showKey = false
        }
    }

    LaunchedEffect(detectedProvider) {
        if (detectedProvider != AiProvider.UNKNOWN) {
            val defaultModel = detectedProvider.defaultFastModel
            val currentLooksValidForProvider = availableModels.any { it.id == draftModel }
            if (draftModel.isBlank() || !currentLooksValidForProvider) {
                draftModel = defaultModel
            }
        }
    }

    if (showModelPicker && detectedProvider != AiProvider.UNKNOWN) {
        BackupModelPickerSheet(
            provider = detectedProvider,
            models = availableModels,
            selectedModel = draftModel.ifBlank { detectedProvider.defaultFastModel },
            onSelect = { modelId ->
                draftModel = modelId
                showModelPicker = false
            },
            onDismiss = { showModelPicker = false }
        )
    }

    SectionCard(modifier = modifier) {
        SectionHeader(
            title = "API key cadangan (opsional)",
            icon = Icons.Filled.Key
        )

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("backup_api_key_status_indicator"),
            shape = RoundedCornerShape(14.dp),
            color = if (hasSavedBackup) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
            },
            border = BorderStroke(
                1.dp,
                if (hasSavedBackup) {
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                }
            )
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (hasSavedBackup) Icons.Filled.Lock else Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    tint = if (hasSavedBackup) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (hasSavedBackup) {
                            "Cadangan aktif (${settings.backupProvider.displayName})"
                        } else {
                            "Belum diatur (opsional)"
                        },
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (hasSavedBackup) {
                            val storageText = if (isKeystoreEncrypted) "Android Keystore" else "Mode privat lokal"
                            "Kunci: $savedMaskedKey · $storageText"
                        } else {
                            "Dipakai otomatis saat key utama gagal. Penyedia boleh berbeda dari key utama."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(
                    text = if (hasSavedBackup) "Siap" else "Opsional",
                    containerColor = if (hasSavedBackup) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (hasSavedBackup) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }

        OutlinedTextField(
            value = draftKey,
            onValueChange = { draftKey = it },
            label = {
                Text(if (hasSavedBackup) "Ganti API key cadangan" else "API key cadangan (opsional)")
            },
            placeholder = { Text("AIza…, AQ.…, sk-…, gsk_…, xai-…, sk-ant-…") },
            singleLine = true,
            isError = isDraftInvalid || isDraftWhitespaceOnly,
            textStyle = MaterialTheme.typography.labelMedium,
            visualTransformation = if (showKey) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            supportingText = {
                val message = when {
                    isDraftWhitespaceOnly -> "API Key cadangan tidak boleh hanya berisi spasi."
                    isDraftInvalid && keyValidation is ApiKeyValidationResult.Invalid -> keyValidation.message
                    keyValidation is ApiKeyValidationResult.Valid ->
                        "Format valid · ${detectedProvider.displayName}"
                    hasSavedBackup -> "Biarkan kosong jika tidak ingin mengganti key cadangan."
                    else -> "Kosongkan bila tidak memakai key cadangan."
                }
                val tint = when {
                    isDraftInvalid || isDraftWhitespaceOnly -> MaterialTheme.colorScheme.error
                    keyValidation is ApiKeyValidationResult.Valid -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = message,
                    color = tint,
                    modifier = Modifier.testTag("backup_api_key_validation_message")
                )
            },
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            if (!clipText.isNullOrBlank()) {
                                draftKey = SecureKeyStore.normalizeApiKey(clipText)
                            }
                        },
                        modifier = Modifier.testTag("paste_backup_api_key_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ContentPaste,
                            contentDescription = "Tempel API key cadangan",
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    IconButton(
                        onClick = { showKey = !showKey },
                        modifier = Modifier.testTag("toggle_backup_api_key_visibility")
                    ) {
                        Icon(
                            imageVector = if (showKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = stringResource(R.string.cd_toggle_visibility),
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("backup_api_key_input")
        )

        AnimatedVisibility(visible = detectedProvider != AiProvider.UNKNOWN) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { showModelPicker = true }
                        .testTag("open_backup_model_picker_button"),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Model AI Cadangan (${detectedProvider.shortName})",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = draftModel.ifBlank { detectedProvider.defaultFastModel },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = Icons.Filled.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { onFetchBackupModels(effectiveTestKey) },
                        enabled = !modelFetchState.isLoading && canTestOrFetch,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("fetch_backup_models_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (modelFetchState.isLoading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                imageVector = Icons.Filled.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Ambil Model", maxLines = 1)
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            onTestBackupKey(
                                effectiveTestKey,
                                draftModel.ifBlank { detectedProvider.defaultFastModel }
                            )
                        },
                        enabled = !testState.isTesting && canTestOrFetch,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("test_backup_api_key_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (testState.isTesting) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("Menguji…", maxLines = 1)
                        } else {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Tes Key", maxLines = 1)
                        }
                    }
                }

                if (!modelFetchState.message.isNullOrBlank() && modelFetchState.provider == detectedProvider) {
                    Text(
                        text = modelFetchState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (modelFetchState.isError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    )
                }

                if (!testState.message.isNullOrBlank()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (testState.isSuccess) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (testState.isSuccess) Icons.Filled.Check else Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = if (testState.isSuccess) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                },
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = testState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (testState.isSuccess) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                }
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (hasSavedBackup || draftKey.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        draftKey = ""
                        draftModel = ""
                        showKey = false
                        onClearBackupKey()
                    },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("clear_backup_api_key_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Clear,
                        contentDescription = "Hapus API key cadangan",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Button(
                onClick = {
                    if (keyValidation is ApiKeyValidationResult.Valid) {
                        onSaveBackupConfig(
                            keyValidation.normalizedKey,
                            draftModel.ifBlank { detectedProvider.defaultFastModel }
                        )
                    }
                },
                enabled = keyValidation.isValid && detectedProvider != AiProvider.UNKNOWN,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("save_backup_api_key_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Save,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("Simpan Key Cadangan")
            }
        }

        Text(
            text = "Key cadangan disimpan terenkripsi terpisah dari key utama dan tidak pernah dicatat di log atau notifikasi.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackupModelPickerSheet(
    provider: AiProvider,
    models: List<AiModelOption>,
    selectedModel: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var search by remember { mutableStateOf("") }
    var customModel by remember { mutableStateOf("") }
    val filtered = remember(models, search) {
        val q = search.trim().lowercase()
        if (q.isEmpty()) models
        else models.filter { it.id.lowercase().contains(q) || it.displayName.lowercase().contains(q) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Pilih Model Cadangan (${provider.displayName})",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )

            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text(stringResource(R.string.settings_model_search_hint)) },
                leadingIcon = {
                    Icon(Icons.Filled.Search, contentDescription = null)
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(filtered, key = { it.id }) { option ->
                    val isSelected = option.id == selectedModel
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(option.id) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                        } else {
                            MaterialTheme.colorScheme.surface
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = option.displayName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = option.id,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = customModel,
                    onValueChange = { customModel = it },
                    label = { Text(stringResource(R.string.settings_model_custom_label)) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { onSelect(customModel.trim()) },
                    enabled = AiProviderDetector.isValidModelId(customModel.trim()),
                    modifier = Modifier.height(48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Pakai")
                }
            }
        }
    }
}
