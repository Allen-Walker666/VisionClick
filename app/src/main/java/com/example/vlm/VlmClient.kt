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
 * Zero-dependency HTTP client for Gemini and OpenAI-compatible VLM endpoints
 * built on [HttpURLConnection] and [org.json].
 */
object VlmClient {

    private const val TAG = "VlmClient"
    const val TARGET_IMAGE_WIDTH_PX = 540
    const val JPEG_QUALITY = 70
    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 15_000
    const val HTTP_TOO_MANY_REQUESTS = 429
    private const val MAX_REASON_LENGTH = 40

    /**
     * Scales [bitmap] down to [TARGET_IMAGE_WIDTH_PX] width preserving aspect ratio, encodes it
     * as JPEG (quality 70) in Base64, and queries the configured VLM endpoint on [Dispatchers.IO].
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

            val requestSpec =
                try {
                    if (config.isGemini) {
                        buildGeminiAnalyzeRequest(config, apiKey, base64Jpeg)
                    } else {
                        buildOpenAiAnalyzeRequest(config, apiKey, base64Jpeg)
                    }
                } catch (ex: Exception) {
                    return@withContext VlmResponse.Error(
                        code = -2,
                        message = ex.message ?: "Неверный URL/конфиг",
                    )
                }

            val httpResult = executePostJson(requestSpec)
            if (!httpResult.isSuccess) {
                val parsedErr = extractApiErrorMessage(httpResult.body)
                return@withContext VlmResponse.Error(
                    code = httpResult.code,
                    message = parsedErr ?: httpResult.fallbackError,
                )
            }

            if (config.isGemini) {
                parseGeminiResponseBody(httpResult.body)
            } else {
                parseOpenAiResponseBody(httpResult.body)
            }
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
     * Scales [bitmap] down to width [TARGET_IMAGE_WIDTH_PX] (preserving aspect ratio) and
     * compresses to Base64 JPEG with quality [JPEG_QUALITY]. Never recycles the caller's [bitmap].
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
        systemPrompt: String,
        base64Jpeg: String?,
        userText: String,
    ): JSONObject {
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

        val responseSchema =
            JSONObject()
                .put("type", "OBJECT")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "action",
                            JSONObject()
                                .put("type", "STRING")
                                .put("enum", JSONArray().put("CLICK").put("WAIT")),
                        )
                        .put("x", JSONObject().put("type", "INTEGER"))
                        .put("y", JSONObject().put("type", "INTEGER"))
                        .put("reason", JSONObject().put("type", "STRING")),
                )
                .put(
                    "required",
                    JSONArray().put("action").put("x").put("y").put("reason"),
                )

        val generationConfig =
            JSONObject()
                .put("temperature", 0.1)
                .put("responseMimeType", "application/json")
                .put("responseSchema", responseSchema)

        return JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))),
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

            ФОРМАТ ОТВЕТА (строго один JSON-объект без пояснений и без markdown):
            {"action":"CLICK" или "WAIT","x":целое 0..1000,"y":целое 0..1000,"reason":"кратко на русском до 40 символов"}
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
     * Parses a model JSON payload (`{"action":"CLICK"|"WAIT","x":0..1000,"y":0..1000,"reason":"..."}`),
     * tolerating optional markdown code fences or surrounding prose.
     */
    fun parseActionJson(rawText: String): VlmResponse {
        val jsonSubstring = extractJsonObjectString(rawText)
            ?: return VlmResponse.Error(code = -4, message = "Ответ не содержит JSON")

        return try {
            val obj = JSONObject(jsonSubstring)
            val action = obj.optString("action", "WAIT").trim().uppercase()
            val rawReason = obj.optString("reason", "").trim().replace('\n', ' ')
            val cleanReason = rawReason.take(MAX_REASON_LENGTH)

            if (action == "CLICK") {
                val normX = obj.optDouble("x", -1.0).roundToInt().coerceIn(0, 1000)
                val normY = obj.optDouble("y", -1.0).roundToInt().coerceIn(0, 1000)
                VlmResponse.Click(
                    normX = normX,
                    normY = normY,
                    reason = cleanReason.ifBlank { "Клик" },
                )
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
                systemPrompt = config.effectiveSystemPrompt,
                base64Jpeg = base64Jpeg,
                userText =
                    "Проанализируй текущий скриншот экрана игры и верни JSON с action (CLICK или WAIT), координатами x, y (0..1000) и кратким reason на русском до 40 символов.",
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
                systemPrompt = "Ответь строго JSON: {\"action\":\"WAIT\",\"x\":0,\"y\":0,\"reason\":\"OK\"}",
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
                    "Проанализируй текущий скриншот экрана игры и верни JSON с action (CLICK или WAIT), координатами x, y (0..1000) и кратким reason на русском до 40 символов.",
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
                systemPrompt = "Верни JSON: {\"action\":\"WAIT\",\"x\":0,\"y\":0,\"reason\":\"OK\"}",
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
        require(trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            "Endpoint должен начинаться с https://"
        }
        return trimmed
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
            HttpResult(code = -10, body = "", isSuccess = false, fallbackError = "Таймаут сети")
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
