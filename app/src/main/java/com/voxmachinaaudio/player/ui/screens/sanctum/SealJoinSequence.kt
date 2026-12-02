/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.ui.screens.sanctum

// Pure tap-join-sequence validation.
//
// All functions below are pure: no Android framework types, no Compose types,
// no mutable state. Inputs are plain Ints. Unit-testable on the JVM without
// any instrumentation framework. The composable [ChapterThresholdPage] calls
// these from its per-dot tap handler in the armed state; the sequence
// predicate is enforced here.
//
// A discrete tap-to-join sequence over the existing 12 clock-face touch zones,
// with no continuous pointer contact: a circular drag gesture would consume
// HorizontalPager swipe events.

/**
 * The directional state of the tap-join sequence.
 *
 * [UNKNOWN] until the second tap establishes the adjacency direction.
 * Once locked, [CW] (clockwise, index +1 mod 12) or [CCW] (counter-clockwise,
 * index -1 mod 12) is fixed for the duration of the sequence.
 */
public enum class JoinDirection {
    UNKNOWN,
    CW,
    CCW,
}

/**
 * Returns `true` if dot index [b] is rotationally adjacent to [a] on the
 * 12-dot clock-face ring.
 *
 * Adjacent means exactly one step clockwise (`b == (a + 1) % 12`) or one
 * step counter-clockwise (`b == (a + 11) % 12`). The modular arithmetic
 * wraps correctly at the ring boundary (index 11 → 0 is CW-adjacent).
 *
 * Pure function — no side effects.
 *
 * @param a Index of the current last-joined dot (0..11).
 * @param b Index of the candidate next dot (0..11).
 */
public fun isAdjacent(a: Int, b: Int): Boolean =
    b == (a + 1) % 12 || b == (a + 11) % 12

/**
 * Returns the [JoinDirection] implied by tapping dot [b] after [a].
 *
 * CW when `b == (a + 1) % 12`; CCW when `b == (a + 11) % 12`.
 * Returns [JoinDirection.UNKNOWN] if [b] is not adjacent to [a] (caller
 * should not call this function in that case, but it is safe to do so).
 *
 * Pure function — no side effects.
 */
public fun directionOf(a: Int, b: Int): JoinDirection =
    when {
        b == (a + 1) % 12 -> JoinDirection.CW
        b == (a + 11) % 12 -> JoinDirection.CCW
        else -> JoinDirection.UNKNOWN
    }

/**
 * The outcome of feeding a new tap index into the join state machine.
 *
 * - [APPEND]: [b] is the valid next dot in the current sequence; it has
 *   been appended to the chain. Caller may emit a short haptic tick.
 * - [START_OVER]: [b] is not a valid continuation (non-adjacent, or moves
 *   against the locked direction). The chain is reset to `[b]`. Caller
 *   may trigger the brief desaturation flash.
 * - [COMPLETE]: [b] is the valid next dot AND the chain now covers all 12
 *   dots in an unbroken adjacent sequence (length == 12). Caller invokes
 *   the success callback.
 */
public enum class JoinStepResult {
    APPEND,
    START_OVER,
    COMPLETE,
}

/**
 * Immutable snapshot of the current tap-join sequence state.
 *
 * [chain] is the ordered list of dot indices joined so far (1..12 entries).
 * [direction] is [JoinDirection.UNKNOWN] until the second tap, then locked
 * [JoinDirection.CW] or [JoinDirection.CCW] for the remainder of the sequence.
 *
 * The empty state ([chain] = emptyList(), [direction] = UNKNOWN) is the initial
 * state before any tap in the armed phase. The chain always has at least one entry
 * after the first tap (START_OVER seeds the chain with the tapped dot).
 *
 * Pure data carrier — no behavior. [step] produces the next [JoinSequenceState]
 * by delegating to [advanceJoinSequence].
 */
public data class JoinSequenceState(
    val chain: List<Int> = emptyList(),
    val direction: JoinDirection = JoinDirection.UNKNOWN,
)

