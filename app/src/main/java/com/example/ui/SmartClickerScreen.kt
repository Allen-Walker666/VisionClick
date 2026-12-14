package com.example.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BuildConfig
import com.example.R
import com.example.model.ClickRule
import com.example.service.ClickGestureTelemetry
import com.example.service.MonitorState
import com.example.service.MonitorStatusInfo
import com.example.ui.theme.MonoChipTextStyle
import com.example.vision.TessDataState
import java.io.File
import kotlin.math.roundToInt

@Composable
fun SmartClickerScreen(
    uiState: SmartClickerUiState,
    snackbarHostState: SnackbarHostState,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onAddRuleClick: () -> Unit,
    onDismissAddDialog: () -> Unit,
    onSaveNewRule: (name: String, triggerText: String, actionText: String, cooldownMs: Long) -> Unit,
    onToggleRule: (ruleId: String, enabled: Boolean) -> Unit,
    onUpdateRule: (ClickRule) -> Unit,
    onUpdateRuleThreshold: (ruleId: String, threshold: Float) -> Unit,
    onDeleteRule: (ClickRule) -> Unit,
    onResetPresets: () -> Unit,
    onToggleFloatingPanel: () -> Unit,
    onTestClick: () -> Unit,
    onCheckUpdatesClick: () -> Unit,
    onConfirmUpdateDownload: () -> Unit,
    onDismissUpdateDialog: () -> Unit,
    onRetryTessDataDownload: () -> Unit,
    onToggleGateAutoSelect: (Boolean) -> Unit,
    onGateCooldownChange: (Long) -> Unit,
    onResetGateZones: () -> Unit,
    onToggleUseVlm: (Boolean) -> Unit,
    onVlmProviderChange: (String) -> Unit,
    onVlmApiKeyChange: (String) -> Unit,
    onVlmModelNameChange: (String) -> Unit,
    onVlmSelectModelPreset: (String) -> Unit,
    onVlmFetchAvailableModels: () -> Unit,
    onVlmEndpointChange: (String) -> Unit,
    onVlmSystemPromptChange: (String) -> Unit,
    onVlmResetPrompt: () -> Unit,
    onVlmTestConnection: () -> Unit,
    onCopyVlmLogs: () -> Unit,
    onClearVlmLogs: () -> Unit,
) {
    var editingRule by remember { mutableStateOf<ClickRule?>(null) }
    val bgGlowPrimary = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    val bgGlowSecondary = MaterialTheme.colorScheme.secondary.copy(alpha = 0.08f)

    Scaffold(
        modifier =
            Modifier.fillMaxSize().drawBehind {
                drawRect(
                    brush =
                        Brush.radialGradient(
                            colors = listOf(bgGlowPrimary, bgGlowSecondary, androidx.compose.ui.graphics.Color.Transparent),
                            center = Offset(size.width * 0.85f, size.height * 0.06f),
                            radius = size.width * 0.9f,
                        )
                )
            },
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            BottomLaunchPanelBar(
                isRunning = uiState.isPanelRunning,
                isPaused = uiState.isPanelPaused,
                onToggleFloatingPanel = onToggleFloatingPanel,
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().widthIn(max = 680.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item(key = "hero_header") {
                    HeroStatusHeader(
                        uiState = uiState,
                        onTestClick = onTestClick,
                        onCheckUpdatesClick = onCheckUpdatesClick,
                        onRetryTessDataDownload = onRetryTessDataDownload,
                    )
                }

                item(key = "vlm_settings_section") {
                    VlmSettingsCard(
                        vlmConfig = uiState.vlmConfig,
                        testState = uiState.vlmTestState,
                        modelsState = uiState.vlmModelsState,
                        onToggleUseVlm = onToggleUseVlm,
                        onProviderChange = onVlmProviderChange,
                        onApiKeyChange = onVlmApiKeyChange,
                        onModelNameChange = onVlmModelNameChange,
                        onSelectModelPreset = onVlmSelectModelPreset,
                        onFetchAvailableModels = onVlmFetchAvailableModels,
                        onEndpointChange = onVlmEndpointChange,
                        onSystemPromptChange = onVlmSystemPromptChange,
                        onResetPrompt = onVlmResetPrompt,
                        onTestConnection = onVlmTestConnection,
                    )
                }

                item(key = "permissions_section") {
                    PermissionsPanel(
                        permissions = uiState.permissions,
                        onOpenOverlaySettings = onOpenOverlaySettings,
                        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    )
                }

                item(key = "gate_auto_select_section") {
                    GateAutoSelectCard(
                        gateConfig = uiState.gateConfig,
                        onToggleEnabled = onToggleGateAutoSelect,
                        onCooldownChange = onGateCooldownChange,
                        onResetZones = onResetGateZones,
                    )
                }

                item(key = "rules_header") {
                    RulesSectionHeader(
                        onAddRuleClick = onAddRuleClick,
                        onResetPresets = onResetPresets,
                    )
                }

                if (uiState.rules.isEmpty()) {
                    item(key = "rules_empty") {
                        EmptyRulesCard(
                            onAddRuleClick = onAddRuleClick,
                            onResetPresets = onResetPresets,
                        )
                    }
                } else {
                    items(items = uiState.rules, key = { it.id }) { rule ->
                        ClickRuleCard(
                            rule = rule,
                            onToggle = { enabled -> onToggleRule(rule.id, enabled) },
                            onEdit = { editingRule = rule },
                            onThresholdChange = { threshold ->
                                onUpdateRuleThreshold(rule.id, threshold)
                            },
                            onDelete = { onDeleteRule(rule) },
                        )
                    }
                }

                item(key = "vlm_log_section") {
                    VlmLogCard(
                        logs = uiState.vlmLogs,
                        onCopyLogs = onCopyVlmLogs,
                        onClearLogs = onClearVlmLogs,
                    )
                }

                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }

    if (uiState.isAddDialogVisible) {
        AddRuleDialog(
            onDismiss = onDismissAddDialog,
            onSaveRule = onSaveNewRule,
        )
    }

    editingRule?.let { ruleToEdit ->
        EditRuleDialog(
            rule = ruleToEdit,
            onDismiss = { editingRule = null },
            onSaveRule = { updated ->
                onUpdateRule(updated)
                editingRule = null
            },
            onResetGateZones = onResetGateZones,
        )
    }

    if (uiState.update.availableRelease != null) {
        UpdateDialog(
            updateState = uiState.update,
            onConfirmUpdate = onConfirmUpdateDownload,
            onDismiss = onDismissUpdateDialog,
        )
    }
}

@Composable
private fun HeroStatusHeader(
    uiState: SmartClickerUiState,
    onTestClick: () -> Unit,
    onCheckUpdatesClick: () -> Unit,
    onRetryTessDataDownload: () -> Unit,
) {
    val statusColor by
        animateColorAsState(
            targetValue =
                when {
                    uiState.monitorState == MonitorState.ERROR ||
                        uiState.monitorState == MonitorState.CAPTURE_STOPPED ->
                        MaterialTheme.colorScheme.error
                    uiState.isPanelRunning && uiState.isPanelPaused -> MaterialTheme.colorScheme.tertiary
                    uiState.monitorState == MonitorState.CLICKED -> MaterialTheme.colorScheme.secondary
                    uiState.monitorState == MonitorState.COOLDOWN -> MaterialTheme.colorScheme.tertiary
                    uiState.monitorState == MonitorState.SCANNING -> MaterialTheme.colorScheme.primary
                    uiState.permissions.allGranted -> MaterialTheme.colorScheme.secondary
                    else -> MaterialTheme.colorScheme.tertiary
                },
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "status_indicator_color",
        )

    val statusText =
        when {
            uiState.monitorState == MonitorState.CAPTURE_STOPPED ->
                stringResource(R.string.overlay_status_capture_stopped)
            uiState.monitorState == MonitorState.ERROR -> stringResource(R.string.monitor_state_error)
            uiState.isPanelRunning && uiState.isPanelPaused -> stringResource(R.string.overlay_status_paused)
            uiState.isPanelRunning ->
                when (uiState.monitorState) {
                    MonitorState.IDLE -> stringResource(R.string.monitor_state_idle)
                    MonitorState.SCANNING -> stringResource(R.string.monitor_state_scanning)
                    MonitorState.CLICKED -> stringResource(R.string.monitor_state_clicked)
                    MonitorState.COOLDOWN -> stringResource(R.string.monitor_state_cooldown)
                    MonitorState.CAPTURE_STOPPED ->
                        stringResource(R.string.overlay_status_capture_stopped)
                    MonitorState.ERROR -> stringResource(R.string.monitor_state_error)
                }
            uiState.permissions.allGranted -> stringResource(R.string.status_ready)
            else -> stringResource(R.string.status_setup_required)
        }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.35f)),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall.copy(fontSize = 22.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("app_header_title"),
                    )

                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Text(
                            text = stringResource(R.string.app_version_format, BuildConfig.VERSION_NAME),
                            style = MonoChipTextStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            modifier =
                                Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                    .testTag("app_version_badge"),
                        )
                    }
                }

                IconButton(
                    onClick = onCheckUpdatesClick,
                    enabled = !uiState.update.isChecking && !uiState.update.isDownloading,
                    modifier =
                        Modifier.minimumInteractiveComponentSize()
                            .testTag("check_updates_button"),
                ) {
                    if (uiState.update.isChecking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.SystemUpdateAlt,
                            contentDescription = stringResource(R.string.action_check_updates),
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.app_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = statusColor.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                    modifier = Modifier.testTag("monitor_state_badge"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier =
                                Modifier.size(7.dp)
                                    .clip(CircleShape)
                                    .background(statusColor)
                        )
                        Text(
                            text = statusText,
                            style = MonoChipTextStyle,
                            color = statusColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text =
                        stringResource(
                            R.string.status_active_rules_count,
                            uiState.enabledRulesCount,
                            uiState.rules.size,
                        ),
                    style = MonoChipTextStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedButton(
                    onClick = onTestClick,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("test_click_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.TouchApp,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_test_click),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            TessDataStatusStrip(
                tessDataState = uiState.tessDataState,
                onRetry = onRetryTessDataDownload,
            )

            MonitorStatusDetailStrip(info = uiState.monitorStatusInfo)

            uiState.lastGesture?.let { gesture ->
                LastGestureTelemetryStrip(gesture = gesture)
            }
        }
    }
}

@Composable
private fun TessDataStatusStrip(
    tessDataState: TessDataState,
    onRetry: () -> Unit,
) {
    val tint =
        when (tessDataState) {
            is TessDataState.Ready -> MaterialTheme.colorScheme.primary
            is TessDataState.Error -> MaterialTheme.colorScheme.error
            is TessDataState.Checking,
            is TessDataState.Downloading -> MaterialTheme.colorScheme.secondary
        }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = tint.copy(alpha = 0.11f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth().testTag("tessdata_status_strip"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector =
                        when (tessDataState) {
                            is TessDataState.Ready -> Icons.Rounded.CheckCircle
                            is TessDataState.Error -> Icons.Rounded.WarningAmber
                            else -> Icons.Rounded.Translate
                        },
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(16.dp),
                )

                val statusMessage =
                    when (tessDataState) {
                        is TessDataState.Checking -> stringResource(R.string.tessdata_checking)
                        is TessDataState.Downloading ->
                            if (tessDataState.progressPercent != null) {
                                stringResource(
                                    R.string.tessdata_downloading_percent,
                                    tessDataState.progressPercent,
                                )
                            } else {
                                stringResource(R.string.tessdata_downloading)
                            }
                        is TessDataState.Ready -> stringResource(R.string.tessdata_ready)
                        is TessDataState.Error ->
                            stringResource(R.string.tessdata_error, tessDataState.message)
                    }

                Text(
                    text = statusMessage,
                    style = MonoChipTextStyle,
                    color = tint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (tessDataState is TessDataState.Error) {
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.testTag("tessdata_retry_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.tessdata_retry),
                            style = MaterialTheme.typography.labelMedium,
                            color = tint,
                        )
                    }
                }
            }

            if (tessDataState is TessDataState.Downloading) {
                val progress = tessDataState.progressPercent
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { (progress / 100f).coerceIn(0f, 1f) },
                        color = tint,
                        trackColor = tint.copy(alpha = 0.2f),
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                    )
                } else {
                    LinearProgressIndicator(
                        color = tint,
                        trackColor = tint.copy(alpha = 0.2f),
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun MonitorStatusDetailStrip(info: MonitorStatusInfo) {
    val detailText =
        when (info.state) {
            MonitorState.ERROR,
            MonitorState.CAPTURE_STOPPED -> info.errorMessage
            MonitorState.CLICKED ->
                if (info.lastRuleName != null && info.lastClickX != null && info.lastClickY != null) {
                    stringResource(
                        R.string.monitor_detail_clicked,
                        info.lastRuleName,
                        info.lastClickX,
                        info.lastClickY,
                    )
                } else {
                    null
                }
            MonitorState.COOLDOWN ->
                info.customStatusText?.takeIf { it.isNotBlank() }
                    ?: if (info.lastRuleName != null && info.cooldownMs > 0L) {
                        stringResource(
                            R.string.monitor_detail_cooldown,
                            info.lastRuleName,
                            info.cooldownMs,
                        )
                    } else {
                        null
                    }
            MonitorState.SCANNING -> info.customStatusText?.takeIf { it.isNotBlank() }
            else -> null
        } ?: return

    val tint =
        when (info.state) {
            MonitorState.ERROR,
            MonitorState.CAPTURE_STOPPED -> MaterialTheme.colorScheme.error
            MonitorState.COOLDOWN -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.secondary
        }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = tint.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth().testTag("monitor_detail_strip"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector =
                    if (info.state == MonitorState.ERROR) Icons.Rounded.WarningAmber
                    else Icons.Rounded.Timer,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = detailText,
                style = MonoChipTextStyle,
                color = tint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LastGestureTelemetryStrip(gesture: ClickGestureTelemetry) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.TouchApp,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text =
                    stringResource(
                        R.string.snackbar_test_click_sent,
                        gesture.x,
                        gesture.y,
                        gesture.durationMs,
                    ),
                style = MonoChipTextStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PermissionsPanel(
    permissions: PermissionStatus,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.section_permissions_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                val badgeColor =
                    if (permissions.allGranted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.tertiary
                    }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = badgeColor.copy(alpha = 0.14f),
                ) {
                    Text(
                        text =
                            stringResource(
                                R.string.section_permissions_progress,
                                permissions.grantedCount,
                            ),
                        style = MonoChipTextStyle,
                        color = badgeColor,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            PermissionRowItem(
                icon = Icons.Rounded.Layers,
                title = stringResource(R.string.permission_overlay_title),
                description = stringResource(R.string.permission_overlay_desc),
                isGranted = permissions.hasOverlayPermission,
                buttonTestTag = "overlay_permission_button",
                onActionClick = onOpenOverlaySettings,
            )

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 12.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )

            PermissionRowItem(
                icon = Icons.Rounded.AccessibilityNew,
                title = stringResource(R.string.permission_accessibility_title),
                description = stringResource(R.string.permission_accessibility_desc),
                isGranted = permissions.hasAccessibilityPermission,
                buttonTestTag = "accessibility_permission_button",
                onActionClick = onOpenAccessibilitySettings,
            )
        }
    }
}

@Composable
private fun PermissionRowItem(
    icon: ImageVector,
    title: String,
    description: String,
    isGranted: Boolean,
    buttonTestTag: String,
    onActionClick: () -> Unit,
) {
    val accentColor =
        if (isGranted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = accentColor.copy(alpha = 0.14f),
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector =
                        if (isGranted) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                    contentDescription =
                        stringResource(
                            if (isGranted) R.string.permission_status_granted
                            else R.string.permission_status_required
                        ),
                    tint = accentColor,
                    modifier = Modifier.size(16.dp),
                )
            }

            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (isGranted) {
            OutlinedButton(
                onClick = onActionClick,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.heightIn(min = 48.dp).testTag(buttonTestTag),
            ) {
                Text(
                    text = stringResource(R.string.action_settings_check),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        } else {
            FilledTonalButton(
                onClick = onActionClick,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                colors =
                    ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    ),
                modifier = Modifier.heightIn(min = 48.dp).testTag(buttonTestTag),
            ) {
                Text(
                    text = stringResource(R.string.action_open_settings),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun RulesSectionHeader(
    onAddRuleClick: () -> Unit,
    onResetPresets: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.section_rules_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onResetPresets,
                modifier = Modifier.minimumInteractiveComponentSize().testTag("reset_presets_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.action_reset_presets),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FilledTonalButton(
                onClick = onAddRuleClick,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                modifier = Modifier.heightIn(min = 48.dp).testTag("add_rule_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.action_add_rule),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun ClickRuleCard(
    rule: ClickRule,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onThresholdChange: (Float) -> Unit,
    onDelete: () -> Unit,
) {
    val cardAlpha by
        animateFloatAsState(
            targetValue = if (rule.isEnabled) 1f else 0.62f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "rule_card_alpha",
        )
    val borderColor by
        animateColorAsState(
            targetValue =
                if (rule.isEnabled) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.32f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
            label = "rule_card_border",
        )

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth().alpha(cardAlpha).testTag("rule_card_${rule.id}"),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = rule.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = rule.isEnabled,
                        onCheckedChange = onToggle,
                        modifier = Modifier.testTag("rule_switch_${rule.id}"),
                    )
                    IconButton(
                        onClick = onEdit,
                        modifier =
                            Modifier.minimumInteractiveComponentSize()
                                .testTag("rule_edit_${rule.id}"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = stringResource(R.string.rule_edit_cd, rule.name),
                            tint = MaterialTheme.colorScheme.secondary,
                        )
                    }
                    IconButton(
                        onClick = onDelete,
                        modifier =
                            Modifier.minimumInteractiveComponentSize()
                                .testTag("rule_delete_${rule.id}"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.rule_delete_cd, rule.name),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            if (rule.isTemplateRule) {
                TemplateRulePreviewRow(
                    ruleId = rule.id,
                    templatePath = rule.templatePath,
                    matchThreshold = rule.matchThreshold,
                    onThresholdCommit = onThresholdChange,
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RuleTokenPill(
                        label = stringResource(R.string.rule_trigger_label),
                        value =
                            rule.triggerText.ifBlank {
                                stringResource(R.string.rule_trigger_any_screen)
                            },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        accentColor = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.weight(1f),
                    )

                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )

                    RuleTokenPill(
                        label = stringResource(R.string.rule_action_label),
                        value = rule.actionText,
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        accentColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Timer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = stringResource(R.string.rule_cooldown_format, rule.cooldownMs),
                    style = MonoChipTextStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TemplateRulePreviewRow(
    ruleId: String,
    templatePath: String?,
    matchThreshold: Float,
    onThresholdCommit: (Float) -> Unit,
) {
    val previewBitmap =
        remember(templatePath) {
            templatePath
                ?.takeIf { File(it).exists() }
                ?.let { runCatching { BitmapFactory.decodeFile(it)?.asImageBitmap() }.getOrNull() }
        }
    var sliderValue by
        remember(ruleId, matchThreshold) {
            mutableFloatStateOf(
                matchThreshold.coerceIn(
                    ClickRule.MIN_MATCH_THRESHOLD,
                    ClickRule.MAX_MATCH_THRESHOLD,
                )
            )
        }
    val thresholdPercent = (sliderValue * 100f).roundToInt()

    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap,
                        contentDescription = stringResource(R.string.rule_template_label),
                        contentScale = ContentScale.Fit,
                        modifier =
                            Modifier.widthIn(min = 56.dp, max = 112.dp)
                                .heightIn(min = 34.dp, max = 48.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.surface),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.CropFree,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(28.dp),
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.rule_template_label).uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    Text(
                        text = stringResource(R.string.rule_template_threshold, thresholdPercent),
                        style = MonoChipTextStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            Slider(
                value = sliderValue,
                onValueChange = { raw ->
                    sliderValue = ((raw * 100f).roundToInt() / 100f)
                        .coerceIn(
                            ClickRule.MIN_MATCH_THRESHOLD,
                            ClickRule.MAX_MATCH_THRESHOLD,
                        )
                },
                onValueChangeFinished = { onThresholdCommit(sliderValue) },
                valueRange = ClickRule.MIN_MATCH_THRESHOLD..ClickRule.MAX_MATCH_THRESHOLD,
                steps = 44,
                colors =
                    SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.secondary,
                        activeTrackColor = MaterialTheme.colorScheme.secondary,
                    ),
                modifier = Modifier.fillMaxWidth().testTag("rule_threshold_slider_$ruleId"),
            )
        }
    }
}

@Composable
private fun RuleTokenPill(
    label: String,
    value: String,
    containerColor: androidx.compose.ui.graphics.Color,
    accentColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = accentColor,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EmptyRulesCard(
    onAddRuleClick: () -> Unit,
    onResetPresets: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("empty_rules_card"),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp),
            )
            Text(
                text = stringResource(R.string.rules_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.rules_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onResetPresets,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.action_reset_presets))
                }
                Button(
                    onClick = onAddRuleClick,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.action_add_rule))
                }
            }
        }
    }
}

@Composable
private fun BottomLaunchPanelBar(
    isRunning: Boolean,
    isPaused: Boolean,
    onToggleFloatingPanel: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            val containerColor =
                if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            val contentColor =
                if (isRunning) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary

            Button(
                onClick = onToggleFloatingPanel,
                shape = MaterialTheme.shapes.medium,
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = containerColor,
                        contentColor = contentColor,
                    ),
                modifier =
                    Modifier.fillMaxWidth()
                        .widthIn(max = 680.dp)
                        .heightIn(min = 56.dp)
                        .testTag("launch_panel_button"),
            ) {
                Icon(
                    imageVector = if (isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                val labelRes =
                    if (isRunning) {
                        R.string.action_stop_floating_panel
                    } else {
                        R.string.action_launch_floating_panel
                    }
                val suffix =
                    if (isRunning && isPaused) {
                        " (${stringResource(R.string.overlay_status_paused)})"
                    } else {
                        ""
                    }
                Text(
                    text = stringResource(labelRes) + suffix,
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
    }
}
