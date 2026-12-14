package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import androidx.test.core.app.ApplicationProvider
import com.example.data.GateConfigRepository
import com.example.vision.GateConfig
import com.example.vision.GateDetector
import com.example.vision.GateTier
import com.example.vision.PendingClickTarget
import com.example.vision.TargetStabilityTracker
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GateDetectorTest {

    @Test
    fun `classifyRingMetrics uses meanHue and meanRG to separate Purple Gold and Orange`() {
        assertEquals(GateTier.PURPLE, GateDetector.classifyRingMetrics(meanHue = 285f, meanRG = 30f))
        assertEquals(GateTier.ORANGE, GateDetector.classifyRingMetrics(meanHue = 24f, meanRG = 110f))
        // Boundary hue 37 deg: high (R - G) >= 72 -> ORANGE; low (R - G) < 72 -> GOLD
        assertEquals(GateTier.ORANGE, GateDetector.classifyRingMetrics(meanHue = 37f, meanRG = 75f))
        assertEquals(GateTier.GOLD, GateDetector.classifyRingMetrics(meanHue = 37f, meanRG = 45f))
        assertEquals(GateTier.GOLD, GateDetector.classifyRingMetrics(meanHue = 52f, meanRG = 30f))

        // Dull or out-of-range hues must be NONE
        assertEquals(GateTier.NONE, GateDetector.classifyRingMetrics(meanHue = 120f, meanRG = 0f))
        assertEquals(GateTier.NONE, GateDetector.classifyTierFromHsv(200f, 0.35f, 0.85f))
        assertEquals(GateTier.NONE, GateDetector.classifyTierFromHsv(28f, 0.40f, 0.50f))
        assertEquals(GateTier.NONE, GateDetector.classifyTierFromHsv(280f, 0.40f, 0.55f))
    }

    @Test
    fun `analyzeGates rejects solid menu background fill when corners match ring color`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(18, 22, 28))

        // Solid menu panels completely filling both zones (including all 4 corners) -> MUST BE REJECTED
        val neonOrange = Color.HSVToColor(floatArrayOf(24f, 0.90f, 0.90f))
        val neonGold = Color.HSVToColor(floatArrayOf(50f, 0.90f, 0.90f))
        fillRelativeRect(bitmap, config.leftGateRect, neonOrange)
        fillRelativeRect(bitmap, config.rightGateRect, neonGold)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNull(result)
    }

    @Test
    fun `analyzeGates detects oval neon gate rings with dark interior and picks strictly higher tier rank`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(20, 24, 30))

        // Left: thick Purple ring + lots of bright golden stars in top third
        val purpleNeon = Color.HSVToColor(floatArrayOf(285f, 0.85f, 0.85f))
        drawOvalGateRing(bitmap, config.leftGateRect, purpleNeon, ringThicknessFraction = 0.24f)
        val starGold = Color.HSVToColor(floatArrayOf(52f, 0.60f, 0.95f))
        drawTopThirdStars(bitmap, config.leftGateRect, starGold)

        // Right: thinner Gold ring with NO stars -> MUST still beat Purple strictly by tier.rank!
        val goldNeon = Color.HSVToColor(floatArrayOf(50f, 0.85f, 0.92f))
        drawOvalGateRing(bitmap, config.rightGateRect, goldNeon, ringThicknessFraction = 0.12f)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertFalse(result!!.winnerIsLeft)
        assertEquals(GateTier.GOLD, result.winner.tier)
        assertEquals(GateTier.PURPLE, result.loser.tier)
        assertEquals("Золотые > Фиолетовые", result.comparisonSummary)
        assertEquals("Клик: Золотые > Фиолетовые", result.comparisonLog)

        val expectedCenterX = ((config.rightGateRect.left + config.rightGateRect.right) * 0.5f) * width
        val expectedCenterY = ((config.rightGateRect.top + config.rightGateRect.bottom) * 0.5f) * height
        assertEquals(expectedCenterX, result.centerX, 2f)
        assertEquals(expectedCenterY, result.centerY, 2f)
    }

    @Test
    fun `analyzeGates prefers thin Diamond ring over thick Orange ring`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.BLACK)

        val diamondNeon = Color.HSVToColor(floatArrayOf(198f, 0.72f, 0.92f))
        val orangeNeon = Color.HSVToColor(floatArrayOf(22f, 0.90f, 0.90f))
        drawOvalGateRing(bitmap, config.leftGateRect, diamondNeon, ringThicknessFraction = 0.12f)
        drawOvalGateRing(bitmap, config.rightGateRect, orangeNeon, ringThicknessFraction = 0.25f)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertTrue(result!!.winnerIsLeft)
        assertEquals(GateTier.DIAMOND, result.winner.tier)
        assertEquals(GateTier.ORANGE, result.loser.tier)
        assertEquals("Бриллиантовые > Оранжевые", result.comparisonSummary)
    }

    @Test
    fun `analyzeGates classifies pearlescent 5-star cyan white lavender gate as DIAMOND before PURPLE`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(18, 22, 30))

        // Left: Pearlescent 5-star Diamond ring (icy cyan + white rim + lavender glow — even with more lavender than cyan!)
        val icyCyan = Color.HSVToColor(floatArrayOf(205f, 0.35f, 0.94f))
        val whiteRim = Color.HSVToColor(floatArrayOf(210f, 0.08f, 0.98f))
        val lavenderGlow = Color.HSVToColor(floatArrayOf(295f, 0.42f, 0.92f))
        drawMultiBandOvalGateRing(
            bitmap = bitmap,
            relRect = config.leftGateRect,
            outerColor = lavenderGlow,
            middleColor = icyCyan,
            innerColor = whiteRim,
            ringThicknessFraction = 0.24f,
        )

        // Right: Solid Neon Orange ring -> Diamond (rank 4) must strictly beat Orange (rank 3)!
        val orangeNeon = Color.HSVToColor(floatArrayOf(22f, 0.90f, 0.90f))
        drawOvalGateRing(bitmap, config.rightGateRect, orangeNeon, ringThicknessFraction = 0.22f)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertTrue(result!!.winnerIsLeft)
        assertEquals(GateTier.DIAMOND, result.left.tier)
        assertEquals(GateTier.ORANGE, result.right.tier)
        assertEquals("Бриллиантовые > Оранжевые", result.comparisonSummary)
    }

    @Test
    fun `analyzeGates rejects solid icy white menu panel via 4-corner guard`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(18, 22, 30))

        // Solid icy cyan / white menu filling all 4 corners -> must NOT false-trigger as Diamond
        val icyCyan = Color.HSVToColor(floatArrayOf(205f, 0.30f, 0.95f))
        val orangeNeon = Color.HSVToColor(floatArrayOf(22f, 0.90f, 0.90f))
        fillRelativeRect(bitmap, config.leftGateRect, icyCyan)
        drawOvalGateRing(bitmap, config.rightGateRect, orangeNeon, ringThicknessFraction = 0.20f)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNull(result)
    }

    @Test
    fun `analyzeGates uses top-third golden stars as tie-breaker when both gates share the same tier`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.BLACK)

        val purpleNeon = Color.HSVToColor(floatArrayOf(282f, 0.85f, 0.85f))
        drawOvalGateRing(bitmap, config.leftGateRect, purpleNeon, ringThicknessFraction = 0.16f)
        drawOvalGateRing(bitmap, config.rightGateRect, purpleNeon, ringThicknessFraction = 0.16f)

        // Bright golden stars in top third of the RIGHT gate
        val starColor = Color.HSVToColor(floatArrayOf(50f, 0.55f, 0.95f))
        drawTopThirdStars(bitmap, config.rightGateRect, starColor)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertFalse(result!!.winnerIsLeft)
        assertEquals(GateTier.PURPLE, result.left.tier)
        assertEquals(GateTier.PURPLE, result.right.tier)
        assertTrue(result.right.starScore > result.left.starScore)
    }

    @Test
    fun `analyzeGates returns null when only one zone has a valid gate`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(18, 22, 28))

        val orangeNeon = Color.HSVToColor(floatArrayOf(22f, 0.90f, 0.90f))
        drawOvalGateRing(bitmap, config.leftGateRect, orangeNeon, ringThicknessFraction = 0.18f)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNull(result)
    }

    @Test
    fun `analyzeGates counts 3 vs 2 rank diamonds promotes 3-diamond gate to ORANGE and logs stars`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(16, 20, 28))

        // Left: Borderline yellowish-orange ring (base GOLD) with 3 compact glowing diamonds above
        // -> safeguarded to ORANGE (rank 3)!
        val goldRing = Color.HSVToColor(floatArrayOf(46f, 0.85f, 0.90f))
        drawOvalGateRing(bitmap, config.leftGateRect, goldRing, ringThicknessFraction = 0.16f)
        drawRankDiamonds(bitmap, config.leftGateRect, count = 3)

        // Right: Gold ring with 2 compact glowing diamonds above -> stays GOLD (rank 2)
        drawOvalGateRing(bitmap, config.rightGateRect, goldRing, ringThicknessFraction = 0.16f)
        drawRankDiamonds(bitmap, config.rightGateRect, count = 2)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertTrue(result!!.winnerIsLeft)
        assertEquals(GateTier.ORANGE, result.left.tier)
        assertEquals(3, result.left.diamondCount)
        assertEquals(GateTier.GOLD, result.right.tier)
        assertEquals(2, result.right.diamondCount)
        assertEquals("Клик: Оранжевые (3★) > Золотые (2★)", result.comparisonLog)
    }

    @Test
    fun `analyzeGates forces 5-diamond gate to DIAMOND and breaks equal-tier ties by diamondCount`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(16, 20, 28))

        // Left: Purple-tinted ring with 5 distinct glowing diamonds -> forced to DIAMOND (rank 4)
        val purpleRing = Color.HSVToColor(floatArrayOf(285f, 0.80f, 0.88f))
        drawOvalGateRing(bitmap, config.leftGateRect, purpleRing, ringThicknessFraction = 0.16f)
        drawRankDiamonds(bitmap, config.leftGateRect, count = 5)

        // Right: Orange ring with 3 diamonds
        val orangeRing = Color.HSVToColor(floatArrayOf(20f, 0.90f, 0.90f))
        drawOvalGateRing(bitmap, config.rightGateRect, orangeRing, ringThicknessFraction = 0.18f)
        drawRankDiamonds(bitmap, config.rightGateRect, count = 3)

        val result5vs3 = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result5vs3)
        assertTrue(result5vs3!!.winnerIsLeft)
        assertEquals(GateTier.DIAMOND, result5vs3.left.tier)
        assertEquals(5, result5vs3.left.diamondCount)
        assertEquals(GateTier.ORANGE, result5vs3.right.tier)
        assertEquals(3, result5vs3.right.diamondCount)
        assertEquals("Клик: Бриллиантовые (5★) > Оранжевые (3★)", result5vs3.comparisonLog)

        // Same color tier (both GOLD): 2 diamonds must beat 1 diamond!
        val tieBitmap = createFilledBitmap(width, height, Color.rgb(16, 20, 28))
        val goldRing = Color.HSVToColor(floatArrayOf(50f, 0.85f, 0.92f))
        drawOvalGateRing(tieBitmap, config.leftGateRect, goldRing, ringThicknessFraction = 0.16f)
        drawRankDiamonds(tieBitmap, config.leftGateRect, count = 1)
        drawOvalGateRing(tieBitmap, config.rightGateRect, goldRing, ringThicknessFraction = 0.16f)
        drawRankDiamonds(tieBitmap, config.rightGateRect, count = 2)

        val tieResult = GateDetector.analyzeGates(tieBitmap, config)
        tieBitmap.recycle()

        assertNotNull(tieResult)
        assertFalse(tieResult!!.winnerIsLeft)
        assertEquals(1, tieResult.left.diamondCount)
        assertEquals(2, tieResult.right.diamondCount)
        assertEquals("Клик: Золотые (2★) > Золотые (1★)", tieResult.comparisonLog)
    }

    @Test
    fun `targetStabilityTracker confirms dual gates on Frame 2 without resetting when tier shifts from GOLD to ORANGE`() {
        val tracker = TargetStabilityTracker(coordinateTolerancePx = 40f)

        val gateFrame1 =
            PendingClickTarget.Gate(
                leftTier = GateTier.PURPLE,
                rightTier = GateTier.GOLD,
                winnerIsLeft = false,
                centerX = 760f,
                centerY = 820f,
            )
        // Frame 1: not yet confirmed
        assertFalse(tracker.submitAndConfirm(gateFrame1))

        // Frame 2: color refined from GOLD -> ORANGE (or even shifted winner) -> MUST confirm immediately!
        val gateFrame2Refined =
            PendingClickTarget.Gate(
                leftTier = GateTier.ORANGE,
                rightTier = GateTier.GOLD,
                winnerIsLeft = true,
                centerX = 320f,
                centerY = 820f,
            )
        assertTrue(tracker.submitAndConfirm(gateFrame2Refined))

        // After confirmation tracker resets, so next single frame must NOT immediately re-confirm
        assertFalse(tracker.submitAndConfirm(gateFrame2Refined))

        // Empty frame breaks sequence
        assertFalse(tracker.submitAndConfirm(null))

        // Rule stability still enforces strict ruleId & coordinate tolerance
        val rule1 = PendingClickTarget.Rule(ruleId = "retry_btn", centerX = 540f, centerY = 1600f)
        assertFalse(tracker.submitAndConfirm(rule1))
        assertTrue(tracker.submitAndConfirm(rule1.copy(centerX = 544f, centerY = 1602f)))
    }

    @Test
    fun `analyzeGates ignores bright sunset and pillar corners outside inscribed ellipse`() {
        val width = 400
        val height = 400
        val config = GateConfig()

        // Case 1: Bright neon orange sunset/pillars ONLY in the 4 rectangular corners outside
        // the inscribed ellipse (dark center) -> must NOT falsely detect gates!
        val cornerOnlyBitmap = createFilledBitmap(width, height, Color.rgb(18, 22, 28))
        val sunsetOrange = Color.HSVToColor(floatArrayOf(20f, 0.95f, 0.95f))
        fillOutsideInscribedEllipse(cornerOnlyBitmap, config.leftGateRect, sunsetOrange)
        fillOutsideInscribedEllipse(cornerOnlyBitmap, config.rightGateRect, sunsetOrange)

        val cornerOnlyResult = GateDetector.analyzeGates(cornerOnlyBitmap, config)
        cornerOnlyBitmap.recycle()
        assertNull(cornerOnlyResult)

        // Case 2: Bright sunset corners outside the ellipse PLUS real Purple (left) & Gold (right)
        // rings inside -> corners must NOT skew Purple into Orange and must NOT reject the gates!
        val ringedBitmap = createFilledBitmap(width, height, Color.rgb(18, 22, 28))
        fillOutsideInscribedEllipse(ringedBitmap, config.leftGateRect, sunsetOrange)
        fillOutsideInscribedEllipse(ringedBitmap, config.rightGateRect, sunsetOrange)
        val purpleNeon = Color.HSVToColor(floatArrayOf(285f, 0.85f, 0.86f))
        val goldNeon = Color.HSVToColor(floatArrayOf(50f, 0.85f, 0.92f))
        drawOvalGateRing(ringedBitmap, config.leftGateRect, purpleNeon, ringThicknessFraction = 0.16f)
        drawOvalGateRing(ringedBitmap, config.rightGateRect, goldNeon, ringThicknessFraction = 0.16f)

        val ringedResult = GateDetector.analyzeGates(ringedBitmap, config)
        ringedBitmap.recycle()

        assertNotNull(ringedResult)
        assertFalse(ringedResult!!.winnerIsLeft)
        assertEquals(GateTier.PURPLE, ringedResult.left.tier)
        assertEquals(GateTier.GOLD, ringedResult.right.tier)
        assertEquals("Золотые > Фиолетовые", ringedResult.comparisonSummary)
    }

    @Test
    fun `gateConfigRepository uses raised default rects above chat and persists changes`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = GateConfigRepository.getInstance(context)
        repo.resetZonesToDefault()
        repo.setEnabled(true)
        repo.setCooldownMs(GateConfig.DEFAULT_COOLDOWN_MS)

        val initial = repo.getConfig()
        assertTrue(initial.isEnabled)
        assertEquals(1500L, initial.cooldownMs)
        assertEquals(0.14f, initial.leftGateRect.left, 0.001f)
        assertEquals(0.34f, initial.leftGateRect.top, 0.001f)
        assertEquals(0.45f, initial.leftGateRect.right, 0.001f)
        assertEquals(0.53f, initial.leftGateRect.bottom, 0.001f)
        assertEquals(0.55f, initial.rightGateRect.left, 0.001f)
        assertEquals(0.34f, initial.rightGateRect.top, 0.001f)
        assertEquals(0.86f, initial.rightGateRect.right, 0.001f)
        assertEquals(0.53f, initial.rightGateRect.bottom, 0.001f)

        repo.setEnabled(false)
        repo.setCooldownMs(5000L)
        repo.updateGateRects(
            leftGateRect = RectF(0.08f, 0.25f, 0.44f, 0.60f),
            rightGateRect = RectF(0.56f, 0.25f, 0.92f, 0.60f),
        )

        val updated = repo.getConfig()
        assertFalse(updated.isEnabled)
        assertEquals(5000L, updated.cooldownMs)
        assertEquals(0.08f, updated.leftGateRect.left, 0.001f)
        assertEquals(0.92f, updated.rightGateRect.right, 0.001f)

        repo.resetZonesToDefault()
        assertEquals(0.14f, repo.getConfig().leftGateRect.left, 0.001f)
        repo.setEnabled(true)
        repo.setCooldownMs(GateConfig.DEFAULT_COOLDOWN_MS)
    }

    private fun fillOutsideInscribedEllipse(bitmap: Bitmap, relRect: RectF, color: Int) {
        val left = (relRect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (relRect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = (relRect.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (relRect.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        val rectW = right - left
        val rectH = bottom - top
        val pixels = IntArray(rectW * rectH)
        bitmap.getPixels(pixels, 0, rectW, left, top, rectW, rectH)

        val cx = rectW * 0.5f
        val cy = rectH * 0.5f
        val rx = (rectW * 0.5f).coerceAtLeast(1f)
        val ry = (rectH * 0.5f).coerceAtLeast(1f)
        for (y in 0 until rectH) {
            val normDy = (y - cy) / ry
            val normDySq = normDy * normDy
            for (x in 0 until rectW) {
                val normDx = (x - cx) / rx
                if (normDx * normDx + normDySq > 1.0f) {
                    pixels[y * rectW + x] = color
                }
            }
        }
        bitmap.setPixels(pixels, 0, rectW, left, top, rectW, rectH)
    }

    private fun createFilledBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { color }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun fillRelativeRect(bitmap: Bitmap, relRect: RectF, color: Int) {
        val left = (relRect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (relRect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = (relRect.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (relRect.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        val rectW = right - left
        val rectH = bottom - top
        val pixels = IntArray(rectW * rectH) { color }
        bitmap.setPixels(pixels, 0, rectW, left, top, rectW, rectH)
    }

    private fun drawOvalGateRing(
        bitmap: Bitmap,
        relRect: RectF,
        ringColor: Int,
        ringThicknessFraction: Float,
    ) {
        val left = (relRect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (relRect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = (relRect.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (relRect.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        val rectW = right - left
        val rectH = bottom - top
        val pixels = IntArray(rectW * rectH)
        bitmap.getPixels(pixels, 0, rectW, left, top, rectW, rectH)

        val cx = rectW * 0.5f
        val cy = rectH * 0.5f
        val rxOuter = rectW * 0.42f
        val ryOuter = rectH * 0.42f
        val rxInner = (rxOuter * (1f - ringThicknessFraction)).coerceAtLeast(1f)
        val ryInner = (ryOuter * (1f - ringThicknessFraction)).coerceAtLeast(1f)

        for (y in 0 until rectH) {
            for (x in 0 until rectW) {
                val dx = x - cx
                val dy = y - cy
                val outerDist = (dx / rxOuter).pow(2) + (dy / ryOuter).pow(2)
                val innerDist = (dx / rxInner).pow(2) + (dy / ryInner).pow(2)
                if (outerDist <= 1.0f && innerDist >= 1.0f) {
                    pixels[y * rectW + x] = ringColor
                }
            }
        }
        bitmap.setPixels(pixels, 0, rectW, left, top, rectW, rectH)
    }

    private fun drawTopThirdStars(bitmap: Bitmap, relRect: RectF, starColor: Int) {
        val centerL = relRect.left + relRect.width() * 0.25f
        val centerR = relRect.right - relRect.width() * 0.25f
        val bandTop = relRect.top + relRect.height() * 0.08f
        val bandBottom = relRect.top + relRect.height() * 0.26f
        fillRelativeRect(bitmap, RectF(centerL, bandTop, centerR, bandBottom), starColor)
    }

    private fun drawMultiBandOvalGateRing(
        bitmap: Bitmap,
        relRect: RectF,
        outerColor: Int,
        middleColor: Int,
        innerColor: Int,
        ringThicknessFraction: Float,
    ) {
        val left = (relRect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (relRect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = (relRect.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (relRect.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        val rectW = right - left
        val rectH = bottom - top
        val pixels = IntArray(rectW * rectH)
        bitmap.getPixels(pixels, 0, rectW, left, top, rectW, rectH)

        val cx = rectW * 0.5f
        val cy = rectH * 0.5f
        val rxOuter = rectW * 0.42f
        val ryOuter = rectH * 0.42f
        val rxMid = rxOuter * (1f - ringThicknessFraction * 0.35f)
        val ryMid = ryOuter * (1f - ringThicknessFraction * 0.35f)
        val rxMidInner = rxOuter * (1f - ringThicknessFraction * 0.70f)
        val ryMidInner = ryOuter * (1f - ringThicknessFraction * 0.70f)
        val rxInner = (rxOuter * (1f - ringThicknessFraction)).coerceAtLeast(1f)
        val ryInner = (ryOuter * (1f - ringThicknessFraction)).coerceAtLeast(1f)

        for (y in 0 until rectH) {
            for (x in 0 until rectW) {
                val dx = x - cx
                val dy = y - cy
                val dOuter = (dx / rxOuter).pow(2) + (dy / ryOuter).pow(2)
                val dMid = (dx / rxMid).pow(2) + (dy / ryMid).pow(2)
                val dMidInner = (dx / rxMidInner).pow(2) + (dy / ryMidInner).pow(2)
                val dInner = (dx / rxInner).pow(2) + (dy / ryInner).pow(2)
                when {
                    dOuter <= 1.0f && dMid > 1.0f -> pixels[y * rectW + x] = outerColor
                    dMid <= 1.0f && dMidInner > 1.0f -> pixels[y * rectW + x] = middleColor
                    dMidInner <= 1.0f && dInner >= 1.0f -> pixels[y * rectW + x] = innerColor
                }
            }
        }
        bitmap.setPixels(pixels, 0, rectW, left, top, rectW, rectH)
    }

    /**
     * Draws [count] distinct 5x5 glowing diamond clusters spaced evenly in the strip just above
     * [relRect] (within rect.top - 4% screen height .. rect.top) for connected-component testing.
     */
    private fun drawRankDiamonds(
        bitmap: Bitmap,
        relRect: RectF,
        count: Int,
        color: Int = Color.HSVToColor(floatArrayOf(50f, 0.70f, 0.96f)),
    ) {
        val zoneCenterX = ((relRect.left + relRect.right) * 0.5f) * bitmap.width
        val bandW = (relRect.width() * 0.50f) * bitmap.width
        val centerY = ((relRect.top - 0.02f) * bitmap.height).toInt().coerceIn(4, bitmap.height - 5)
        val spacing = if (count > 1) bandW / (count - 1) else 0f
        val startX = if (count > 1) zoneCenterX - bandW * 0.5f else zoneCenterX

        val gemSize = 4
        val gemPixels = IntArray(gemSize * gemSize) { color }
        for (i in 0 until count) {
            val gx = (startX + i * spacing - gemSize * 0.5f).toInt().coerceIn(0, bitmap.width - gemSize)
            val gy = (centerY - gemSize / 2).coerceIn(0, bitmap.height - gemSize)
            bitmap.setPixels(gemPixels, 0, gemSize, gx, gy, gemSize, gemSize)
        }
    }
}
