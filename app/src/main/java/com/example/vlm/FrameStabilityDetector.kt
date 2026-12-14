package com.example.vlm

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * Decision produced by [VlmTriggerTracker] on each 300 ms VLM scan poll.
 */
enum class VlmTriggerDecision {
    /** Screen is changing actively (e.g. battle animations) — skip API request. */
    SKIP_COMBAT,

    /** First stable frame detected; waiting for second consecutive stable check. */
    WAIT_STABILIZING,

    /** Screen is stable and minimum cooldown elapsed — send screenshot to VLM now. */
    SEND_STABILIZED,

    /** Screen remained unchanged for > 5000 ms after last action — send safety retry. */
    SEND_SAFETY_RETRY,

    /** Waiting for either minimum interval (2500 ms) or safety retry timeout (5000 ms). */
    WAIT_COOLDOWN,
}

/**
 * Lightweight 32x64 grid pixel-diff calculator and smart anti-spam VLM request scheduler.
 *
 * Sends frames only when:
 *  a) screen stabilized (diff < 3.5% for 2 consecutive checks) AND >= 2500 ms passed since last request;
 *  b) OR screen stayed unchanged for >= 5000 ms after the last action (safety retry if a click was dropped).
 */
class VlmTriggerTracker(
    private val stableDiffThreshold: Float = STABLE_DIFF_THRESHOLD,
    private val requiredStableChecks: Int = REQUIRED_STABLE_CHECKS,
    private val minRequestIntervalMs: Long = MIN_REQUEST_INTERVAL_MS,
    private val safetyRetryIntervalMs: Long = STATIC_SAFETY_RETRY_MS,
    private val waitStaticRetryIntervalMs: Long = WAIT_STATIC_RETRY_MS,
) {
    private var previousGrid: IntArray? = null
    private var consecutiveStableChecks: Int = 0
    private var lastRequestAtMs: Long = 0L
    private var lastActionAtMs: Long = 0L
    private var screenChangedSinceLastRequest: Boolean = true
    private var lastResultWasWait: Boolean = false

    fun reset() {
        previousGrid = null
        consecutiveStableChecks = 0
        screenChangedSinceLastRequest = true
        lastResultWasWait = false
    }

    /**
     * Evaluates a newly captured [bitmap] at timestamp [nowMs] and returns whether a VLM request
     * should be dispatched along with the computed grid pixel diff ratio (`0f..1f`).
     */
    fun evaluateBitmap(bitmap: Bitmap, nowMs: Long): Pair<VlmTriggerDecision, Float> {
        val currentGrid = sampleFrameGrid(bitmap)
        val prev = previousGrid
        previousGrid = currentGrid

        if (prev == null || prev.size != currentGrid.size) {
            consecutiveStableChecks = 0
            return VlmTriggerDecision.WAIT_STABILIZING to 1f
        }

        val diffRatio = computeGridDiffRatio(prev, currentGrid)
        val decision = evaluateDiff(diffRatio, nowMs)
        return decision to diffRatio
    }

    internal fun evaluateDiff(diffRatio: Float, nowMs: Long): VlmTriggerDecision {
        if (diffRatio >= stableDiffThreshold) {
            consecutiveStableChecks = 0
            screenChangedSinceLastRequest = true
            return VlmTriggerDecision.SKIP_COMBAT
        }

        consecutiveStableChecks++
        if (consecutiveStableChecks < requiredStableChecks) {
            return VlmTriggerDecision.WAIT_STABILIZING
        }

        val elapsedSinceRequest =
            if (lastRequestAtMs == 0L) Long.MAX_VALUE else (nowMs - lastRequestAtMs)
        if (screenChangedSinceLastRequest && elapsedSinceRequest >= minRequestIntervalMs) {
            return VlmTriggerDecision.SEND_STABILIZED
        }

        val elapsedSinceAction =
            if (lastActionAtMs == 0L) Long.MAX_VALUE else (nowMs - lastActionAtMs)
        val requiredStaticInterval =
            if (lastResultWasWait) waitStaticRetryIntervalMs else safetyRetryIntervalMs
        if (
            !screenChangedSinceLastRequest &&
                elapsedSinceAction >= requiredStaticInterval &&
                elapsedSinceRequest >= minRequestIntervalMs
        ) {
            return VlmTriggerDecision.SEND_SAFETY_RETRY
        }

        return VlmTriggerDecision.WAIT_COOLDOWN
    }

    fun markRequestCompleted(nowMs: Long, wasWaitResponse: Boolean = false) {
        lastRequestAtMs = nowMs
        lastActionAtMs = nowMs
        screenChangedSinceLastRequest = false
        lastResultWasWait = wasWaitResponse
    }

    companion object {
        const val GRID_COLS = 32
        const val GRID_ROWS = 64
        const val STABLE_DIFF_THRESHOLD = 0.035f
        const val REQUIRED_STABLE_CHECKS = 2
        const val MIN_REQUEST_INTERVAL_MS = 2_500L
        const val WAIT_STATIC_RETRY_MS = 2_500L
        const val STATIC_SAFETY_RETRY_MS = 5_000L

        /**
         * Samples a [GRID_COLS] x [GRID_ROWS] (32x64) RGB pixel grid from [bitmap] in < 1 ms.
         */
        fun sampleFrameGrid(bitmap: Bitmap): IntArray {
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0) return IntArray(0)

            val grid = IntArray(GRID_COLS * GRID_ROWS)
            val rowPixels = IntArray(width)
            for (gy in 0 until GRID_ROWS) {
                val sy = (((gy + 0.5f) / GRID_ROWS) * height).toInt().coerceIn(0, height - 1)
                bitmap.getPixels(rowPixels, 0, width, 0, sy, width, 1)
                val rowOffset = gy * GRID_COLS
                for (gx in 0 until GRID_COLS) {
                    val sx = (((gx + 0.5f) / GRID_COLS) * width).toInt().coerceIn(0, width - 1)
                    grid[rowOffset + gx] = rowPixels[sx]
                }
            }
            return grid
        }

        /**
         * Computes mean normalized RGB difference in `0f..1f` between two equal-sized grids.
         */
        fun computeGridDiffRatio(prev: IntArray, curr: IntArray): Float {
            if (prev.isEmpty() || prev.size != curr.size) return 1f
            var totalChannelDelta = 0L
            for (i in prev.indices) {
                val p1 = prev[i]
                val p2 = curr[i]
                if (p1 == p2) continue
                totalChannelDelta += abs(Color.red(p1) - Color.red(p2))
                totalChannelDelta += abs(Color.green(p1) - Color.green(p2))
                totalChannelDelta += abs(Color.blue(p1) - Color.blue(p2))
            }
            val maxPossibleDelta = prev.size.toDouble() * 3.0 * 255.0
            return (totalChannelDelta.toDouble() / maxPossibleDelta).toFloat().coerceIn(0f, 1f)
        }
    }
}
