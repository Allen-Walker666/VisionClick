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
 * built on [HttpURLConnection] and [org.json].
 */
object VlmClient {

    private const val TAG = "VlmClient"
    const val TARGET_IMAGE_WIDTH_PX = 768
    const val JPEG_QUALITY = 85
    const val CONNECT_TIMEOUT_MS = 5_000
    const val READ_TIMEOUT_MS = 7_000
    const val HTTP_TOO_MANY_REQUESTS = 429
    const val HTTP_NOT_FOUND = 404
    const val HTTP_SERVICE_UNAVAILABLE = 503
    const val ERROR_CODE_TIMEOUT = -10
    const val FALLBACK_MODEL_NAME = VlmConfig.MODEL_GEMINI_35_FLASH_LITE
    const val SECONDARY_FALLBACK_MODEL_NAME = VlmConfig.MODEL_GEMINI_4_HYDROGEN
    private const val MAX_REASON_LENGTH = 40
    private const val DEFAULT_LEFT_GATE_NORM_X = 295
    private const val DEFAULT_RIGHT_GATE_NORM_X = 705
    private const val DEFAULT_GATE_NORM_Y = 435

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
     * Scales [bitmap] down to [TARGET_IMAGE_WIDTH_PX] (768 px) preserving aspect ratio, compresses
     * to JPEG (quality 85) in Base64, and queries the configured VLM endpoint on [Dispatchers.IO].
     *
     * On HTTP 503, HTTP 429, or [SocketTimeoutException] with a non-fallback Gemini model,
     * transparently retries once against [FALLBACK_MODEL_NAME] (`gemini-3.5-flash-lite`)
     * within the same call without stopping the autoclicker.
     */
    suspend fun analyzeScreen(
        bitmap: Bitmap,
        config: VlmConfig,
    ): VlmResponse =
        withContext(Dispatchers.IO) {
            val apiKey = config.apiKey.trim()
            if (apiKey.isEmpty()) {
                return@withContext VlmResponse.Error(code = 0, message = "Укажите API-ключ")
            }

            val base64Jpeg =
                try {
                    encodeBitmapToJpegBase64(bitmap)
                } catch (ex: Exception) {
                    Log.e(TAG, "Failed to encode screenshot for VLM", ex)
                    return@withContext VlmResponse.Error(
                        code = -1,
                        message = "Ошибка сжатия кадра",
                    )
                }

            val primaryResponse = executeAnalyzeAttempt(config, apiKey, base64Jpeg)
            if (
                primaryResponse is VlmResponse.Error &&
                    isTransientFallbackError(primaryResponse.code)
            ) {
                var lastResponse: VlmResponse = primaryResponse
                val fallbacks = fallbackModelsFor(config)
                for (fallbackModel in fallbacks) {
                    Log.w(
                        TAG,
                        "Model failed (code=${(lastResponse as? VlmResponse.Error)?.code}); falling back to $fallbackModel",
                    )
                    val fallbackConfig = config.copy(modelName = fallbackModel)
                    val attempt = executeAnalyzeAttempt(fallbackConfig, apiKey, base64Jpeg)
                    if (attempt !is VlmResponse.Error) {
                        return@withContext attempt
                    }
                    lastResponse = attempt
                    if (
                        !isTransientFallbackError(attempt.code) &&
                            attempt.code != HTTP_NOT_FOUND
                    ) {
                        return@withContext attempt
                    }
                }
                return@withContext lastResponse
            }
            primaryResponse
        }

