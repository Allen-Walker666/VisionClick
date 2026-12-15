package com.example.vlm

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Structured decision returned by a cloud multimodal VLM model.
 */
sealed class VlmResponse {
    data class Click(
        val normX: Int,
        val normY: Int,
        val reason: String,
    ) : VlmResponse()

    data class Wait(
        val reason: String,
    ) : VlmResponse()

    data class Error(
        val code: Int,
        val message: String,
    ) : VlmResponse()
}

/**
 * Result of the manual "Тест запроса VLM" connectivity check in settings.
 */
sealed class VlmTestResult {
    data class Success(val message: String) : VlmTestResult()

    data class Failure(val code: Int, val message: String) : VlmTestResult()
}

/**
 * Result of fetching the live list of available Gemini models from Google's API.
 */
sealed class VlmModelsFetchResult {
    data class Success(val models: List<String>) : VlmModelsFetchResult()

    data class Failure(val code: Int, val message: String) : VlmModelsFetchResult()
}

/**
 * Zero-dependency HTTP client for Gemini and OpenAI-compatible VLM endpoints
 * built on [HttpURLConnection] and [org.json], with per-phase timing and [VlmLogger] telemetry.
 */
object VlmClient {

    private const val TAG = "VlmClient"
    const val CROP_TOP_HEIGHT_FRACTION = 0.70f
    const val TARGET_IMAGE_WIDTH_PX = 480
    const val JPEG_QUALITY = 62
    const val CONNECT_TIMEOUT_MS = 5_000
    const val READ_TIMEOUT_MS = 12_000
    const val HTTP_BAD_REQUEST = 400
    const val HTTP_TOO_MANY_REQUESTS = 429
    const val HTTP_SERVICE_UNAVAILABLE = 503
    const val ERROR_CODE_TIMEOUT = -10
    const val FALLBACK_MODEL_NAME = VlmConfig.MODEL_GEMINI_FLASH_LATEST
    const val FALLBACK_ALTERNATE_MODEL_NAME = VlmConfig.MODEL_GEMINI_35_FLASH_LITE
    private const val MAX_REASON_LENGTH = 40
    private const val MAX_ERROR_BODY_LOG_CHARS = 120
    private const val DEFAULT_LEFT_GATE_NORM_X = 295
    private const val DEFAULT_RIGHT_GATE_NORM_X = 705
    private const val DEFAULT_GATE_NORM_Y = 620

    private val keyRotationLock = Any()
    private var activeApiKeyIndex: Int = 0

    private val GATE_ENUM_VALUES = listOf("DIAMOND", "ORANGE", "GOLD", "PURPLE", "NONE")

    private val CHAIN_OF_THOUGHT_PROTOCOL_RULE =
        """
        СТРОГИЙ ПРОТОКОЛ ОТВЕТА:
        1) Сначала проверь has_gate_arrows (true, если в центре экрана видны два жёлтых треугольника-указателя ▼ над двумя порталами).
        2) Определи left_gate и right_gate из ["DIAMOND", "ORANGE", "GOLD", "PURPLE", "NONE"] (DIAMOND = перламутровые/радужно-голубые 5 ромбов, ORANGE = оранжевые 3 ромба, GOLD = золотые/жёлтые 2 ромба, PURPLE = фиолетовые 1 ромб).
        3) ОБЯЗАТЕЛЬНОЕ ПРАВИЛО: Если has_gate_arrows == true, возвращать action = "WAIT" СТРОГО ЗАПРЕЩЕНО — обязательно выбери портал с высшим рангом (DIAMOND > ORANGE > GOLD > PURPLE) и верни action = "CLICK" с координатами центра этого портала (x, y от 0 до 1000).
        4) В reason укажи краткий итог на русском до 40 символов (например: "Перламутровые > Оранжевые").
        """.trimIndent()

    /**
     * Crops the top 70% of [bitmap] (dropping the bottom 30% skill bar), scales to
     * [TARGET_IMAGE_WIDTH_PX] (480 px) preserving aspect ratio, compresses to JPEG (quality 62)
     * in Base64, logs per-phase timings to [VlmLogger], and queries the configured VLM endpoint.
     *
     * - On HTTP 429: never switches models on the same key; rotates circularly to the next key
     *   in the pool (if multiple keys are configured) or returns 429 so the service pauses 15s.
     * - On HTTP 503 ONLY: performs one automatic fallback retry to `gemini-flash-latest`
     *   (or `gemini-3.5-flash-lite` if primary is already `gemini-flash-latest`).
     * - On [SocketTimeoutException]: returns timeout error immediately without sending a second
     *   request over a slow VPN connection.
     */
    suspend fun analyzeScreen(
        bitmap: Bitmap,
        config: VlmConfig,
        onPhaseUpdate: ((String) -> Unit)? = null,
    ): VlmResponse =
        withContext(Dispatchers.IO) {
            val apiKeys = config.apiKeys
            if (apiKeys.isEmpty()) {
                return@withContext VlmResponse.Error(code = 0, message = "Укажите API-ключ")
            }

            val prepStartMs = System.currentTimeMillis()
            val encoded =
                try {
                    encodeBitmapToJpegWithStats(bitmap)
                } catch (ex: Exception) {
                    Log.e(TAG, "Failed to encode screenshot for VLM", ex)
                    VlmLogger.error("PREP: ошибка сжатия кадра (${ex.javaClass.simpleName})")
                    return@withContext VlmResponse.Error(
                        code = -1,
                        message = "Ошибка сжатия кадра",
                    )
                }
            val prepMs = (System.currentTimeMillis() - prepStartMs).coerceAtLeast(0L)
            val sizeKb = ((encoded.byteCount + 512) / 1024).coerceAtLeast(1)
            VlmLogger.info("PREP: сжато до ${TARGET_IMAGE_WIDTH_PX}px за ${prepMs}мс, вес $sizeKb КБ")

            executeWithKeyRotationAndFallback(
                config = config,
                keys = apiKeys,
            ) { attemptConfig, activeKey ->
                executeAnalyzeAttempt(
                    config = attemptConfig,
                    apiKey = activeKey,
                    base64Jpeg = encoded.base64,
                    onPhaseUpdate = onPhaseUpdate,
                )
            }
        }

