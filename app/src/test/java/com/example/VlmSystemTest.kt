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

        repo.setUseVlmMode(true)
        repo.setProvider(VlmConfig.PROVIDER_GEMINI)
        repo.setCustomEndpoint(VlmConfig.DEFAULT_GEMINI_ENDPOINT)
        repo.setModelName(VlmConfig.DEFAULT_MODEL_NAME)
        repo.setApiKey("")
        repo.resetSystemPrompt()

        val initial = repo.getConfig()
        assertTrue(initial.useVlmMode)
        assertEquals(VlmConfig.PROVIDER_GEMINI, initial.provider)
        assertEquals(VlmConfig.MODEL_GEMINI_4_HYDROGEN, initial.modelName)
        assertEquals(VlmConfig.DEFAULT_GEMINI_ENDPOINT, initial.customEndpoint)
        assertTrue(initial.systemPrompt.contains("has_gate_arrows"))
        assertTrue(VlmConfig.MODEL_PRESETS.contains(VlmConfig.MODEL_GEMINI_4_HYDROGEN))
        assertTrue(VlmConfig.MODEL_PRESETS.contains(VlmConfig.MODEL_GEMINI_4_NEON))
        assertTrue(VlmConfig.MODEL_PRESETS.contains(VlmConfig.MODEL_GEMINI_35_FLASH_LITE))

        repo.selectModelPreset(VlmConfig.MODEL_QWEN_25_VL_72B)
        val openRouterCfg = repo.getConfig()
        assertEquals(VlmConfig.PROVIDER_OPENAI_COMPATIBLE, openRouterCfg.provider)
        assertEquals(VlmConfig.MODEL_QWEN_25_VL_72B, openRouterCfg.modelName)
        assertEquals(VlmConfig.DEFAULT_OPENAI_ENDPOINT, openRouterCfg.customEndpoint)

        repo.selectModelPreset(VlmConfig.MODEL_GEMINI_4_NEON)
        val geminiCfg = repo.getConfig()
        assertEquals(VlmConfig.PROVIDER_GEMINI, geminiCfg.provider)
        assertEquals(VlmConfig.MODEL_GEMINI_4_NEON, geminiCfg.modelName)
        assertEquals(VlmConfig.DEFAULT_GEMINI_ENDPOINT, geminiCfg.customEndpoint)

        repo.setSystemPrompt("Кастомный промт")
        assertEquals("Кастомный промт", repo.getConfig().systemPrompt)
        repo.resetSystemPrompt()
        assertEquals(VlmConfig.DEFAULT_SYSTEM_PROMPT, repo.getConfig().systemPrompt)

        repo.setUseVlmMode(false)
        assertFalse(repo.getConfig().useVlmMode)
        repo.setUseVlmMode(true)
    }

    @Test
    fun `vlmClient scales to 768px quality 85 builds ordered schema and excludes flash-lite from thinkingConfig`() {
        assertEquals(768, VlmClient.TARGET_IMAGE_WIDTH_PX)
        assertEquals(85, VlmClient.JPEG_QUALITY)
        assertEquals(5_000, VlmClient.CONNECT_TIMEOUT_MS)
        assertEquals(7_000, VlmClient.READ_TIMEOUT_MS)

        val src = Bitmap.createBitmap(1080, 2160, Bitmap.Config.ARGB_8888)
        src.eraseColor(Color.rgb(40, 80, 120))

        val scaled = VlmClient.scaleBitmapForVlm(src, VlmClient.TARGET_IMAGE_WIDTH_PX)
        assertEquals(768, scaled.width)
        assertEquals(1536, scaled.height)
        if (scaled !== src) scaled.recycle()

        val base64 = VlmClient.encodeBitmapToJpegBase64(src)
        assertTrue(base64.isNotBlank())
        assertFalse(src.isRecycled)
        src.recycle()

        // Regular Flash model (without "lite"): MUST include thinkingConfig.thinkingBudget = 0
        val flashPayload =
            VlmClient.buildGeminiRequestPayload(
                modelName = "gemini-2.5-flash",
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        val flashGenCfg = flashPayload.getJSONObject("generationConfig")
        assertEquals("application/json", flashGenCfg.getString("responseMimeType"))
        assertEquals(0.1, flashGenCfg.getDouble("temperature"), 0.001)
        assertTrue(flashGenCfg.has("thinkingConfig"))
        assertEquals(0, flashGenCfg.getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        val schema = flashGenCfg.getJSONObject("responseSchema")
        val ordering = schema.getJSONArray("propertyOrdering")
        val expectedOrder =
            listOf("has_gate_arrows", "left_gate", "right_gate", "action", "x", "y", "reason")
        assertEquals(expectedOrder.size, ordering.length())
        expectedOrder.forEachIndexed { idx, field ->
            assertEquals(field, ordering.getString(idx))
        }

        // Flash-Lite model: MUST NOT include thinkingConfig (causes HTTP 400)
        val flashLitePayload =
            VlmClient.buildGeminiRequestPayload(
                modelName = "gemini-3.5-flash-lite",
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        assertFalse(flashLitePayload.getJSONObject("generationConfig").has("thinkingConfig"))

        // Non-Flash model: MUST NOT attach thinkingConfig
        val hydrogenPayload =
            VlmClient.buildGeminiRequestPayload(
                modelName = "gemini-4-hydrogen",
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        assertFalse(hydrogenPayload.getJSONObject("generationConfig").has("thinkingConfig"))

        // OpenAI-compatible payload must contain chain-of-thought instructions and image_url
        val openAiPayload =
            VlmClient.buildOpenAiRequestPayload(
                modelName = VlmConfig.MODEL_QWEN_25_VL_72B,
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        val systemMsgContent =
            openAiPayload.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(systemMsgContent.contains("has_gate_arrows"))
        assertTrue(systemMsgContent.contains("left_gate"))
        assertTrue(systemMsgContent.contains("right_gate"))
        val userMsg = openAiPayload.getJSONArray("messages").getJSONObject(1)
        val imagePart = userMsg.getJSONArray("content").getJSONObject(1)
        assertEquals("image_url", imagePart.getString("type"))
        assertTrue(
            imagePart.getJSONObject("image_url").getString("url").startsWith("data:image/jpeg;base64,")
        )
    }

    @Test
    fun `vlmClient parses chain-of-thought responses and enforces click when has_gate_arrows is true`() {
        val geminiClickJson =
            """
            {
              "candidates": [{
                "content": {
                  "parts": [{
                    "text": "{\"has_gate_arrows\":true,\"left_gate\":\"DIAMOND\",\"right_gate\":\"ORANGE\",\"action\":\"CLICK\",\"x\":315,\"y\":440,\"reason\":\"Перламутровые > Оранжевые\"}"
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
        assertEquals("Перламутровые > Оранжевые", click.reason)

        // Safeguard: even if a model mistakenly returns WAIT when has_gate_arrows == true,
        // VlmClient upgrades it to CLICK on the strictly higher-rank gate!
        val forcedClick =
            VlmClient.parseActionJson(
                """{"has_gate_arrows":true,"left_gate":"ORANGE","right_gate":"DIAMOND","action":"WAIT","x":0,"y":0,"reason":"WAIT"}"""
            ) as VlmResponse.Click
        assertTrue(forcedClick.normX > 500)
        assertEquals("Перламутровые > Оранжевые", forcedClick.reason)

        val openAiFencedWait =
            """
            {
              "choices": [{
                "message": {
                  "content": "```json\n{\"has_gate_arrows\":false,\"left_gate\":\"NONE\",\"right_gate\":\"NONE\",\"action\":\"WAIT\",\"x\":0,\"y\":0,\"reason\":\"Идёт активный бой с монстрами\"}\n```"
                }
              }]
            }
            """.trimIndent()
        val waitResult = VlmClient.parseOpenAiResponseBody(openAiFencedWait)
        assertTrue(waitResult is VlmResponse.Wait)
        assertEquals("Идёт активный бой с монстрами", (waitResult as VlmResponse.Wait).reason)
    }

    @Test
    fun `vlmClient builds two-step fallback chain flash-lite then gemini-4-hydrogen on 503 429 and timeout`() {
        assertTrue(VlmClient.isTransientFallbackError(503))
        assertTrue(VlmClient.isTransientFallbackError(429))
        assertTrue(VlmClient.isTransientFallbackError(VlmClient.ERROR_CODE_TIMEOUT))
        assertFalse(VlmClient.isTransientFallbackError(400))
        assertFalse(VlmClient.isTransientFallbackError(401))

        val neonCfg = VlmConfig(provider = VlmConfig.PROVIDER_GEMINI, modelName = "gemini-4-neon")
        assertEquals(
            listOf("gemini-3.5-flash-lite", "gemini-4-hydrogen"),
            VlmClient.fallbackModelsFor(neonCfg),
        )

        val hydrogenCfg =
            VlmConfig(provider = VlmConfig.PROVIDER_GEMINI, modelName = "gemini-4-hydrogen")
        assertEquals(
            listOf("gemini-3.5-flash-lite"),
            VlmClient.fallbackModelsFor(hydrogenCfg),
        )

        val liteCfg =
            VlmConfig(provider = VlmConfig.PROVIDER_GEMINI, modelName = "gemini-3.5-flash-lite")
        assertEquals(
            listOf("gemini-4-hydrogen"),
            VlmClient.fallbackModelsFor(liteCfg),
        )

        val openRouter =
            VlmConfig(
                provider = VlmConfig.PROVIDER_OPENAI_COMPATIBLE,
                modelName = VlmConfig.MODEL_QWEN_25_VL_72B,
            )
        assertTrue(VlmClient.fallbackModelsFor(openRouter).isEmpty())
    }

    @Test
    fun `vlmClient filters live Google models list to gemini generateContent models`() {
        val mockApiJson =
            """
            {
              "models": [
                {
                  "name": "models/gemini-2.5-flash",
                  "supportedGenerationMethods": ["generateContent", "countTokens"]
                },
                {
                  "name": "models/gemini-2.5-pro",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/text-embedding-004",
                  "supportedGenerationMethods": ["embedContent"]
                },
                {
                  "name": "models/gemini-embedding-exp",
                  "supportedGenerationMethods": ["embedContent"]
                },
                {
                  "name": "models/imagen-3.0-generate-002",
                  "supportedGenerationMethods": ["generateContent"]
                }
              ]
            }
            """.trimIndent()

        val parsed = VlmClient.parseAvailableGeminiModels(mockApiJson)
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), parsed)
    }

    @Test
    fun `vlmTriggerTracker retries static WAIT after 2500ms and static CLICK after 5000ms`() {
        val tracker = VlmTriggerTracker()

        // Active combat frames never trigger requests
        assertEquals(VlmTriggerDecision.SKIP_COMBAT, tracker.evaluateDiff(0.14f, 1_000L))

        // Screen stabilizes -> 2nd check sends
        assertEquals(VlmTriggerDecision.WAIT_STABILIZING, tracker.evaluateDiff(0.01f, 1_300L))
        assertEquals(VlmTriggerDecision.SEND_STABILIZED, tracker.evaluateDiff(0.01f, 1_600L))

        // After a CLICK response, static screen waits full 5000 ms safety retry
        tracker.markRequestCompleted(2_000L, wasWaitResponse = false)
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.005f, 4_600L))
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.005f, 6_800L))
        assertEquals(VlmTriggerDecision.SEND_SAFETY_RETRY, tracker.evaluateDiff(0.005f, 7_100L))

        // After a WAIT response on a static screen, re-check triggers in just 2500 ms!
        tracker.markRequestCompleted(7_200L, wasWaitResponse = true)
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.005f, 9_500L))
        assertEquals(VlmTriggerDecision.SEND_SAFETY_RETRY, tracker.evaluateDiff(0.005f, 9_750L))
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
