package com.example.vision

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF

/**
 * Gate rarity tiers ordered strictly by ascending priority.
 */
enum class GateTier(
    val rank: Int,
    val displayName: String,
) {
    NONE(rank = 0, displayName = "Нет"),
    PURPLE(rank = 1, displayName = "Фиолетовые"),
    GOLD(rank = 2, displayName = "Золотые"),
    ORANGE(rank = 3, displayName = "Оранжевые"),
    DIAMOND(rank = 4, displayName = "Бриллиантовые"),
}

/**
 * Relative-coordinate (0.0f..1.0f) configuration for automatic dual-gate detection and selection.
 */
data class GateConfig(
    val isEnabled: Boolean = true,
    val leftGateRect: RectF = defaultLeftGateRect(),
    val rightGateRect: RectF = defaultRightGateRect(),
    val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    fun sanitized(): GateConfig =
        GateConfig(
            isEnabled = isEnabled,
            leftGateRect = sanitizeNormalizedRect(leftGateRect, defaultLeftGateRect()),
            rightGateRect = sanitizeNormalizedRect(rightGateRect, defaultRightGateRect()),
            cooldownMs = cooldownMs.coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS),
        )

    companion object {
        const val DEFAULT_COOLDOWN_MS = 3500L
        const val MIN_COOLDOWN_MS = 500L
        const val MAX_COOLDOWN_MS = 30_000L
        const val MIN_NORMALIZED_EXTENT = 0.05f

        fun defaultLeftGateRect(): RectF = RectF(0.12f, 0.30f, 0.46f, 0.65f)

        fun defaultRightGateRect(): RectF = RectF(0.54f, 0.30f, 0.88f, 0.65f)

        fun sanitizeNormalizedRect(rect: RectF, fallback: RectF): RectF {
            if (
                !rect.left.isFinite() ||
                    !rect.top.isFinite() ||
                    !rect.right.isFinite() ||
                    !rect.bottom.isFinite()
            ) {
                return RectF(fallback)
            }
            val left = rect.left.coerceIn(0f, 1f - MIN_NORMALIZED_EXTENT)
            val top = rect.top.coerceIn(0f, 1f - MIN_NORMALIZED_EXTENT)
            val right = rect.right.coerceIn(left + MIN_NORMALIZED_EXTENT, 1f)
            val bottom = rect.bottom.coerceIn(top + MIN_NORMALIZED_EXTENT, 1f)
            return RectF(left, top, right, bottom)
        }
    }
}

/**
 * Detailed analysis metrics for a single gate zone.
 */
data class GateZoneAnalysis(
    val tier: GateTier,
    val dominantRatio: Float,
    val starScore: Float,
    val totalScore: Float,
    val centerX: Float,
    val centerY: Float,
)

/**
 * Output of [GateDetector.analyzeGates] when BOTH left and right zones contain valid gates.
 */
data class GateDetectionResult(
    val centerX: Float,
    val centerY: Float,
    val winnerIsLeft: Boolean,
    val winner: GateZoneAnalysis,
    val loser: GateZoneAnalysis,
    val left: GateZoneAnalysis,
    val right: GateZoneAnalysis,
    val comparisonSummary: String,
    val comparisonLog: String,
)

/**
 * Analyzes left and right gate regions using HSV color classification and top-25% star brightness
 * scoring to automatically choose the highest-priority gate.
 */
object GateDetector {

    private const val SAMPLE_STEP_PX = 4
    private const val MIN_DOMINANT_AREA_RATIO = 0.08f
    private const val TOP_STAR_BAND_FRACTION = 0.25f
    private const val MAX_STAR_SCORE = 50f

    /**
     * Classifies a single ARGB pixel into its [GateTier] based on HSV thresholds.
     */
    fun classifyTierFromHsv(hue: Float, saturation: Float, value: Float): GateTier {
        return when {
            hue in 175f..225f && saturation >= 0.28f && value >= 0.55f -> GateTier.DIAMOND
            hue in 8f..37f && saturation >= 0.50f && value >= 0.45f -> GateTier.ORANGE
            hue in 38f..58f && saturation >= 0.45f && value >= 0.50f -> GateTier.GOLD
            hue in 255f..315f && saturation >= 0.30f && value >= 0.25f -> GateTier.PURPLE
            else -> GateTier.NONE
        }
    }

    /**
     * Returns true if the HSV sample matches a bright golden star pixel in the top 25% of a gate.
     */
    fun isStarPixelHsv(hue: Float, saturation: Float, value: Float): Boolean {
        return hue in 35f..62f && saturation >= 0.35f && value >= 0.75f
    }

