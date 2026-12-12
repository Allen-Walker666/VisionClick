package com.example

import com.example.model.ClickRule
import com.example.vision.PixelBounds
import com.example.vision.RecognizedTextRegion
import com.example.vision.VisionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VisionEngineTest {

    @Test
    fun `matches trigger and action case-insensitively preferring line bounds`() {
        val regions =
            listOf(
                RecognizedTextRegion("DEFEAT\nTRY AGAIN", 0, 0, 500, 400, isLine = false),
                RecognizedTextRegion("DEFEAT", 100, 50, 300, 110, isLine = true),
                RecognizedTextRegion("Try Again", 150, 260, 350, 320, isLine = true),
            )
        val rules =
            listOf(
                ClickRule(
                    id = "r1",
                    name = "Defeat Retry",
                    triggerText = "defeat",
                    actionText = "try again",
                    cooldownMs = 4000L,
                    isEnabled = true,
                )
            )

        val match = VisionEngine.matchRules(regions, rules)
        assertNotNull(match)
        assertEquals(250f, match!!.centerX, 0.01f)
        assertEquals(290f, match.centerY, 0.01f)
        assertEquals(4000L, match.cooldownMs)
    }

    @Test
    fun `empty triggerText skips trigger check and matches actionText directly`() {
        val regions =
            listOf(
                RecognizedTextRegion("Продолжить", 200, 800, 400, 880, isLine = true)
            )
        val rules =
            listOf(
                ClickRule(
                    id = "r2",
                    name = "Any Continue",
                    triggerText = "",
                    actionText = "продолжить",
                    cooldownMs = 2500L,
                    isEnabled = true,
                )
            )

        val match = VisionEngine.matchRules(regions, rules)
        assertNotNull(match)
        assertEquals(300f, match!!.centerX, 0.01f)
        assertEquals(840f, match.centerY, 0.01f)
        assertEquals(2500L, match.cooldownMs)
    }

    @Test
    fun `returns null when trigger is absent or action button not found`() {
        val regions =
            listOf(
                RecognizedTextRegion("Поражение", 100, 100, 300, 160, isLine = true),
                RecognizedTextRegion("Меню", 100, 300, 250, 360, isLine = true),
            )
        val rules =
            listOf(
                ClickRule(
                    id = "r3",
                    name = "Defeat Retry",
                    triggerText = "Поражение",
                    actionText = "Повтор",
                    cooldownMs = 3000L,
                    isEnabled = true,
                ),
                ClickRule(
                    id = "r4",
                    name = "Victory Continue",
                    triggerText = "Победа",
                    actionText = "Меню",
                    cooldownMs = 3000L,
                    isEnabled = true,
                ),
            )

        assertNull(VisionEngine.matchRules(regions, rules))
    }

    @Test
    fun `ignores text regions inside floating overlay bounds`() {
        val overlayBounds = PixelBounds(left = 10, top = 40, right = 260, bottom = 90)
        val regions =
            listOf(
                // Floating panel's own label — must be ignored!
                RecognizedTextRegion("Клик: Повтор", 20, 50, 140, 80, isLine = true),
                // Actual game button outside overlay
                RecognizedTextRegion("Повтор", 180, 620, 340, 680, isLine = true),
            )
        val rules =
            listOf(
                ClickRule(
                    id = "r5",
                    name = "Retry",
                    triggerText = "",
                    actionText = "Повтор",
                    cooldownMs = 3000L,
                    isEnabled = true,
                )
            )

        val match = VisionEngine.matchRules(regions, rules, ignoredBounds = overlayBounds)
        assertNotNull(match)
        assertEquals(260f, match!!.centerX, 0.01f)
        assertEquals(650f, match.centerY, 0.01f)
    }

    @Test
    fun `extractSelectableTexts deduplicates and orders detected words`() {
        val regions =
            listOf(
                RecognizedTextRegion("Продолжить", 100, 500, 300, 550, isLine = true),
                RecognizedTextRegion("ПОБЕДА", 120, 100, 280, 150, isLine = true),
                RecognizedTextRegion("продолжить", 110, 560, 310, 610, isLine = true),
                RecognizedTextRegion("X", 450, 20, 470, 40, isLine = true),
            )

        val detected = VisionEngine.extractSelectableTexts(regions)
        assertEquals(2, detected.size)
        assertEquals("ПОБЕДА", detected[0].text)
        assertEquals("Продолжить", detected[1].text)
    }

    @Test
    fun `maps half-resolution capture coordinates back to real screen pixels`() {
        val (realX, realY) =
            VisionEngine.mapToScreenCoordinates(
                bitmapX = 270f,
                bitmapY = 600f,
                captureWidth = 540,
                captureHeight = 1200,
                screenWidth = 1080,
                screenHeight = 2400,
            )

        assertEquals(540f, realX, 0.01f)
        assertEquals(1200f, realY, 0.01f)
    }

    @Test
    fun `matches Cyrillic rule against visually similar Latin OCR lookalikes`() {
        val regions =
            listOf(
                RecognizedTextRegion("NOBTOP", 200, 700, 400, 760, isLine = true),
            )
        val rules =
            listOf(
                ClickRule(
                    id = "r_cyr",
                    name = "Повтор",
                    triggerText = "",
                    actionText = "Повтор",
                    cooldownMs = 3000L,
                    isEnabled = true,
                )
            )

        val match = VisionEngine.matchRules(regions, rules)
        assertNotNull(match)
        assertEquals(300f, match!!.centerX, 0.01f)
        assertEquals(730f, match.centerY, 0.01f)
    }

    @Test
    fun `templateMatcher finds exact RGB button patch and returns center coordinates`() {
        val screenW = 120
        val screenH = 120
        val screenPixels = IntArray(screenW * screenH) { 0xFF101820.toInt() }

        val tplW = 24
        val tplH = 20
        val templatePixels = IntArray(tplW * tplH)
        val targetX = 48
        val targetY = 64

        for (y in 0 until tplH) {
            for (x in 0 until tplW) {
                val color =
                    if ((x + y) % 3 == 0) 0xFFE53935.toInt() else 0xFFFFCA28.toInt()
                templatePixels[y * tplW + x] = color
                screenPixels[(targetY + y) * screenW + (targetX + x)] = color
            }
        }

        val match =
            com.example.vision.TemplateMatcher.matchInPixelBuffer(
                screenPixels = screenPixels,
                screenWidth = screenW,
                screenHeight = screenH,
                templatePixels = templatePixels,
                templateWidth = tplW,
                templateHeight = tplH,
                stepPx = 4,
                threshold = 0.80f,
            )

        assertNotNull(match)
        assertEquals(targetX + tplW * 0.5f, match!!.centerX, 0.01f)
        assertEquals(targetY + tplH * 0.5f, match.centerY, 0.01f)
        assertEquals(1.0f, match.similarity, 0.01f)
    }

    @Test
    fun `templateMatcher returns null when pattern is absent or inside ignored overlay bounds`() {
        val screenW = 100
        val screenH = 100
        val screenPixels = IntArray(screenW * screenH) { 0xFF000000.toInt() }
        val tplW = 20
        val tplH = 20
        val templatePixels = IntArray(tplW * tplH) { 0xFFFFFFFF.toInt() }

        // Absent on black screen -> null
        val absent =
            com.example.vision.TemplateMatcher.matchInPixelBuffer(
                screenPixels = screenPixels,
                screenWidth = screenW,
                screenHeight = screenH,
                templatePixels = templatePixels,
                templateWidth = tplW,
                templateHeight = tplH,
                stepPx = 4,
                threshold = 0.80f,
            )
        assertNull(absent)

        // Place white square inside ignored overlay bounds -> must still return null
        for (y in 12 until 12 + tplH) {
            for (x in 12 until 12 + tplW) {
                screenPixels[y * screenW + x] = 0xFFFFFFFF.toInt()
            }
        }
        val ignored =
            com.example.vision.TemplateMatcher.matchInPixelBuffer(
                screenPixels = screenPixels,
                screenWidth = screenW,
                screenHeight = screenH,
                templatePixels = templatePixels,
                templateWidth = tplW,
                templateHeight = tplH,
                stepPx = 4,
                threshold = 0.80f,
                ignoredBounds = PixelBounds(left = 0, top = 0, right = 50, bottom = 50),
            )
        assertNull(ignored)
    }
}
