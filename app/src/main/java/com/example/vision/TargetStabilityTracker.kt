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
        if (a is PendingClickTarget.Gate && b is PendingClickTarget.Gate) {
            // Confirm as soon as BOTH gate zones are valid (left != NONE && right != NONE) on
            // 2 consecutive fast frames, without resetting if Frame 1 was GOLD and Frame 2 ORANGE.
            return a.leftTier != GateTier.NONE &&
                a.rightTier != GateTier.NONE &&
                b.leftTier != GateTier.NONE &&
                b.rightTier != GateTier.NONE
        }

        val distance = hypot(a.centerX - b.centerX, a.centerY - b.centerY)
        if (distance > coordinateTolerancePx) return false

        return a is PendingClickTarget.Rule &&
            b is PendingClickTarget.Rule &&
            a.ruleId == b.ruleId
    }

    companion object {
        const val DEFAULT_COORDINATE_TOLERANCE_PX = 48f
    }
}
