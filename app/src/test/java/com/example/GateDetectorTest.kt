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
    fun `classifyTierFromHsv respects exact HSV priority ranges`() {
        assertEquals(GateTier.PURPLE, GateDetector.classifyTierFromHsv(285f, 0.50f, 0.50f))
        assertEquals(GateTier.GOLD, GateDetector.classifyTierFromHsv(48f, 0.65f, 0.85f))
        assertEquals(GateTier.ORANGE, GateDetector.classifyTierFromHsv(22f, 0.80f, 0.80f))
        assertEquals(GateTier.DIAMOND, GateDetector.classifyTierFromHsv(200f, 0.45f, 0.85f))
        // Out of range / desaturated gray -> NONE
        assertEquals(GateTier.NONE, GateDetector.classifyTierFromHsv(120f, 0.80f, 0.80f))
        assertEquals(GateTier.NONE, GateDetector.classifyTierFromHsv(200f, 0.10f, 0.90f))
    }

    @Test
    fun `analyzeGates chooses higher tier gate and builds comparison log`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(20, 24, 30))

        // Left gate: Purple (Hue 280, Sat 0.65, Val 0.65)
        val purpleColor = Color.HSVToColor(floatArrayOf(280f, 0.65f, 0.65f))
        fillRelativeRect(bitmap, config.leftGateRect, purpleColor)

        // Right gate: Gold (Hue 48, Sat 0.75, Val 0.85)
        val goldColor = Color.HSVToColor(floatArrayOf(48f, 0.75f, 0.85f))
        fillRelativeRect(bitmap, config.rightGateRect, goldColor)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertFalse(result!!.winnerIsLeft)
        assertEquals(GateTier.GOLD, result.winner.tier)
        assertEquals(GateTier.PURPLE, result.loser.tier)
        assertEquals("Золотые > Фиолетовые", result.comparisonSummary)
        assertEquals("Врата: Золотые > Фиолетовые", result.comparisonLog)

        val expectedCenterX = ((config.rightGateRect.left + config.rightGateRect.right) * 0.5f) * width
        val expectedCenterY = ((config.rightGateRect.top + config.rightGateRect.bottom) * 0.5f) * height
        assertEquals(expectedCenterX, result.centerX, 2f)
        assertEquals(expectedCenterY, result.centerY, 2f)
    }

    @Test
    fun `analyzeGates prefers Diamond over Orange`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.BLACK)

        val diamondColor = Color.HSVToColor(floatArrayOf(195f, 0.45f, 0.90f))
        val orangeColor = Color.HSVToColor(floatArrayOf(24f, 0.85f, 0.85f))
        fillRelativeRect(bitmap, config.leftGateRect, diamondColor)
        fillRelativeRect(bitmap, config.rightGateRect, orangeColor)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertTrue(result!!.winnerIsLeft)
        assertEquals(GateTier.DIAMOND, result.winner.tier)
        assertEquals(GateTier.ORANGE, result.loser.tier)
        assertEquals("Бриллиантовые > Оранжевые", result.comparisonSummary)
    }

    @Test
    fun `analyzeGates breaks same-tier tie using top 25 percent bright golden stars`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.BLACK)

        val purpleColor = Color.HSVToColor(floatArrayOf(285f, 0.60f, 0.60f))
        fillRelativeRect(bitmap, config.leftGateRect, purpleColor)
        fillRelativeRect(bitmap, config.rightGateRect, purpleColor)

        // Paint bright golden stars in the top 25% of the RIGHT gate
        val starColor = Color.HSVToColor(floatArrayOf(50f, 0.70f, 0.95f))
        val r = config.rightGateRect
        val starBand = RectF(r.left, r.top, r.right, r.top + r.height() * 0.22f)
        fillRelativeRect(bitmap, starBand, starColor)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNotNull(result)
        assertFalse(result!!.winnerIsLeft)
        assertEquals(GateTier.PURPLE, result.left.tier)
        assertEquals(GateTier.PURPLE, result.right.tier)
        assertTrue(result.right.starScore > result.left.starScore)
        assertTrue(result.right.starScore <= 50f)
        assertTrue(result.right.totalScore > result.left.totalScore)
    }

    @Test
    fun `analyzeGates returns null when only one zone has a valid gate`() {
        val width = 400
        val height = 400
        val config = GateConfig()
        val bitmap = createFilledBitmap(width, height, Color.rgb(18, 22, 28))

        // Only left gate is colored; right gate stays dark background
        val orangeColor = Color.HSVToColor(floatArrayOf(22f, 0.85f, 0.85f))
        fillRelativeRect(bitmap, config.leftGateRect, orangeColor)

        val result = GateDetector.analyzeGates(bitmap, config)
        bitmap.recycle()

        assertNull(result)
    }

    @Test
    fun `gateConfigRepository persists toggle cooldown and relative rects`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = GateConfigRepository.getInstance(context)
        repo.resetZonesToDefault()
        repo.setEnabled(true)
        repo.setCooldownMs(GateConfig.DEFAULT_COOLDOWN_MS)

        val initial = repo.getConfig()
        assertTrue(initial.isEnabled)
        assertEquals(3500L, initial.cooldownMs)
        assertEquals(0.12f, initial.leftGateRect.left, 0.001f)
        assertEquals(0.54f, initial.rightGateRect.left, 0.001f)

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
        assertEquals(0.12f, repo.getConfig().leftGateRect.left, 0.001f)
        repo.setEnabled(true)
        repo.setCooldownMs(GateConfig.DEFAULT_COOLDOWN_MS)
    }

    private fun createFilledBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { color }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun fillRelativeRect(
        bitmap: Bitmap,
        relRect: RectF,
        color: Int,
    ) {
        val left = (relRect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (relRect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = (relRect.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (relRect.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        val rectW = right - left
        val rectH = bottom - top
        val pixels = IntArray(rectW * rectH) { color }
        bitmap.setPixels(pixels, 0, rectW, left, top, rectW, rectH)
    }
}