    /**
     * Fetches available Gemini models supporting `generateContent` for the active key in [apiKey]
     * from `https://generativelanguage.googleapis.com/v1beta/models?key={apiKey}`.
     */
    suspend fun fetchAvailableGeminiModels(apiKey: String): VlmModelsFetchResult =
        withContext(Dispatchers.IO) {
            val keys = VlmConfig.parseApiKeys(apiKey)
            if (keys.isEmpty()) {
                return@withContext VlmModelsFetchResult.Failure(
                    code = 0,
                    message = "Сначала укажите API-ключ",
                )
            }

            val activeKey = keys[resolveActiveKeyIndex(keys.size)]
            val encodedKey = URLEncoder.encode(activeKey, Charsets.UTF_8.name())
            val url = "${VlmConfig.DEFAULT_GEMINI_ENDPOINT}?key=$encodedKey"
            val httpResult = executeGetJson(url)
            if (!httpResult.isSuccess) {
                val errMsg = extractApiErrorMessage(httpResult.body) ?: httpResult.fallbackError
                return@withContext VlmModelsFetchResult.Failure(
                    code = httpResult.code,
                    message = errMsg,
                )
            }

            val models = parseAvailableGeminiModels(httpResult.body)
            VlmModelsFetchResult.Success(models)
        }

    /**
     * Lightweight connectivity test verifying API key, model name, and endpoint accessibility.
     */
    suspend fun testConnection(config: VlmConfig): VlmTestResult =
        withContext(Dispatchers.IO) {
            val keys = config.apiKeys
            if (keys.isEmpty()) {
                return@withContext VlmTestResult.Failure(code = 0, message = "Сначала укажите API-ключ")
            }

            val activeKey = keys[resolveActiveKeyIndex(keys.size)]
            val requestSpec =
                try {
                    if (config.isGemini) {
                        buildGeminiPingRequest(config, activeKey)
                    } else {
                        buildOpenAiPingRequest(config, activeKey)
                    }
                } catch (ex: Exception) {
                    return@withContext VlmTestResult.Failure(
                        code = -2,
                        message = ex.message ?: "Некорректный адрес Endpoint",
                    )
                }

            val httpResult = executePostJson(requestSpec)
            if (httpResult.isSuccess) {
                VlmTestResult.Success("API подключён")
            } else {
                val errMsg = extractApiErrorMessage(httpResult.body) ?: httpResult.fallbackError
                VlmTestResult.Failure(code = httpResult.code, message = errMsg)
            }
        }

    /**
     * Maps normalized VLM coordinates (`0..1000`) back to full-screen pixel coordinates,
     * accounting for the top 70% crop ([CROP_TOP_HEIGHT_FRACTION]) sent to the model.
     */
    fun mapNormalizedCoordsToScreen(
        normX: Int,
        normY: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): Pair<Float, Float> {
        val realX = (normX.coerceIn(0, 1000) / 1000f) * screenWidth.coerceAtLeast(1)
        val realY =
            (normY.coerceIn(0, 1000) / 1000f) *
                (screenHeight.coerceAtLeast(1) * CROP_TOP_HEIGHT_FRACTION)
        return realX to realY
    }

    /**
     * Crops the top 70% of [bitmap], scales down to width [TARGET_IMAGE_WIDTH_PX] (480 px,
     * preserving aspect ratio), and compresses to Base64 JPEG with quality [JPEG_QUALITY] (62).
     * Never recycles caller's [bitmap].
     */
    fun encodeBitmapToJpegBase64(bitmap: Bitmap): String =
        encodeBitmapToJpegWithStats(bitmap).base64

