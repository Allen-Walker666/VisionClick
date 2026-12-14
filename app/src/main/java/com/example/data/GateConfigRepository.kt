package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.RectF
import com.example.vision.GateConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persists [GateConfig] in [SharedPreferences] using normalized 0.0f..1.0f screen coordinates
 * and exposes a reactive [StateFlow] shared by the main UI, [com.example.overlay.OverlayManager],
 * and [com.example.service.ScreenMonitorService].
 */
class GateConfigRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<GateConfig> = _config.asStateFlow()

    fun getConfig(): GateConfig = _config.value

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            saveConfigLocked(_config.value.copy(isEnabled = enabled))
        }
    }

    fun setCooldownMs(cooldownMs: Long) {
        val clamped = cooldownMs.coerceIn(GateConfig.MIN_COOLDOWN_MS, GateConfig.MAX_COOLDOWN_MS)
        synchronized(lock) {
            saveConfigLocked(_config.value.copy(cooldownMs = clamped))
        }
    }

    fun updateGateRects(leftGateRect: RectF, rightGateRect: RectF) {
        synchronized(lock) {
            saveConfigLocked(
                _config.value.copy(
                    leftGateRect = RectF(leftGateRect),
                    rightGateRect = RectF(rightGateRect),
                )
            )
        }
    }

    fun resetZonesToDefault() {
        synchronized(lock) {
            saveConfigLocked(
                _config.value.copy(
                    leftGateRect = GateConfig.defaultLeftGateRect(),
                    rightGateRect = GateConfig.defaultRightGateRect(),
                )
            )
        }
    }

    private fun loadConfig(): GateConfig {
        val defaultLeft = GateConfig.defaultLeftGateRect()
        val defaultRight = GateConfig.defaultRightGateRect()
        val isEnabled = prefs.getBoolean(KEY_ENABLED, true)
        var cooldownMs =
            prefs.getLong(KEY_COOLDOWN_MS, GateConfig.DEFAULT_COOLDOWN_MS)
                .coerceIn(GateConfig.MIN_COOLDOWN_MS, GateConfig.MAX_COOLDOWN_MS)
        if (!prefs.getBoolean(KEY_COOLDOWN_MIGRATED_V200, false)) {
            if (cooldownMs == LEGACY_DEFAULT_COOLDOWN_MS) {
                cooldownMs = GateConfig.DEFAULT_COOLDOWN_MS
            }
            prefs
                .edit()
                .putLong(KEY_COOLDOWN_MS, cooldownMs)
                .putBoolean(KEY_COOLDOWN_MIGRATED_V200, true)
                .apply()
        }

        val leftRect =
            RectF(
                prefs.getFloat(KEY_LEFT_L, defaultLeft.left),
                prefs.getFloat(KEY_LEFT_T, defaultLeft.top),
                prefs.getFloat(KEY_LEFT_R, defaultLeft.right),
                prefs.getFloat(KEY_LEFT_B, defaultLeft.bottom),
            )
        val rightRect =
            RectF(
                prefs.getFloat(KEY_RIGHT_L, defaultRight.left),
                prefs.getFloat(KEY_RIGHT_T, defaultRight.top),
                prefs.getFloat(KEY_RIGHT_R, defaultRight.right),
                prefs.getFloat(KEY_RIGHT_B, defaultRight.bottom),
            )

        return GateConfig(
            isEnabled = isEnabled,
            leftGateRect = leftRect,
            rightGateRect = rightRect,
            cooldownMs = cooldownMs,
        ).sanitized()
    }

    private fun saveConfigLocked(raw: GateConfig) {
        val safe = raw.sanitized()
        prefs
            .edit()
            .putBoolean(KEY_ENABLED, safe.isEnabled)
            .putLong(KEY_COOLDOWN_MS, safe.cooldownMs)
            .putFloat(KEY_LEFT_L, safe.leftGateRect.left)
            .putFloat(KEY_LEFT_T, safe.leftGateRect.top)
            .putFloat(KEY_LEFT_R, safe.leftGateRect.right)
            .putFloat(KEY_LEFT_B, safe.leftGateRect.bottom)
            .putFloat(KEY_RIGHT_L, safe.rightGateRect.left)
            .putFloat(KEY_RIGHT_T, safe.rightGateRect.top)
            .putFloat(KEY_RIGHT_R, safe.rightGateRect.right)
            .putFloat(KEY_RIGHT_B, safe.rightGateRect.bottom)
            .apply()
        _config.value = safe
    }

    companion object {
        private const val PREFS_NAME = "vision_click_gate_config_prefs"
        private const val KEY_ENABLED = "gate_enabled"
        private const val KEY_COOLDOWN_MS = "gate_cooldown_ms"
        private const val KEY_LEFT_L = "left_gate_l"
        private const val KEY_LEFT_T = "left_gate_t"
        private const val KEY_LEFT_R = "left_gate_r"
        private const val KEY_LEFT_B = "left_gate_b"
        private const val KEY_RIGHT_L = "right_gate_l"
        private const val KEY_RIGHT_T = "right_gate_t"
        private const val KEY_RIGHT_R = "right_gate_r"
        private const val KEY_RIGHT_B = "right_gate_b"
        private const val KEY_COOLDOWN_MIGRATED_V200 = "gate_cooldown_migrated_v200"
        private const val LEGACY_DEFAULT_COOLDOWN_MS = 3500L

        @Volatile private var instance: GateConfigRepository? = null

        fun getInstance(context: Context): GateConfigRepository {
            return instance
                ?: synchronized(this) {
                    instance
                        ?: GateConfigRepository(context.applicationContext).also { instance = it }
                }
        }
    }
}
