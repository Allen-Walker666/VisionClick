package com.example.model

import android.graphics.RectF
import java.util.UUID

/**
 * Describes a single click automation rule, triggered either by screen text (OCR / Accessibility)
 * or by visual PNG template matching captured via Crosshair region selection.
 */
data class ClickRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val triggerText: String = "",
    val actionText: String = "",
    val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    val isEnabled: Boolean = true,
    val templatePath: String? = null,
    val matchThreshold: Float = DEFAULT_MATCH_THRESHOLD,
    val lastTriggeredAt: Long = 0L,
    val originRect: RectF? = null,
) {
    val isTemplateRule: Boolean
        get() = !templatePath.isNullOrBlank()

    fun isOnCooldown(nowMs: Long, externalLastTriggeredAt: Long = 0L): Boolean {
        val last = maxOf(lastTriggeredAt, externalLastTriggeredAt)
        return last > 0L && (nowMs - last) < cooldownMs
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS: Long = 3000L
        const val MIN_COOLDOWN_MS: Long = 200L
        const val MAX_COOLDOWN_MS: Long = 60_000L
        const val DEFAULT_MATCH_THRESHOLD: Float = 0.74f
        const val MIN_MATCH_THRESHOLD: Float = 0.50f
        const val MAX_MATCH_THRESHOLD: Float = 0.95f
    }
}
