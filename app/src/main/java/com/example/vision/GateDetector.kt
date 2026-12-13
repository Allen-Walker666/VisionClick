package com.example.vision

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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
    val diamondCount: Int = 0,
    val meanHue: Float = -1f,
    val meanRG: Float = 0f,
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
 * Analyzes left and right gate regions using:
 * 1) Pearlescent 5-star Diamond detection (icy cyan + white rim / lavender glow checked FIRST),
 * 2) Weighted mean hue & mean (R - G) channel difference across all bright saturated ring pixels
 *    (Val >= 0.70, Sat >= 0.52, area >= 2.5% of zone) with 4-corner solid background rejection,
 * 3) Connected-component rank diamond counting (1–5 compact glowing clusters above each gate) to
 *    promote 5-diamond gates to DIAMOND, guard 3-diamond gates as at least ORANGE, and break ties
 *    when both gates share the same color tier.
 */
object GateDetector {

    private const val SAMPLE_STEP_PX = 4
    const val MIN_RING_AREA_RATIO = 0.025f
    const val MIN_RING_SAT = 0.52f
    const val MIN_RING_VAL = 0.70f
    const val ORANGE_MIN_MEAN_RG = 72f
    const val TOP_STAR_BAND_FRACTION = 1f / 3f
    private const val MAX_STAR_SCORE = 50f
    private const val SOLID_BACKGROUND_CORNER_LIMIT = 3

    private const val DIAMOND_COMPONENT_MIN_RATIO = 0.012f
    private const val DIAMOND_CYAN_WHITE_SUM_MIN_RATIO = 0.040f
    private const val DIAMOND_MIN_CYAN_FOR_SUM_RULE = 0.005f

    private const val DIAMOND_BAND_WIDTH_FRACTION = 0.60f
    private const val DIAMOND_BAND_ABOVE_SCREEN_FRACTION = 0.04f
    private const val DIAMOND_BAND_INSIDE_ZONE_FRACTION = 0.25f
    private const val DIAMOND_CLUSTER_MIN_SAT = 0.30f
    private const val DIAMOND_CLUSTER_MIN_VAL = 0.75f
    private const val BASE_MIN_CLUSTER_PX = 6
    private const val BASE_MAX_CLUSTER_PX = 200
    private const val REFERENCE_SCREEN_WIDTH_PX = 1080f

    /**
     * Classifies a single pixel's HSV values into a neon [GateTier].
     */
    fun classifyTierFromHsv(hue: Float, saturation: Float, value: Float): GateTier {
        return when {
            hue in 180f..235f && saturation >= 0.52f && value >= 0.75f -> GateTier.DIAMOND
            hue in 8f..38.5f && saturation >= 0.52f && value >= 0.70f -> GateTier.ORANGE
            hue in 35f..62f && saturation >= 0.52f && value >= 0.70f -> GateTier.GOLD
            hue in 250f..315f && saturation >= 0.52f && value >= 0.70f -> GateTier.PURPLE
            else -> GateTier.NONE
        }
    }

    /**
     * Classifies a gate ring from its circular [meanHue] and average `(R - G)` channel delta
     * ([meanRG]) over all bright saturated ring pixels (`Val >= 0.70`, `Sat >= 0.52`).
     */
    fun classifyRingMetrics(meanHue: Float, meanRG: Float): GateTier {
        return when {
            meanHue in 250f..315f -> GateTier.PURPLE
            meanHue in 8f..38.5f && meanRG >= ORANGE_MIN_MEAN_RG -> GateTier.ORANGE
            meanHue in 35f..62f -> GateTier.GOLD
            else -> GateTier.NONE
        }
    }

    fun isIcyCyanHsv(hue: Float, saturation: Float, value: Float): Boolean =
        hue in 180f..235f && saturation in 0.18f..0.80f && value >= 0.80f

    fun isWhiteRimHsv(saturation: Float, value: Float): Boolean =
        saturation <= 0.22f && value >= 0.92f

