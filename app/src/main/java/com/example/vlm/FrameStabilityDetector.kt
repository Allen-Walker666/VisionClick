package com.example.vlm

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * Decision produced by [VlmTriggerTracker] on each 300 ms VLM scan poll.
 */
enum class VlmTriggerDecision {
    /** Two yellow gate arrows ▼ detected in central band — dispatch immediately without waiting! */
    SEND_INSTANT_ARROWS,

    /** Screen is changing actively (e.g. battle animations) — skip API request. */
    SKIP_COMBAT,

    /** First stable frame detected; waiting for second consecutive stable check. */
    WAIT_STABILIZING,

    /** Screen is stable and minimum cooldown elapsed — send screenshot to VLM now. */
    SEND_STABILIZED,

    /** Screen remained unchanged after last action — send safety/WAIT retry. */
    SEND_SAFETY_RETRY,

    /** Waiting for either minimum interval (2500 ms) or safety retry timeout (5000 ms). */
    WAIT_COOLDOWN,
}

/**
 * Lightweight 32x64 grid pixel-diff calculator, instant yellow gate-arrow ▼ pre-detector,
 * chat-band exclusion mask (Y 53%..61%), and smart anti-spam VLM request scheduler.
 */
class VlmTriggerTracker(
    private val stableDiffThreshold: Float = STABLE_DIFF_THRESHOLD,
    private val requiredStableChecks: Int = REQUIRED_STABLE_CHECKS,
    private val minRequestIntervalMs: Long = MIN_REQUEST_INTERVAL_MS,
    private val safetyRetryIntervalMs: Long = STATIC_SAFETY_RETRY_MS,
    private val waitStaticRetryIntervalMs: Long = WAIT_STATIC_RETRY_MS,
    private val arrowRetriggerCooldownMs: Long = ARROW_RETRIGGER_COOLDOWN_MS,
) {
    private var previousGrid: IntArray? = null
    private var consecutiveStableChecks: Int = 0
    private var lastRequestAtMs: Long = 0L
    private var lastActionAtMs: Long = 0L
    private var lastArrowRequestAtMs: Long = 0L
    private var arrowsPreviouslyVisible: Boolean = false
    private var screenChangedSinceLastRequest: Boolean = true
    private var lastResultWasWait: Boolean = false

    fun reset() {
        previousGrid = null
        consecutiveStableChecks = 0
        arrowsPreviouslyVisible = false
        screenChangedSinceLastRequest = true
        lastResultWasWait = false
    }

    /**
     * Evaluates a newly captured [bitmap] at timestamp [nowMs]:
     * 1) Checks the central gate-arrow band (Y 28%..42%, X 15%..85%) for >= 25 bright yellow ▼
     *    pixels on both left and right halves -> returns [VlmTriggerDecision.SEND_INSTANT_ARROWS]
     *    immediately without waiting for the 8000 ms background combat interval or 2-frame
     *    stabilization.
     * 2) Otherwise evaluates stability over the 32x64 grid excluding the chat band (Y 53%..61%)
     *    using a 6.0% difference threshold and an 8000 ms minimum background interval to preserve
     *    free API quota during combat.
     */
    fun evaluateBitmap(bitmap: Bitmap, nowMs: Long): Pair<VlmTriggerDecision, Float> {
        val currentGrid = sampleFrameGrid(bitmap)
        val prev = previousGrid
        previousGrid = currentGrid

        if (detectYellowGateArrows(bitmap)) {
            val isFreshArrowAppearance = !arrowsPreviouslyVisible
            arrowsPreviouslyVisible = true
            val elapsedSinceArrowRequest =
                if (lastArrowRequestAtMs == 0L) Long.MAX_VALUE else (nowMs - lastArrowRequestAtMs)
            return if (isFreshArrowAppearance || elapsedSinceArrowRequest >= arrowRetriggerCooldownMs) {
                VlmTriggerDecision.SEND_INSTANT_ARROWS to 0f
            } else {
                VlmTriggerDecision.WAIT_COOLDOWN to 0f
            }
        }

        arrowsPreviouslyVisible = false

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

    fun markRequestCompleted(
        nowMs: Long,
        wasWaitResponse: Boolean = false,
        wasArrowTrigger: Boolean = false,
    ) {
        lastRequestAtMs = nowMs
        lastActionAtMs = nowMs
        if (wasArrowTrigger) {
            lastArrowRequestAtMs = nowMs
        }
        screenChangedSinceLastRequest = false
        lastResultWasWait = wasWaitResponse
    }

    companion object {
        const val GRID_COLS = 32
        const val GRID_ROWS = 64
        const val STABLE_DIFF_THRESHOLD = 0.060f
        const val REQUIRED_STABLE_CHECKS = 2
        const val MIN_REQUEST_INTERVAL_MS = 8_000L
        const val WAIT_STATIC_RETRY_MS = 8_000L
        const val STATIC_SAFETY_RETRY_MS = 8_000L
        const val ARROW_RETRIGGER_COOLDOWN_MS = 2_000L

        // Excluded chat banner vertical range (Y 53%..61%)
        const val CHAT_BAND_TOP_FRACTION = 0.53f
        const val CHAT_BAND_BOTTOM_FRACTION = 0.61f

        // Symmetric yellow gate-arrow ▼ zones: Y 30%..38%, Left X 18%..40%, Right X 60%..82%
        const val ARROW_BAND_TOP_FRACTION = 0.30f
        const val ARROW_BAND_BOTTOM_FRACTION = 0.38f
        const val ARROW_LEFT_MIN_X_FRACTION = 0.18f
        const val ARROW_LEFT_MAX_X_FRACTION = 0.40f
        const val ARROW_RIGHT_MIN_X_FRACTION = 0.60f
        const val ARROW_RIGHT_MAX_X_FRACTION = 0.82f
        const val ARROW_HUE_MIN = 42f
        const val ARROW_HUE_MAX = 60f
        const val ARROW_SAT_MIN = 0.70f
        const val ARROW_VAL_MIN = 0.82f
        const val ARROW_MIN_PIXELS_PER_ZONE = 12
        const val ARROW_MAX_PIXELS_PER_ZONE = 90

        /**
         * Scans two symmetric central gate-arrow zones (`Y 30%..38%`, left `X 18%..40%` and right
         * `X 60%..82%`) for bright yellow ▼ pixels (`Hue 42..60`, `Sat >= 0.70`, `Val >= 0.82`).
         *
         * Returns `true` ONLY when BOTH left and right zones each contain between `12` and `90`
         * qualifying pixels — rejecting large yellow backgrounds or combat VFX (> 90 px).
         */
        fun detectYellowGateArrows(bitmap: Bitmap): Boolean {
            val width = bitmap.width
            val height = bitmap.height
            if (width < 20 || height < 20) return false

            val topY = (height * ARROW_BAND_TOP_FRACTION).toInt().coerceIn(0, height - 1)
            val bottomY = (height * ARROW_BAND_BOTTOM_FRACTION).toInt().coerceIn(topY + 1, height)

            val leftStartX = (width * ARROW_LEFT_MIN_X_FRACTION).toInt().coerceIn(0, width - 1)
            val leftEndX = (width * ARROW_LEFT_MAX_X_FRACTION).toInt().coerceIn(leftStartX + 1, width)
            val rightStartX = (width * ARROW_RIGHT_MIN_X_FRACTION).toInt().coerceIn(0, width - 1)
            val rightEndX = (width * ARROW_RIGHT_MAX_X_FRACTION).toInt().coerceIn(rightStartX + 1, width)

            val leftW = leftEndX - leftStartX
            val rightW = rightEndX - rightStartX
            if (leftW <= 0 || rightW <= 0) return false

            val leftRow = IntArray(leftW)
            val rightRow = IntArray(rightW)
            val hsv = FloatArray(3)
            var leftYellowCount = 0
            var rightYellowCount = 0

            for (y in topY until bottomY) {
                bitmap.getPixels(leftRow, 0, leftW, leftStartX, y, leftW, 1)
                for (i in 0 until leftW) {
                    if (isQualifyingYellowArrowPixel(leftRow[i], hsv)) {
                        leftYellowCount++
                        if (leftYellowCount > ARROW_MAX_PIXELS_PER_ZONE) return false
                    }
                }

                bitmap.getPixels(rightRow, 0, rightW, rightStartX, y, rightW, 1)
                for (i in 0 until rightW) {
                    if (isQualifyingYellowArrowPixel(rightRow[i], hsv)) {
                        rightYellowCount++
                        if (rightYellowCount > ARROW_MAX_PIXELS_PER_ZONE) return false
                    }
                }
            }

            return leftYellowCount in ARROW_MIN_PIXELS_PER_ZONE..ARROW_MAX_PIXELS_PER_ZONE &&
                rightYellowCount in ARROW_MIN_PIXELS_PER_ZONE..ARROW_MAX_PIXELS_PER_ZONE
        }

        private fun isQualifyingYellowArrowPixel(px: Int, hsv: FloatArray): Boolean {
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            // Fast mathematical pre-filter for Val >= 0.82, Sat >= 0.70, Hue 42..60
            if (r < 209 || g < 140 || b > 77) return false
            Color.RGBToHSV(r, g, b, hsv)
            return hsv[0] in ARROW_HUE_MIN..ARROW_HUE_MAX &&
                hsv[1] >= ARROW_SAT_MIN &&
                hsv[2] >= ARROW_VAL_MIN
        }

        /**
         * Samples a [GRID_COLS] x [GRID_ROWS] (32x64) RGB pixel grid from [bitmap],
         * excluding the chat banner rows (Y 53%..61%) so chat updates never break stability.
         */
        fun sampleFrameGrid(bitmap: Bitmap): IntArray {
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0) return IntArray(0)

            val includedRows = ArrayList<Int>(GRID_ROWS)
            for (gy in 0 until GRID_ROWS) {
                val relY = (gy + 0.5f) / GRID_ROWS
                if (relY in CHAT_BAND_TOP_FRACTION..CHAT_BAND_BOTTOM_FRACTION) continue
                includedRows.add(gy)
            }

            val grid = IntArray(GRID_COLS * includedRows.size)
            val rowPixels = IntArray(width)
            includedRows.forEachIndexed { rowIdx, gy ->
                val sy = (((gy + 0.5f) / GRID_ROWS) * height).toInt().coerceIn(0, height - 1)
                bitmap.getPixels(rowPixels, 0, width, 0, sy, width, 1)
                val rowOffset = rowIdx * GRID_COLS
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
