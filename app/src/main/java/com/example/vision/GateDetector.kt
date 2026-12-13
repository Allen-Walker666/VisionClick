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

        fun defaultLeftGateRect(): RectF = RectF(0.14f, 0.34f, 0.45f, 0.53f)

        fun defaultRightGateRect(): RectF = RectF(0.55f, 0.34f, 0.86f, 0.53f)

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
 * Analyzes left and right gate regions using pearlescent 5-star Diamond detection (icy cyan +
 * white rim + lavender glow checked before Purple), strict neon HSV thresholds, 4-corner solid
 * background rejection, strict tier-rank priority (DIAMOND > ORANGE > GOLD > PURPLE), and
 * top-third golden star tie-breaking.
 */
object GateDetector {

    private const val SAMPLE_STEP_PX = 4
    const val MIN_DOMINANT_AREA_RATIO = 0.035f
    const val TOP_STAR_BAND_FRACTION = 1f / 3f
    private const val MAX_STAR_SCORE = 50f
    private const val SOLID_BACKGROUND_CORNER_LIMIT = 3

    private const val DIAMOND_COMPONENT_MIN_RATIO = 0.012f
    private const val DIAMOND_CYAN_WHITE_SUM_MIN_RATIO = 0.040f
    private const val DIAMOND_MIN_CYAN_FOR_SUM_RULE = 0.005f

    /**
     * Classifies a single ARGB pixel into its [GateTier] using high-saturation & high-brightness
     * neon thresholds so sky, ground, wood menus, and chat elements are rejected.
     */
    fun classifyTierFromHsv(hue: Float, saturation: Float, value: Float): GateTier {
        return when {
            hue in 180f..220f && saturation >= 0.55f && value >= 0.75f -> GateTier.DIAMOND
            hue in 10f..38f && saturation >= 0.70f && value >= 0.70f -> GateTier.ORANGE
            hue in 43f..62f && saturation >= 0.65f && value >= 0.75f -> GateTier.GOLD
            hue in 260f..305f && saturation >= 0.60f && value >= 0.65f -> GateTier.PURPLE
            else -> GateTier.NONE
        }
    }

    fun isIcyCyanHsv(hue: Float, saturation: Float, value: Float): Boolean =
        hue in 180f..235f && saturation in 0.18f..0.80f && value >= 0.80f

    fun isWhiteRimHsv(saturation: Float, value: Float): Boolean =
        saturation <= 0.22f && value >= 0.92f

    fun isLavenderGlowHsv(hue: Float, saturation: Float, value: Float): Boolean =
        hue in 270f..330f && saturation in 0.22f..0.75f && value >= 0.82f

    /**
     * Returns true if the HSV sample matches a bright golden star pixel in the top third of a gate.
     */
    fun isStarPixelHsv(hue: Float, saturation: Float, value: Float): Boolean {
        return hue in 35f..62f && saturation >= 0.35f && value >= 0.75f
    }

