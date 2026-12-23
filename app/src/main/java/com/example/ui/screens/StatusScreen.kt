package com.example.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FilterAlt
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Storefront
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.AppSettings
import com.example.service.DiagnosticCounters
import com.example.service.DiagnosticEvent
import com.example.service.PendingQueueItem
import com.example.ui.components.BackgroundResilienceCard
import com.example.ui.components.DiagnosticPanelCard
import com.example.ui.components.SectionCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.components.providerAccentColor
import com.example.viewmodel.TodayStats
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatusScreen(
    settings: AppSettings,
    stats: TodayStats,
    activeQueue: List<PendingQueueItem>,
    isNotificationAccessGranted: Boolean,
    isServiceConnected: Boolean,
    isForegroundServiceRunning: Boolean,
    isIgnoringBatteryOptimizations: Boolean,
    diagnosticCounters: DiagnosticCounters,
    diagnosticEvents: List<DiagnosticEvent>,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleWaPersonal: (Boolean) -> Unit,
    onToggleWaBusiness: (Boolean) -> Unit,
    onCancelPending: (String) -> Unit,
    onRebindListener: () -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onClearDiagnostics: () -> Unit,
    onDiagnosticsCopied: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSimulator: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Tick every 500ms only when activeQueue is non-empty for smooth live countdown
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(activeQueue.isNotEmpty()) {
        while (activeQueue.isNotEmpty()) {
            nowMs = System.currentTimeMillis()
            delay(500L)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header brand title
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.status_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (settings.isConfigured) {
                    val accent = providerAccentColor(settings.detectedProvider)
                    StatusPill(
                        text = settings.detectedProvider.shortName,
                        containerColor = accent.copy(alpha = 0.14f),
                        contentColor = accent,
                        leadingIcon = Icons.Filled.AutoAwesome,
                        useMono = true
                    )
                }
            }
        }

        // Hero Master Switch Card
        item {
            HeroStatusCard(
                isEnabled = settings.isEnabled,
                isAccessGranted = isNotificationAccessGranted,
                isServiceConnected = isServiceConnected,
                onToggle = onToggleEnabled
            )
        }

        // Live Pending Delay Queue Card
        if (activeQueue.isNotEmpty()) {
            item {
                SectionCard(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)) {
                    SectionHeader(
                        title = "${stringResource(R.string.queue_active_title)} (${activeQueue.size})",
                        icon = Icons.Filled.Schedule
                    )
                    activeQueue.forEachIndexed { index, item ->
                        if (index > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        val totalMs = (item.delaySeconds * 1000L).coerceAtLeast(1L)
                        val elapsedMs = (nowMs - (item.scheduledAtMs - totalMs)).coerceIn(0L, totalMs)
                        val progress = (elapsedMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                        val remainSec = item.remainingSeconds(nowMs)

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.senderName,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = item.latestMessage,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                StatusPill(
                                    text = stringResource(R.string.queue_countdown_format, remainSec),
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    leadingIcon = Icons.Filled.Schedule,
                                    useMono = true
                                )
                            }
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(50))
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (item.messageCount > 1) {
                                        "${item.appLabel} · ${stringResource(R.string.queue_merged_count, item.messageCount)}"
                                    } else {
                                        item.appLabel
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(
                                    onClick = { onCancelPending(item.senderKey) },
                                    modifier = Modifier.testTag("cancel_pending_${item.senderName}")
                                ) {
                                    Text(
                                        text = stringResource(R.string.action_cancel_reply),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Missing API Key banner
        if (!settings.isConfigured) {
            item {
                ActionBannerCard(
                    icon = Icons.Outlined.Key,
                    title = stringResource(R.string.status_api_missing_title),
                    description = stringResource(R.string.status_api_missing_desc),
                    buttonText = stringResource(R.string.status_api_missing_action),
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    testTag = "go_setup_api_button",
                    onAction = onOpenSettings
                )
            }
        }

        // Background & Battery Resilience Card (includes Notification Access + FGS + Battery + OEM guide)
        item {
            BackgroundResilienceCard(
                isNotificationAccessGranted = isNotificationAccessGranted,
                isForegroundServiceRunning = isForegroundServiceRunning,
                isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations
            )
        }

        // Listener Diagnostics & Raw Event Log Panel
        item {
            DiagnosticPanelCard(
                isListenerConnected = isServiceConnected,
                counters = diagnosticCounters,
                events = diagnosticEvents,
                onRebindListener = onRebindListener,
                onRefreshStatus = onRefreshDiagnostics,
                onClearLogs = onClearDiagnostics,
                onCopyLogs = { onDiagnosticsCopied() }
            )
        }

        // Today Stats 2x2 Grid
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.status_today_overview),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatTile(
                        label = stringResource(R.string.status_stat_sent),
                        value = stats.sentCount.toString(),
                        icon = Icons.Filled.CheckCircle,
                        accentColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    StatTile(
                        label = stringResource(R.string.status_stat_skipped),
                        value = stats.skippedCount.toString(),
                        icon = Icons.Outlined.FilterAlt,
                        accentColor = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatTile(
                        label = stringResource(R.string.status_stat_failed),
                        value = stats.failedCount.toString(),
                        icon = Icons.Outlined.ErrorOutline,
                        accentColor = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                    StatTile(
                        label = stringResource(R.string.status_stat_latency),
                        value = if (stats.avgLatencyMs > 0L) {
                            "${"%.1f".format(stats.avgLatencyMs / 1000.0)} dtk"
                        } else {
                            "—"
                        },
                        icon = Icons.Filled.Speed,
                        accentColor = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Active AI Engine summary
        item {
            SectionCard {
                SectionHeader(
                    title = stringResource(R.string.status_active_engine),
                    icon = Icons.Outlined.SmartToy,
                    trailing = {
                        Surface(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(50))
                                .clickable(onClick = onOpenSettings)
                                .testTag("edit_engine_button"),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(50)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.nav_settings),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val accent = providerAccentColor(settings.detectedProvider)
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Bolt,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (settings.isConfigured) {
                                settings.detectedProvider.displayName
                            } else {
                                stringResource(R.string.status_api_missing_title)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (settings.isConfigured) {
                                settings.selectedModel
                            } else {
                                stringResource(R.string.settings_provider_empty)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Target Apps Quick Toggles
        item {
            SectionCard {
                SectionHeader(
                    title = stringResource(R.string.status_target_apps),
                    icon = Icons.Outlined.ChatBubbleOutline
                )
                AppToggleRow(
                    icon = Icons.Outlined.ChatBubbleOutline,
                    title = stringResource(R.string.status_wa_personal),
                    subtitle = stringResource(R.string.settings_wa_desc),
                    checked = settings.waPersonalEnabled,
                    testTag = "quick_toggle_wa",
                    onCheckedChange = onToggleWaPersonal
                )
                AppToggleRow(
                    icon = Icons.Outlined.Storefront,
                    title = stringResource(R.string.status_wa_business),
                    subtitle = stringResource(R.string.settings_wab_desc),
                    checked = settings.waBusinessEnabled,
                    testTag = "quick_toggle_wab",
                    onCheckedChange = onToggleWaBusiness
                )
            }
        }

        // Anti-Spam & Timing Filter Pills
        item {
            SectionCard {
                SectionHeader(
                    title = stringResource(R.string.status_filters_summary),
                    icon = Icons.Filled.Shield
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusPill(
                        text = "Delay: ${settings.replyDelaySeconds}s",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        leadingIcon = Icons.Filled.Schedule,
                        useMono = true
                    )
                    StatusPill(
                        text = "Cooldown: ${settings.cooldownSeconds}s",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        useMono = true
                    )
                    StatusPill(
                        text = if (settings.ignoreGroups) "Grup: Diabaikan" else "Grup: Dibalas",
                        containerColor = if (settings.ignoreGroups) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (settings.ignoreGroups) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    StatusPill(
                        text = if (settings.antiLoopEnabled) "Anti-Loop: Aktif" else "Anti-Loop: Off",
                        containerColor = if (settings.antiLoopEnabled) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (settings.antiLoopEnabled) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    if (settings.hasActiveFileRules) {
                        StatusPill(
                            text = "Rules .md: Aktif",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            useMono = true
                        )
                    }
                }
            }
        }

        // Test Simulator Callout
        item {
            SectionCard(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.status_test_cta),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.status_test_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onOpenSimulator,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("open_simulator_button"),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.status_test_cta),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun HeroStatusCard(
    isEnabled: Boolean,
    isAccessGranted: Boolean,
    isServiceConnected: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val activeBrush = Brush.linearGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.secondary
        )
    )
    val inactiveColor by animateColorAsState(
        targetValue = MaterialTheme.colorScheme.surface,
        animationSpec = spring(),
        label = "hero_bg"
    )
    val textColor = if (isEnabled) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val subTextColor = if (isEnabled) {
        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.86f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    val pulseTransition = rememberInfiniteTransition(label = "pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.3f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        color = Color.Transparent,
        border = if (!isEnabled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
        tonalElevation = if (isEnabled) 4.dp else 1.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isEnabled) Modifier.background(activeBrush) else Modifier.background(inactiveColor)
                )
                .padding(20.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .alpha(if (isEnabled) pulseAlpha else 1f)
                                .clip(CircleShape)
                                .background(
                                    if (isEnabled) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    }
                                )
                        )
                        Text(
                            text = if (isEnabled) {
                                stringResource(R.string.status_active_title)
                            } else {
                                stringResource(R.string.status_inactive_title)
                            },
                            style = MaterialTheme.typography.titleLarge,
                            color = textColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = isEnabled,
                        onCheckedChange = onToggle,
                        modifier = Modifier.testTag("master_auto_reply_switch"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.primary,
                            checkedTrackColor = MaterialTheme.colorScheme.primaryContainer,
                            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    )
                }

                Text(
                    text = if (isEnabled) {
                        stringResource(R.string.status_active_desc)
                    } else {
                        stringResource(R.string.status_inactive_desc)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = subTextColor
                )

                val badgeText = when {
                    !isAccessGranted -> stringResource(R.string.settings_notif_denied)
                    isServiceConnected -> stringResource(R.string.status_listener_connected)
                    else -> stringResource(R.string.status_listener_reconnecting)
                }
                val badgeIcon = if (!isAccessGranted) {
                    Icons.Filled.WarningAmber
                } else {
                    Icons.Filled.NotificationsActive
                }

                StatusPill(
                    text = badgeText,
                    containerColor = if (isEnabled) {
                        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.18f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (isEnabled) {
                        MaterialTheme.colorScheme.onPrimary
                    } else if (!isAccessGranted) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    leadingIcon = badgeIcon
                )
            }
        }
    }
}

@Composable
private fun ActionBannerCard(
    icon: ImageVector,
    title: String,
    description: String,
    buttonText: String,
    containerColor: Color,
    contentColor: Color,
    testTag: String,
    onAction: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = containerColor
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = contentColor
                )
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor.copy(alpha = 0.9f)
            )
            FilledTonalButton(
                onClick = onAction,
                modifier = Modifier.testTag(testTag),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = contentColor.copy(alpha = 0.14f),
                    contentColor = contentColor
                )
            ) {
                Text(text = buttonText)
            }
        }
    }
}

@Composable
private fun StatTile(
    label: String,
    value: String,
    icon: ImageVector,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(accentColor.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column {
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun AppToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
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
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
