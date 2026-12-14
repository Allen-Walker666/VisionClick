package com.example.vlm

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent configuration for VisionClick's cloud multimodal VLM controller.
 * When [useVlmMode] is false, the service falls back to the local gate/template/OCR engine.
 */
data class VlmConfig(
    val useVlmMode: Boolean = true,
    val provider: String = PROVIDER_GEMINI,
    val apiKey: String = "",
    val modelName: String = DEFAULT_MODEL_NAME,
    val customEndpoint: String = DEFAULT_GEMINI_ENDPOINT,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
) {
    val isGemini: Boolean
        get() = provider.equals(PROVIDER_GEMINI, ignoreCase = true)

    val effectiveEndpoint: String
        get() =
            customEndpoint.trim().ifBlank {
                if (isGemini) DEFAULT_GEMINI_ENDPOINT else DEFAULT_OPENAI_ENDPOINT
            }

    val effectiveModelName: String
        get() = modelName.trim().ifBlank { DEFAULT_MODEL_NAME }

    val effectiveSystemPrompt: String
        get() = systemPrompt.trim().ifBlank { DEFAULT_SYSTEM_PROMPT }

    val apiKeys: List<String>
        get() = parseApiKeys(apiKey)

    val hasApiKey: Boolean
        get() = apiKeys.isNotEmpty()

    companion object {
        const val PROVIDER_GEMINI = "GEMINI"
        const val PROVIDER_OPENAI_COMPATIBLE = "OPENAI_COMPATIBLE"

        const val MODEL_GEMINI_FLASH_LATEST = "gemini-flash-latest"
        const val MODEL_GEMINI_4_HYDROGEN = "gemini-4-hydrogen"
        const val MODEL_GEMINI_4_NEON = "gemini-4-neon"
        const val MODEL_GEMINI_35_FLASH_LITE = "gemini-3.5-flash-lite"
        const val MODEL_QWEN_25_VL_72B = "qwen/qwen2.5-vl-72b-instruct"

        const val DEFAULT_MODEL_NAME = MODEL_GEMINI_4_HYDROGEN

        val MODEL_PRESETS: List<String> =
            listOf(
                MODEL_GEMINI_FLASH_LATEST,
                MODEL_GEMINI_4_HYDROGEN,
                MODEL_GEMINI_35_FLASH_LITE,
                MODEL_QWEN_25_VL_72B,
            )

        const val DEFAULT_GEMINI_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models"
        const val DEFAULT_OPENAI_ENDPOINT =
            "https://openrouter.ai/api/v1/chat/completions"

        val DEFAULT_SYSTEM_PROMPT: String =
            """
            Ты игровой автокликер. Проанализируй скриншот экрана игры и реши, нужно ли нажать на экран.
            Правила приоритета:
            1. ВЫБОР ВРАТ: Если в центре экрана видны два жёлтых треугольника-указателя ▼ над двумя порталами (has_gate_arrows = true), определи ранг левого (left_gate) и правого (right_gate) портала по цвету свечения и количеству ромбов под названием: DIAMOND (Бриллиантовые/перламутровые, радужно-голубые, 5 ромбов) > ORANGE (Оранжевые, 3 ромба) > GOLD (Золотые/жёлтые, 2 ромба) > PURPLE (Фиолетовые, 1 ромб). Если has_gate_arrows == true, возвращать action = "WAIT" СТРОГО ЗАПРЕЩЕНО — обязательно выбери портал с высшим рангом (DIAMOND > ORANGE > GOLD > PURPLE) и верни action = "CLICK" в его центр.
            2. ОКОНЧАНИЕ БОЯ И МЕНЮ: Если появилось окно победы/поражения, наград или меню запуска уровня — нажми на кнопку «Повтор», «Продолжить», «Испытание» или закрой всплывающее окно.
            3. АКТИВНЫЙ БОЙ: Если идёт бой с монстрами и врат/кнопок завершения нет (has_gate_arrows = false) — верни action = WAIT. Не нажимай на навыки внизу, чат или кнопку паузы.
            4. ЗАПРЕТ: Никогда не нажимай на плавающую панель VisionClick в верхней части экрана.
            """.trimIndent()

        fun parseApiKeys(raw: String): List<String> =
            raw.split(',', '\n', '\r')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

        fun defaultEndpointForProvider(provider: String): String =
            if (provider.equals(PROVIDER_OPENAI_COMPATIBLE, ignoreCase = true)) {
                DEFAULT_OPENAI_ENDPOINT
            } else {
                DEFAULT_GEMINI_ENDPOINT
            }

        fun recommendedProviderForModel(modelName: String): String =
            if (modelName.contains('/')) {
                PROVIDER_OPENAI_COMPATIBLE
            } else {
                PROVIDER_GEMINI
            }
    }
}

/**
 * SharedPreferences-backed repository for [VlmConfig], shared between MainActivity UI
 * and [com.example.service.ScreenMonitorService].
 */
class VlmConfigRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<VlmConfig> = _config.asStateFlow()

    fun getConfig(): VlmConfig = _config.value

    fun setUseVlmMode(enabled: Boolean) {
        updateAndPersist { it.copy(useVlmMode = enabled) }
    }

    fun setProvider(provider: String) {
        val normalized =
            if (provider.equals(VlmConfig.PROVIDER_OPENAI_COMPATIBLE, ignoreCase = true)) {
                VlmConfig.PROVIDER_OPENAI_COMPATIBLE
            } else {
                VlmConfig.PROVIDER_GEMINI
            }
        updateAndPersist { current ->
            val currentEndpoint = current.customEndpoint.trim()
            val shouldSwitchEndpoint =
                currentEndpoint.isBlank() ||
                    currentEndpoint == VlmConfig.DEFAULT_GEMINI_ENDPOINT ||
                    currentEndpoint == VlmConfig.DEFAULT_OPENAI_ENDPOINT
            val nextEndpoint =
                if (shouldSwitchEndpoint) {
                    VlmConfig.defaultEndpointForProvider(normalized)
                } else {
                    current.customEndpoint
                }
            current.copy(
                provider = normalized,
                customEndpoint = nextEndpoint,
            )
        }
    }

    fun setApiKey(apiKey: String) {
        updateAndPersist { it.copy(apiKey = apiKey) }
    }

    fun setModelName(modelName: String) {
        updateAndPersist { it.copy(modelName = modelName) }
    }

    /**
     * Applies a quick model preset and aligns provider/default endpoint when switching
     * between Gemini and OpenRouter-style `org/model` identifiers.
     */
    fun selectModelPreset(presetModel: String) {
        val recommendedProvider = VlmConfig.recommendedProviderForModel(presetModel)
        updateAndPersist { current ->
            val currentEndpoint = current.customEndpoint.trim()
            val shouldSwitchEndpoint =
                currentEndpoint.isBlank() ||
                    currentEndpoint == VlmConfig.DEFAULT_GEMINI_ENDPOINT ||
                    currentEndpoint == VlmConfig.DEFAULT_OPENAI_ENDPOINT
            val nextEndpoint =
                if (shouldSwitchEndpoint) {
                    VlmConfig.defaultEndpointForProvider(recommendedProvider)
                } else {
                    current.customEndpoint
                }
            current.copy(
                provider = recommendedProvider,
                modelName = presetModel,
                customEndpoint = nextEndpoint,
            )
        }
    }

    fun setCustomEndpoint(endpoint: String) {
        updateAndPersist { it.copy(customEndpoint = endpoint) }
    }

    fun setSystemPrompt(prompt: String) {
        updateAndPersist { it.copy(systemPrompt = prompt) }
    }

    fun resetSystemPrompt() {
        updateAndPersist { it.copy(systemPrompt = VlmConfig.DEFAULT_SYSTEM_PROMPT) }
    }

    private fun updateAndPersist(transform: (VlmConfig) -> VlmConfig) {
        val updated = transform(_config.value)
        saveConfig(updated)
        _config.value = updated
    }

    private fun loadConfig(): VlmConfig {
        val provider =
            prefs.getString(KEY_PROVIDER, VlmConfig.PROVIDER_GEMINI)
                ?.takeIf {
                    it == VlmConfig.PROVIDER_GEMINI || it == VlmConfig.PROVIDER_OPENAI_COMPATIBLE
                } ?: VlmConfig.PROVIDER_GEMINI
        val defaultEndpoint = VlmConfig.defaultEndpointForProvider(provider)
        return VlmConfig(
            useVlmMode = prefs.getBoolean(KEY_USE_VLM_MODE, true),
            provider = provider,
            apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
            modelName =
                prefs.getString(KEY_MODEL_NAME, VlmConfig.DEFAULT_MODEL_NAME)
                    ?: VlmConfig.DEFAULT_MODEL_NAME,
            customEndpoint = prefs.getString(KEY_CUSTOM_ENDPOINT, defaultEndpoint) ?: defaultEndpoint,
            systemPrompt =
                prefs.getString(KEY_SYSTEM_PROMPT, VlmConfig.DEFAULT_SYSTEM_PROMPT)
                    ?: VlmConfig.DEFAULT_SYSTEM_PROMPT,
        )
    }

    private fun saveConfig(config: VlmConfig) {
        prefs
            .edit()
            .putBoolean(KEY_USE_VLM_MODE, config.useVlmMode)
            .putString(KEY_PROVIDER, config.provider)
            .putString(KEY_API_KEY, config.apiKey)
            .putString(KEY_MODEL_NAME, config.modelName)
            .putString(KEY_CUSTOM_ENDPOINT, config.customEndpoint)
            .putString(KEY_SYSTEM_PROMPT, config.systemPrompt)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "visionclick_vlm_prefs"
        private const val KEY_USE_VLM_MODE = "use_vlm_mode"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_CUSTOM_ENDPOINT = "custom_endpoint"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"

        @Volatile private var instance: VlmConfigRepository? = null

        fun getInstance(context: Context): VlmConfigRepository {
            return instance
                ?: synchronized(this) {
                    instance ?: VlmConfigRepository(context).also { instance = it }
                }
        }
    }
}