    private fun encodeBitmapToJpegWithStats(bitmap: Bitmap): EncodedScreenshot {
        val prepared = cropAndScaleBitmapForVlm(bitmap, TARGET_IMAGE_WIDTH_PX, CROP_TOP_HEIGHT_FRACTION)
        val shouldRecyclePrepared = prepared !== bitmap
        return try {
            val output = ByteArrayOutputStream()
            prepared.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            val bytes = output.toByteArray()
            EncodedScreenshot(
                base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                byteCount = bytes.size,
            )
        } finally {
            if (shouldRecyclePrepared && !prepared.isRecycled) {
                prepared.recycle()
            }
        }
    }

    internal fun resolveActiveKeyIndex(keyCount: Int): Int {
        if (keyCount <= 1) return 0
        synchronized(keyRotationLock) {
            val normalized = ((activeApiKeyIndex % keyCount) + keyCount) % keyCount
            activeApiKeyIndex = normalized
            return normalized
        }
    }

    internal fun rotateToNextKey(keyCount: Int): Pair<Int, Int> {
        if (keyCount <= 1) return 0 to 0
        synchronized(keyRotationLock) {
            val oldIndex = ((activeApiKeyIndex % keyCount) + keyCount) % keyCount
            val newIndex = (oldIndex + 1) % keyCount
            activeApiKeyIndex = newIndex
            return oldIndex to newIndex
        }
    }

    internal fun resetActiveKeyIndexForTesting() {
        synchronized(keyRotationLock) {
            activeApiKeyIndex = 0
        }
    }

    /**
     * Runs an analyze request with circular API-key rotation on HTTP 429 (without burning fallback
     * models on an exhausted key) and single-retry model fallback strictly on HTTP 503 or timeout.
     */
    internal fun executeWithKeyRotationAndFallback(
        config: VlmConfig,
        keys: List<String>,
        attemptExecutor: (VlmConfig, String) -> VlmResponse,
    ): VlmResponse {
        if (keys.isEmpty()) {
            return VlmResponse.Error(code = 0, message = "Укажите API-ключ")
        }

        var lastResponse: VlmResponse = VlmResponse.Error(code = 0, message = "Укажите API-ключ")
        for (attempt in keys.indices) {
            val keyIndex = resolveActiveKeyIndex(keys.size)
            val activeKey = keys[keyIndex]
            val primaryResponse = attemptExecutor(config, activeKey)
            lastResponse = primaryResponse

            if (primaryResponse is VlmResponse.Error) {
                if (primaryResponse.code == HTTP_TOO_MANY_REQUESTS) {
                    // Never switch models on the same exhausted key.
                    if (keys.size > 1 && attempt < keys.size - 1) {
                        val (oldIdx, newIdx) = rotateToNextKey(keys.size)
                        VlmLogger.warn(
                            "WARN: ключ #${oldIdx + 1} исчерпан (429), переключение на ключ #${newIdx + 1}"
                        )
                        continue
                    }
                    return primaryResponse
                }

                if (isFallbackError(primaryResponse.code)) {
                    val fallbackModel = fallbackModelFor(config)
                    if (fallbackModel != null) {
                        VlmLogger.warn("WARN: резервный переход -> $fallbackModel")
                        val fallbackConfig = config.copy(modelName = fallbackModel)
                        return attemptExecutor(fallbackConfig, activeKey)
                    }
                }
            }
            return primaryResponse
        }
        return lastResponse
    }

    /**
     * Automatic model fallback is triggered ONLY on HTTP 503 (server overload).
     * Socket timeouts return immediately without firing a second request over a slow VPN,
     * and HTTP 429 is handled exclusively via key rotation or service rate-limit cooldown.
     */
    internal fun isFallbackError(errorCode: Int): Boolean =
        errorCode == HTTP_SERVICE_UNAVAILABLE

    /**
     * Returns the single automatic fallback Gemini model for [config]:
     * - `gemini-3.5-flash-lite` when the primary model is already `gemini-flash-latest`
     * - `gemini-flash-latest` for all other Gemini models
     * - `null` for non-Gemini providers
     */
    internal fun fallbackModelFor(config: VlmConfig): String? {
        if (!config.isGemini) return null
        val normalizedPrimary = config.effectiveModelName.removePrefix("models/")
        val target =
            if (normalizedPrimary.equals(FALLBACK_MODEL_NAME, ignoreCase = true)) {
                FALLBACK_ALTERNATE_MODEL_NAME
            } else {
                FALLBACK_MODEL_NAME
            }
        return target.takeUnless { it.equals(normalizedPrimary, ignoreCase = true) }
    }

    /**
     * Adds `thinkingConfig: { thinkingBudget: 0 }` for all Gemini models whose name does NOT
     * contain `"lite"` and does NOT contain `"pro"` (including `gemini-4-hydrogen`).
     */
    internal fun shouldDisableThinkingForModel(modelName: String): Boolean =
        !modelName.contains("lite", ignoreCase = true) &&
            !modelName.contains("pro", ignoreCase = true)

