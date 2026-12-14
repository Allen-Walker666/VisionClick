package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.vlm.VlmClient
import com.example.vlm.VlmConfig
import com.example.vlm.VlmConfigRepository
import com.example.vlm.VlmResponse
import com.example.vlm.VlmTriggerDecision
import com.example.vlm.VlmTriggerTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VlmSystemTest {

    @Test
    fun `vlmConfigRepository persists defaults provider switching presets and prompt reset`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = VlmConfigRepository.getInstance(context)

        // Reset clean baseline
        repo.setUseVlmMode(true)
        repo.setProvider(VlmConfig.PROVIDER_GEMINI)
        repo.setCustomEndpoint(VlmConfig.DEFAULT_GEMINI_ENDPOINT)
        repo.setModelName(VlmConfig.DEFAULT_MODEL_NAME)
        repo.setApiKey("")
        repo.resetSystemPrompt()

        val initial = repo.getConfig()
        assertTrue(initial.useVlmMode)
        assertEquals(VlmConfig.PROVIDER_GEMINI, initial.provider)
        assertEquals(VlmConfig.MODEL_GEMINI_35_FLASH_LITE, initial.modelName)
        assertEquals(VlmConfig.DEFAULT_GEMINI_ENDPOINT, initial.customEndpoint)
        assertTrue(initial.systemPrompt.contains("ВЫБОР ВРАТ"))

        // Selecting OpenRouter Qwen preset automatically switches provider and endpoint
        repo.selectModelPreset(VlmConfig.MODEL_QWEN_25_VL_72B)
        val openRouterCfg = repo.getConfig()
        assertEquals(VlmConfig.PROVIDER_OPENAI_COMPATIBLE, openRouterCfg.provider)
        assertEquals(VlmConfig.MODEL_QWEN_25_VL_72B, openRouterCfg.modelName)
        assertEquals(VlmConfig.DEFAULT_OPENAI_ENDPOINT, openRouterCfg.customEndpoint)

        // Selecting Gemini 3.8 preset switches back to Gemini + default Gemini endpoint
        repo.selectModelPreset(VlmConfig.MODEL_GEMINI_38_FLASH)
        val geminiCfg = repo.getConfig()
        assertEquals(VlmConfig.PROVIDER_GEMINI, geminiCfg.provider)
        assertEquals(VlmConfig.MODEL_GEMINI_38_FLASH, geminiCfg.modelName)
        assertEquals(VlmConfig.DEFAULT_GEMINI_ENDPOINT, geminiCfg.customEndpoint)

        // Prompt edit & reset
        repo.setSystemPrompt("Кастомный промт")
        assertEquals("Кастомный промт", repo.getConfig().systemPrompt)
        repo.resetSystemPrompt()
        assertEquals(VlmConfig.DEFAULT_SYSTEM_PROMPT, repo.getConfig().systemPrompt)

        // Toggle local fallback mode
        repo.setUseVlmMode(false)
        assertFalse(repo.getConfig().useVlmMode)
        repo.setUseVlmMode(true)
    }

    @Test
    fun `vlmClient scales screenshot to 540px width and builds valid Gemini and OpenAI payloads`() {
        val src = Bitmap.createBitmap(1080, 2160, Bitmap.Config.ARGB_8888)
        src.eraseColor(Color.rgb(40, 80, 120))

        val scaled = VlmClient.scaleBitmapForVlm(src, VlmClient.TARGET_IMAGE_WIDTH_PX)
        assertEquals(540, scaled.width)
        assertEquals(1080, scaled.height)
        if (scaled !== src) scaled.recycle()

        val base64 = VlmClient.encodeBitmapToJpegBase64(src)
        assertTrue(base64.isNotBlank())
        assertFalse(src.isRecycled)
        src.recycle()

        val geminiPayload =
            VlmClient.buildGeminiRequestPayload(
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        val genCfg = geminiPayload.getJSONObject("generationConfig")
        assertEquals("application/json", genCfg.getString("responseMimeType"))
        assertEquals(0.1, genCfg.getDouble("temperature"), 0.001)
        val props = genCfg.getJSONObject("responseSchema").getJSONObject("properties")
        assertTrue(props.has("action"))
        assertTrue(props.has("x"))
        assertTrue(props.has("y"))
        assertTrue(props.has("reason"))

        val openAiPayload =
            VlmClient.buildOpenAiRequestPayload(
                modelName = VlmConfig.MODEL_QWEN_25_VL_72B,
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        assertEquals(VlmConfig.MODEL_QWEN_25_VL_72B, openAiPayload.getString("model"))
        val userMsg = openAiPayload.getJSONArray("messages").getJSONObject(1)
        val imagePart = userMsg.getJSONArray("content").getJSONObject(1)
        assertEquals("image_url", imagePart.getString("type"))
        assertTrue(
            imagePart.getJSONObject("image_url").getString("url").startsWith("data:image/jpeg;base64,")
        )
    }

    @Test
    fun `vlmClient parses Gemini JSON and markdown-fenced OpenAI responses with clamping`() {
        val geminiClickJson =
            """
            {
              "candidates": [{
                "content": {
                  "parts": [{
                    "text": "{\"action\":\"CLICK\",\"x\":315,\"y\":440,\"reason\":\"Оранжевые врата > Золотые\"}"
                  }]
                }
              }]
            }
            """.trimIndent()
        val geminiResult = VlmClient.parseGeminiResponseBody(geminiClickJson)
        assertTrue(geminiResult is VlmResponse.Click)
        val click = geminiResult as VlmResponse.Click
        assertEquals(315, click.normX)
        assertEquals(440, click.normY)
        assertEquals("Оранжевые врата > Золотые", click.reason)

        val openAiFencedWait =
            """
            {
              "choices": [{
                "message": {
                  "content": "```json\n{\"action\":\"WAIT\",\"x\":0,\"y\":0,\"reason\":\"Идёт активный бой с монстрами\"}\n```"
                }
              }]
            }
            """.trimIndent()
        val waitResult = VlmClient.parseOpenAiResponseBody(openAiFencedWait)
        assertTrue(waitResult is VlmResponse.Wait)
        assertEquals("Идёт активный бой с монстрами", (waitResult as VlmResponse.Wait).reason)

        // Clamping out-of-range coordinates & 40-char reason truncation
        val clamped =
            VlmClient.parseActionJson(
                """{"action":"CLICK","x":1450,"y":-20,"reason":"Очень длинное пояснение которое явно превышает сорок символов"}"""
            ) as VlmResponse.Click
        assertEquals(1000, clamped.normX)
        assertEquals(0, clamped.normY)
        assertTrue(clamped.reason.length <= 40)
    }

    @Test
    fun `vlmTriggerTracker suppresses combat spam sends on 2 stable checks and retries after 5000ms`() {
        val tracker = VlmTriggerTracker()

        // Active combat frames (diff >= 3.5%) never trigger requests
        assertEquals(VlmTriggerDecision.SKIP_COMBAT, tracker.evaluateDiff(0.14f, 1_000L))
        assertEquals(VlmTriggerDecision.SKIP_COMBAT, tracker.evaluateDiff(0.08f, 1_300L))

        // Screen stabilizes (< 3.5%) -> 1st check waits, 2nd check triggers SEND_STABILIZED
        assertEquals(VlmTriggerDecision.WAIT_STABILIZING, tracker.evaluateDiff(0.01f, 1_600L))
        assertEquals(VlmTriggerDecision.SEND_STABILIZED, tracker.evaluateDiff(0.01f, 1_900L))
        tracker.markRequestCompleted(2_000L)

        // Static screen right after click waits (no spam before 5000 ms)
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.005f, 4_600L))
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.005f, 6_800L))

        // Static screen unchanged > 5000 ms after last action -> safety retry fires!
        assertEquals(VlmTriggerDecision.SEND_SAFETY_RETRY, tracker.evaluateDiff(0.005f, 7_100L))
        tracker.markRequestCompleted(7_200L)

        // Screen moves into new room then stabilizes -> respects 2500 ms minimum interval
        assertEquals(VlmTriggerDecision.SKIP_COMBAT, tracker.evaluateDiff(0.20f, 8_000L))
        assertEquals(VlmTriggerDecision.WAIT_STABILIZING, tracker.evaluateDiff(0.01f, 8_600L))
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.01f, 9_000L))
        assertEquals(VlmTriggerDecision.SEND_STABILIZED, tracker.evaluateDiff(0.01f, 9_800L))
    }

    @Test
    fun `vlmTriggerTracker 32x64 grid diff measures identical vs changed bitmaps accurately`() {
        val black = createFilledBitmap(128, 256, Color.BLACK)
        val blackCopy = createFilledBitmap(128, 256, Color.BLACK)
        val white = createFilledBitmap(128, 256, Color.WHITE)

        val gridA = VlmTriggerTracker.sampleFrameGrid(black)
        val gridB = VlmTriggerTracker.sampleFrameGrid(blackCopy)
        val gridC = VlmTriggerTracker.sampleFrameGrid(white)

        assertEquals(32 * 64, gridA.size)
        assertEquals(0f, VlmTriggerTracker.computeGridDiffRatio(gridA, gridB), 0.0001f)
        assertEquals(1f, VlmTriggerTracker.computeGridDiffRatio(gridA, gridC), 0.0001f)

        black.recycle()
        blackCopy.recycle()
        white.recycle()
    }

    private fun createFilledBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { color }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }
}
