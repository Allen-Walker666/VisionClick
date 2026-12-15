package com.example.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.example.MainActivity
import com.example.R
import com.example.data.GateConfigRepository
import com.example.data.RuleRepository
import com.example.model.ClickRule
import com.example.overlay.OverlayManager
import com.example.vision.DetectedScreenText
import com.example.vision.GateDetectionResult
import com.example.vision.GateDetector
import com.example.vision.PendingClickTarget
import com.example.vision.TargetStabilityTracker
import com.example.vision.TessDataManager
import com.example.vision.VisionEngine
import com.example.vlm.VlmClient
import com.example.vlm.VlmConfig
import com.example.vlm.VlmConfigRepository
import com.example.vlm.VlmLogger
import com.example.vlm.VlmResponse
import com.example.vlm.VlmTriggerDecision
import com.example.vlm.VlmTriggerTracker
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runtime state published by [ScreenMonitorService] for the main UI and floating overlay.
 */
enum class MonitorState {
    IDLE,
    SCANNING,
    CLICKED,
    COOLDOWN,
    CAPTURE_STOPPED,
    ERROR,
}

/**
 * Additional human-readable diagnostics for the current [MonitorState].
 */
data class MonitorStatusInfo(
    val state: MonitorState = MonitorState.IDLE,
    val activeRulesCount: Int = 0,
    val lastRuleName: String? = null,
    val lastMatchedAction: String? = null,
    val lastClickX: Int? = null,
    val lastClickY: Int? = null,
    val cooldownMs: Long = 0L,
    val errorMessage: String? = null,
    val heartbeatCount: Long = 0L,
    val customStatusText: String? = null,
)

/**
 * Foreground service (mediaProjection type) capturing the screen via [VirtualDisplay] and
 * [ImageReader] at half resolution, scanning frames every 800 ms with [VisionEngine],
 * dispatching randomized taps through [SmartClickAccessibilityService], and hosting
 * [OverlayManager] for live floating controls and 1-tap Crosshair rule creation.
 */
