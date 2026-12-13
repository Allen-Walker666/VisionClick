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
                threshold = 0.68f,
                ignoredBounds = PixelBounds(left = 0, top = 0, right = 50, bottom = 50),
            )
        assertNull(ignored)
    }

    @Test
    fun `evaluateRulesInOrder checks every enabled rule top-to-bottom across mixed template and text rules`() =
        kotlinx.coroutines.test.runTest {
            val evaluatedIds = mutableListOf<String>()
            val rules =
                listOf(
                    ClickRule(
                        id = "tpl_miss",
                        name = "Шаблон #1",
                        templatePath = "/tmp/tpl1.png",
                        isEnabled = true,
                    ),
                    ClickRule(
                        id = "disabled_rule",
                        name = "Отключено",
                        actionText = "Повтор",
                        isEnabled = false,
                    ),
                    ClickRule(
                        id = "text_miss",
                        name = "Победа → Продолжить",
                        triggerText = "Победа",
                        actionText = "Продолжить",
                        isEnabled = true,
                    ),
                    ClickRule(
                        id = "tpl_hit",
                        name = "Шаблон #2",
                        templatePath = "/tmp/tpl2.png",
                        cooldownMs = 2200L,
                        isEnabled = true,
                    ),
                    ClickRule(
                        id = "text_after_hit",
                        name = "Повтор",
                        actionText = "Повтор",
                        isEnabled = true,
                    ),
                )

            val match =
                VisionEngine.evaluateRulesInOrder(
                    rules = rules,
                    fastTextRegions = emptyList(),
                    loadFullTextRegions = {
                        listOf(RecognizedTextRegion("Повтор", 100, 500, 220, 560, isLine = true))
                    },
                    findTemplateMatch = { rule ->
                        evaluatedIds.add(rule.id)
                        if (rule.id == "tpl_hit") {
                            com.example.vision.TemplateMatchResult(
                                centerX = 320f,
                                centerY = 640f,
                                similarity = 0.74f,
                            )
                        } else {
                            null
                        }
                    },
                )

            assertNotNull(match)
            assertEquals("tpl_hit", match!!.rule.id)
            assertEquals("Шаблон #2", match.rule.name)
            assertEquals(320f, match.centerX, 0.01f)
            assertEquals(640f, match.centerY, 0.01f)
            assertEquals(2200L, match.cooldownMs)
            assertEquals(listOf("tpl_miss", "tpl_hit"), evaluatedIds)
        }

    @Test
    fun `evaluateRulesInOrder falls through missed template rules to match a subsequent text rule`() =
        kotlinx.coroutines.test.runTest {
            val rules =
                listOf(
                    ClickRule(
                        id = "tpl_miss",
                        name = "Шаблон #1",
                        templatePath = "/tmp/missing.png",
                        isEnabled = true,
                    ),
                    ClickRule(
                        id = "text_hit",
                        name = "Поражение → Повтор",
                        triggerText = "Поражение",
                        actionText = "Повтор",
                        cooldownMs = 3100L,
                        isEnabled = true,
                    ),
                )

            val match =
                VisionEngine.evaluateRulesInOrder(
                    rules = rules,
                    fastTextRegions = emptyList(),
                    loadFullTextRegions = {
                        listOf(
                            RecognizedTextRegion("Поражение", 80, 120, 280, 180, isLine = true),
                            RecognizedTextRegion("Повтор", 120, 700, 320, 760, isLine = true),
                        )
                    },
                    findTemplateMatch = { null },
                )

            assertNotNull(match)
            assertEquals("text_hit", match!!.rule.id)
            assertEquals(220f, match.centerX, 0.01f)
            assertEquals(730f, match.centerY, 0.01f)
            assertEquals(0.82f, ClickRule.DEFAULT_MATCH_THRESHOLD, 0.001f)
            assertEquals(30f, VisionEngine.MIN_OCR_CONFIDENCE, 0.01f)
        }

    @Test
    fun `evaluateRulesInOrder skips rule on independent cooldown so next rule triggers immediately`() =
        kotlinx.coroutines.test.runTest {
            val rules =
                listOf(
                    ClickRule(
                        id = "rule_a",
                        name = "Кнопка А",
                        actionText = "Испытание",
                        cooldownMs = 5000L,
                        isEnabled = true,
                    ),
                    ClickRule(
                        id = "rule_b",
                        name = "Кнопка Б",
                        actionText = "Повтор",
                        cooldownMs = 3000L,
                        isEnabled = true,
                    ),
                )
            val regions =
                listOf(
                    RecognizedTextRegion("Испытание", 100, 300, 300, 360, isLine = true),
                    RecognizedTextRegion("Повтор", 100, 700, 300, 760, isLine = true),
                )

            // rule_a was triggered 1000ms ago (still inside its 5000ms cooldown) -> must skip to rule_b!
            val match =
                VisionEngine.evaluateRulesInOrder(
                    rules = rules,
                    fastTextRegions = regions,
                    ruleLastTriggeredAt = mapOf("rule_a" to 10_000L),
                    nowMs = 11_000L,
                    loadFullTextRegions = { regions },
                    findTemplateMatch = { null },
                )

            assertNotNull(match)
            assertEquals("rule_b", match!!.rule.id)
            assertEquals(200f, match.centerX, 0.01f)
            assertEquals(730f, match.centerY, 0.01f)
        }

    @Test
    fun `templateMatcher enforces strict 22 RGB channel tolerance and 0_82 default threshold`() {
        val screenW = 100
        val screenH = 100
        val screenPixels = IntArray(screenW * screenH) { 0xFF000000.toInt() }

        val tplW = 24
        val tplH = 24
        // Template is RGB(100, 140, 200)
        val templatePixels = IntArray(tplW * tplH) { 0xFF648CC8.toInt() }
        // Slight shift within +/-22 per channel: RGB(118, 158, 218) -> diff (18, 18, 18) <= 22
        val subtleShiftColor = 0xFF769EDA.toInt()
        for (y in 40 until 40 + tplH) {
            for (x in 32 until 32 + tplW) {
                screenPixels[y * screenW + x] = subtleShiftColor
            }
        }

        assertEquals(22, com.example.vision.TemplateMatcher.RGB_CHANNEL_TOLERANCE)
        assertEquals(0.82f, ClickRule.DEFAULT_MATCH_THRESHOLD, 0.001f)

        val match =
            com.example.vision.TemplateMatcher.matchInPixelBuffer(
                screenPixels = screenPixels,
                screenWidth = screenW,
                screenHeight = screenH,
                templatePixels = templatePixels,
                templateWidth = tplW,
                templateHeight = tplH,
                stepPx = 4,
                threshold = ClickRule.DEFAULT_MATCH_THRESHOLD,
            )

        assertNotNull(match)
        assertEquals(32 + tplW * 0.5f, match!!.centerX, 0.01f)
        assertEquals(40 + tplH * 0.5f, match.centerY, 0.01f)
        assertEquals(1.0f, match.similarity, 0.01f)

        // Larger shift outside +/-22 per channel: RGB(135, 175, 230) -> diff (35, 35, 30) > 22 -> MUST NOT match
        val shiftedOutsideTolerance = 0xFF87AFE6.toInt()
        for (y in 40 until 40 + tplH) {
            for (x in 32 until 32 + tplW) {
                screenPixels[y * screenW + x] = shiftedOutsideTolerance
            }
        }
        val rejected =
            com.example.vision.TemplateMatcher.matchInPixelBuffer(
                screenPixels = screenPixels,
                screenWidth = screenW,
                screenHeight = screenH,
                templatePixels = templatePixels,
                templateWidth = tplW,
                templateHeight = tplH,
                stepPx = 4,
                threshold = ClickRule.DEFAULT_MATCH_THRESHOLD,
            )
        assertNull(rejected)
    }

    @Test
    fun `computeOcrDimensions downscales wide frames to 800px preserving aspect ratio`() {
        val (w1, h1) = VisionEngine.computeOcrDimensions(1080, 2400)
        assertEquals(800, w1)
        assertEquals(1778, h1)

        val (w2, h2) = VisionEngine.computeOcrDimensions(640, 480)
        assertEquals(640, w2)
        assertEquals(480, h2)
    }
}
