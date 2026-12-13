package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.RectF
import com.example.model.ClickRule
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Persists [ClickRule] entries in [SharedPreferences] serialized as a lightweight org.json array.
 * Supports both text-based rules and PNG template-matching rules stored in `filesDir/templates/`.
 */
class RuleRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    private val _rules = MutableStateFlow(loadOrSeedRules())
    val rules: StateFlow<List<ClickRule>> = _rules.asStateFlow()

    fun getRules(): List<ClickRule> = _rules.value

    fun getEnabledRules(): List<ClickRule> = _rules.value.filter { it.isEnabled }

    fun addRule(
        name: String,
        triggerText: String,
        actionText: String,
        cooldownMs: Long = ClickRule.DEFAULT_COOLDOWN_MS,
        isEnabled: Boolean = true,
    ): ClickRule {
        val newRule =
            ClickRule(
                id = UUID.randomUUID().toString(),
                name = name.trim(),
                triggerText = triggerText.trim(),
                actionText = actionText.trim(),
                cooldownMs = cooldownMs.coerceIn(ClickRule.MIN_COOLDOWN_MS, ClickRule.MAX_COOLDOWN_MS),
                isEnabled = isEnabled,
            )
        synchronized(lock) {
            val updated = _rules.value + newRule
            saveRulesLocked(updated)
        }
        return newRule
    }

    fun addTemplateRule(
        name: String,
        templatePath: String,
        matchThreshold: Float = ClickRule.DEFAULT_MATCH_THRESHOLD,
        cooldownMs: Long = ClickRule.DEFAULT_COOLDOWN_MS,
        triggerText: String = "",
        isEnabled: Boolean = true,
        originRect: RectF? = null,
    ): ClickRule {
        val sanitizedOrigin = sanitizeOriginRect(originRect)
        val newRule =
            ClickRule(
                id = UUID.randomUUID().toString(),
                name = name.trim(),
                triggerText = triggerText.trim(),
                actionText = "",
                cooldownMs = cooldownMs.coerceIn(ClickRule.MIN_COOLDOWN_MS, ClickRule.MAX_COOLDOWN_MS),
                isEnabled = isEnabled,
                templatePath = templatePath,
                matchThreshold =
                    matchThreshold.coerceIn(
                        ClickRule.MIN_MATCH_THRESHOLD,
                        ClickRule.MAX_MATCH_THRESHOLD,
                    ),
                originRect = sanitizedOrigin,
            )
        synchronized(lock) {
            val updated = _rules.value + newRule
            saveRulesLocked(updated)
        }
        return newRule
    }

    fun toggleRule(ruleId: String, enabled: Boolean) {
        synchronized(lock) {
            val updated =
                _rules.value.map { rule ->
                    if (rule.id == ruleId) rule.copy(isEnabled = enabled) else rule
                }
            saveRulesLocked(updated)
        }
    }

    fun updateRule(updatedRule: ClickRule) {
        val sanitized =
            updatedRule.copy(
                name = updatedRule.name.trim(),
                triggerText = updatedRule.triggerText.trim(),
                actionText = updatedRule.actionText.trim(),
                cooldownMs =
                    updatedRule.cooldownMs.coerceIn(
                        ClickRule.MIN_COOLDOWN_MS,
                        ClickRule.MAX_COOLDOWN_MS,
                    ),
                matchThreshold =
                    updatedRule.matchThreshold.coerceIn(
                        ClickRule.MIN_MATCH_THRESHOLD,
                        ClickRule.MAX_MATCH_THRESHOLD,
                    ),
            )
        synchronized(lock) {
            val updated =
                _rules.value.map { rule ->
                    if (rule.id == sanitized.id) sanitized else rule
                }
            saveRulesLocked(updated)
        }
    }

    fun updateRuleThreshold(ruleId: String, matchThreshold: Float) {
        val clamped =
            matchThreshold.coerceIn(
                ClickRule.MIN_MATCH_THRESHOLD,
                ClickRule.MAX_MATCH_THRESHOLD,
            )
        synchronized(lock) {
            val updated =
                _rules.value.map { rule ->
                    if (rule.id == ruleId) rule.copy(matchThreshold = clamped) else rule
                }
            saveRulesLocked(updated)
        }
    }

    fun deleteRule(ruleId: String) {
        var deletedTemplatePath: String? = null
        synchronized(lock) {
            deletedTemplatePath = _rules.value.firstOrNull { it.id == ruleId }?.templatePath
            val updated = _rules.value.filterNot { it.id == ruleId }
            saveRulesLocked(updated)
        }
        deletedTemplatePath?.let { path ->
            runCatching {
                val templatesDir = File(appContext.filesDir, TEMPLATES_DIR_NAME).canonicalFile
                val file = File(path).canonicalFile
                if (file.path.startsWith(templatesDir.path) && file.exists()) {
                    file.delete()
                }
            }
        }
    }

    fun resetToDefaultPresets() {
        synchronized(lock) {
            saveRulesLocked(defaultPresetRules())
        }
    }

    private fun loadOrSeedRules(): List<ClickRule> {
        synchronized(lock) {
            if (!prefs.contains(KEY_RULES_JSON)) {
                val defaults = defaultPresetRules()
                prefs.edit().putString(KEY_RULES_JSON, serializeRules(defaults)).apply()
                return defaults
            }
            val rawJson = prefs.getString(KEY_RULES_JSON, null)
            return if (rawJson.isNullOrBlank()) {
                emptyList()
            } else {
                parseRules(rawJson)
            }
        }
    }

    private fun saveRulesLocked(list: List<ClickRule>) {
        prefs.edit().putString(KEY_RULES_JSON, serializeRules(list)).apply()
        _rules.value = list
    }

    private fun serializeRules(rules: List<ClickRule>): String {
        val jsonArray = JSONArray()
        for (rule in rules) {
            val obj =
                JSONObject().apply {
                    put(FIELD_ID, rule.id)
                    put(FIELD_NAME, rule.name)
                    put(FIELD_TRIGGER_TEXT, rule.triggerText)
                    put(FIELD_ACTION_TEXT, rule.actionText)
                    put(FIELD_COOLDOWN_MS, rule.cooldownMs)
                    put(FIELD_IS_ENABLED, rule.isEnabled)
                    if (!rule.templatePath.isNullOrBlank()) {
                        put(FIELD_TEMPLATE_PATH, rule.templatePath)
                    }
                    put(FIELD_MATCH_THRESHOLD, rule.matchThreshold.toDouble())
                    rule.originRect?.let { rect ->
                        put(FIELD_ORIGIN_LEFT, rect.left.toDouble())
                        put(FIELD_ORIGIN_TOP, rect.top.toDouble())
                        put(FIELD_ORIGIN_RIGHT, rect.right.toDouble())
                        put(FIELD_ORIGIN_BOTTOM, rect.bottom.toDouble())
                    }
                }
            jsonArray.put(obj)
        }
        return jsonArray.toString()
    }

    private fun parseRules(rawJson: String): List<ClickRule> {
        return try {
            val jsonArray = JSONArray(rawJson)
            buildList(jsonArray.length()) {
                for (index in 0 until jsonArray.length()) {
                    val obj = jsonArray.optJSONObject(index) ?: continue
                    val id = obj.optString(FIELD_ID).ifBlank { UUID.randomUUID().toString() }
                    val name = obj.optString(FIELD_NAME)
                    val triggerText = obj.optString(FIELD_TRIGGER_TEXT)
                    val actionText = obj.optString(FIELD_ACTION_TEXT)
                    val templatePath = obj.optString(FIELD_TEMPLATE_PATH).takeIf { it.isNotBlank() }
                    if (name.isBlank() || (actionText.isBlank() && templatePath == null)) continue
                    val cooldownMs =
                        obj.optLong(FIELD_COOLDOWN_MS, ClickRule.DEFAULT_COOLDOWN_MS)
                            .coerceIn(ClickRule.MIN_COOLDOWN_MS, ClickRule.MAX_COOLDOWN_MS)
                    val isEnabled = obj.optBoolean(FIELD_IS_ENABLED, true)
                    val matchThreshold =
                        obj.optDouble(FIELD_MATCH_THRESHOLD, ClickRule.DEFAULT_MATCH_THRESHOLD.toDouble())
                            .toFloat()
                            .coerceIn(ClickRule.MIN_MATCH_THRESHOLD, ClickRule.MAX_MATCH_THRESHOLD)
                    val originRect =
                        if (
                            obj.has(FIELD_ORIGIN_LEFT) &&
                                obj.has(FIELD_ORIGIN_TOP) &&
                                obj.has(FIELD_ORIGIN_RIGHT) &&
                                obj.has(FIELD_ORIGIN_BOTTOM)
                        ) {
                            sanitizeOriginRect(
                                RectF(
                                    obj.optDouble(FIELD_ORIGIN_LEFT, 0.0).toFloat(),
                                    obj.optDouble(FIELD_ORIGIN_TOP, 0.0).toFloat(),
                                    obj.optDouble(FIELD_ORIGIN_RIGHT, 0.0).toFloat(),
                                    obj.optDouble(FIELD_ORIGIN_BOTTOM, 0.0).toFloat(),
                                )
                            )
                        } else {
                            null
                        }
                    add(
                        ClickRule(
                            id = id,
                            name = name,
                            triggerText = triggerText,
                            actionText = actionText,
                            cooldownMs = cooldownMs,
                            isEnabled = isEnabled,
                            templatePath = templatePath,
                            matchThreshold = matchThreshold,
                            originRect = originRect,
                        )
                    )
                }
            }
        } catch (_: JSONException) {
            defaultPresetRules()
        }
    }

    private fun sanitizeOriginRect(rect: RectF?): RectF? {
        if (rect == null) return null
        if (
            !rect.left.isFinite() ||
                !rect.top.isFinite() ||
                !rect.right.isFinite() ||
                !rect.bottom.isFinite()
        ) {
            return null
        }
        val left = rect.left.coerceIn(0f, 1f)
        val top = rect.top.coerceIn(0f, 1f)
        val right = rect.right.coerceIn(0f, 1f)
        val bottom = rect.bottom.coerceIn(0f, 1f)
        return if (right > left && bottom > top) RectF(left, top, right, bottom) else null
    }

    private fun defaultPresetRules(): List<ClickRule> =
        listOf(
            ClickRule(
                id = "preset_defeat_retry",
                name = "Поражение → Повтор",
                triggerText = "Поражение",
                actionText = "Повтор",
                cooldownMs = ClickRule.DEFAULT_COOLDOWN_MS,
                isEnabled = true,
            ),
            ClickRule(
                id = "preset_victory_continue",
                name = "Победа → Продолжить",
                triggerText = "Победа",
                actionText = "Продолжить",
                cooldownMs = ClickRule.DEFAULT_COOLDOWN_MS,
                isEnabled = true,
            ),
        )

    companion object {
        private const val PREFS_NAME = "smart_clicker_rules_prefs"
        private const val KEY_RULES_JSON = "rules_json_v1"
        const val TEMPLATES_DIR_NAME = "templates"

        private const val FIELD_ID = "id"
        private const val FIELD_NAME = "name"
        private const val FIELD_TRIGGER_TEXT = "triggerText"
        private const val FIELD_ACTION_TEXT = "actionText"
        private const val FIELD_COOLDOWN_MS = "cooldownMs"
        private const val FIELD_IS_ENABLED = "isEnabled"
        private const val FIELD_TEMPLATE_PATH = "templatePath"
        private const val FIELD_MATCH_THRESHOLD = "matchThreshold"
        private const val FIELD_ORIGIN_LEFT = "originLeft"
        private const val FIELD_ORIGIN_TOP = "originTop"
        private const val FIELD_ORIGIN_RIGHT = "originRight"
        private const val FIELD_ORIGIN_BOTTOM = "originBottom"

        @Volatile private var instance: RuleRepository? = null

        fun getInstance(context: Context): RuleRepository {
            return instance
                ?: synchronized(this) {
                    instance ?: RuleRepository(context.applicationContext).also { instance = it }
                }
        }
    }
}