    /**
     * Evaluates both configured gate zones on [bitmap].
     *
     * Triggers ONLY when BOTH the left and right zones are recognized as valid gates
     * (`tier != GateTier.NONE`). Returns the center coordinates of the zone with the higher
     * `totalScore = tier.rank * 100f + starScore` along with a human-readable comparison log.
     */
    fun analyzeGates(bitmap: Bitmap, config: GateConfig): GateDetectionResult? {
        if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return null
        val safeConfig = config.sanitized()
        val hsvBuffer = FloatArray(3)

        val leftAnalysis = analyzeZone(bitmap, safeConfig.leftGateRect, hsvBuffer) ?: return null
        if (leftAnalysis.tier == GateTier.NONE) return null

        val rightAnalysis = analyzeZone(bitmap, safeConfig.rightGateRect, hsvBuffer) ?: return null
        if (rightAnalysis.tier == GateTier.NONE) return null

        val winnerIsLeft = leftAnalysis.totalScore >= rightAnalysis.totalScore
        val winner = if (winnerIsLeft) leftAnalysis else rightAnalysis
        val loser = if (winnerIsLeft) rightAnalysis else leftAnalysis

        val comparisonSummary =
            if (winner.tier != loser.tier) {
                "${winner.tier.displayName} > ${loser.tier.displayName}"
            } else {
                val sideTag = if (winnerIsLeft) "Л" else "П"
                "${winner.tier.displayName} ★($sideTag)"
            }

        return GateDetectionResult(
            centerX = winner.centerX,
            centerY = winner.centerY,
            winnerIsLeft = winnerIsLeft,
            winner = winner,
            loser = loser,
            left = leftAnalysis,
            right = rightAnalysis,
            comparisonSummary = comparisonSummary,
            comparisonLog = "Врата: $comparisonSummary",
        )
    }

    /**
     * Analyzes a single normalized [zoneRect] on [bitmap] with a 4-pixel sampling stride.
     */
    fun analyzeZone(
        bitmap: Bitmap,
        zoneRect: RectF,
        hsvBuffer: FloatArray = FloatArray(3),
    ): GateZoneAnalysis? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null

        val leftPx = (zoneRect.left * width).toInt().coerceIn(0, width - 1)
        val topPx = (zoneRect.top * height).toInt().coerceIn(0, height - 1)
        val rightPx = (zoneRect.right * width).toInt().coerceIn(leftPx + 1, width)
        val bottomPx = (zoneRect.bottom * height).toInt().coerceIn(topPx + 1, height)

        val zoneW = rightPx - leftPx
        val zoneH = bottomPx - topPx
        if (zoneW <= 0 || zoneH <= 0) return null

        val pixels = IntArray(zoneW * zoneH)
        bitmap.getPixels(pixels, 0, zoneW, leftPx, topPx, zoneW, zoneH)

        var purpleCount = 0
        var goldCount = 0
        var orangeCount = 0
        var diamondCount = 0
        var totalSamples = 0

        val starBandHeight = (zoneH * TOP_STAR_BAND_FRACTION).toInt().coerceAtLeast(1)
        var topBandSamples = 0
        var starPixelCount = 0

        var y = 0
        while (y < zoneH) {
            val rowOffset = y * zoneW
            val inStarBand = y < starBandHeight
            var x = 0
            while (x < zoneW) {
                val pixel = pixels[rowOffset + x]
                Color.colorToHSV(pixel, hsvBuffer)
                val hue = hsvBuffer[0]
                val sat = hsvBuffer[1]
                val value = hsvBuffer[2]

                when (classifyTierFromHsv(hue, sat, value)) {
                    GateTier.PURPLE -> purpleCount++
                    GateTier.GOLD -> goldCount++
                    GateTier.ORANGE -> orangeCount++
                    GateTier.DIAMOND -> diamondCount++
                    GateTier.NONE -> Unit
                }

                if (inStarBand) {
                    topBandSamples++
                    if (isStarPixelHsv(hue, sat, value)) {
                        starPixelCount++
                    }
                }

                totalSamples++
                x += SAMPLE_STEP_PX
            }
            y += SAMPLE_STEP_PX
        }

        if (totalSamples == 0) return null

        // Pick dominant tier (tie-breaks favor higher priority tier).
        var bestTier = GateTier.NONE
        var bestCount = 0

        fun consider(tier: GateTier, count: Int) {
            if (count > bestCount || (count == bestCount && count > 0 && tier.rank > bestTier.rank)) {
                bestCount = count
                bestTier = tier
            }
        }

        consider(GateTier.PURPLE, purpleCount)
        consider(GateTier.GOLD, goldCount)
        consider(GateTier.ORANGE, orangeCount)
        consider(GateTier.DIAMOND, diamondCount)

        val dominantRatio = bestCount.toFloat() / totalSamples.toFloat()
        val resolvedTier =
            if (dominantRatio >= MIN_DOMINANT_AREA_RATIO) {
                bestTier
            } else {
                GateTier.NONE
            }

        val starRatio =
            if (topBandSamples > 0) {
                starPixelCount.toFloat() / topBandSamples.toFloat()
            } else {
                0f
            }
        val starScore = (starRatio * MAX_STAR_SCORE).coerceIn(0f, MAX_STAR_SCORE)
        val totalScore =
            if (resolvedTier == GateTier.NONE) {
                0f
            } else {
                resolvedTier.rank * 100f + starScore
            }

        return GateZoneAnalysis(
            tier = resolvedTier,
            dominantRatio = dominantRatio,
            starScore = starScore,
            totalScore = totalScore,
            centerX = (leftPx + rightPx) * 0.5f,
            centerY = (topPx + bottomPx) * 0.5f,
        )
    }
}