class ScreenMonitorService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val captureLock = Any()
    private val frameCacheLock = Any()
    private val ruleLastTriggeredAt = ConcurrentHashMap<String, Long>()
    private val stabilityTracker = TargetStabilityTracker()
    private val vlmTriggerTracker = VlmTriggerTracker()

    private lateinit var ruleRepository: RuleRepository
    private lateinit var gateConfigRepository: GateConfigRepository
    private lateinit var vlmConfigRepository: VlmConfigRepository
    private var visionEngine: VisionEngine? = null
    private var overlayManager: OverlayManager? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var lastValidBitmap: Bitmap? = null
    private var scanJob: Job? = null
    private var crosshairJob: Job? = null
    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastWakeLockRefreshAt: Long = 0L
    @Volatile private var heartbeatCounter: Long = 0L
    @Volatile private var vlmRateLimitUntilMs: Long = 0L
    @Volatile private var lastUnstableLogAtMs: Long = 0L
    @Volatile private var lastVlmStatusHint: String? = null
    @Volatile private var wasVlmModeActive: Boolean = false

    @Volatile private var lastGateTriggeredAt: Long = 0L
    @Volatile private var isCrosshairCapturing: Boolean = false
    @Volatile private var isStoppingManually: Boolean = false
    @Volatile private var realScreenWidth: Int = 1080
    @Volatile private var realScreenHeight: Int = 1920
    @Volatile private var captureWidth: Int = 540
    @Volatile private var captureHeight: Int = 960

    private val projectionCallback =
        object : MediaProjection.Callback() {
            override fun onStop() {
                Log.w(TAG, "MediaProjection stopped/revoked by system")
                if (isStoppingManually) return
                releaseCaptureSession(clearCachedFrame = false)
                stabilityTracker.reset()
                _isPaused.value = true
                publishState(
                    state = MonitorState.CAPTURE_STOPPED,
                    errorMessage = getString(R.string.overlay_status_capture_stopped),
                )
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width <= 0 || height <= 0) return
                Log.i(TAG, "Captured content resized to ${width}x${height}")
                resizeCaptureSurface(width, height)
            }
        }

    override fun onCreate() {
        super.onCreate()
        ruleRepository = RuleRepository.getInstance(applicationContext)
        gateConfigRepository = GateConfigRepository.getInstance(applicationContext)
        vlmConfigRepository = VlmConfigRepository.getInstance(applicationContext)
        VlmLogger.init(applicationContext)
        visionEngine = VisionEngine(dataPath = TessDataManager.getDataPath(applicationContext))
        serviceScope.launch {
            TessDataManager.ensureRussianModelReady(applicationContext)
        }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isStoppingManually = true
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                if (_monitorState.value != MonitorState.CAPTURE_STOPPED) {
                    togglePauseState()
                }
                return START_STICKY
            }
        }

        val resultCode =
            intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                ?: Activity.RESULT_CANCELED
        val resultData =
            intent?.let {
                IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
            }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            publishState(
                state = MonitorState.ERROR,
                errorMessage = getString(R.string.monitor_error_projection_missing),
            )
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(MonitorState.SCANNING, isPaused = false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } catch (securityException: SecurityException) {
            Log.e(TAG, "Failed to start mediaProjection foreground service", securityException)
            publishState(
                state = MonitorState.ERROR,
                errorMessage =
                    securityException.localizedMessage
                        ?: getString(R.string.monitor_error_foreground_failed),
            )
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startScreenCaptureSession(resultCode, resultData)) {
            stopSelf()
            return START_NOT_STICKY
        }

        _isRunning.value = true
        _isPaused.value = false
        heartbeatCounter = 0L
        acquireOrRefreshWakeLock(force = true)
        publishState(MonitorState.SCANNING)

        if (Settings.canDrawOverlays(this)) {
            mainHandler.post { attachOverlayManager() }
        }

        startScanLoop()
        return START_STICKY
    }

    private fun attachOverlayManager() {
        val existing = overlayManager
        if (existing != null) {
            if (!existing.isShowing) {
                existing.show()
            }
            return
        }

        overlayManager =
            OverlayManager(
                context = this,
                stateFlow = stateFlow,
                statusInfoFlow = statusInfo,
                isPausedFlow = isPaused,
                onTogglePause = { togglePauseState() },
                onRequestCrosshairScan = { runCrosshairCapture() },
                onWordSelected = { detected -> handleCrosshairWordSelected(detected) },
                onRegionSelected = { screenRect -> captureAndSaveTemplateRule(screenRect) },
                getGateConfig = { gateConfigRepository.getConfig() },
                onGateZonesSaved = { leftRect, rightRect ->
                    gateConfigRepository.updateGateRects(leftRect, rightRect)
                    Toast.makeText(
                        this,
                        getString(R.string.gate_calibration_saved_toast),
                        Toast.LENGTH_SHORT,
                    ).show()
                },
                onCloseService = {
                    isStoppingManually = true
                    stopSelf()
                },
            ).also { manager ->
                manager.show()
            }
    }

    private fun startScreenCaptureSession(resultCode: Int, resultData: Intent): Boolean {
        isStoppingManually = false
        releaseCaptureSession(clearCachedFrame = true)

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            publishState(
                state = MonitorState.ERROR,
                errorMessage = getString(R.string.monitor_error_projection_missing),
            )
            return false
        }

        // Android 14+ requires registering MediaProjection.Callback before createVirtualDisplay().
        projection.registerCallback(projectionCallback, mainHandler)
        mediaProjection = projection

        val (screenW, screenH, densityDpi) = resolveRealDisplayMetrics()
        synchronized(captureLock) {
            realScreenWidth = screenW
            realScreenHeight = screenH
            captureWidth = (screenW / CAPTURE_SCALE_FACTOR).coerceAtLeast(1)
            captureHeight = (screenH / CAPTURE_SCALE_FACTOR).coerceAtLeast(1)
            val captureDensityDpi = (densityDpi / CAPTURE_SCALE_FACTOR).coerceAtLeast(1)

            val reader =
                ImageReader.newInstance(
                    captureWidth,
                    captureHeight,
                    PixelFormat.RGBA_8888,
                    IMAGE_READER_MAX_IMAGES,
                )
            imageReader = reader

            virtualDisplay =
                projection.createVirtualDisplay(
                    VIRTUAL_DISPLAY_NAME,
                    captureWidth,
                    captureHeight,
                    captureDensityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    mainHandler,
                )
        }

        Log.i(
            TAG,
            "VirtualDisplay active: capture=${captureWidth}x${captureHeight} (real=${realScreenWidth}x${realScreenHeight})",
        )
        return true
    }

    private fun resizeCaptureSurface(newRealWidth: Int, newRealHeight: Int) {
        synchronized(captureLock) {
            val display = virtualDisplay ?: return
            val nextCaptureW = (newRealWidth / CAPTURE_SCALE_FACTOR).coerceAtLeast(1)
            val nextCaptureH = (newRealHeight / CAPTURE_SCALE_FACTOR).coerceAtLeast(1)
            if (nextCaptureW == captureWidth && nextCaptureH == captureHeight) return

            val densityDpi = (resources.displayMetrics.densityDpi / CAPTURE_SCALE_FACTOR).coerceAtLeast(1)
            val oldReader = imageReader
            val newReader =
                ImageReader.newInstance(
                    nextCaptureW,
                    nextCaptureH,
                    PixelFormat.RGBA_8888,
                    IMAGE_READER_MAX_IMAGES,
                )

            realScreenWidth = newRealWidth
            realScreenHeight = newRealHeight
            captureWidth = nextCaptureW
            captureHeight = nextCaptureH
            imageReader = newReader

            display.resize(nextCaptureW, nextCaptureH, densityDpi)
            display.surface = newReader.surface
            runCatching { oldReader?.close() }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveRealDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), densityDpi)
        } else {
            val metrics = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            Triple(
                metrics.widthPixels.coerceAtLeast(1),
                metrics.heightPixels.coerceAtLeast(1),
                densityDpi,
            )
        }
    }

    private fun startScanLoop() {
        scanJob?.cancel()
        scanJob =
            serviceScope.launch {
                while (isActive) {
                    try {
                        val interactiveOverlayOpen = overlayManager?.isInteractiveOverlayOpen == true
                        if (_isPaused.value || isCrosshairCapturing || interactiveOverlayOpen) {
                            stabilityTracker.reset()
                            vlmTriggerTracker.reset()
                            if (_isPaused.value) {
                                releaseWakeLock()
                                if (_monitorState.value != MonitorState.IDLE) {
                                    publishState(MonitorState.IDLE)
                                }
                            }
                            delay(PAUSED_POLL_INTERVAL_MS)
                            continue
                        }

                        acquireOrRefreshWakeLock(force = false)

                        val vlmConfig = vlmConfigRepository.getConfig()
                        if (vlmConfig.useVlmMode) {
                            if (!wasVlmModeActive) {
                                stabilityTracker.reset()
                                vlmTriggerTracker.reset()
                                lastVlmStatusHint = null
                                wasVlmModeActive = true
                            }
                            runVlmScanTick(vlmConfig)
                            continue
                        } else if (wasVlmModeActive) {
                            vlmTriggerTracker.reset()
                            lastVlmStatusHint = null
                            wasVlmModeActive = false
                        }

                        val enabledRules = ruleRepository.getEnabledRules()
                        val gateConfig = gateConfigRepository.getConfig()
                        if (enabledRules.isEmpty() && !gateConfig.isEnabled) {
                            stabilityTracker.reset()
                            if (
                                _monitorState.value != MonitorState.IDLE ||
                                    _statusInfo.value.activeRulesCount != 0
                            ) {
                                publishState(MonitorState.IDLE, activeRulesCount = 0)
                            }
                            delay(SCAN_LOOP_INTERVAL_MS)
                            continue
                        }

                        val hasTextRules =
                            enabledRules.any { rule ->
                                (!rule.isTemplateRule && rule.actionText.isNotBlank()) ||
                                    (rule.isTemplateRule && rule.triggerText.isNotBlank())
                            }

                        heartbeatCounter++
                        publishState(
                            state = MonitorState.SCANNING,
                            activeRulesCount = enabledRules.size,
                            heartbeatCount = heartbeatCounter,
                        )

                        val overlayScreenBounds =
                            withContext(Dispatchers.Main.immediate) {
                                overlayManager?.getOverlayScreenBounds()
                            }

                        // Pull fresh frame when screen redrew, or ALWAYS reuse cached lastValidBitmap
                        // on static screens so the loop never stalls waiting for SurfaceFlinger.
                        val freshFrame = acquireLatestFrameBitmap()
                        val frameBitmap =
                            if (freshFrame != null) {
                                cacheValidFrame(freshFrame)
                                freshFrame
                            } else {
                                copyLastValidFrame()
                            }
                        if (frameBitmap == null || frameBitmap.isRecycled) {
                            stabilityTracker.reset()
                            delay(SCAN_LOOP_INTERVAL_MS)
                            continue
                        }

                        val nowMs = System.currentTimeMillis()
                        var gateMatch: GateDetectionResult? = null

                        // Stage 1: Gate detection FIRST (~5 ms). When gates are detected, skip
                        // template matching and slow Tesseract OCR completely.
                        if (
                            gateConfig.isEnabled &&
                                (nowMs - lastGateTriggeredAt) >= gateConfig.cooldownMs
                        ) {
                            gateMatch = GateDetector.analyzeGates(frameBitmap, gateConfig)
                        }

                        val ruleMatch =
                            if (gateMatch != null || enabledRules.isEmpty()) {
                                null
                            } else {
                                // Stage 2 & 3: Template rules first (local ±150px ROI), then
                                // Tesseract OCR ONLY when enabled text rules exist.
                                val ignoredBitmapBounds =
                                    overlayScreenBounds?.let { rect ->
                                        VisionEngine.mapScreenRectToBitmapBounds(
                                            screenLeft = rect.left,
                                            screenTop = rect.top,
                                            screenRight = rect.right,
                                            screenBottom = rect.bottom,
                                            captureWidth = captureWidth,
                                            captureHeight = captureHeight,
                                            screenWidth = realScreenWidth,
                                            screenHeight = realScreenHeight,
                                        )
                                    }

                                val extraAccessibilityRegions =
                                    if (hasTextRules) {
                                        SmartClickAccessibilityService.instance
                                            ?.extractWindowTextRegions()
                                            .orEmpty()
                                    } else {
                                        emptyList()
                                    }

                                visionEngine?.analyze(
                                    bitmap = frameBitmap,
                                    activeRules = enabledRules,
                                    ignoredBitmapBounds = ignoredBitmapBounds,
                                    extraRegions = extraAccessibilityRegions,
                                    ruleLastTriggeredAt = ruleLastTriggeredAt,
                                    nowMs = nowMs,
                                )
                            }

                        if (gateMatch != null) {
                            val (realX, realY) =
                                VisionEngine.mapToScreenCoordinates(
                                    bitmapX = gateMatch.centerX,
                                    bitmapY = gateMatch.centerY,
                                    captureWidth = captureWidth,
                                    captureHeight = captureHeight,
                                    screenWidth = realScreenWidth,
                                    screenHeight = realScreenHeight,
                                )

                            val gateCandidate =
                                PendingClickTarget.Gate(
                                    leftTier = gateMatch.left.tier,
                                    rightTier = gateMatch.right.tier,
                                    winnerIsLeft = gateMatch.winnerIsLeft,
                                    centerX = realX,
                                    centerY = realY,
                                )
                            if (!stabilityTracker.submitAndConfirm(gateCandidate)) {
                                // Fast 120ms follow-up frame confirmation before clicking gates.
                                delay(GATE_CONFIRM_INTERVAL_MS)
                                continue
                            }

                            val accessibilityService = SmartClickAccessibilityService.instance
                            if (accessibilityService == null) {
                                publishState(
                                    state = MonitorState.ERROR,
                                    activeRulesCount = enabledRules.size,
                                    lastRuleName = gateMatch.comparisonSummary,
                                    lastMatchedAction = gateMatch.comparisonLog,
                                    errorMessage =
                                        getString(R.string.overlay_toast_accessibility_missing),
                                )
                                delay(ERROR_RECOVERY_DELAY_MS)
                                continue
                            }

                            publishState(
                                state = MonitorState.CLICKED,
                                activeRulesCount = enabledRules.size,
                                lastRuleName = gateMatch.comparisonSummary,
                                lastMatchedAction = gateMatch.comparisonLog,
                                lastClickX = realX.toInt(),
                                lastClickY = realY.toInt(),
                                cooldownMs = gateConfig.cooldownMs,
                            )

                            val needsTemporaryHide =
                                overlayScreenBounds?.contains(realX.toInt(), realY.toInt()) == true
                            val dispatched =
                                if (needsTemporaryHide) {
                                    withContext(Dispatchers.Main.immediate) {
                                        overlayManager?.setTemporarilyHidden(true)
                                    }
                                    try {
                                        delay(OVERLAY_TAP_CLEAR_DELAY_MS)
                                        accessibilityService.performSmartClickAsync(realX, realY)
                                    } finally {
                                        withContext(Dispatchers.Main.immediate) {
                                            overlayManager?.setTemporarilyHidden(false)
                                        }
                                    }
                                } else {
                                    accessibilityService.performSmartClickAsync(realX, realY)
                                }

                            if (!dispatched) {
                                publishState(
                                    state = MonitorState.ERROR,
                                    activeRulesCount = enabledRules.size,
                                    lastRuleName = gateMatch.comparisonSummary,
                                    lastMatchedAction = gateMatch.comparisonLog,
                                    errorMessage = getString(R.string.monitor_error_gesture_failed),
                                )
                                delay(ERROR_RECOVERY_DELAY_MS)
                                continue
                            }

                            // 1500ms gate cooldown: if the game drops the tap during transition
                            // and gates remain visible 1.5s later, the loop retries automatically.
                            lastGateTriggeredAt = System.currentTimeMillis()
                            publishState(
                                state = MonitorState.COOLDOWN,
                                activeRulesCount = enabledRules.size,
                                lastRuleName = gateMatch.comparisonSummary,
                                lastMatchedAction = gateMatch.comparisonLog,
                                lastClickX = realX.toInt(),
                                lastClickY = realY.toInt(),
                                cooldownMs = gateConfig.cooldownMs,
                            )
                            delay(SCAN_LOOP_INTERVAL_MS)
                            continue
                        }

                        if (ruleMatch != null) {
                            val (realX, realY) =
                                VisionEngine.mapToScreenCoordinates(
                                    bitmapX = ruleMatch.centerX,
                                    bitmapY = ruleMatch.centerY,
                                    captureWidth = captureWidth,
                                    captureHeight = captureHeight,
                                    screenWidth = realScreenWidth,
                                    screenHeight = realScreenHeight,
                                )

                            val ruleCandidate =
                                PendingClickTarget.Rule(
                                    ruleId = ruleMatch.rule.id,
                                    centerX = realX,
                                    centerY = realY,
                                )
                            if (!stabilityTracker.submitAndConfirm(ruleCandidate)) {
                                delay(SCAN_LOOP_INTERVAL_MS)
                                continue
                            }

                            val matchedActionLabel =
                                ruleMatch.matchedActionText.ifBlank { ruleMatch.rule.name }
                            val accessibilityService = SmartClickAccessibilityService.instance
                            if (accessibilityService == null) {
                                publishState(
                                    state = MonitorState.ERROR,
                                    activeRulesCount = enabledRules.size,
                                    lastRuleName = ruleMatch.rule.name,
                                    lastMatchedAction = matchedActionLabel,
                                    errorMessage =
                                        getString(R.string.overlay_toast_accessibility_missing),
                                )
                                delay(ERROR_RECOVERY_DELAY_MS)
                                continue
                            }

                            publishState(
                                state = MonitorState.CLICKED,
                                activeRulesCount = enabledRules.size,
                                lastRuleName = ruleMatch.rule.name,
                                lastMatchedAction = matchedActionLabel,
                                lastClickX = realX.toInt(),
                                lastClickY = realY.toInt(),
                                cooldownMs = ruleMatch.cooldownMs,
                            )

                            // Temporarily hide overlay only if the click coordinate overlaps the bar.
                            val needsTemporaryHide =
                                overlayScreenBounds?.contains(realX.toInt(), realY.toInt()) == true
                            val dispatched =
                                if (needsTemporaryHide) {
                                    withContext(Dispatchers.Main.immediate) {
                                        overlayManager?.setTemporarilyHidden(true)
                                    }
                                    try {
                                        delay(OVERLAY_TAP_CLEAR_DELAY_MS)
                                        accessibilityService.performSmartClickAsync(realX, realY)
                                    } finally {
                                        withContext(Dispatchers.Main.immediate) {
                                            overlayManager?.setTemporarilyHidden(false)
                                        }
                                    }
                                } else {
                                    accessibilityService.performSmartClickAsync(realX, realY)
                                }

                            if (!dispatched) {
                                publishState(
                                    state = MonitorState.ERROR,
                                    activeRulesCount = enabledRules.size,
                                    lastRuleName = ruleMatch.rule.name,
                                    lastMatchedAction = matchedActionLabel,
                                    errorMessage = getString(R.string.monitor_error_gesture_failed),
                                )
                                delay(ERROR_RECOVERY_DELAY_MS)
                                continue
                            }

                            // Record independent cooldown only for this triggered rule so other rules
                            // remain unblocked on the very next scan tick.
                            ruleLastTriggeredAt[ruleMatch.rule.id] = System.currentTimeMillis()
                            publishState(
                                state = MonitorState.COOLDOWN,
                                activeRulesCount = enabledRules.size,
                                lastRuleName = ruleMatch.rule.name,
                                lastMatchedAction = matchedActionLabel,
                                lastClickX = realX.toInt(),
                                lastClickY = realY.toInt(),
                                cooldownMs = ruleMatch.cooldownMs,
                            )
                            delay(SCAN_LOOP_INTERVAL_MS)
                        } else {
                            stabilityTracker.submitAndConfirm(null)
                            delay(SCAN_LOOP_INTERVAL_MS)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (t: Throwable) {
                        Log.e(TAG, "Scan loop tick recovered from unexpected error", t)
                        val shortError =
                            t.message?.trim()?.take(42)?.ifBlank { null }
                                ?: t.javaClass.simpleName
                        publishState(
                            state = MonitorState.ERROR,
                            errorMessage = shortError,
                            heartbeatCount = heartbeatCounter,
                        )
                        delay(ERROR_RECOVERY_DELAY_MS)
                    }
                }
            }
    }

    /**
     * Executes a single 300 ms VLM-mode tick:
     * - Checks API key presence and HTTP 429 rate-limit pause (4.0 s).
     * - Runs instant yellow gate-arrow ▼ pre-check before stability wait.
     * - Evaluates 32x64 grid stability (excluding chat band Y 53%..61%, threshold 6.0%).
     * - Displays live phase & waiting timer on the floating panel and logs every stage to [VlmLogger].
     */
    private suspend fun runVlmScanTick(vlmConfig: VlmConfig) {
        if (!vlmConfig.hasApiKey) {
            vlmTriggerTracker.reset()
            publishState(
                state = MonitorState.ERROR,
                errorMessage = getString(R.string.vlm_status_no_key),
                heartbeatCount = heartbeatCounter,
            )
            delay(VLM_POLL_INTERVAL_MS)
            return
        }

        val nowMs = System.currentTimeMillis()
        if (nowMs < vlmRateLimitUntilMs) {
            heartbeatCounter++
            val rateLimitText = getString(R.string.vlm_status_rate_limit)
            publishState(
                state = MonitorState.COOLDOWN,
                cooldownMs = vlmRateLimitUntilMs - nowMs,
                customStatusText = rateLimitText,
                heartbeatCount = heartbeatCounter,
            )
            delay(VLM_POLL_INTERVAL_MS)
            return
        }

        val freshFrame = acquireLatestFrameBitmap()
        val frameBitmap =
            if (freshFrame != null) {
                cacheValidFrame(freshFrame)
                freshFrame
            } else {
                copyLastValidFrame()
            }
        if (frameBitmap == null || frameBitmap.isRecycled) {
            delay(VLM_POLL_INTERVAL_MS)
            return
        }

        heartbeatCounter++
        val (decision, diffRatio) = vlmTriggerTracker.evaluateBitmap(frameBitmap, nowMs)
        when (decision) {
            VlmTriggerDecision.SEND_INSTANT_ARROWS -> {
                VlmLogger.info("INFO: триггер указателей ▼ -> мгновенный запрос")
            }
            VlmTriggerDecision.SKIP_COMBAT -> {
                if ((nowMs - lastUnstableLogAtMs) >= UNSTABLE_LOG_THROTTLE_MS) {
                    lastUnstableLogAtMs = nowMs
                    val diffPercent = String.format(Locale.US, "%.1f", diffRatio * 100f)
                    VlmLogger.info("INFO: ожидание стабильности (diff=${diffPercent}%)")
                }
                publishState(
                    state = MonitorState.SCANNING,
                    customStatusText = getString(R.string.vlm_status_combat_skip),
                    heartbeatCount = heartbeatCounter,
                )
                delay(VLM_POLL_INTERVAL_MS)
                return
            }
            VlmTriggerDecision.WAIT_STABILIZING,
            VlmTriggerDecision.WAIT_COOLDOWN -> {
                publishState(
                    state = MonitorState.SCANNING,
                    customStatusText = lastVlmStatusHint ?: getString(R.string.vlm_status_watching),
                    heartbeatCount = heartbeatCounter,
                )
                delay(VLM_POLL_INTERVAL_MS)
                return
            }
            VlmTriggerDecision.SEND_STABILIZED,
            VlmTriggerDecision.SEND_SAFETY_RETRY -> Unit
        }

        val requestStartedAt = System.currentTimeMillis()
        val activeModelDisplay = vlmConfig.effectiveModelName.removePrefix("models/")
        publishState(
            state = MonitorState.SCANNING,
            customStatusText = getString(R.string.vlm_status_sending, activeModelDisplay),
            heartbeatCount = heartbeatCounter,
        )

        val waitTimerJob =
            serviceScope.launch {
                delay(LIVE_TIMER_INITIAL_DELAY_MS)
                while (isActive) {
                    val elapsedSec =
                        String.format(
                            Locale.US,
                            "%.1f",
                            (System.currentTimeMillis() - requestStartedAt) / 1000f,
                        )
                    publishState(
                        state = MonitorState.SCANNING,
                        customStatusText =
                            getString(R.string.vlm_status_waiting_timer, elapsedSec),
                        heartbeatCount = heartbeatCounter,
                    )
                    delay(LIVE_TIMER_TICK_MS)
                }
            }

        val response =
            try {
                VlmClient.analyzeScreen(
                    bitmap = frameBitmap,
                    config = vlmConfig,
                    onPhaseUpdate = { phaseText ->
                        publishState(
                            state = MonitorState.SCANNING,
                            customStatusText = phaseText,
                            heartbeatCount = heartbeatCounter,
                        )
                    },
                )
            } finally {
                waitTimerJob.cancel()
            }

        val completedAt = System.currentTimeMillis()
        val wasArrowTrigger = decision == VlmTriggerDecision.SEND_INSTANT_ARROWS

        when (response) {
            is VlmResponse.Click -> {
                vlmTriggerTracker.markRequestCompleted(
                    nowMs = completedAt,
                    wasWaitResponse = false,
                    wasArrowTrigger = wasArrowTrigger,
                )
                val (realX, realY) =
                    VlmClient.mapNormalizedCoordsToScreen(
                        normX = response.normX,
                        normY = response.normY,
                        screenWidth = realScreenWidth,
                        screenHeight = realScreenHeight,
                    )
                val vlmLabel = getString(R.string.vlm_status_click_reason, response.reason)

                val accessibilityService = SmartClickAccessibilityService.instance
                if (accessibilityService == null) {
                    publishState(
                        state = MonitorState.ERROR,
                        lastRuleName = vlmLabel,
                        lastMatchedAction = response.reason,
                        errorMessage = getString(R.string.overlay_toast_accessibility_missing),
                        heartbeatCount = heartbeatCounter,
                    )
                    delay(ERROR_RECOVERY_DELAY_MS)
                    return
                }

                publishState(
                    state = MonitorState.CLICKED,
                    lastRuleName = vlmLabel,
                    lastMatchedAction = response.reason,
                    lastClickX = realX.toInt(),
                    lastClickY = realY.toInt(),
                    cooldownMs = VlmTriggerTracker.MIN_REQUEST_INTERVAL_MS,
                    customStatusText = vlmLabel,
                    heartbeatCount = heartbeatCounter,
                )

                val overlayScreenBounds =
                    withContext(Dispatchers.Main.immediate) {
                        overlayManager?.getOverlayScreenBounds()
                    }
                val needsTemporaryHide =
                    overlayScreenBounds?.contains(realX.toInt(), realY.toInt()) == true
                val dispatched =
                    if (needsTemporaryHide) {
                        withContext(Dispatchers.Main.immediate) {
                            overlayManager?.setTemporarilyHidden(true)
                        }
                        try {
                            delay(OVERLAY_TAP_CLEAR_DELAY_MS)
                            accessibilityService.performSmartClickAsync(realX, realY)
                        } finally {
                            withContext(Dispatchers.Main.immediate) {
                                overlayManager?.setTemporarilyHidden(false)
                            }
                        }
                    } else {
                        accessibilityService.performSmartClickAsync(realX, realY)
                    }

                if (!dispatched) {
                    VlmLogger.error("ERROR: жест нажатия отклонён системой (${realX.toInt()},${realY.toInt()})")
                    publishState(
                        state = MonitorState.ERROR,
                        lastRuleName = vlmLabel,
                        lastMatchedAction = response.reason,
                        errorMessage = getString(R.string.monitor_error_gesture_failed),
                        heartbeatCount = heartbeatCounter,
                    )
                    delay(ERROR_RECOVERY_DELAY_MS)
                    return
                }

                val totalSec =
                    String.format(
                        Locale.US,
                        "%.1f",
                        (System.currentTimeMillis() - requestStartedAt) / 1000f,
                    )
                val timedClickLabel =
                    getString(R.string.vlm_status_click_timed, totalSec, response.reason)
                lastVlmStatusHint = timedClickLabel

                publishState(
                    state = MonitorState.COOLDOWN,
                    lastRuleName = timedClickLabel,
                    lastMatchedAction = response.reason,
                    lastClickX = realX.toInt(),
                    lastClickY = realY.toInt(),
                    cooldownMs = VlmTriggerTracker.MIN_REQUEST_INTERVAL_MS,
                    customStatusText = timedClickLabel,
                    heartbeatCount = heartbeatCounter,
                )
                delay(VLM_POLL_INTERVAL_MS)
            }
            is VlmResponse.Wait -> {
                vlmTriggerTracker.markRequestCompleted(
                    nowMs = completedAt,
                    wasWaitResponse = true,
                    wasArrowTrigger = wasArrowTrigger,
                )
                val waitLabel = getString(R.string.vlm_status_wait_reason, response.reason)
                lastVlmStatusHint = waitLabel
                publishState(
                    state = MonitorState.SCANNING,
                    lastRuleName = waitLabel,
                    customStatusText = waitLabel,
                    heartbeatCount = heartbeatCounter,
                )
                delay(VLM_POLL_INTERVAL_MS)
            }
            is VlmResponse.Error -> {
                vlmTriggerTracker.markRequestCompleted(
                    nowMs = completedAt,
                    wasWaitResponse = false,
                    wasArrowTrigger = wasArrowTrigger,
                )
                if (response.code == VlmClient.HTTP_TOO_MANY_REQUESTS) {
                    vlmRateLimitUntilMs = completedAt + VLM_RATE_LIMIT_PAUSE_MS
                    VlmLogger.warn("WARN: пауза 15.0с из-за лимита API (429)")
                    val rateLimitText = getString(R.string.vlm_status_rate_limit)
                    lastVlmStatusHint = rateLimitText
                    publishState(
                        state = MonitorState.COOLDOWN,
                        cooldownMs = VLM_RATE_LIMIT_PAUSE_MS,
                        customStatusText = rateLimitText,
                        heartbeatCount = heartbeatCounter,
                    )
                    delay(VLM_POLL_INTERVAL_MS)
                } else {
                    val shortErr =
                        if (response.code > 0) {
                            "VLM (${response.code}): ${response.message.take(28)}"
                        } else {
                            "VLM: ${response.message.take(34)}"
                        }
                    publishState(
                        state = MonitorState.ERROR,
                        errorMessage = shortErr,
                        heartbeatCount = heartbeatCounter,
                    )
                    delay(ERROR_RECOVERY_DELAY_MS)
                }
            }
        }
    }

    /**
     * Captures a completely unobstructed frame of the underlying app/game (temporarily hiding
     * the floating panel), runs ML Kit OCR to discover all readable words/buttons, restores the
     * floating panel, and opens the 1-tap Crosshair selection sheet.
     */
    private fun runCrosshairCapture() {
        if (isCrosshairCapturing) return
        crosshairJob?.cancel()
        crosshairJob =
            serviceScope.launch {
                isCrosshairCapturing = true
                try {
                    val overlayBoundsBeforeHide =
                        withContext(Dispatchers.Main.immediate) {
                            val bounds = overlayManager?.getOverlayScreenBounds(includeHidden = true)
                            overlayManager?.setTemporarilyHidden(true)
                            bounds
                        }

                    // Wait 120 ms with the overlay INVISIBLE so SurfaceFlinger produces a clean
                    // frame without clicker panel text.
                    delay(OVERLAY_CAPTURE_HIDE_DELAY_MS)

                    val captured = acquireFreshOrCachedFrameBitmap()
                    if (captured == null) {
                        withContext(Dispatchers.Main.immediate) {
                            overlayManager?.setTemporarilyHidden(false)
                            overlayManager?.setCrosshairScanning(false)
                            Toast.makeText(
                                this@ScreenMonitorService,
                                getString(R.string.overlay_toast_frame_unavailable),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return@launch
                    }

                    val (bitmap, usedCachedFallback) = captured
                    val ignoredBounds =
                        if (usedCachedFallback && overlayBoundsBeforeHide != null) {
                            VisionEngine.mapScreenRectToBitmapBounds(
                                screenLeft = overlayBoundsBeforeHide.left,
                                screenTop = overlayBoundsBeforeHide.top,
                                screenRight = overlayBoundsBeforeHide.right,
                                screenBottom = overlayBoundsBeforeHide.bottom,
                                captureWidth = bitmap.width,
                                captureHeight = bitmap.height,
                                screenWidth = realScreenWidth,
                                screenHeight = realScreenHeight,
                            )
                        } else {
                            null
                        }

                    val extraAccessibilityRegions =
                        SmartClickAccessibilityService.instance
                            ?.extractWindowTextRegions()
                            .orEmpty()

                    val detectedTexts =
                        try {
                            visionEngine?.detectScreenTexts(
                                bitmap = bitmap,
                                ignoredBitmapBounds = ignoredBounds,
                                extraRegions = extraAccessibilityRegions,
                            ) ?: emptyList()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (ex: Exception) {
                            Log.e(TAG, "Crosshair OCR scan failed", ex)
                            emptyList()
                        } finally {
                            if (!bitmap.isRecycled) {
                                bitmap.recycle()
                            }
                        }

                    withContext(Dispatchers.Main.immediate) {
                        overlayManager?.setTemporarilyHidden(false)
                        overlayManager?.showCrosshairPicker(detectedTexts)
                    }
                } finally {
                    isCrosshairCapturing = false
                    withContext(Dispatchers.Main.immediate) {
                        overlayManager?.setTemporarilyHidden(false)
                        overlayManager?.setCrosshairScanning(false)
                    }
                }
            }
    }

    private fun handleCrosshairWordSelected(selected: DetectedScreenText) {
        val actionWord = selected.text.trim()
        if (actionWord.isEmpty()) return

        ruleRepository.addRule(
            name = "→ $actionWord",
            triggerText = "",
            actionText = actionWord,
            cooldownMs = ClickRule.DEFAULT_COOLDOWN_MS,
            isEnabled = true,
        )

        if (!_isPaused.value) {
            publishState(MonitorState.SCANNING)
        } else {
            updateNotification(_monitorState.value, isPaused = true)
        }

        mainHandler.post {
            Toast.makeText(
                this,
                getString(R.string.overlay_toast_rule_saved, actionWord),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /**
     * Captures an unobstructed 1:1 native screen frame (falling back to [lastValidBitmap] if the
     * screen is static), crops [screenRect], compresses it to a PNG inside `filesDir/templates/`,
     * and registers a new template-matching [ClickRule].
     */
    private fun captureAndSaveTemplateRule(screenRect: Rect) {
        if (isCrosshairCapturing) {
            mainHandler.post { overlayManager?.dismissRegionSelectorOverlay(restorePanel = true) }
            return
        }
        crosshairJob?.cancel()
        crosshairJob =
            serviceScope.launch {
                isCrosshairCapturing = true
                try {
                    withContext(Dispatchers.Main.immediate) {
                        overlayManager?.setTemporarilyHidden(true)
                    }

                    // Wait 120 ms with both panel and selection frame INVISIBLE so SurfaceFlinger
                    // delivers a clean, unobstructed game frame without overlay artifacts.
                    delay(OVERLAY_CAPTURE_HIDE_DELAY_MS)

                    val captured = acquireFreshOrCachedFrameBitmap()
                    if (captured == null) {
                        withContext(Dispatchers.Main.immediate) {
                            Toast.makeText(
                                this@ScreenMonitorService,
                                getString(R.string.overlay_toast_frame_unavailable),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return@launch
                    }

                    val frameBitmap = captured.first

                    val savedInfo: Pair<Triple<File, Int, Int>, RectF>? =
                        try {
                            val (screenW, screenH, _) = resolveRealDisplayMetrics()
                            realScreenWidth = screenW
                            realScreenHeight = screenH
                            val scaleX = frameBitmap.width.toFloat() / screenW.coerceAtLeast(1).toFloat()
                            val scaleY = frameBitmap.height.toFloat() / screenH.coerceAtLeast(1).toFloat()
                            val left = (screenRect.left * scaleX).toInt().coerceIn(0, frameBitmap.width - 1)
                            val top = (screenRect.top * scaleY).toInt().coerceIn(0, frameBitmap.height - 1)
                            val right = (screenRect.right * scaleX).toInt().coerceIn(left + 1, frameBitmap.width)
                            val bottom = (screenRect.bottom * scaleY).toInt().coerceIn(top + 1, frameBitmap.height)
                            val cropW = right - left
                            val cropH = bottom - top

                            if (cropW < 8 || cropH < 8) {
                                null
                            } else {
                                val cropped = Bitmap.createBitmap(frameBitmap, left, top, cropW, cropH)
                                try {
                                    val templatesDir =
                                        File(filesDir, RuleRepository.TEMPLATES_DIR_NAME).apply { mkdirs() }
                                    val pngFile = File(templatesDir, "tpl_${System.currentTimeMillis()}.png")
                                    FileOutputStream(pngFile).use { fos ->
                                        cropped.compress(Bitmap.CompressFormat.PNG, 100, fos)
                                        fos.flush()
                                    }
                                    val originRect =
                                        RectF(
                                            left.toFloat() / frameBitmap.width.toFloat(),
                                            top.toFloat() / frameBitmap.height.toFloat(),
                                            right.toFloat() / frameBitmap.width.toFloat(),
                                            bottom.toFloat() / frameBitmap.height.toFloat(),
                                        )
                                    Triple(pngFile, cropW, cropH) to originRect
                                } finally {
                                    if (!cropped.isRecycled) {
                                        cropped.recycle()
                                    }
                                }
                            }
                        } catch (ex: Exception) {
                            Log.e(TAG, "Failed to crop and save PNG template", ex)
                            null
                        } finally {
                            if (!frameBitmap.isRecycled) {
                                frameBitmap.recycle()
                            }
                        }

                    if (savedInfo == null) {
                        withContext(Dispatchers.Main.immediate) {
                            Toast.makeText(
                                this@ScreenMonitorService,
                                getString(R.string.overlay_toast_template_failed),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return@launch
                    }

                    val (fileAndSize, originRect) = savedInfo
                    val (pngFile, cropW, cropH) = fileAndSize
                    val nextTemplateNumber =
                        ruleRepository.getRules().count { it.isTemplateRule } + 1
                    val ruleName = getString(R.string.rule_template_default_name, nextTemplateNumber)

                    ruleRepository.addTemplateRule(
                        name = ruleName,
                        templatePath = pngFile.absolutePath,
                        matchThreshold = ClickRule.DEFAULT_MATCH_THRESHOLD,
                        cooldownMs = ClickRule.DEFAULT_COOLDOWN_MS,
                        originRect = originRect,
                    )

                    if (!_isPaused.value) {
                        publishState(MonitorState.SCANNING)
                    } else {
                        updateNotification(_monitorState.value, isPaused = true)
                    }

                    withContext(Dispatchers.Main.immediate) {
                        Toast.makeText(
                            this@ScreenMonitorService,
                            getString(R.string.overlay_toast_template_saved, cropW, cropH),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                } finally {
                    isCrosshairCapturing = false
                    withContext(Dispatchers.Main.immediate) {
                        overlayManager?.dismissRegionSelectorOverlay(restorePanel = true)
                        overlayManager?.setTemporarilyHidden(false)
                    }
                }
            }
    }

    /**
     * Captures a fresh frame from [imageReader] (with one short retry) and automatically falls
     * back to a copy of [lastValidBitmap] when no new frame has been queued on a static screen.
     */
    private suspend fun acquireFreshOrCachedFrameBitmap(): Pair<Bitmap, Boolean>? {
        var fresh = acquireLatestFrameBitmap()
        if (fresh == null) {
            delay(CROSSHAIR_RETRY_DELAY_MS)
            fresh = acquireLatestFrameBitmap()
        }
        if (fresh != null) {
            cacheValidFrame(fresh)
            return fresh to false
        }
        val cachedCopy = copyLastValidFrame() ?: return null
        return cachedCopy to true
    }

    private fun cacheValidFrame(source: Bitmap) {
        if (source.isRecycled) return
        val copy =
            runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
        synchronized(frameCacheLock) {
            // Never manually recycle previous lastValidBitmap — let Android's native GC reclaim
            // it safely once no active analysis or crosshair capture references it.
            lastValidBitmap = copy
        }
    }

    private fun copyLastValidFrame(): Bitmap? {
        synchronized(frameCacheLock) {
            val cached = lastValidBitmap ?: return null
            if (cached.isRecycled) return null
            return runCatching { cached.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }
    }

    private fun clearLastValidFrame() {
        synchronized(frameCacheLock) {
            lastValidBitmap = null
        }
    }

    /**
     * Pulls the freshest frame from [imageReader], copies RGBA_8888 bytes into a tightly cropped
     * [Bitmap], and ALWAYS closes the [Image] inside `finally` so the ImageReader buffer queue
     * can never fill up and stall capture.
     */
    private fun acquireLatestFrameBitmap(): Bitmap? {
        val image: Image =
            synchronized(captureLock) {
                val reader = imageReader ?: return null
                try {
                    reader.acquireLatestImage()
                } catch (t: Throwable) {
                    Log.w(TAG, "ImageReader busy while acquiring latest image", t)
                    null
                }
            } ?: return null

        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer ?: return null
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            if (pixelStride <= 0 || width <= 0 || height <= 0) return null

            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + (rowPadding / pixelStride)

            val paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            paddedBitmap.copyPixelsFromBuffer(buffer)

            if (paddedWidth == width) {
                paddedBitmap
            } else {
                Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to decode frame from ImageReader", t)
            null
        } finally {
            runCatching { image.close() }
        }
    }

    private fun acquireOrRefreshWakeLock(force: Boolean) {
        val nowMs = System.currentTimeMillis()
        synchronized(wakeLockLock) {
            val existing = wakeLock
            val needsRefresh =
                force ||
                    existing == null ||
                    !existing.isHeld ||
                    (nowMs - lastWakeLockRefreshAt) >= WAKE_LOCK_REFRESH_INTERVAL_MS
            if (!needsRefresh) return

            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val lock =
                    existing
                        ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                            setReferenceCounted(false)
                        }
                lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                wakeLock = lock
                lastWakeLockRefreshAt = nowMs
            }.onFailure { err ->
                Log.w(TAG, "Failed to acquire/refresh PARTIAL_WAKE_LOCK", err)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            runCatching {
                val lock = wakeLock
                if (lock != null && lock.isHeld) {
                    lock.release()
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to release PARTIAL_WAKE_LOCK", err)
            }
            lastWakeLockRefreshAt = 0L
        }
    }

    private fun publishState(
        state: MonitorState,
        activeRulesCount: Int = ruleRepository.getEnabledRules().size,
        lastRuleName: String? = _statusInfo.value.lastRuleName,
        lastMatchedAction: String? = _statusInfo.value.lastMatchedAction,
        lastClickX: Int? = _statusInfo.value.lastClickX,
        lastClickY: Int? = _statusInfo.value.lastClickY,
        cooldownMs: Long = if (state == MonitorState.COOLDOWN) _statusInfo.value.cooldownMs else 0L,
        errorMessage: String? = null,
        heartbeatCount: Long = heartbeatCounter,
        customStatusText: String? = null,
    ) {
        val prev = _statusInfo.value
        val notificationRelevantChange =
            prev.state != state ||
                prev.activeRulesCount != activeRulesCount ||
                prev.lastRuleName != lastRuleName ||
                prev.errorMessage != errorMessage

        _monitorState.value = state
        _statusInfo.value =
            MonitorStatusInfo(
                state = state,
                activeRulesCount = activeRulesCount,
                lastRuleName = lastRuleName,
                lastMatchedAction = lastMatchedAction,
                lastClickX = lastClickX,
                lastClickY = lastClickY,
                cooldownMs = cooldownMs,
                errorMessage = errorMessage,
                heartbeatCount = heartbeatCount,
                customStatusText = customStatusText,
            )
        if (notificationRelevantChange) {
            mainHandler.post {
                if (_isRunning.value) {
                    updateNotification(state = state, isPaused = _isPaused.value)
                }
            }
        }
    }

    private fun togglePauseState() {
        if (_monitorState.value == MonitorState.CAPTURE_STOPPED) return
        val nextPaused = !_isPaused.value
        _isPaused.value = nextPaused
        if (nextPaused) {
            releaseWakeLock()
        } else {
            acquireOrRefreshWakeLock(force = true)
        }
        val nextState = if (nextPaused) MonitorState.IDLE else MonitorState.SCANNING
        publishState(nextState)
    }

    private fun updateNotification(state: MonitorState, isPaused: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(state, isPaused))
    }

    private fun createNotificationChannel() {
        val channel =
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: MonitorState, isPaused: Boolean): Notification {
        val openAppIntent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val openAppPendingIntent =
            PendingIntent.getActivity(
                this,
                REQUEST_CODE_OPEN_APP,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val stopIntent =
            Intent(this, ScreenMonitorService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent =
            PendingIntent.getService(
                this,
                REQUEST_CODE_STOP,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val activeRulesCount = ruleRepository.getEnabledRules().size
        val stateLabel =
            when {
                state == MonitorState.CAPTURE_STOPPED ->
                    getString(R.string.overlay_status_capture_stopped)
                isPaused -> getString(R.string.overlay_status_paused)
                else -> stateLabelFor(state)
            }
        val contentText =
            getString(R.string.notification_text_state, stateLabel, activeRulesCount)

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title_active))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppPendingIntent)
            .addAction(0, getString(R.string.notification_action_stop), stopPendingIntent)
            .build()
    }

    private fun stateLabelFor(state: MonitorState): String =
        when (state) {
            MonitorState.IDLE -> getString(R.string.monitor_state_idle)
            MonitorState.SCANNING -> getString(R.string.monitor_state_scanning)
            MonitorState.CLICKED -> getString(R.string.monitor_state_clicked)
            MonitorState.COOLDOWN -> getString(R.string.monitor_state_cooldown)
            MonitorState.CAPTURE_STOPPED -> getString(R.string.overlay_status_capture_stopped)
            MonitorState.ERROR -> getString(R.string.monitor_state_error)
        }

    private fun releaseCaptureSession(clearCachedFrame: Boolean = true) {
        scanJob?.cancel()
        scanJob = null
        crosshairJob?.cancel()
        crosshairJob = null
        synchronized(captureLock) {
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            runCatching { imageReader?.close() }
            imageReader = null
        }
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        if (clearCachedFrame) {
            clearLastValidFrame()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isStoppingManually = true
        releaseWakeLock()
        releaseCaptureSession(clearCachedFrame = true)
        ruleLastTriggeredAt.clear()
        lastGateTriggeredAt = 0L
        heartbeatCounter = 0L
        vlmRateLimitUntilMs = 0L
        lastUnstableLogAtMs = 0L
        lastVlmStatusHint = null
        wasVlmModeActive = false
        stabilityTracker.reset()
        vlmTriggerTracker.reset()
        overlayManager?.destroy()
        overlayManager = null
        runCatching { visionEngine?.close() }
        visionEngine = null
        serviceScope.cancel()
        _isRunning.value = false
        _isPaused.value = false
        _monitorState.value = MonitorState.IDLE
        _statusInfo.value = MonitorStatusInfo(state = MonitorState.IDLE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ScreenMonitorService"
        private const val VIRTUAL_DISPLAY_NAME = "VisionClickCapture"
        private const val WAKE_LOCK_TAG = "VisionClick:ScreenMonitorWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val WAKE_LOCK_REFRESH_INTERVAL_MS = 5L * 60L * 1000L
        private const val CAPTURE_SCALE_FACTOR = 1
        private const val IMAGE_READER_MAX_IMAGES = 3
        private const val GATE_CONFIRM_INTERVAL_MS = 120L
        private const val SCAN_LOOP_INTERVAL_MS = 200L
        private const val VLM_POLL_INTERVAL_MS = 300L
        private const val VLM_RATE_LIMIT_PAUSE_MS = 15_000L
        private const val UNSTABLE_LOG_THROTTLE_MS = 2_000L
        private const val LIVE_TIMER_INITIAL_DELAY_MS = 500L
        private const val LIVE_TIMER_TICK_MS = 250L
        private const val ERROR_RECOVERY_DELAY_MS = 500L
        private const val PAUSED_POLL_INTERVAL_MS = 350L
        private const val OVERLAY_CAPTURE_HIDE_DELAY_MS = 120L
        private const val CROSSHAIR_RETRY_DELAY_MS = 120L
        private const val OVERLAY_TAP_CLEAR_DELAY_MS = 45L

        private const val NOTIFICATION_CHANNEL_ID = "smart_clicker_monitor_channel"
        private const val NOTIFICATION_ID = 4101
        private const val REQUEST_CODE_OPEN_APP = 100
        private const val REQUEST_CODE_STOP = 101

        const val ACTION_START = "com.example.action.START_MONITOR"
        const val ACTION_STOP = "com.example.action.STOP_MONITOR"
        const val ACTION_TOGGLE_PAUSE = "com.example.action.TOGGLE_PAUSE"

        private const val EXTRA_RESULT_CODE = "extra_projection_result_code"
        private const val EXTRA_RESULT_DATA = "extra_projection_result_data"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _isPaused = MutableStateFlow(false)
        val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

        private val _monitorState = MutableStateFlow(MonitorState.IDLE)
        val stateFlow: StateFlow<MonitorState> = _monitorState.asStateFlow()
        val monitorState: StateFlow<MonitorState> = stateFlow

        private val _statusInfo = MutableStateFlow(MonitorStatusInfo())
        val statusInfo: StateFlow<MonitorStatusInfo> = _statusInfo.asStateFlow()

        fun createStartIntent(context: Context, resultCode: Int, data: Intent): Intent {
            return Intent(context, ScreenMonitorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, ScreenMonitorService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }
}
