package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.data.GateConfigRepository
import com.example.data.RuleRepository
import com.example.model.ClickRule
import com.example.service.ClickGestureTelemetry
import com.example.service.MonitorState
import com.example.service.MonitorStatusInfo
import com.example.service.ScreenMonitorService
import com.example.service.SmartClickAccessibilityService
import com.example.update.AppReleaseInfo
import com.example.update.AppUpdater
import com.example.update.UpdateCheckResult
import com.example.util.PermissionHelper
import com.example.vision.GateConfig
import com.example.vision.TessDataManager
import com.example.vision.TessDataState
import com.example.vlm.LogEntry
import com.example.vlm.VlmClient
import com.example.vlm.VlmConfig
import com.example.vlm.VlmConfigRepository
import com.example.vlm.VlmLogger
import com.example.vlm.VlmModelsFetchResult
import com.example.vlm.VlmTestResult
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PermissionStatus(
    val hasOverlayPermission: Boolean = false,
    val hasAccessibilityPermission: Boolean = false,
) {
    val grantedCount: Int
        get() = (if (hasOverlayPermission) 1 else 0) + (if (hasAccessibilityPermission) 1 else 0)

    val allGranted: Boolean
        get() = hasOverlayPermission && hasAccessibilityPermission
}

data class UpdateUiState(
    val isChecking: Boolean = false,
    val availableRelease: AppReleaseInfo? = null,
    val isDownloading: Boolean = false,
    val downloadProgress: Int? = null,
    val downloadError: String? = null,
)

sealed interface UpdateFeedbackEvent {
    data class UpToDate(val versionName: String) : UpdateFeedbackEvent

    data class CheckError(val message: String) : UpdateFeedbackEvent

    data class ReadyToInstall(val apkFile: File) : UpdateFeedbackEvent
}

data class SmartClickerUiState(
    val permissions: PermissionStatus = PermissionStatus(),
    val rules: List<ClickRule> = emptyList(),
    val isPanelRunning: Boolean = false,
    val isPanelPaused: Boolean = false,
    val monitorState: MonitorState = MonitorState.IDLE,
    val monitorStatusInfo: MonitorStatusInfo = MonitorStatusInfo(),
    val isAddDialogVisible: Boolean = false,
    val lastGesture: ClickGestureTelemetry? = null,
    val update: UpdateUiState = UpdateUiState(),
    val tessDataState: TessDataState = TessDataState.Checking,
    val gateConfig: GateConfig = GateConfig(),
    val vlmConfig: VlmConfig = VlmConfig(),
    val vlmTestState: VlmTestUiState = VlmTestUiState.Idle,
    val vlmModelsState: VlmModelsUiState = VlmModelsUiState(),
    val vlmLogs: List<LogEntry> = emptyList(),
) {
    val enabledRulesCount: Int
        get() = rules.count { it.isEnabled }
}

private data class ServiceRuntimeSnapshot(
    val isAccessibilityConnected: Boolean,
    val isPanelRunning: Boolean,
    val isPanelPaused: Boolean,
    val monitorState: MonitorState,
    val statusInfo: MonitorStatusInfo,
    val lastGesture: ClickGestureTelemetry?,
)

class SmartClickerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = RuleRepository.getInstance(application)
    private val gateConfigRepository = GateConfigRepository.getInstance(application)
    private val vlmConfigRepository = VlmConfigRepository.getInstance(application)
    private val permissionStatus = MutableStateFlow(readPermissions())
    private val addDialogVisible = MutableStateFlow(false)
    private val updateState = MutableStateFlow(UpdateUiState())
    private val vlmTestState = MutableStateFlow<VlmTestUiState>(VlmTestUiState.Idle)
    private val vlmModelsState = MutableStateFlow(VlmModelsUiState())

    private val _updateEvents = MutableSharedFlow<UpdateFeedbackEvent>(extraBufferCapacity = 4)
    val updateEvents: SharedFlow<UpdateFeedbackEvent> = _updateEvents.asSharedFlow()

    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var tessDownloadJob: Job? = null
    private var vlmTestJob: Job? = null
    private var vlmModelsJob: Job? = null
    private var pendingInstallApk: File? = null

    init {
        ensureTessDataReady()
        checkForUpdates(isManual = false)
    }

    private val monitorStateFlow =
        combine(
            ScreenMonitorService.isRunning,
            ScreenMonitorService.isPaused,
            ScreenMonitorService.stateFlow,
            ScreenMonitorService.statusInfo,
        ) { running, paused, state, info ->
            Quadruple(running, paused, state, info)
        }

    private val serviceSnapshotFlow =
        combine(
            SmartClickAccessibilityService.isConnected,
            SmartClickAccessibilityService.lastGesture,
            monitorStateFlow,
        ) { connected, lastGesture, monitor ->
            ServiceRuntimeSnapshot(
                isAccessibilityConnected = connected,
                isPanelRunning = monitor.first,
                isPanelPaused = monitor.second,
                monitorState = monitor.third,
                statusInfo = monitor.fourth,
                lastGesture = lastGesture,
            )
        }

    private val vlmCombinedFlow =
        combine(vlmConfigRepository.config, vlmTestState, vlmModelsState, VlmLogger.logs) {
            vlmCfg,
            testSt,
            modelsSt,
            logs ->
            Quadruple(vlmCfg, testSt, modelsSt, logs)
        }

    private val auxiliaryStateFlow =
        combine(
            updateState,
            TessDataManager.state,
            gateConfigRepository.config,
            vlmCombinedFlow,
        ) { update, tess, gateCfg, vlmQuad ->
            Quadruple(update, tess, gateCfg, vlmQuad)
        }

    val uiState: StateFlow<SmartClickerUiState> =
        combine(
            permissionStatus,
            repository.rules,
            addDialogVisible,
            serviceSnapshotFlow,
            auxiliaryStateFlow,
        ) { perms, rules, dialogVisible, runtime, aux ->
            val effectivePermissions =
                perms.copy(
                    hasAccessibilityPermission =
                        perms.hasAccessibilityPermission || runtime.isAccessibilityConnected
                )
            SmartClickerUiState(
                permissions = effectivePermissions,
                rules = rules,
                isPanelRunning = runtime.isPanelRunning,
                isPanelPaused = runtime.isPanelPaused,
                monitorState = runtime.monitorState,
                monitorStatusInfo = runtime.statusInfo,
                isAddDialogVisible = dialogVisible,
                lastGesture = runtime.lastGesture,
                update = aux.first,
                tessDataState = aux.second,
                gateConfig = aux.third,
                vlmConfig = aux.fourth.first,
                vlmTestState = aux.fourth.second,
                vlmModelsState = aux.fourth.third,
                vlmLogs = aux.fourth.fourth,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue =
                SmartClickerUiState(
                    permissions = permissionStatus.value,
                    rules = repository.getRules(),
                    tessDataState = TessDataManager.state.value,
                    gateConfig = gateConfigRepository.getConfig(),
                    vlmConfig = vlmConfigRepository.getConfig(),
                    vlmTestState = vlmTestState.value,
                    vlmModelsState = vlmModelsState.value,
                    vlmLogs = VlmLogger.logs.value,
                ),
        )

    fun retryTessDataDownload() {
        ensureTessDataReady()
    }

    private fun ensureTessDataReady() {
        if (tessDownloadJob?.isActive == true) return
        tessDownloadJob =
            viewModelScope.launch {
                TessDataManager.ensureRussianModelReady(getApplication())
            }
    }

    fun refreshPermissions() {
        permissionStatus.value = readPermissions()
    }

    fun openAddRuleDialog() {
        addDialogVisible.value = true
    }

    fun dismissAddRuleDialog() {
        addDialogVisible.value = false
    }

    fun addRule(name: String, triggerText: String, actionText: String, cooldownMs: Long) {
        repository.addRule(
            name = name,
            triggerText = triggerText,
            actionText = actionText,
            cooldownMs = cooldownMs,
            isEnabled = true,
        )
        addDialogVisible.value = false
    }

    fun toggleRule(ruleId: String, enabled: Boolean) {
        repository.toggleRule(ruleId, enabled)
    }

    fun updateRule(updatedRule: ClickRule) {
        repository.updateRule(updatedRule)
    }

    fun updateRuleThreshold(ruleId: String, matchThreshold: Float) {
        repository.updateRuleThreshold(ruleId, matchThreshold)
    }

    fun deleteRule(ruleId: String) {
        repository.deleteRule(ruleId)
    }

    fun resetPresetRules() {
        repository.resetToDefaultPresets()
    }

    fun setGateAutoSelectEnabled(enabled: Boolean) {
        gateConfigRepository.setEnabled(enabled)
    }

    fun setGateCooldownMs(cooldownMs: Long) {
        gateConfigRepository.setCooldownMs(cooldownMs)
    }

    fun resetGateZones() {
        gateConfigRepository.resetZonesToDefault()
    }

    fun setUseVlmMode(enabled: Boolean) {
        vlmConfigRepository.setUseVlmMode(enabled)
    }

    fun setVlmProvider(provider: String) {
        vlmConfigRepository.setProvider(provider)
        vlmTestState.value = VlmTestUiState.Idle
    }

    fun setVlmApiKey(apiKey: String) {
        vlmConfigRepository.setApiKey(apiKey)
        if (vlmTestState.value !is VlmTestUiState.Testing) {
            vlmTestState.value = VlmTestUiState.Idle
        }
    }

    fun setVlmModelName(modelName: String) {
        vlmConfigRepository.setModelName(modelName)
        if (vlmTestState.value !is VlmTestUiState.Testing) {
            vlmTestState.value = VlmTestUiState.Idle
        }
    }

    fun selectVlmModelPreset(presetModel: String) {
        vlmConfigRepository.selectModelPreset(presetModel)
        if (vlmTestState.value !is VlmTestUiState.Testing) {
            vlmTestState.value = VlmTestUiState.Idle
        }
    }

    fun setVlmCustomEndpoint(endpoint: String) {
        vlmConfigRepository.setCustomEndpoint(endpoint)
        if (vlmTestState.value !is VlmTestUiState.Testing) {
            vlmTestState.value = VlmTestUiState.Idle
        }
    }

    fun setVlmSystemPrompt(prompt: String) {
        vlmConfigRepository.setSystemPrompt(prompt)
    }

    fun resetVlmSystemPrompt() {
        vlmConfigRepository.resetSystemPrompt()
    }

    fun clearVlmLogs() {
        VlmLogger.clear()
    }

    fun testVlmConnection() {
        if (vlmTestState.value is VlmTestUiState.Testing) return
        val config = vlmConfigRepository.getConfig()
        vlmTestJob?.cancel()
        vlmTestJob =
            viewModelScope.launch {
                vlmTestState.value = VlmTestUiState.Testing
                when (val result = VlmClient.testConnection(config)) {
                    is VlmTestResult.Success -> {
                        vlmTestState.value = VlmTestUiState.Success(result.message)
                    }
                    is VlmTestResult.Failure -> {
                        val msg =
                            if (result.code > 0) {
                                "Ошибка ${result.code}: ${result.message}"
                            } else {
                                result.message
                            }
                        vlmTestState.value = VlmTestUiState.Error(msg)
                    }
                }
            }
    }

    fun fetchAvailableVlmModels() {
        if (vlmModelsState.value.isLoading) return
        val apiKey = vlmConfigRepository.getConfig().apiKey
        vlmModelsJob?.cancel()
        vlmModelsJob =
            viewModelScope.launch {
                vlmModelsState.update { it.copy(isLoading = true, errorMessage = null) }
                when (val result = VlmClient.fetchAvailableGeminiModels(apiKey)) {
                    is VlmModelsFetchResult.Success -> {
                        vlmModelsState.value =
                            VlmModelsUiState(
                                isLoading = false,
                                models = result.models,
                                errorMessage = null,
                                hasLoaded = true,
                            )
                    }
                    is VlmModelsFetchResult.Failure -> {
                        val msg =
                            if (result.code > 0) {
                                "Ошибка ${result.code}: ${result.message}"
                            } else {
                                result.message
                            }
                        vlmModelsState.update {
                            it.copy(isLoading = false, errorMessage = msg)
                        }
                    }
                }
            }
    }

    fun checkForUpdates(isManual: Boolean) {
        if (updateState.value.isChecking || updateState.value.isDownloading) return
        updateCheckJob?.cancel()
        updateCheckJob =
            viewModelScope.launch {
                updateState.update { it.copy(isChecking = true, downloadError = null) }
                when (val result = AppUpdater.checkForUpdates(BuildConfig.VERSION_NAME)) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        updateState.update {
                            it.copy(
                                isChecking = false,
                                availableRelease = result.release,
                                downloadError = null,
                            )
                        }
                    }
                    is UpdateCheckResult.UpToDate -> {
                        updateState.update { it.copy(isChecking = false) }
                        if (isManual) {
                            _updateEvents.tryEmit(UpdateFeedbackEvent.UpToDate(result.currentVersion))
                        }
                    }
                    is UpdateCheckResult.Error -> {
                        updateState.update { it.copy(isChecking = false) }
                        if (isManual) {
                            _updateEvents.tryEmit(UpdateFeedbackEvent.CheckError(result.message))
                        }
                    }
                }
            }
    }

    fun dismissUpdateDialog() {
        if (updateState.value.isDownloading) return
        updateState.update {
            it.copy(
                availableRelease = null,
                downloadProgress = null,
                downloadError = null,
            )
        }
    }

    fun startUpdateDownload() {
        val release = updateState.value.availableRelease ?: return
        if (updateState.value.isDownloading) return

        updateDownloadJob?.cancel()
        updateDownloadJob =
            viewModelScope.launch {
                updateState.update {
                    it.copy(
                        isDownloading = true,
                        downloadProgress = 0,
                        downloadError = null,
                    )
                }
                try {
                    val apkFile =
                        AppUpdater.downloadApk(
                            context = getApplication(),
                            downloadUrl = release.downloadUrl,
                        ) { percent ->
                            updateState.update {
                                it.copy(downloadProgress = if (percent >= 0) percent else null)
                            }
                        }
                    pendingInstallApk = apkFile
                    updateState.update {
                        it.copy(
                            isDownloading = false,
                            downloadProgress = 100,
                            availableRelease = null,
                        )
                    }
                    _updateEvents.tryEmit(UpdateFeedbackEvent.ReadyToInstall(apkFile))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ex: Exception) {
                    updateState.update {
                        it.copy(
                            isDownloading = false,
                            downloadProgress = null,
                            downloadError = ex.localizedMessage ?: "Ошибка сети",
                        )
                    }
                }
            }
    }

    fun rememberPendingApkInstall(apkFile: File) {
        pendingInstallApk = apkFile
    }

    fun consumePendingApkInstall(): File? {
        val file = pendingInstallApk
        if (file != null && file.exists()) {
            pendingInstallApk = null
            return file
        }
        pendingInstallApk = null
        return null
    }

    private fun readPermissions(): PermissionStatus {
        val context = getApplication<Application>()
        return PermissionStatus(
            hasOverlayPermission = PermissionHelper.hasOverlayPermission(context),
            hasAccessibilityPermission = PermissionHelper.isAccessibilityServiceEnabled(context),
        )
    }

    private data class Quadruple<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )
}
