package com.example

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.service.ScreenMonitorService
import com.example.service.SmartClickAccessibilityService
import com.example.ui.SmartClickerScreen
import com.example.ui.SmartClickerViewModel
import com.example.ui.UpdateFeedbackEvent
import com.example.ui.theme.SmartClickerTheme
import com.example.update.AppUpdater
import com.example.util.PermissionHelper
import com.example.vlm.VlmLogger
import java.io.File
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: SmartClickerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VlmLogger.init(applicationContext)
        enableEdgeToEdge()

        setContent {
            SmartClickerTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val snackbarHostState = remember { SnackbarHostState() }
                val coroutineScope = rememberCoroutineScope()

                fun launchApkInstaller(apkFile: File) {
                    if (!AppUpdater.canRequestPackageInstalls(this@MainActivity)) {
                        viewModel.rememberPendingApkInstall(apkFile)
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(
                                message = getString(R.string.update_install_permission_needed),
                                duration = SnackbarDuration.Long,
                            )
                        }
                        startActivity(AppUpdater.createUnknownSourcesSettingsIntent(this@MainActivity))
                        return
                    }
                    startActivity(AppUpdater.createInstallApkIntent(this@MainActivity, apkFile))
                }

                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    viewModel.refreshPermissions()
                    if (AppUpdater.canRequestPackageInstalls(this@MainActivity)) {
                        viewModel.consumePendingApkInstall()?.let { pendingApk ->
                            startActivity(AppUpdater.createInstallApkIntent(this@MainActivity, pendingApk))
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    viewModel.updateEvents.collect { event ->
                        when (event) {
                            is UpdateFeedbackEvent.UpToDate -> {
                                snackbarHostState.showSnackbar(
                                    message =
                                        getString(R.string.update_status_up_to_date, event.versionName),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                            is UpdateFeedbackEvent.CheckError -> {
                                snackbarHostState.showSnackbar(
                                    message =
                                        getString(R.string.update_error_network, event.message),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                            is UpdateFeedbackEvent.ReadyToInstall -> {
                                launchApkInstaller(event.apkFile)
                            }
                        }
                    }
                }

                val mediaProjectionLauncher =
                    rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.StartActivityForResult()
                    ) { result ->
                        val resultData = result.data
                        if (result.resultCode == Activity.RESULT_OK && resultData != null) {
                            val startIntent =
                                ScreenMonitorService.createStartIntent(
                                    context = this@MainActivity,
                                    resultCode = result.resultCode,
                                    data = resultData,
                                )
                            ContextCompat.startForegroundService(this@MainActivity, startIntent)
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(
                                    message = getString(R.string.snackbar_panel_started),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                        } else {
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(
                                    message = getString(R.string.snackbar_projection_denied),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                        }
                    }

                fun requestMediaProjectionStart() {
                    val projectionManager =
                        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val captureIntent =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            projectionManager.createScreenCaptureIntent(
                                MediaProjectionConfig.createConfigForDefaultDisplay()
                            )
                        } else {
                            projectionManager.createScreenCaptureIntent()
                        }
                    mediaProjectionLauncher.launch(captureIntent)
                }

                val notificationPermissionLauncher =
                    rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.RequestPermission()
                    ) {
                        // Proceed to launch MediaProjection regardless so monitoring still works.
                        requestMediaProjectionStart()
                    }

                fun openOverlaySettings() {
                    startActivity(PermissionHelper.createOverlaySettingsIntent(this@MainActivity))
                }

                fun openAccessibilitySettings() {
                    startActivity(PermissionHelper.createAccessibilitySettingsIntent())
                }

                fun handleToggleFloatingPanel() {
                    if (uiState.isPanelRunning) {
                        stopService(Intent(this@MainActivity, ScreenMonitorService::class.java))
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(
                                message = getString(R.string.snackbar_panel_stopped),
                                duration = SnackbarDuration.Short,
                            )
                        }
                        return
                    }

                    if (!PermissionHelper.hasOverlayPermission(this@MainActivity)) {
                        coroutineScope.launch {
                            val result =
                                snackbarHostState.showSnackbar(
                                    message = getString(R.string.snackbar_overlay_required),
                                    actionLabel = getString(R.string.action_open_settings),
                                    duration = SnackbarDuration.Long,
                                )
                            if (result == SnackbarResult.ActionPerformed) {
                                openOverlaySettings()
                            }
                        }
                        return
                    }

                    if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.POST_NOTIFICATIONS,
                            ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        requestMediaProjectionStart()
                    }
                }

                fun handleTestClick() {
                    val service = SmartClickAccessibilityService.instance
                    if (service == null) {
                        coroutineScope.launch {
                            val result =
                                snackbarHostState.showSnackbar(
                                    message = getString(R.string.snackbar_accessibility_required),
                                    actionLabel = getString(R.string.action_open_settings),
                                    duration = SnackbarDuration.Long,
                                )
                            if (result == SnackbarResult.ActionPerformed) {
                                openAccessibilitySettings()
                            }
                        }
                        return
                    }

                    val metrics = resources.displayMetrics
                    val centerX = metrics.widthPixels * 0.5f
                    val centerY = metrics.heightPixels * 0.2f
                    service.performSmartClick(centerX, centerY)
                }

                Box(
                    modifier =
                        Modifier.fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .statusBarsPadding()
                ) {
                    SmartClickerScreen(
                        uiState = uiState,
                        snackbarHostState = snackbarHostState,
                        onOpenOverlaySettings = ::openOverlaySettings,
                        onOpenAccessibilitySettings = ::openAccessibilitySettings,
                        onAddRuleClick = viewModel::openAddRuleDialog,
                        onDismissAddDialog = viewModel::dismissAddRuleDialog,
                        onSaveNewRule = viewModel::addRule,
                        onToggleRule = viewModel::toggleRule,
                        onUpdateRule = viewModel::updateRule,
                        onUpdateRuleThreshold = viewModel::updateRuleThreshold,
                        onDeleteRule = { rule ->
                            viewModel.deleteRule(rule.id)
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(
                                    message = getString(R.string.snackbar_rule_deleted, rule.name),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                        },
                        onResetPresets = viewModel::resetPresetRules,
                        onToggleFloatingPanel = ::handleToggleFloatingPanel,
                        onTestClick = ::handleTestClick,
                        onCheckUpdatesClick = { viewModel.checkForUpdates(isManual = true) },
                        onConfirmUpdateDownload = viewModel::startUpdateDownload,
                        onDismissUpdateDialog = viewModel::dismissUpdateDialog,
                        onRetryTessDataDownload = viewModel::retryTessDataDownload,
                        onToggleGateAutoSelect = viewModel::setGateAutoSelectEnabled,
                        onGateCooldownChange = viewModel::setGateCooldownMs,
                        onResetGateZones = {
                            viewModel.resetGateZones()
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(
                                    message = getString(R.string.snackbar_gate_zones_reset),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                        },
                        onToggleUseVlm = viewModel::setUseVlmMode,
                        onVlmProviderChange = viewModel::setVlmProvider,
                        onVlmApiKeyChange = viewModel::setVlmApiKey,
                        onVlmModelNameChange = viewModel::setVlmModelName,
                        onVlmSelectModelPreset = viewModel::selectVlmModelPreset,
                        onVlmFetchAvailableModels = viewModel::fetchAvailableVlmModels,
                        onVlmEndpointChange = viewModel::setVlmCustomEndpoint,
                        onVlmSystemPromptChange = viewModel::setVlmSystemPrompt,
                        onVlmResetPrompt = {
                            viewModel.resetVlmSystemPrompt()
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(
                                    message = getString(R.string.vlm_prompt_reset_snackbar),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                        },
                        onVlmTestConnection = viewModel::testVlmConnection,
                        onCopyVlmLogs = {
                            val text = VlmLogger.exportAsText()
                            if (text.isNotEmpty()) {
                                val clipboard =
                                    getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(
                                    ClipData.newPlainText("VisionClick VLM Log", text)
                                )
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        message = getString(R.string.toast_log_copied),
                                        duration = SnackbarDuration.Short,
                                    )
                                }
                            }
                        },
                        onClearVlmLogs = viewModel::clearVlmLogs,
                    )
                }
            }
        }
    }
}