    fun isLavenderGlowHsv(hue: Float, saturation: Float, value: Float): Boolean =
        hue in 270f..330f && saturation in 0.20f..0.80f && value >= 0.82f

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
     * 1. Strictly compares `tier.rank` (DIAMOND > ORANGE > GOLD > PURPLE).
     * 2. When `left.tier == right.tier`, higher `diamondCount` (1–5 rank diamonds above the gate) wins.
     * 3. If `diamondCount` is also tied, uses top-third `starScore` as final tie-breaker.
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
                leftAnalysis.diamondCount != rightAnalysis.diamondCount ->
                    leftAnalysis.diamondCount > rightAnalysis.diamondCount
                else ->
                    leftAnalysis.starScore >= rightAnalysis.starScore
            }

        val winner = if (winnerIsLeft) leftAnalysis else rightAnalysis
        val loser = if (winnerIsLeft) rightAnalysis else leftAnalysis

        val winnerLabel = formatTierWithDiamonds(winner)
        val loserLabel = formatTierWithDiamonds(loser)
        val comparisonSummary =
            if (winner.tier != loser.tier || winner.diamondCount != loser.diamondCount) {
                "$winnerLabel > $loserLabel"
            } else {
                val sideTag = if (winnerIsLeft) "Л" else "П"
                "$winnerLabel ($sideTag)"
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
            comparisonLog = "Клик: $comparisonSummary",
        )
    }

    /**
     * Analyzes a single normalized [zoneRect] on [bitmap].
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

        var icyCyanCount = 0
        var whiteRimCount = 0
        var lavenderGlowCount = 0

        var ringPixelCount = 0
        var bodyRingCount = 0
        var bodyHueSinSum = 0.0
        var bodyHueCosSum = 0.0
        var bodyRgDiffSum = 0L

        var allHueSinSum = 0.0
        var allHueCosSum = 0.0
        var allRgDiffSum = 0L

        var totalSamples = 0

        val starBandHeight = (zoneH * TOP_STAR_BAND_FRACTION).toInt().coerceAtLeast(1)
        val starExcludeLeft = (zoneW * 0.20f).toInt()
        val starExcludeRight = (zoneW * 0.80f).toInt()
        val starExcludeBottom = (zoneH * 0.28f).toInt()
        var topBandSamples = 0
        var starPixelCount = 0

        var y = 0
        while (y < zoneH) {
            val rowOffset = y * zoneW
            val inStarBand = y < starBandHeight
            val inStarExcludeY = y < starExcludeBottom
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

                if (value >= MIN_RING_VAL && sat >= MIN_RING_SAT) {
                    ringPixelCount++
                    val rad = Math.toRadians(hue.toDouble())
                    val sVal = sin(rad)
                    val cVal = cos(rad)
                    val r = (pixel ushr 16) and 0xFF
                    val g = (pixel ushr 8) and 0xFF
                    val rgDiff = (r - g).toLong()

                    allHueSinSum += sVal
                    allHueCosSum += cVal
                    allRgDiffSum += rgDiff

                    val inTopCenterStars =
                        inStarExcludeY && x >= starExcludeLeft && x <= starExcludeRight
                    if (!inTopCenterStars) {
                        bodyRingCount++
                        bodyHueSinSum += sVal
                        bodyHueCosSum += cVal
                        bodyRgDiffSum += rgDiff
                    }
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
        val ringRatio = ringPixelCount / totalF

        val isPearlescentDiamond =
            (icyCyanRatio >= DIAMOND_COMPONENT_MIN_RATIO &&
                (whiteRimRatio >= DIAMOND_COMPONENT_MIN_RATIO ||
                    lavenderGlowRatio >= DIAMOND_COMPONENT_MIN_RATIO)) ||
                (icyCyanRatio >= DIAMOND_MIN_CYAN_FOR_SUM_RULE &&
                    (icyCyanRatio + whiteRimRatio) >= DIAMOND_CYAN_WHITE_SUM_MIN_RATIO)

        var resolvedTier = GateTier.NONE
        var dominantRatio = 0f
        var meanHue = -1f
        var meanRG = 0f

        // 1) Check DIAMOND first (pearlescent cyan + white rim / lavender glow) before all others.
        if (isPearlescentDiamond) {
            val solidDiamondCorners = hasSolidDiamondCorners(pixels, zoneW, zoneH, hsvBuffer)
            if (!solidDiamondCorners) {
                resolvedTier = GateTier.DIAMOND
                dominantRatio = (icyCyanRatio + whiteRimRatio + lavenderGlowRatio).coerceAtMost(1f)
            }
        }

        // 2) For remaining gates, require >= 2.5% bright saturated ring pixels and classify using
        // circular mean Hue + average (R - G) channel difference (excluding top-center star strip
        // when the main ring body has pixels so golden stars never contaminate Purple/Orange hues).
        if (resolvedTier == GateTier.NONE && ringRatio >= MIN_RING_AREA_RATIO && ringPixelCount > 0) {
            val useBody = bodyRingCount >= (ringPixelCount / 3).coerceAtLeast(1)
            val sinSum = if (useBody) bodyHueSinSum else allHueSinSum
            val cosSum = if (useBody) bodyHueCosSum else allHueCosSum
            val rgSum = if (useBody) bodyRgDiffSum else allRgDiffSum
            val countForAvg = if (useBody) bodyRingCount else ringPixelCount

            val angleDeg = Math.toDegrees(atan2(sinSum, cosSum)).toFloat()
            meanHue = if (angleDeg < 0f) angleDeg + 360f else angleDeg
            meanRG = rgSum.toFloat() / countForAvg.toFloat()

            val candidateTier = classifyRingMetrics(meanHue = meanHue, meanRG = meanRG)
            if (
                candidateTier != GateTier.NONE &&
                    !hasSolidRingCorners(pixels, zoneW, zoneH, hsvBuffer)
            ) {
                resolvedTier = candidateTier
                dominantRatio = ringRatio
            }
        }

        // 3) Count compact glowing rank diamonds (1–5 clusters) above the gate when a valid ring
        // was detected, and apply rank elevation safeguards.
        val diamondCount =
            if (resolvedTier != GateTier.NONE) {
                countRankDiamonds(bitmap = bitmap, zoneRect = zoneRect, hsvBuffer = hsvBuffer)
            } else {
                0
            }

        if (resolvedTier != GateTier.NONE && diamondCount in 1..5) {
            resolvedTier = applyDiamondRankSafeguard(baseTier = resolvedTier, diamondCount = diamondCount)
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
                resolvedTier.rank * 100f + diamondCount * 10f + starScore
            }

        return GateZoneAnalysis(
            tier = resolvedTier,
            dominantRatio = dominantRatio,
            starScore = starScore,
            totalScore = totalScore,
            centerX = (leftPx + rightPx) * 0.5f,
            centerY = (topPx + bottomPx) * 0.5f,
            diamondCount = diamondCount,
            meanHue = meanHue,
            meanRG = meanRG,
        )
    }

    /**
     * Applies diamond-count rank safeguards:
     * - 5 diamonds -> forces [GateTier.DIAMOND] (rank 4).
     * - 3 diamonds -> ensures at least [GateTier.ORANGE] (rank 3) so Orange isn't confused with Gold.
     */
    fun applyDiamondRankSafeguard(baseTier: GateTier, diamondCount: Int): GateTier {
        if (baseTier == GateTier.NONE) return GateTier.NONE
        return when (diamondCount) {
            5 -> GateTier.DIAMOND
            3 -> if (baseTier.rank < GateTier.ORANGE.rank) GateTier.ORANGE else baseTier
            else -> baseTier
        }
    }

    /**
     * Counts compact glowing rank diamond clusters (1–5) in the strip centered horizontally across
     * 60% of [zoneRect], spanning vertically from `(rect.top - 4% screen height)` to
     * `(rect.top + 25% zone height)`.
     *
     * Uses 4-connected BFS on pixels with `Val >= 0.75` and `Sat >= 0.30` and filters by
     * resolution-scaled cluster pixel count (`6..200` at 1080p baseline) and compact aspect ratio.
     * Returns `0` if no clusters or more than 5 noisy clusters are found.
     */
    fun countRankDiamonds(
        bitmap: Bitmap,
        zoneRect: RectF,
        hsvBuffer: FloatArray = FloatArray(3),
    ): Int {
        val screenW = bitmap.width
        val screenH = bitmap.height
        if (screenW < 16 || screenH < 16) return 0

        val zoneLeftPx = zoneRect.left * screenW
        val zoneRightPx = zoneRect.right * screenW
        val zoneCenterX = (zoneLeftPx + zoneRightPx) * 0.5f
        val halfBandW = (zoneRightPx - zoneLeftPx) * (DIAMOND_BAND_WIDTH_FRACTION * 0.5f)

        val bandLeft = (zoneCenterX - halfBandW).roundToInt().coerceIn(0, screenW - 1)
        val bandRight = (zoneCenterX + halfBandW).roundToInt().coerceIn(bandLeft + 1, screenW)

        val bandTopNorm = zoneRect.top - DIAMOND_BAND_ABOVE_SCREEN_FRACTION
        val bandBottomNorm = zoneRect.top + zoneRect.height() * DIAMOND_BAND_INSIDE_ZONE_FRACTION
        val bandTop = (bandTopNorm * screenH).roundToInt().coerceIn(0, screenH - 1)
        val bandBottom = (bandBottomNorm * screenH).roundToInt().coerceIn(bandTop + 1, screenH)

        val bandW = bandRight - bandLeft
        val bandH = bandBottom - bandTop
        if (bandW < 4 || bandH < 4) return 0

        val pixels = IntArray(bandW * bandH)
        bitmap.getPixels(pixels, 0, bandW, bandLeft, bandTop, bandW, bandH)

        val total = bandW * bandH
        val mask = BooleanArray(total)
        for (i in 0 until total) {
            Color.colorToHSV(pixels[i], hsvBuffer)
            if (hsvBuffer[2] >= DIAMOND_CLUSTER_MIN_VAL && hsvBuffer[1] >= DIAMOND_CLUSTER_MIN_SAT) {
                mask[i] = true
            }
        }

        val scale = (screenW / REFERENCE_SCREEN_WIDTH_PX).coerceIn(0.4f, 1.6f)
        val minClusterPx = BASE_MIN_CLUSTER_PX
        val maxClusterPx =
            (BASE_MAX_CLUSTER_PX * scale * scale)
                .roundToInt()
                .coerceIn(BASE_MAX_CLUSTER_PX, 500)
        val maxClusterWidth = (bandW * 0.35f).roundToInt().coerceAtLeast(10)
        val maxClusterHeight = (bandH * 0.65f).roundToInt().coerceAtLeast(10)

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var validClusters = 0

        for (startIdx in 0 until total) {
            if (!mask[startIdx] || visited[startIdx]) continue

            var head = 0
            var tail = 0
            queue[tail++] = startIdx
            visited[startIdx] = true

            var clusterSize = 0
            var minX = startIdx % bandW
            var maxX = minX
            var minY = startIdx / bandW
            var maxY = minY

            while (head < tail) {
                val curr = queue[head++]
                clusterSize++
                val cx = curr % bandW
                val cy = curr / bandW
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                if (cx > 0) {
                    val leftIdx = curr - 1
                    if (mask[leftIdx] && !visited[leftIdx]) {
                        visited[leftIdx] = true
                        queue[tail++] = leftIdx
                    }
                }
                if (cx + 1 < bandW) {
                    val rightIdx = curr + 1
                    if (mask[rightIdx] && !visited[rightIdx]) {
                        visited[rightIdx] = true
                        queue[tail++] = rightIdx
                    }
                }
                if (cy > 0) {
                    val upIdx = curr - bandW
                    if (mask[upIdx] && !visited[upIdx]) {
                        visited[upIdx] = true
                        queue[tail++] = upIdx
                    }
                }
                if (cy + 1 < bandH) {
                    val downIdx = curr + bandW
                    if (mask[downIdx] && !visited[downIdx]) {
                        visited[downIdx] = true
                        queue[tail++] = downIdx
                    }
                }
            }

            if (clusterSize in minClusterPx..maxClusterPx) {
                val bboxW = maxX - minX + 1
                val bboxH = maxY - minY + 1
                val aspect = bboxW.toFloat() / bboxH.toFloat()
                if (
                    bboxW <= maxClusterWidth &&
                        bboxH <= maxClusterHeight &&
                        aspect in 0.35f..2.8f
                ) {
                    validClusters++
                    if (validClusters > 5) {
                        return 0
                    }
                }
            }
        }

        return if (validClusters in 1..5) validClusters else 0
    }

    private fun formatTierWithDiamonds(analysis: GateZoneAnalysis): String {
        return if (analysis.diamondCount in 1..5) {
            "${analysis.tier.displayName} (${analysis.diamondCount}★)"
        } else {
            analysis.tier.displayName
        }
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

    private fun hasSolidRingCorners(
        pixels: IntArray,
        zoneW: Int,
        zoneH: Int,
        hsvBuffer: FloatArray,
    ): Boolean {
        val cornerPixels = extractCornerPixels(pixels, zoneW, zoneH)
        var matchingCorners = 0
        for (pixel in cornerPixels) {
            Color.colorToHSV(pixel, hsvBuffer)
            if (hsvBuffer[2] >= MIN_RING_VAL && hsvBuffer[1] >= MIN_RING_SAT) {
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