    /**
     * Fetches available Gemini models supporting `generateContent` for the provided [apiKey]
     * from `https://generativelanguage.googleapis.com/v1beta/models?key={apiKey}`.
     */
    suspend fun fetchAvailableGeminiModels(apiKey: String): VlmModelsFetchResult =
        withContext(Dispatchers.IO) {
            val trimmedKey = apiKey.trim()
            if (trimmedKey.isEmpty()) {
                return@withContext VlmModelsFetchResult.Failure(
                    code = 0,
                    message = "Сначала укажите API-ключ",
                )
            }

            val encodedKey = URLEncoder.encode(trimmedKey, Charsets.UTF_8.name())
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
            val apiKey = config.apiKey.trim()
            if (apiKey.isEmpty()) {
                return@withContext VlmTestResult.Failure(code = 0, message = "Сначала укажите API-ключ")
            }

            val requestSpec =
                try {
                    if (config.isGemini) {
                        buildGeminiPingRequest(config, apiKey)
                    } else {
                        buildOpenAiPingRequest(config, apiKey)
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
     * Scales [bitmap] down to width [TARGET_IMAGE_WIDTH_PX] (768 px, preserving aspect ratio) and
     * compresses to Base64 JPEG with quality [JPEG_QUALITY] (85). Never recycles caller's [bitmap].
     */
    fun encodeBitmapToJpegBase64(bitmap: Bitmap): String {
        val scaled = scaleBitmapForVlm(bitmap, TARGET_IMAGE_WIDTH_PX)
        val shouldRecycleScaled = scaled !== bitmap
        return try {
            val output = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (shouldRecycleScaled && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    internal fun isTransientFallbackError(errorCode: Int): Boolean =
        errorCode == HTTP_SERVICE_UNAVAILABLE ||
            errorCode == HTTP_TOO_MANY_REQUESTS ||
            errorCode == ERROR_CODE_TIMEOUT

    internal fun fallbackModelsFor(config: VlmConfig): List<String> {
        if (!config.isGemini) return emptyList()
        val normalizedPrimary = config.effectiveModelName.removePrefix("models/")
        return listOf(FALLBACK_MODEL_NAME, SECONDARY_FALLBACK_MODEL_NAME)
            .filterNot { it.equals(normalizedPrimary, ignoreCase = true) }
    }

    internal fun shouldDisableThinkingForModel(modelName: String): Boolean =
        modelName.contains("flash", ignoreCase = true) &&
            !modelName.contains("lite", ignoreCase = true)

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

        // Disable hidden thinking tokens on Gemini Flash models, EXCEPT flash-lite variants
        // which do not support thinkingConfig and return HTTP 400 if it is included.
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

    internal fun parseGeminiResponseBody(responseBody: String): VlmResponse {
        return try {
            val root = JSONObject(responseBody)
            val candidates = root.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                return VlmResponse.Error(code = -3, message = "Пустой ответ Gemini")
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
                return VlmResponse.Error(code = -3, message = "Нет текста в ответе Gemini")
            }
            parseActionJson(rawText)
        } catch (ex: Exception) {
            VlmResponse.Error(code = -3, message = "Ошибка разбора ответа Gemini")
        }
    }

    internal fun parseOpenAiResponseBody(responseBody: String): VlmResponse {
        return try {
            val root = JSONObject(responseBody)
            val choices = root.optJSONArray("choices")
            if (choices == null || choices.length() == 0) {
                return VlmResponse.Error(code = -3, message = "Пустой ответ модели")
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
                return VlmResponse.Error(code = -3, message = "Пустой content в ответе")
            }
            parseActionJson(rawText)
        } catch (ex: Exception) {
            VlmResponse.Error(code = -3, message = "Ошибка разбора ответа API")
        }
    }

    /**
     * Parses chain-of-thought VLM JSON (`has_gate_arrows`, `left_gate`, `right_gate`,
     * `action`, `x`, `y`, `reason`). Enforces the gate rule even if a model mistakenly emits
     * `WAIT` while `has_gate_arrows == true` and at least one gate rank was recognized.
     */
    fun parseActionJson(rawText: String): VlmResponse {
        val jsonSubstring = extractJsonObjectString(rawText)
            ?: return VlmResponse.Error(code = -4, message = "Ответ не содержит JSON")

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
                    }
                VlmResponse.Click(
                    normX = normX,
                    normY = normY,
                    reason = finalReason.take(MAX_REASON_LENGTH),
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
                        buildGateComparisonReason(leftGate, rightGate)
                            ?: cleanReason.ifBlank { "Выбор врат" }
                    VlmResponse.Click(
                        normX = targetX,
                        normY = targetY,
                        reason = summary.take(MAX_REASON_LENGTH),
                    )
                } else {
                    VlmResponse.Wait(reason = cleanReason.ifBlank { "Ожидание" })
                }
            } else {
                VlmResponse.Wait(reason = cleanReason.ifBlank { "Ожидание" })
            }
        } catch (ex: Exception) {
            VlmResponse.Error(code = -4, message = "Некорректный JSON от VLM")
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
    ): VlmResponse {
        val requestSpec =
            try {
                if (config.isGemini) {
                    buildGeminiAnalyzeRequest(config, apiKey, base64Jpeg)
                } else {
                    buildOpenAiAnalyzeRequest(config, apiKey, base64Jpeg)
                }
            } catch (ex: Exception) {
                return VlmResponse.Error(
                    code = -2,
                    message = ex.message ?: "Неверный URL/конфиг",
                )
            }

        val httpResult = executePostJson(requestSpec)
        if (!httpResult.isSuccess) {
            val parsedErr = extractApiErrorMessage(httpResult.body)
            return VlmResponse.Error(
                code = httpResult.code,
                message = parsedErr ?: httpResult.fallbackError,
            )
        }

        return if (config.isGemini) {
            parseGeminiResponseBody(httpResult.body)
        } else {
            parseOpenAiResponseBody(httpResult.body)
        }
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
