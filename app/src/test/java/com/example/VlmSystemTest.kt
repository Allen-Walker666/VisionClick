package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.vlm.VlmClient
import com.example.vlm.VlmConfig
import com.example.vlm.VlmConfigRepository
import com.example.vlm.VlmLogLevel
import com.example.vlm.VlmLogger
import com.example.vlm.VlmResponse
import com.example.vlm.VlmTriggerDecision
import com.example.vlm.VlmTriggerTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VlmSystemTest {

    @Test
    fun `vlmConfigRepository persists defaults presets multi-key parsing and prompt reset`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = VlmConfigRepository.getInstance(context)

        repo.setUseVlmMode(true)
        repo.setProvider(VlmConfig.PROVIDER_GEMINI)
        repo.setCustomEndpoint(VlmConfig.DEFAULT_GEMINI_ENDPOINT)
        repo.setModelName(VlmConfig.DEFAULT_MODEL_NAME)
        repo.setApiKey("  keyA , keyB \n keyC \r\n , ")
        repo.resetSystemPrompt()

        val initial = repo.getConfig()
        assertTrue(initial.useVlmMode)
        assertEquals(VlmConfig.PROVIDER_GEMINI, initial.provider)
        assertEquals(VlmConfig.MODEL_GEMINI_4_HYDROGEN, initial.modelName)
        assertEquals(VlmConfig.DEFAULT_GEMINI_ENDPOINT, initial.customEndpoint)
        assertTrue(initial.hasApiKey)
        assertEquals(listOf("keyA", "keyB", "keyC"), initial.apiKeys)
        assertTrue(initial.systemPrompt.contains("has_gate_arrows"))
        assertTrue(VlmConfig.MODEL_PRESETS.contains(VlmConfig.MODEL_GEMINI_FLASH_LATEST))
        assertTrue(VlmConfig.MODEL_PRESETS.contains(VlmConfig.MODEL_GEMINI_4_HYDROGEN))
        assertTrue(VlmConfig.MODEL_PRESETS.contains(VlmConfig.MODEL_GEMINI_35_FLASH_LITE))

        repo.setApiKey(" , \n  ")
        assertFalse(repo.getConfig().hasApiKey)
        assertTrue(repo.getConfig().apiKeys.isEmpty())

        repo.selectModelPreset(VlmConfig.MODEL_QWEN_25_VL_72B)
        val openRouterCfg = repo.getConfig()
        assertEquals(VlmConfig.PROVIDER_OPENAI_COMPATIBLE, openRouterCfg.provider)
        assertEquals(VlmConfig.MODEL_QWEN_25_VL_72B, openRouterCfg.modelName)
        assertEquals(VlmConfig.DEFAULT_OPENAI_ENDPOINT, openRouterCfg.customEndpoint)

        repo.selectModelPreset(VlmConfig.MODEL_GEMINI_FLASH_LATEST)
        val geminiCfg = repo.getConfig()
        assertEquals(VlmConfig.PROVIDER_GEMINI, geminiCfg.provider)
        assertEquals(VlmConfig.MODEL_GEMINI_FLASH_LATEST, geminiCfg.modelName)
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
    fun `vlmClient crops top 70 percent scales to 480px quality 62 uses 12s readTimeout and remaps Y`() {
        assertEquals(0.70f, VlmClient.CROP_TOP_HEIGHT_FRACTION, 0.0001f)
        assertEquals(480, VlmClient.TARGET_IMAGE_WIDTH_PX)
        assertEquals(62, VlmClient.JPEG_QUALITY)
        assertEquals(5_000, VlmClient.CONNECT_TIMEOUT_MS)
        assertEquals(12_000, VlmClient.READ_TIMEOUT_MS)

        val src = Bitmap.createBitmap(1080, 2000, Bitmap.Config.ARGB_8888)
        src.eraseColor(Color.rgb(40, 80, 120))

        // Top 70% of 2000px = 1400px; scaled to 480px width => 480 x 622
        val croppedScaled = VlmClient.cropAndScaleBitmapForVlm(src)
        assertEquals(480, croppedScaled.width)
        assertEquals(622, croppedScaled.height)
        if (croppedScaled !== src) croppedScaled.recycle()

        val (mappedX, mappedY) = VlmClient.mapNormalizedCoordsToScreen(500, 1000, 1080, 2000)
        assertEquals(540f, mappedX, 0.1f)
        assertEquals(1400f, mappedY, 0.1f)
        val (gateX, gateY) = VlmClient.mapNormalizedCoordsToScreen(300, 600, 1080, 2000)
        assertEquals(324f, gateX, 0.1f)
        assertEquals(840f, gateY, 0.1f)

        val base64 = VlmClient.encodeBitmapToJpegBase64(src)
        assertTrue(base64.isNotBlank())
        assertFalse(src.isRecycled)
        src.recycle()

        // Regular Flash model: MUST include thinkingConfig.thinkingBudget = 0
        val flashPayload =
            VlmClient.buildGeminiRequestPayload(
                modelName = "gemini-flash-latest",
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

        // gemini-4-hydrogen (neither "lite" nor "pro"): MUST include thinkingConfig.thinkingBudget = 0
        val hydrogenPayload =
            VlmClient.buildGeminiRequestPayload(
                modelName = "gemini-4-hydrogen",
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        val hydrogenGenCfg = hydrogenPayload.getJSONObject("generationConfig")
        assertTrue(hydrogenGenCfg.has("thinkingConfig"))
        assertEquals(0, hydrogenGenCfg.getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        // Flash-Lite model: MUST NOT include thinkingConfig
        val flashLitePayload =
            VlmClient.buildGeminiRequestPayload(
                modelName = "gemini-3.5-flash-lite",
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        assertFalse(flashLitePayload.getJSONObject("generationConfig").has("thinkingConfig"))

        // Pro model: MUST NOT include thinkingConfig
        val proPayload =
            VlmClient.buildGeminiRequestPayload(
                modelName = "gemini-2.5-pro",
                systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT,
                base64Jpeg = base64,
                userText = "Analyze",
            )
        assertFalse(proPayload.getJSONObject("generationConfig").has("thinkingConfig"))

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
    fun `vlmClient rotates API keys on HTTP 429 and falls back strictly on HTTP 503 only`() {
        VlmLogger.clear()
        VlmClient.resetActiveKeyIndexForTesting()

        // Fallback errors: STRICTLY HTTP 503 ONLY (NOT timeout, NOT 429, NOT 400)
        assertTrue(VlmClient.isFallbackError(503))
        assertFalse(VlmClient.isFallbackError(VlmClient.ERROR_CODE_TIMEOUT))
        assertFalse(VlmClient.isFallbackError(429))
        assertFalse(VlmClient.isFallbackError(400))
        assertFalse(VlmClient.isFallbackError(401))

        val hydrogenCfg =
            VlmConfig(provider = VlmConfig.PROVIDER_GEMINI, modelName = "gemini-4-hydrogen")
        assertEquals("gemini-flash-latest", VlmClient.fallbackModelFor(hydrogenCfg))

        val flashLatestCfg =
            VlmConfig(provider = VlmConfig.PROVIDER_GEMINI, modelName = "gemini-flash-latest")
        assertEquals("gemini-3.5-flash-lite", VlmClient.fallbackModelFor(flashLatestCfg))

        val liteCfg =
            VlmConfig(provider = VlmConfig.PROVIDER_GEMINI, modelName = "gemini-3.5-flash-lite")
        assertEquals("gemini-flash-latest", VlmClient.fallbackModelFor(liteCfg))

        val openRouter =
            VlmConfig(
                provider = VlmConfig.PROVIDER_OPENAI_COMPATIBLE,
                modelName = VlmConfig.MODEL_QWEN_25_VL_72B,
            )
        assertNull(VlmClient.fallbackModelFor(openRouter))

        // 1) Multi-key pool on HTTP 429: switches key #1 -> #2 without changing model, remembers key #2
        val attempts = mutableListOf<Pair<String, String>>()
        val rotatedResult =
            VlmClient.executeWithKeyRotationAndFallback(
                config = hydrogenCfg,
                keys = listOf("key1", "key2", "key3"),
            ) { cfg, key ->
                attempts.add(cfg.effectiveModelName to key)
                if (key == "key1") {
                    VlmResponse.Error(429, "Quota exceeded")
                } else {
                    VlmResponse.Wait("OK on $key")
                }
            }
        assertTrue(rotatedResult is VlmResponse.Wait)
        assertEquals(
            listOf("gemini-4-hydrogen" to "key1", "gemini-4-hydrogen" to "key2"),
            attempts,
        )
        assertTrue(
            VlmLogger.exportAsText()
                .contains("WARN: ключ #1 исчерпан (429), переключение на ключ #2")
        )
        assertEquals(1, VlmClient.resolveActiveKeyIndex(3))

        // 2) Single key on HTTP 429: returns 429 immediately with NO fallback attempt
        VlmClient.resetActiveKeyIndexForTesting()
        val singleKeyAttempts = mutableListOf<Pair<String, String>>()
        val single429 =
            VlmClient.executeWithKeyRotationAndFallback(
                config = hydrogenCfg,
                keys = listOf("onlyKey"),
            ) { cfg, key ->
                singleKeyAttempts.add(cfg.effectiveModelName to key)
                VlmResponse.Error(429, "Quota exceeded")
            }
        assertTrue(single429 is VlmResponse.Error && single429.code == 429)
        assertEquals(listOf("gemini-4-hydrogen" to "onlyKey"), singleKeyAttempts)

        // 3) SocketTimeoutException: returns timeout immediately with NO fallback retry!
        val timeoutAttempts = mutableListOf<Pair<String, String>>()
        val timeoutResult =
            VlmClient.executeWithKeyRotationAndFallback(
                config = hydrogenCfg,
                keys = listOf("keyA", "keyB"),
            ) { cfg, key ->
                timeoutAttempts.add(cfg.effectiveModelName to key)
                VlmResponse.Error(VlmClient.ERROR_CODE_TIMEOUT, "Timeout")
            }
        assertTrue(
            timeoutResult is VlmResponse.Error && timeoutResult.code == VlmClient.ERROR_CODE_TIMEOUT
        )
        assertEquals(listOf("gemini-4-hydrogen" to "keyA"), timeoutAttempts)

        // 4) HTTP 503: keeps same key and performs single model fallback to gemini-flash-latest
        VlmLogger.clear()
        val fallbackAttempts = mutableListOf<Pair<String, String>>()
        val fallbackResult =
            VlmClient.executeWithKeyRotationAndFallback(
                config = hydrogenCfg,
                keys = listOf("keyA", "keyB"),
            ) { cfg, key ->
                fallbackAttempts.add(cfg.effectiveModelName to key)
                if (cfg.effectiveModelName == "gemini-4-hydrogen") {
                    VlmResponse.Error(503, "Overloaded")
                } else {
                    VlmResponse.Click(300, 600, "Перламутровые > Золотые")
                }
            }
        assertTrue(fallbackResult is VlmResponse.Click)
        assertEquals(
            listOf("gemini-4-hydrogen" to "keyA", "gemini-flash-latest" to "keyA"),
            fallbackAttempts,
        )
        assertTrue(VlmLogger.exportAsText().contains("WARN: резервный переход -> gemini-flash-latest"))
        assertEquals(0, VlmClient.resolveActiveKeyIndex(2))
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
    fun `vlmTriggerTracker enforces 8000ms background combat interval with 6 percent stability threshold`() {
        assertEquals(0.060f, VlmTriggerTracker.STABLE_DIFF_THRESHOLD, 0.0001f)
        assertEquals(8_000L, VlmTriggerTracker.MIN_REQUEST_INTERVAL_MS)
        val tracker = VlmTriggerTracker()

        // Active combat frames (>= 6.0%) never trigger requests
        assertEquals(VlmTriggerDecision.SKIP_COMBAT, tracker.evaluateDiff(0.08f, 1_000L))

        // 4.5% minor spark/HUD animation is below 6.0% threshold -> treated as stable!
        assertEquals(VlmTriggerDecision.WAIT_STABILIZING, tracker.evaluateDiff(0.045f, 1_300L))
        assertEquals(VlmTriggerDecision.SEND_STABILIZED, tracker.evaluateDiff(0.045f, 1_600L))

        // After a background request, next non-arrow frame must wait full 8000 ms!
        tracker.markRequestCompleted(2_000L, wasWaitResponse = true, wasArrowTrigger = false)
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.005f, 5_600L))
        assertEquals(VlmTriggerDecision.WAIT_COOLDOWN, tracker.evaluateDiff(0.005f, 9_500L))
        assertEquals(VlmTriggerDecision.SEND_SAFETY_RETRY, tracker.evaluateDiff(0.005f, 10_100L))
    }

    @Test
    fun `vlmTriggerTracker fires yellow gate arrows immediately even during 8000ms background cooldown`() {
        // 1) Chat-band exclusion: changing Y 53%..61% from black to white yields 0% diff!
        val base = createFilledBitmap(200, 400, Color.BLACK)
        val chatChanged = createFilledBitmap(200, 400, Color.BLACK)
        val chatTop = (400 * 0.535f).toInt()
        val chatBottom = (400 * 0.605f).toInt()
        for (y in chatTop until chatBottom) {
            for (x in 0 until 200) {
                chatChanged.setPixel(x, y, Color.WHITE)
            }
        }
        val gridBase = VlmTriggerTracker.sampleFrameGrid(base)
        val gridChat = VlmTriggerTracker.sampleFrameGrid(chatChanged)
        assertTrue(gridBase.size < 32 * 64)
        assertEquals(0f, VlmTriggerTracker.computeGridDiffRatio(gridBase, gridChat), 0.0001f)

        // 2) Full white bitmap still yields 1.0 diff
        val white = createFilledBitmap(200, 400, Color.WHITE)
        val gridWhite = VlmTriggerTracker.sampleFrameGrid(white)
        assertEquals(1f, VlmTriggerTracker.computeGridDiffRatio(gridBase, gridWhite), 0.0001f)

        // 3) Yellow gate arrows ▼ on only LEFT zone (X 18%..40%, Y 30%..38%) must NOT trigger
        val brightYellow = Color.rgb(255, 220, 20) // Hue ~51, Sat ~0.92, Val = 1.0
        val leftOnlyArrows = createFilledBitmap(200, 400, Color.BLACK)
        for (y in 130 until 136) {
            for (x in 54 until 60) { // 36 yellow px (within 12..90) in left zone (X 27%..30%, Y 32.5%..34%)
                leftOnlyArrows.setPixel(x, y, brightYellow)
            }
        }
        assertFalse(VlmTriggerTracker.detectYellowGateArrows(leftOnlyArrows))

        // 4) Two symmetric small ▼ arrows (36 px each, in 12..90) trigger IMMEDIATELY even during 8s cooldown!
        val bothArrows = leftOnlyArrows.copy(Bitmap.Config.ARGB_8888, true)
        for (y in 130 until 136) {
            for (x in 136 until 142) { // 36 yellow px (within 12..90) in right zone (X 68%..71%, Y 32.5%..34%)
                bothArrows.setPixel(x, y, brightYellow)
            }
        }
        assertTrue(VlmTriggerTracker.detectYellowGateArrows(bothArrows))

        // 5) Yellow combat VFX / background (> 90 px in a zone) must be REJECTED!
        val yellowVfx = bothArrows.copy(Bitmap.Config.ARGB_8888, true)
        for (y in 125 until 140) {
            for (x in 50 until 65) { // 225 yellow px > 90 in left zone -> false
                yellowVfx.setPixel(x, y, brightYellow)
            }
        }
        assertFalse(VlmTriggerTracker.detectYellowGateArrows(yellowVfx))

        val tracker = VlmTriggerTracker()
        tracker.markRequestCompleted(nowMs = 10_000L, wasWaitResponse = true, wasArrowTrigger = false)
        val (decision, diff) = tracker.evaluateBitmap(bothArrows, 10_300L)
        assertEquals(VlmTriggerDecision.SEND_INSTANT_ARROWS, decision)
        assertEquals(0f, diff, 0.0001f)

        base.recycle()
        chatChanged.recycle()
        white.recycle()
        leftOnlyArrows.recycle()
        bothArrows.recycle()
        yellowVfx.recycle()
    }

    @Test
    fun `vlmLogger enforces 100-entry ring buffer formats lines exports text and trims file over 200KB`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        VlmLogger.init(context)
        VlmLogger.clear()

        assertTrue(VlmLogger.logs.value.isEmpty())
        assertEquals("", VlmLogger.exportAsText())

        // Write 120 entries -> ring buffer must retain only the latest 100
        for (i in 1..120) {
            VlmLogger.log(
                if (i % 2 == 0) VlmLogLevel.NET else VlmLogLevel.INFO,
                "Event #$i",
            )
        }
        val entries = VlmLogger.logs.value
        assertEquals(VlmLogger.MAX_ENTRIES, entries.size)
        assertEquals("Event #21", entries.first().message)
        assertEquals("Event #120", entries.last().message)

        val firstLine = entries.first().formatLine()
        assertTrue(
            Regex("""^\[\d{2}:\d{2}:\d{2}\.\d{3}] \[INFO] Event #21$""").matches(firstLine)
        )

        val exported = VlmLogger.exportAsText()
        assertEquals(100, exported.lines().size)
        assertTrue(exported.contains("[NET] Event #120"))

        // Verify disk persistence & >200 KB trim
        val payload = "X".repeat(2_048)
        for (i in 1..130) {
            VlmLogger.warn("trim-$i $payload")
        }
        val logFile = VlmLogger.getLogFileForTesting()
        assertTrue(logFile != null && logFile.exists())
        assertTrue(logFile!!.length() <= VlmLogger.MAX_FILE_BYTES)
        assertTrue(logFile.length() > 0L)

        VlmLogger.clear()
        assertTrue(VlmLogger.logs.value.isEmpty())
    }

    private fun createFilledBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { color }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }
}
