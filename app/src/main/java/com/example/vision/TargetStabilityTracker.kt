package com.example.vision

import kotlin.math.hypot

/**
 * Represents a detected click candidate from a single scan frame (either dual gates or a click rule)
 * awaiting 2-consecutive-frame confirmation before dispatching a real tap.
 */
sealed interface PendingClickTarget {
    val centerX: Float
    val centerY: Float

    data class Gate(
        val leftTier: GateTier,
        val rightTier: GateTier,
        val winnerIsLeft: Boolean,
        override val centerX: Float,
        override val centerY: Float,
    ) : PendingClickTarget

    data class Rule(
        val ruleId: String,
        override val centerX: Float,
        override val centerY: Float,
    ) : PendingClickTarget
}

/**
 * Enforces 2-consecutive-frame stability confirmation so transient animations, screen transitions,
 * and brief menu flashes never trigger accidental taps.
 *
 * A target is confirmed ONLY when 2 consecutive scan frames detect the same gate ranks/winner or
 * the same rule ID within [coordinateTolerancePx].
 */
class TargetStabilityTracker(
    private val coordinateTolerancePx: Float = DEFAULT_COORDINATE_TOLERANCE_PX,
) {
    private var previousTarget: PendingClickTarget? = null

    /**
     * Submits the current frame's [candidate] (or `null` when nothing matched on this frame).
     *
     * @return `true` if [candidate] matches the previous consecutive frame's target and is now
     *   confirmed for clicking (automatically resetting state after confirmation); `false` otherwise.
     */
    @Synchronized
    fun submitAndConfirm(candidate: PendingClickTarget?): Boolean {
        if (candidate == null) {
            previousTarget = null
            return false
        }

        val prev = previousTarget
        if (prev != null && isSameTarget(prev, candidate)) {
            previousTarget = null
            return true
        }

        previousTarget = candidate
        return false
    }

    @Synchronized
    fun reset() {
        previousTarget = null
    }

    private fun isSameTarget(a: PendingClickTarget, b: PendingClickTarget): Boolean {
        val distance = hypot(a.centerX - b.centerX, a.centerY - b.centerY)
        if (distance > coordinateTolerancePx) return false

        return when {
            a is PendingClickTarget.Gate && b is PendingClickTarget.Gate ->
                a.leftTier == b.leftTier &&
                    a.rightTier == b.rightTier &&
                    a.winnerIsLeft == b.winnerIsLeft
            a is PendingClickTarget.Rule && b is PendingClickTarget.Rule ->
                a.ruleId == b.ruleId
            else -> false
        }
    }

    companion object {
        const val DEFAULT_COORDINATE_TOLERANCE_PX = 48f
    }
}