/**
 * Returns the Canvas arc parameters needed to draw a gold connecting arc from clock-face
 * dot index [fromIndex] in the given [direction], sweeping one step along the ring.
 *
 * ## Clock → Canvas angle mapping
 *
 * The 12 clock-face dots are placed at `bitIndex * 30°` measured clockwise from 12 o'clock.
 * Compose's [androidx.compose.ui.graphics.drawscope.DrawScope.drawArc] uses a coordinate
 * system where **0° = 3 o'clock** and **positive sweep = clockwise**. The conversion from
 * clock index `k` to Canvas angle is therefore:
 *
 * ```
 * canvasAngle(k) = k * 30° − 90°
 * ```
 *
 * (Subtracting 90° rotates the 3-o'clock origin back to 12 o'clock.)
 *
 * ## Sweep direction
 *
 * - [JoinDirection.CW]: `sweepAngleDeg = +30f` (one clockwise step).
 * - [JoinDirection.CCW]: `sweepAngleDeg = -30f` (one counter-clockwise step).
 * - [JoinDirection.UNKNOWN]: returns `null` — no arc can be drawn before direction is locked.
 *
 * The modular index arithmetic (e.g. 11 → 0 CW wrap) is handled naturally by the sweep:
 * a +30° sweep from Canvas angle 240° (index 11 → `11*30-90 = 240°`) ends at 270°
 * (index 0 → `0*30-90 = -90° ≡ 270°`), which is correct for the CW 11→0 wrap.
 *
 * The destination index is not a parameter: sweep magnitude is always one step (±30°)
 * determined solely by [direction]. Passing a `toIndex` would be a silent API hazard
 * (a caller supplying a non-adjacent toIndex would receive the same arc regardless,
 * making the parameter meaningless and misleading).
 *
 * Returns a [Pair] of `(startAngleDeg: Float, sweepAngleDeg: Float)` suitable for passing
 * directly to [androidx.compose.ui.graphics.drawscope.DrawScope.drawArc], or `null` if
 * [direction] is [JoinDirection.UNKNOWN].
 *
 * Pure function — no Android or Compose dependencies; fully unit-testable on the JVM.
 *
 * @param fromIndex The clock-face dot index at the arc's start (0..11).
 * @param direction The locked join direction — must be [JoinDirection.CW] or [JoinDirection.CCW].
 * @return Pair(startAngleDeg, sweepAngleDeg) for [DrawScope.drawArc], or null for UNKNOWN.
 */
public fun arcForStep(
    fromIndex: Int,
    direction: JoinDirection,
): Pair<Float, Float>? {
    if (direction == JoinDirection.UNKNOWN) return null
    // Canvas angle for a clock index k: k*30 − 90.
    val startAngleDeg = fromIndex * 30f - 90f
    val sweepAngleDeg = if (direction == JoinDirection.CW) 30f else -30f
    return Pair(startAngleDeg, sweepAngleDeg)
}

/**
 * Advances the join state machine by one tap at dot index [j] (0..11).
 *
 * Rules:
 * 1. If [currentState] is empty (no dots yet joined), this tap starts the chain: new
 *    state has `chain = [j]`, direction = UNKNOWN. Returns [JoinStepResult.APPEND].
 * 2. If [currentState] has one dot: check adjacency. If adjacent, lock direction from
 *    `directionOf(last, j)`, append [j]. Returns APPEND (or COMPLETE if chain reaches 12,
 *    which cannot happen with only 2 dots — unreachable but handled by the general rule).
 * 3. If direction is locked: [j] must equal `(last + 1) % 12` (CW) or `(last + 11) % 12`
 *    (CCW) per the locked direction. If it does, append and return APPEND or COMPLETE.
 *    If it doesn't (non-adjacent OR moves against direction), reset chain to `[j]`,
 *    direction = UNKNOWN, return START_OVER.
 * 4. [COMPLETE] fires when the appended chain length == 12.
 *
 * The sequence is forgiving: any wrong tap simply restarts from that dot; there is no
 * penalty mode, no timeout, no minimum speed. Starting dot and direction are free.
 *
 * Pure function — no side effects.
 *
 * @param currentState The current [JoinSequenceState].
 * @param j The dot index just tapped (0..11).
 * @return Pair of ([JoinStepResult], [JoinSequenceState]) — the outcome and the new state.
 */
public fun advanceJoinSequence(
    currentState: JoinSequenceState,
    j: Int,
): Pair<JoinStepResult, JoinSequenceState> {
    require(j in 0..11) { "Dot index must be in 0..11, got $j" }

    val chain = currentState.chain
    val direction = currentState.direction

    // Empty chain — first tap in the armed phase, start the sequence.
    if (chain.isEmpty()) {
        return Pair(
            JoinStepResult.APPEND,
            JoinSequenceState(chain = listOf(j), direction = JoinDirection.UNKNOWN),
        )
    }

    val last = chain.last()

    // Check validity of this tap given current direction lock.
    val isValid: Boolean = when (direction) {
        JoinDirection.UNKNOWN -> isAdjacent(last, j)  // any adjacent direction accepted on 2nd tap
        JoinDirection.CW -> j == (last + 1) % 12
        JoinDirection.CCW -> j == (last + 11) % 12
    }

    if (!isValid) {
        // Wrong tap — reset the chain to just this dot; direction unlocked.
        return Pair(
            JoinStepResult.START_OVER,
            JoinSequenceState(chain = listOf(j), direction = JoinDirection.UNKNOWN),
        )
    }

    // Valid continuation — determine (or confirm) direction.
    val newDirection = when (direction) {
        JoinDirection.UNKNOWN -> directionOf(last, j)  // lock from this 2nd tap
        else -> direction  // already locked; no change
    }

    val newChain = chain + j

    return if (newChain.size == 12) {
        Pair(
            JoinStepResult.COMPLETE,
            JoinSequenceState(chain = newChain, direction = newDirection),
        )
    } else {
        Pair(
            JoinStepResult.APPEND,
            JoinSequenceState(chain = newChain, direction = newDirection),
        )
    }
}