    /**
     * Crops the top [heightFraction] (70%) of [bitmap] to remove the bottom skill bar, then
     * scales down to [targetWidth] (480 px) preserving aspect ratio. Never recycles [bitmap].
     */
    internal fun cropAndScaleBitmapForVlm(
        bitmap: Bitmap,
        targetWidth: Int = TARGET_IMAGE_WIDTH_PX,
        heightFraction: Float = CROP_TOP_HEIGHT_FRACTION,
    ): Bitmap {
        val srcWidth = bitmap.width
        val srcHeight = bitmap.height
        if (srcWidth <= 0 || srcHeight <= 0) return bitmap

        val croppedHeight =
            (srcHeight * heightFraction).roundToInt().coerceIn(1, srcHeight)
        val cropped =
            if (croppedHeight < srcHeight) {
                Bitmap.createBitmap(bitmap, 0, 0, srcWidth, croppedHeight)
            } else {
                bitmap
            }

        if (srcWidth <= targetWidth) {
            return cropped
        }

        val targetHeight =
            (croppedHeight.toFloat() * targetWidth.toFloat() / srcWidth.toFloat())
                .roundToInt()
                .coerceAtLeast(1)
        return try {
            Bitmap.createScaledBitmap(cropped, targetWidth, targetHeight, true)
        } finally {
            if (cropped !== bitmap && !cropped.isRecycled) {
                cropped.recycle()
            }
        }
    }

    internal fun scaleBitmapForVlm(bitmap: Bitmap, targetWidth: Int): Bitmap {
        val srcWidth = bitmap.width
        val srcHeight = bitmap.height
        if (srcWidth <= 0 || srcHeight <= 0 || srcWidth <= targetWidth) {
            return bitmap
        }
        val targetHeight =
            (srcHeight.toFloat() * targetWidth.toFloat() / srcWidth.toFloat())
                .roundToInt()
                .coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
    }

