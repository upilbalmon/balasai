package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.SettingsApplications
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.service.BatteryOptimizationHelper
import com.example.service.WhatsAppNotificationListenerService

@Composable
fun BackgroundResilienceCard(
    isNotificationAccessGranted: Boolean,
    isForegroundServiceRunning: Boolean,
    isIgnoringBatteryOptimizations: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val detectedGuide = remember { BatteryOptimizationHelper.detectCurrentOemGuide() }
    var showGuide by rememberSaveable { mutableStateOf(false) }
    var selectedGuideId by rememberSaveable { mutableStateOf(detectedGuide.id) }
    val selectedGuide = remember(selectedGuideId) {
        BatteryOptimizationHelper.allGuides.firstOrNull { it.id == selectedGuideId } ?: detectedGuide
    }

    SectionCard(modifier = modifier) {
        SectionHeader(
            title = stringResource(R.string.bg_section_title),
            icon = Icons.Filled.Shield
        )

        // Row 1: Notification Access
        ResilienceStatusRow(
            icon = if (isNotificationAccessGranted) {
                Icons.Filled.NotificationsActive
            } else {
                Icons.Filled.NotificationsOff
            },
            title = stringResource(R.string.settings_notif_access_title),
            subtitle = if (isNotificationAccessGranted) {
                stringResource(R.string.settings_notif_granted)
            } else {
                stringResource(R.string.settings_notif_denied)
            },
            isGood = isNotificationAccessGranted,
            actionLabel = if (!isNotificationAccessGranted) stringResource(R.string.action_open_settings) else null,
            actionTag = "resilience_open_notif_button",
            onAction = { WhatsAppNotificationListenerService.openNotificationAccessSettings(context) }
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Row 2: Foreground Service Status
        ResilienceStatusRow(
            icon = Icons.Filled.VerifiedUser,
            title = stringResource(R.string.bg_fgs_title),
            subtitle = if (isForegroundServiceRunning) {
                stringResource(R.string.bg_fgs_running)
            } else {
                stringResource(R.string.bg_fgs_standby)
            },
            isGood = isForegroundServiceRunning,
            actionLabel = null,
            actionTag = null,
            onAction = null
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Row 3: Battery Optimization Exemption
        ResilienceStatusRow(
            icon = if (isIgnoringBatteryOptimizations) {
                Icons.Filled.BatteryChargingFull
            } else {
                Icons.Filled.BatteryAlert
            },
            title = stringResource(R.string.bg_battery_title),
            subtitle = if (isIgnoringBatteryOptimizations) {
                stringResource(R.string.bg_battery_ignored)
            } else {
                stringResource(R.string.bg_battery_restricted)
            },
            isGood = isIgnoringBatteryOptimizations,
            actionLabel = if (!isIgnoringBatteryOptimizations) stringResource(R.string.bg_battery_cta) else null,
            actionTag = "request_battery_exemption_button",
            onAction = { BatteryOptimizationHelper.openRequestIgnoreBatteryOptimizations(context) }
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { showGuide = !showGuide },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("toggle_oem_guide_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = if (showGuide) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (showGuide) {
                        stringResource(R.string.bg_oem_guide_hide)
                    } else {
                        stringResource(R.string.bg_oem_guide_toggle, detectedGuide.brandLabel)
                    },
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = { BatteryOptimizationHelper.openAppDetailsSettings(context) },
                modifier = Modifier
                    .height(48.dp)
                    .testTag("open_app_info_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.SettingsApplications,
                    contentDescription = stringResource(R.string.bg_app_info_cta),
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        AnimatedVisibility(visible = showGuide) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.bg_oem_guide_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BatteryOptimizationHelper.allGuides.forEach { guide ->
                            FilterChip(
                                selected = selectedGuide.id == guide.id,
                                onClick = { selectedGuideId = guide.id },
                                label = { Text(guide.brandLabel) },
                                modifier = Modifier.testTag("oem_chip_${guide.id}")
                            )
                        }
                    }

                    selectedGuide.steps.forEachIndexed { index, step ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = "${index + 1}.",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = step,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    TextButton(
                        onClick = { BatteryOptimizationHelper.openBatteryOptimizationSettingsList(context) },
                        modifier = Modifier.testTag("open_battery_list_button")
                    ) {
                        Text("Buka daftar optimasi baterai Android")
                    }
                }
            }
        }
    }
}

@Composable
private fun ResilienceStatusRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    isGood: Boolean,
    actionLabel: String?,
    actionTag: String?,
    onAction: (() -> Unit)?
) {
    val iconTint: Color = if (isGood) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.tertiary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (isGood) Icons.Filled.CheckCircle else icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isGood) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            FilledTonalButton(
                onClick = onAction,
                modifier = Modifier
                    .height(48.dp)
                    .then(if (actionTag != null) Modifier.testTag(actionTag) else Modifier),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                )
            ) {
                Text(actionLabel, maxLines = 1)
            }
        }
    }
}