    /**
     * Evaluates both configured gate zones on [bitmap].
     *
     * Triggers ONLY when BOTH the left and right zones are recognized as valid gates
     * (`tier != GateTier.NONE`).
     *
     * Comparison order:
     * 1. Strictly compares `tier.rank` (DIAMOND > ORANGE > GOLD > PURPLE), regardless of ring
     *    thickness or pixel count.
     * 2. Uses `starScore` (bright golden pixels in the top third of the zone) ONLY as a tie-breaker
     *    when `left.tier == right.tier`.
     */
    fun analyzeGates(bitmap: Bitmap, config: GateConfig): GateDetectionResult? {
        if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return null
        val safeConfig = config.sanitized()
        val hsvBuffer = FloatArray(3)

        val leftAnalysis = analyzeZone(bitmap, safeConfig.leftGateRect, hsvBuffer) ?: return null
        if (leftAnalysis.tier == GateTier.NONE) return null

        val rightAnalysis = analyzeZone(bitmap, safeConfig.rightGateRect, hsvBuffer) ?: return null
        if (rightAnalysis.tier == GateTier.NONE) return null

        val winnerIsLeft =
            when {
                leftAnalysis.tier.rank != rightAnalysis.tier.rank ->
                    leftAnalysis.tier.rank > rightAnalysis.tier.rank
                else ->
                    leftAnalysis.starScore >= rightAnalysis.starScore
            }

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
     * Checks pearlescent [GateTier.DIAMOND] (icy cyan + white rim + lavender glow) BEFORE
     * [GateTier.PURPLE] so 5-star pearlescent gates are never misclassified as purple.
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

        var icyCyanCount = 0
        var whiteRimCount = 0
        var lavenderGlowCount = 0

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

                if (isIcyCyanHsv(hue, sat, value)) icyCyanCount++
                if (isWhiteRimHsv(sat, value)) whiteRimCount++
                if (isLavenderGlowHsv(hue, sat, value)) lavenderGlowCount++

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

        val totalF = totalSamples.toFloat()
        val icyCyanRatio = icyCyanCount / totalF
        val whiteRimRatio = whiteRimCount / totalF
        val lavenderGlowRatio = lavenderGlowCount / totalF

        val isPearlescentDiamond =
            (icyCyanRatio >= DIAMOND_COMPONENT_MIN_RATIO &&
                (whiteRimRatio >= DIAMOND_COMPONENT_MIN_RATIO ||
                    lavenderGlowRatio >= DIAMOND_COMPONENT_MIN_RATIO)) ||
                (icyCyanRatio >= DIAMOND_MIN_CYAN_FOR_SUM_RULE &&
                    (icyCyanRatio + whiteRimRatio) >= DIAMOND_CYAN_WHITE_SUM_MIN_RATIO)

        var resolvedTier = GateTier.NONE
        var dominantRatio = 0f

        // Check pearlescent DIAMOND first (strictly before PURPLE) so 5-star cyan/white/lavender
        // rings are never downgraded to Purple.
        if (isPearlescentDiamond) {
            val solidDiamondCorners = hasSolidDiamondCorners(pixels, zoneW, zoneH, hsvBuffer)
            if (!solidDiamondCorners) {
                resolvedTier = GateTier.DIAMOND
                dominantRatio = (icyCyanRatio + whiteRimRatio + lavenderGlowRatio).coerceAtMost(1f)
            }
        }

        if (resolvedTier == GateTier.NONE) {
            // Standard neon ring evaluation for DIAMOND, ORANGE, GOLD, PURPLE.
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

            dominantRatio = bestCount / totalF
            val passesAreaThreshold = dominantRatio >= MIN_DOMINANT_AREA_RATIO
            val isSolidBackgroundFill =
                passesAreaThreshold &&
                    bestTier != GateTier.NONE &&
                    hasSolidColorCorners(pixels, zoneW, zoneH, bestTier, hsvBuffer)

            if (passesAreaThreshold && !isSolidBackgroundFill) {
                resolvedTier = bestTier
            }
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

    private fun extractCornerPixels(pixels: IntArray, zoneW: Int, zoneH: Int): IntArray {
        val insetX = (zoneW * 0.03f).toInt().coerceIn(0, 2).coerceAtMost((zoneW - 1) / 2)
        val insetY = (zoneH * 0.03f).toInt().coerceIn(0, 2).coerceAtMost((zoneH - 1) / 2)
        val rightX = (zoneW - 1 - insetX).coerceAtLeast(0)
        val bottomY = (zoneH - 1 - insetY).coerceAtLeast(0)
        return intArrayOf(
            pixels[insetY * zoneW + insetX],
            pixels[insetY * zoneW + rightX],
            pixels[bottomY * zoneW + insetX],
            pixels[bottomY * zoneW + rightX],
        )
    }

    private fun hasSolidColorCorners(
        pixels: IntArray,
        zoneW: Int,
        zoneH: Int,
        candidateTier: GateTier,
        hsvBuffer: FloatArray,
    ): Boolean {
        val cornerPixels = extractCornerPixels(pixels, zoneW, zoneH)
        var matchingCorners = 0
        for (pixel in cornerPixels) {
            Color.colorToHSV(pixel, hsvBuffer)
            if (classifyTierFromHsv(hsvBuffer[0], hsvBuffer[1], hsvBuffer[2]) == candidateTier) {
                matchingCorners++
            }
        }
        return matchingCorners >= SOLID_BACKGROUND_CORNER_LIMIT
    }

    private fun hasSolidDiamondCorners(
        pixels: IntArray,
        zoneW: Int,
        zoneH: Int,
        hsvBuffer: FloatArray,
    ): Boolean {
        val cornerPixels = extractCornerPixels(pixels, zoneW, zoneH)
        var matchingCorners = 0
        for (pixel in cornerPixels) {
            Color.colorToHSV(pixel, hsvBuffer)
            val hue = hsvBuffer[0]
            val sat = hsvBuffer[1]
            val value = hsvBuffer[2]
            if (
                isIcyCyanHsv(hue, sat, value) ||
                    isWhiteRimHsv(sat, value) ||
                    isLavenderGlowHsv(hue, sat, value) ||
                    classifyTierFromHsv(hue, sat, value) == GateTier.DIAMOND
            ) {
                matchingCorners++
            }
        }
        return matchingCorners >= SOLID_BACKGROUND_CORNER_LIMIT
    }
}