    internal fun buildGeminiRequestPayload(
        modelName: String,
        systemPrompt: String,
        base64Jpeg: String?,
        userText: String,
    ): JSONObject {
        val fullSystemInstruction = "$systemPrompt\n\n$CHAIN_OF_THOUGHT_PROTOCOL_RULE"
        val userParts =
            JSONArray().apply {
                put(JSONObject().put("text", userText))
                if (base64Jpeg != null) {
                    put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", "image/jpeg")
                                .put("data", base64Jpeg),
                        )
                    )
                }
            }

        val gateEnumArray = JSONArray().apply { GATE_ENUM_VALUES.forEach { put(it) } }
        val gateEnumArrayRight = JSONArray().apply { GATE_ENUM_VALUES.forEach { put(it) } }
        val orderedFields =
            JSONArray()
                .put("has_gate_arrows")
                .put("left_gate")
                .put("right_gate")
                .put("action")
                .put("x")
                .put("y")
                .put("reason")

        val properties =
            JSONObject()
                .put("has_gate_arrows", JSONObject().put("type", "BOOLEAN"))
                .put(
                    "left_gate",
                    JSONObject().put("type", "STRING").put("enum", gateEnumArray),
                )
                .put(
                    "right_gate",
                    JSONObject().put("type", "STRING").put("enum", gateEnumArrayRight),
                )
                .put(
                    "action",
                    JSONObject()
                        .put("type", "STRING")
                        .put("enum", JSONArray().put("CLICK").put("WAIT")),
                )
                .put("x", JSONObject().put("type", "INTEGER"))
                .put("y", JSONObject().put("type", "INTEGER"))
                .put("reason", JSONObject().put("type", "STRING"))

        val responseSchema =
            JSONObject()
                .put("type", "OBJECT")
                .put("properties", properties)
                .put("required", orderedFields)
                .put(
                    "propertyOrdering",
                    JSONArray()
                        .put("has_gate_arrows")
                        .put("left_gate")
                        .put("right_gate")
                        .put("action")
                        .put("x")
                        .put("y")
                        .put("reason"),
                )

        val generationConfig =
            JSONObject()
                .put("temperature", 0.1)
                .put("responseMimeType", "application/json")
                .put("responseSchema", responseSchema)

        // Disable hidden thinking tokens on non-lite, non-pro Gemini models (e.g. gemini-4-hydrogen, flash).
        if (shouldDisableThinkingForModel(modelName)) {
            generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }

        return JSONObject()
            .put(
                "systemInstruction",
                JSONObject()
                    .put("parts", JSONArray().put(JSONObject().put("text", fullSystemInstruction))),
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", userParts)
                ),
            )
            .put("generationConfig", generationConfig)
    }

    internal fun buildOpenAiRequestPayload(
        modelName: String,
        systemPrompt: String,
        base64Jpeg: String?,
        userText: String,
    ): JSONObject {
        val strictSystemPrompt =
            """
            $systemPrompt

            $CHAIN_OF_THOUGHT_PROTOCOL_RULE

            ФОРМАТ ОТВЕТА (строго один JSON-объект с полями в указанном порядке, без markdown):
            {"has_gate_arrows":true/false,"left_gate":"DIAMOND"|"ORANGE"|"GOLD"|"PURPLE"|"NONE","right_gate":"DIAMOND"|"ORANGE"|"GOLD"|"PURPLE"|"NONE","action":"CLICK"|"WAIT","x":0..1000,"y":0..1000,"reason":"кратко на русском до 40 символов"}
            """.trimIndent()

        val userContent: Any =
            if (base64Jpeg != null) {
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", userText))
                    .put(
                        JSONObject()
                            .put("type", "image_url")
                            .put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,$base64Jpeg"),
                            )
                    )
            } else {
                userText
            }

        val messages =
            JSONArray()
                .put(JSONObject().put("role", "system").put("content", strictSystemPrompt))
                .put(JSONObject().put("role", "user").put("content", userContent))

        return JSONObject()
            .put("model", modelName)
            .put("temperature", 0.1)
            .put("max_tokens", 256)
            .put("messages", messages)
    }

    internal fun parseAvailableGeminiModels(responseBody: String): List<String> {
        return try {
            val root = JSONObject(responseBody)
            val modelsArray = root.optJSONArray("models") ?: return emptyList()
            val result = LinkedHashSet<String>()
            for (i in 0 until modelsArray.length()) {
                val item = modelsArray.optJSONObject(i) ?: continue
                val rawName = item.optString("name", "").trim()
                val cleanName = rawName.removePrefix("models/")
                if (!cleanName.contains("gemini", ignoreCase = true)) continue

                val methods = item.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGenerateContent = false
                for (m in 0 until methods.length()) {
                    if (methods.optString(m, "") == "generateContent") {
                        supportsGenerateContent = true
                        break
                    }
                }
                if (supportsGenerateContent && cleanName.isNotBlank()) {
                    result.add(cleanName)
                }
            }
            result.sortedWith(
                compareByDescending<String> { it.contains("flash", ignoreCase = true) }
                    .thenBy { it }
            )
        } catch (ex: Exception) {
            Log.w(TAG, "Failed to parse Google models list", ex)
            emptyList()
        }
    }

    internal fun parseGeminiResponseBody(responseBody: String): VlmResponse =
        parseGeminiResponseWithDetails(responseBody).response

    internal fun parseOpenAiResponseBody(responseBody: String): VlmResponse =
        parseOpenAiResponseWithDetails(responseBody).response

    private fun parseGeminiResponseWithDetails(responseBody: String): ParsedVlmDecision {
        return try {
            val root = JSONObject(responseBody)
            val candidates = root.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                return ParsedVlmDecision.error(VlmResponse.Error(code = -3, message = "Пустой ответ Gemini"))
            }
            val content = candidates.optJSONObject(0)?.optJSONObject("content")
            val parts = content?.optJSONArray("parts")
            val textBuilder = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val partText = parts.optJSONObject(i)?.optString("text", "") ?: ""
                    if (partText.isNotBlank()) {
                        textBuilder.append(partText)
                    }
                }
            }
            val rawText = textBuilder.toString().trim()
            if (rawText.isEmpty()) {
                return ParsedVlmDecision.error(
                    VlmResponse.Error(code = -3, message = "Нет текста в ответе Gemini")
                )
            }
            parseActionJsonWithDetails(rawText)
        } catch (ex: Exception) {
            ParsedVlmDecision.error(
                VlmResponse.Error(code = -3, message = "Ошибка разбора ответа Gemini")
            )
        }
    }

    private fun parseOpenAiResponseWithDetails(responseBody: String): ParsedVlmDecision {
        return try {
            val root = JSONObject(responseBody)
            val choices = root.optJSONArray("choices")
            if (choices == null || choices.length() == 0) {
                return ParsedVlmDecision.error(VlmResponse.Error(code = -3, message = "Пустой ответ модели"))
            }
            val message = choices.optJSONObject(0)?.optJSONObject("message")
            val rawContent = message?.opt("content")
            val rawText =
                when (rawContent) {
                    is String -> rawContent
                    is JSONArray -> {
                        val sb = StringBuilder()
                        for (i in 0 until rawContent.length()) {
                            val item = rawContent.optJSONObject(i)
                            val chunk = item?.optString("text", "") ?: ""
                            if (chunk.isNotBlank()) sb.append(chunk)
                        }
                        sb.toString()
                    }
                    else -> ""
                }.trim()

            if (rawText.isEmpty()) {
                return ParsedVlmDecision.error(
                    VlmResponse.Error(code = -3, message = "Пустой content в ответе")
                )
            }
            parseActionJsonWithDetails(rawText)
        } catch (ex: Exception) {
            ParsedVlmDecision.error(
                VlmResponse.Error(code = -3, message = "Ошибка разбора ответа API")
            )
        }
    }

    /**
     * Parses chain-of-thought VLM JSON (`has_gate_arrows`, `left_gate`, `right_gate`,
     * `action`, `x`, `y`, `reason`). Enforces the gate rule even if a model mistakenly emits
     * `WAIT` while `has_gate_arrows == true` and at least one gate rank was recognized.
     */
    fun parseActionJson(rawText: String): VlmResponse =
        parseActionJsonWithDetails(rawText).response

    private fun parseActionJsonWithDetails(rawText: String): ParsedVlmDecision {
        val jsonSubstring = extractJsonObjectString(rawText)
            ?: return ParsedVlmDecision.error(
                VlmResponse.Error(code = -4, message = "Ответ не содержит JSON")
            )

        return try {
            val obj = JSONObject(jsonSubstring)
            val hasGateArrows = obj.optBoolean("has_gate_arrows", false)
            val leftGate = obj.optString("left_gate", "NONE").trim().uppercase()
            val rightGate = obj.optString("right_gate", "NONE").trim().uppercase()
            val action = obj.optString("action", "WAIT").trim().uppercase()
            val rawReason = obj.optString("reason", "").trim().replace('\n', ' ')
            val cleanReason = rawReason.take(MAX_REASON_LENGTH)

            if (action == "CLICK") {
                val normX = obj.optDouble("x", -1.0).roundToInt().coerceIn(0, 1000)
                val normY = obj.optDouble("y", -1.0).roundToInt().coerceIn(0, 1000)
                val finalReason =
                    cleanReason.ifBlank {
                        buildGateComparisonReason(leftGate, rightGate) ?: "Клик"
                    }.take(MAX_REASON_LENGTH)
                ParsedVlmDecision(
                    response = VlmResponse.Click(normX = normX, normY = normY, reason = finalReason),
                    hasGateArrows = hasGateArrows,
                    leftGate = leftGate,
                    rightGate = rightGate,
                    actionName = "CLICK",
                    x = normX,
                    y = normY,
                    reason = finalReason,
                )
            } else if (hasGateArrows) {
                val leftRank = gateRank(leftGate)
                val rightRank = gateRank(rightGate)
                if (leftRank > 0 || rightRank > 0) {
                    val chooseLeft = leftRank >= rightRank
                    val rawX = obj.optDouble("x", -1.0).roundToInt()
                    val rawY = obj.optDouble("y", -1.0).roundToInt()
                    val hasValidCoords = rawX in 1..999 && rawY in 1..999
                    val targetX =
                        if (hasValidCoords) rawX
                        else if (chooseLeft) DEFAULT_LEFT_GATE_NORM_X else DEFAULT_RIGHT_GATE_NORM_X
                    val targetY = if (hasValidCoords) rawY else DEFAULT_GATE_NORM_Y
                    val summary =
                        (buildGateComparisonReason(leftGate, rightGate)
                            ?: cleanReason.ifBlank { "Выбор врат" })
                            .take(MAX_REASON_LENGTH)
                    ParsedVlmDecision(
                        response = VlmResponse.Click(normX = targetX, normY = targetY, reason = summary),
                        hasGateArrows = true,
                        leftGate = leftGate,
                        rightGate = rightGate,
                        actionName = "CLICK",
                        x = targetX,
                        y = targetY,
                        reason = summary,
                    )
                } else {
                    val waitReason = cleanReason.ifBlank { "Ожидание" }
                    ParsedVlmDecision(
                        response = VlmResponse.Wait(reason = waitReason),
                        hasGateArrows = true,
                        leftGate = leftGate,
                        rightGate = rightGate,
                        actionName = "WAIT",
                        x = 0,
                        y = 0,
                        reason = waitReason,
                    )
                }
            } else {
                val waitReason = cleanReason.ifBlank { "Ожидание" }
                ParsedVlmDecision(
                    response = VlmResponse.Wait(reason = waitReason),
                    hasGateArrows = false,
                    leftGate = leftGate,
                    rightGate = rightGate,
                    actionName = "WAIT",
                    x = 0,
                    y = 0,
                    reason = waitReason,
                )
            }
        } catch (ex: Exception) {
            ParsedVlmDecision.error(VlmResponse.Error(code = -4, message = "Некорректный JSON от VLM"))
        }
    }

    internal fun extractJsonObjectString(rawText: String): String? {
        val cleaned =
            rawText
                .trim()
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return cleaned.substring(start, end + 1)
    }

    private fun executeAnalyzeAttempt(
        config: VlmConfig,
        apiKey: String,
        base64Jpeg: String,
        onPhaseUpdate: ((String) -> Unit)?,
    ): VlmResponse {
        val modelDisplay = config.effectiveModelName.removePrefix("models/")
        onPhaseUpdate?.invoke("VLM: Отправка ($modelDisplay)...")
        VlmLogger.net("NET: запрос -> $modelDisplay")

        val requestSpec =
            try {
                if (config.isGemini) {
                    buildGeminiAnalyzeRequest(config, apiKey, base64Jpeg)
                } else {
                    buildOpenAiAnalyzeRequest(config, apiKey, base64Jpeg)
                }
            } catch (ex: Exception) {
                val msg = ex.message ?: "Неверный URL/конфиг"
                VlmLogger.error("NET: ошибка конфига ($modelDisplay): $msg")
                return VlmResponse.Error(code = -2, message = msg)
            }

        val netStartMs = System.currentTimeMillis()
        val httpResult = executePostJson(requestSpec)
        val netMs = (System.currentTimeMillis() - netStartMs).coerceAtLeast(0L)

        if (!httpResult.isSuccess) {
            val rawSnippet =
                httpResult.body
                    .replace('\n', ' ')
                    .replace('\r', ' ')
                    .trim()
                    .take(MAX_ERROR_BODY_LOG_CHARS)
                    .ifBlank { httpResult.fallbackError }
            val codeLabel =
                if (httpResult.code == ERROR_CODE_TIMEOUT) {
                    "SocketTimeoutException"
                } else {
                    "HTTP ${httpResult.code}"
                }
            VlmLogger.error("$codeLabel (${netMs}мс, $modelDisplay): $rawSnippet")
            val parsedErr = extractApiErrorMessage(httpResult.body)
            return VlmResponse.Error(
                code = httpResult.code,
                message = parsedErr ?: httpResult.fallbackError,
            )
        }

        val parsed =
            if (config.isGemini) {
                parseGeminiResponseWithDetails(httpResult.body)
            } else {
                parseOpenAiResponseWithDetails(httpResult.body)
            }

        if (parsed.response is VlmResponse.Error) {
            VlmLogger.error(
                "HTTP 200 (${netMs}мс, $modelDisplay): ${parsed.response.message}"
            )
        } else {
            VlmLogger.decision(
                "DECISION (${netMs}мс): arrows=${parsed.hasGateArrows}, L=${parsed.leftGate}, R=${parsed.rightGate} -> ${parsed.actionName} (${parsed.x},${parsed.y}) [${parsed.reason}]"
            )
        }
        return parsed.response
    }

    private fun gateRank(tier: String): Int =
        when (tier) {
            "DIAMOND" -> 4
            "ORANGE" -> 3
            "GOLD" -> 2
            "PURPLE" -> 1
            else -> 0
        }

    private fun gateLabelRu(tier: String): String =
        when (tier) {
            "DIAMOND" -> "Перламутровые"
            "ORANGE" -> "Оранжевые"
            "GOLD" -> "Золотые"
            "PURPLE" -> "Фиолетовые"
            else -> ""
        }

    private fun buildGateComparisonReason(leftGate: String, rightGate: String): String? {
        val lRank = gateRank(leftGate)
        val rRank = gateRank(rightGate)
        if (lRank == 0 && rRank == 0) return null
        val winner = if (lRank >= rRank) leftGate else rightGate
        val loser = if (lRank >= rRank) rightGate else leftGate
        val wLabel = gateLabelRu(winner)
        val lLabel = gateLabelRu(loser)
        return if (lLabel.isNotEmpty()) "$wLabel > $lLabel" else wLabel
    }

    private fun buildGeminiAnalyzeRequest(
        config: VlmConfig,
        apiKey: String,
        base64Jpeg: String,
    ): HttpPostSpec {
        val endpoint = validateHttpUrl(config.effectiveEndpoint).trimEnd('/')
        val model = config.effectiveModelName.removePrefix("models/")
        val encodedKey = URLEncoder.encode(apiKey, Charsets.UTF_8.name())
        val fullUrl = "$endpoint/$model:generateContent?key=$encodedKey"
        val payload =
            buildGeminiRequestPayload(
                modelName = model,
                systemPrompt = config.effectiveSystemPrompt,
                base64Jpeg = base64Jpeg,
                userText =
                    "Проанализируй текущий скриншот экрана игры: сначала заполни has_gate_arrows, left_gate, right_gate, затем action (CLICK или WAIT), координаты x, y (0..1000) и краткий reason на русском до 40 символов.",
            )
        return HttpPostSpec(
            url = fullUrl,
            headers = mapOf("Content-Type" to "application/json; charset=UTF-8"),
            body = payload.toString(),
        )
    }

    private fun buildGeminiPingRequest(config: VlmConfig, apiKey: String): HttpPostSpec {
        val endpoint = validateHttpUrl(config.effectiveEndpoint).trimEnd('/')
        val model = config.effectiveModelName.removePrefix("models/")
        val encodedKey = URLEncoder.encode(apiKey, Charsets.UTF_8.name())
        val fullUrl = "$endpoint/$model:generateContent?key=$encodedKey"
        val payload =
            buildGeminiRequestPayload(
                modelName = model,
                systemPrompt =
                    "Ответь строго JSON: {\"has_gate_arrows\":false,\"left_gate\":\"NONE\",\"right_gate\":\"NONE\",\"action\":\"WAIT\",\"x\":0,\"y\":0,\"reason\":\"OK\"}",
                base64Jpeg = null,
                userText = "Ping",
            )
        return HttpPostSpec(
            url = fullUrl,
            headers = mapOf("Content-Type" to "application/json; charset=UTF-8"),
            body = payload.toString(),
        )
    }

    private fun buildOpenAiAnalyzeRequest(
        config: VlmConfig,
        apiKey: String,
        base64Jpeg: String,
    ): HttpPostSpec {
        val endpoint = validateHttpUrl(config.effectiveEndpoint)
        val payload =
            buildOpenAiRequestPayload(
                modelName = config.effectiveModelName,
                systemPrompt = config.effectiveSystemPrompt,
                base64Jpeg = base64Jpeg,
                userText =
                    "Проанализируй текущий скриншот экрана игры и верни JSON с полями has_gate_arrows, left_gate, right_gate, action, x, y, reason.",
            )
        return HttpPostSpec(
            url = endpoint,
            headers =
                mapOf(
                    "Content-Type" to "application/json; charset=UTF-8",
                    "Authorization" to "Bearer $apiKey",
                    "HTTP-Referer" to "https://visionclick.app",
                    "X-Title" to "VisionClick",
                ),
            body = payload.toString(),
        )
    }

    private fun buildOpenAiPingRequest(config: VlmConfig, apiKey: String): HttpPostSpec {
        val endpoint = validateHttpUrl(config.effectiveEndpoint)
        val payload =
            buildOpenAiRequestPayload(
                modelName = config.effectiveModelName,
                systemPrompt =
                    "Верни JSON: {\"has_gate_arrows\":false,\"left_gate\":\"NONE\",\"right_gate\":\"NONE\",\"action\":\"WAIT\",\"x\":0,\"y\":0,\"reason\":\"OK\"}",
                base64Jpeg = null,
                userText = "Ping",
            )
        return HttpPostSpec(
            url = endpoint,
            headers =
                mapOf(
                    "Content-Type" to "application/json; charset=UTF-8",
                    "Authorization" to "Bearer $apiKey",
                    "HTTP-Referer" to "https://visionclick.app",
                    "X-Title" to "VisionClick",
                ),
            body = payload.toString(),
        )
    }

    private fun validateHttpUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
        ) {
            "Endpoint должен начинаться с https://"
        }
        return trimmed
    }

    private fun executeGetJson(urlString: String): HttpResult {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            connection =
                (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doInput = true
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                }

            val code = connection.responseCode
            val stream =
                if (code in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResult(
                code = code,
                body = body,
                isSuccess = code in 200..299,
                fallbackError = "HTTP $code",
            )
        } catch (timeout: SocketTimeoutException) {
            Log.w(TAG, "VLM GET request timed out")
            HttpResult(
                code = ERROR_CODE_TIMEOUT,
                body = "",
                isSuccess = false,
                fallbackError = "Таймаут сети",
            )
        } catch (io: IOException) {
            Log.w(TAG, "VLM GET network I/O error: ${io.javaClass.simpleName}")
            HttpResult(
                code = -11,
                body = "",
                isSuccess = false,
                fallbackError = io.localizedMessage?.take(50) ?: "Ошибка сети",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected VLM GET error: ${t.javaClass.simpleName}")
            HttpResult(
                code = -12,
                body = "",
                isSuccess = false,
                fallbackError = t.localizedMessage?.take(50) ?: "Сбой запроса",
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun executePostJson(spec: HttpPostSpec): HttpResult {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(spec.url)
            connection =
                (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doInput = true
                    doOutput = true
                    useCaches = false
                    spec.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }

            val payloadBytes = spec.body.toByteArray(Charsets.UTF_8)
            connection.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }

            val code = connection.responseCode
            val stream =
                if (code in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResult(
                code = code,
                body = body,
                isSuccess = code in 200..299,
                fallbackError = "HTTP $code",
            )
        } catch (timeout: SocketTimeoutException) {
            Log.w(TAG, "VLM request timed out")
            HttpResult(
                code = ERROR_CODE_TIMEOUT,
                body = "",
                isSuccess = false,
                fallbackError = "Таймаут сети",
            )
        } catch (io: IOException) {
            Log.w(TAG, "VLM network I/O error: ${io.javaClass.simpleName}")
            HttpResult(
                code = -11,
                body = "",
                isSuccess = false,
                fallbackError = io.localizedMessage?.take(50) ?: "Ошибка сети",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected VLM client error: ${t.javaClass.simpleName}")
            HttpResult(
                code = -12,
                body = "",
                isSuccess = false,
                fallbackError = t.localizedMessage?.take(50) ?: "Сбой запроса",
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractApiErrorMessage(errorBody: String): String? {
        if (errorBody.isBlank()) return null
        return runCatching {
            val root = JSONObject(errorBody)
            val errObj = root.optJSONObject("error")
            val message = errObj?.optString("message")?.trim()
            if (!message.isNullOrBlank()) {
                message.take(80)
            } else {
                root.optString("message").trim().takeIf { it.isNotBlank() }?.take(80)
            }
        }.getOrNull()
    }

    private data class EncodedScreenshot(
        val base64: String,
        val byteCount: Int,
    )

    private data class ParsedVlmDecision(
        val response: VlmResponse,
        val hasGateArrows: Boolean,
        val leftGate: String,
        val rightGate: String,
        val actionName: String,
        val x: Int,
        val y: Int,
        val reason: String,
    ) {
        companion object {
            fun error(err: VlmResponse.Error): ParsedVlmDecision =
                ParsedVlmDecision(
                    response = err,
                    hasGateArrows = false,
                    leftGate = "NONE",
                    rightGate = "NONE",
                    actionName = "ERROR",
                    x = 0,
                    y = 0,
                    reason = err.message,
                )
        }
    }

    private data class HttpPostSpec(
        val url: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class HttpResult(
        val code: Int,
        val body: String,
        val isSuccess: Boolean,
        val fallbackError: String,
    )
}
