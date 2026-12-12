package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.vision.RecognizedTextRegion
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine

data class ClickGestureTelemetry(
    val x: Int,
    val y: Int,
    val durationMs: Long,
    val completed: Boolean,
    val timestampMs: Long,
)

/**
 * AccessibilityService responsible for dispatching natural, randomized touch gestures
 * without requiring root privileges, and reading exact native/Cyrillic UI text bounds
 * from the active window hierarchy when available.
 */
class SmartClickAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        Log.i(TAG, "SmartClickAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Window events are available for future rule context optimizations.
    }

    override fun onInterrupt() {
        Log.w(TAG, "SmartClickAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
    }

    /**
     * Collects visible text and content descriptions with exact screen coordinates from the
     * active window hierarchy. Provides lossless Cyrillic & Latin text detection for native UIs
     * alongside ML Kit OCR for rendered game canvases.
     */
    fun extractWindowTextRegions(): List<RecognizedTextRegion> {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return emptyList()
        val regions = ArrayList<RecognizedTextRegion>()
        val ownPackage = packageName
        try {
            if (root.packageName?.toString() == ownPackage) {
                return emptyList()
            }
            collectNodeTexts(node = root, out = regions, depth = 0)
        } catch (ex: Exception) {
            Log.w(TAG, "Failed to traverse active window accessibility tree", ex)
        }
        return regions
    }

    private fun collectNodeTexts(
        node: AccessibilityNodeInfo,
        out: MutableList<RecognizedTextRegion>,
        depth: Int,
    ) {
        if (depth > MAX_TREE_DEPTH || out.size >= MAX_COLLECTED_NODES) return

        val label =
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }

        if (label != null && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                out.add(
                    RecognizedTextRegion(
                        text = label,
                        left = rect.left,
                        top = rect.top,
                        right = rect.right,
                        bottom = rect.bottom,
                        isLine = true,
                    )
                )
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            collectNodeTexts(child, out, depth + 1)
        }
    }

    /**
     * Performs a tap gesture via [dispatchGesture] with random coordinate jitter in
     * [-randomizePx..+randomizePx] and random press duration in [40..90] ms.
     *
     * @return true if the gesture request was accepted by the Android Accessibility framework.
     */
    fun performSmartClick(
        x: Float,
        y: Float,
        randomizePx: Int = DEFAULT_RANDOMIZE_PX,
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val safeRadius = randomizePx.coerceAtLeast(0)
        val jitterX = if (safeRadius > 0) Random.nextInt(-safeRadius, safeRadius + 1) else 0
        val jitterY = if (safeRadius > 0) Random.nextInt(-safeRadius, safeRadius + 1) else 0

        val metrics = resources.displayMetrics
        val maxX = (metrics.widthPixels - 1).coerceAtLeast(1).toFloat()
        val maxY = (metrics.heightPixels - 1).coerceAtLeast(1).toFloat()

        val targetX = (x + jitterX).coerceIn(1f, maxX)
        val targetY = (y + jitterY).coerceIn(1f, maxY)
        val durationMs = Random.nextLong(MIN_PRESS_DURATION_MS, MAX_PRESS_DURATION_MS + 1)

        val tapPath = Path().apply { moveTo(targetX, targetY) }
        val stroke = GestureDescription.StrokeDescription(tapPath, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val callback =
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    _lastGesture.value =
                        ClickGestureTelemetry(
                            x = targetX.toInt(),
                            y = targetY.toInt(),
                            durationMs = durationMs,
                            completed = true,
                            timestampMs = System.currentTimeMillis(),
                        )
                    onResult?.invoke(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    _lastGesture.value =
                        ClickGestureTelemetry(
                            x = targetX.toInt(),
                            y = targetY.toInt(),
                            durationMs = durationMs,
                            completed = false,
                            timestampMs = System.currentTimeMillis(),
                        )
                    onResult?.invoke(false)
                }
            }

        val dispatched = dispatchGesture(gesture, callback, null)
        if (!dispatched) {
            Log.w(TAG, "dispatchGesture rejected at ($targetX, $targetY)")
            onResult?.invoke(false)
        }
        return dispatched
    }

    /**
     * Coroutine-friendly wrapper around [performSmartClick] that awaits gesture completion.
     */
    suspend fun performSmartClickAsync(
        x: Float,
        y: Float,
        randomizePx: Int = DEFAULT_RANDOMIZE_PX,
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val dispatched =
            performSmartClick(x, y, randomizePx) { completed ->
                if (continuation.isActive) {
                    continuation.resume(completed)
                }
            }
        if (!dispatched && continuation.isActive) {
            continuation.resume(false)
        }
    }

    companion object {
        private const val TAG = "SmartClickA11y"
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_COLLECTED_NODES = 120
        const val DEFAULT_RANDOMIZE_PX = 6
        const val MIN_PRESS_DURATION_MS = 40L
        const val MAX_PRESS_DURATION_MS = 90L

        @Volatile
        var instance: SmartClickAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _lastGesture = MutableStateFlow<ClickGestureTelemetry?>(null)
        val lastGesture: StateFlow<ClickGestureTelemetry?> = _lastGesture.asStateFlow()
    }
}
