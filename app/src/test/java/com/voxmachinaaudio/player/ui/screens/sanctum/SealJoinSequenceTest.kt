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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the pure tap-join-sequence validator in [SealJoinSequence.kt].
 *
 * All functions under test ([isAdjacent], [directionOf], [advanceJoinSequence],
 * [JoinDirection], [JoinStepResult]) are pure Kotlin — no Android framework, no
 * Compose, no mocks. Tests exercise REAL production code per Law XXV.
 *
 * Replaces [TraceGateTest] (deleted 2026-06-25 per Regent ruling: the continuous
 * trace gesture was replaced by the tap-to-join sequence to resolve the
 * HorizontalPager swipe conflict).
 *
 * ## Coverage families
 *
 * **Family 1 — [isAdjacent]:** rotational adjacency in both directions; ring
 * wrap-around (11→0 CW, 0→11 CCW); non-adjacent pairs; same-index returns false.
 *
 * **Family 2 — [directionOf]:** CW lock, CCW lock, non-adjacent returns UNKNOWN.
 *
 * **Family 3 — [advanceJoinSequence] first tap:** empty chain starts fresh chain.
 *
 * **Family 4 — [advanceJoinSequence] direction lock on 2nd tap:** CW and CCW direction
 * lock; lock persists on subsequent calls.
 *
 * **Family 5 — [advanceJoinSequence] wrong-direction restart:** tapping against
 * the locked direction triggers START_OVER and resets the chain.
 *
 * **Family 6 — [advanceJoinSequence] non-adjacent restart:** a non-adjacent tap
 * triggers START_OVER; the new chain starts from the tapped dot.
 *
 * **Family 7 — [advanceJoinSequence] full 12-join COMPLETE:** a complete CW circuit
 * starting from dot 0 returns COMPLETE; a complete CCW circuit from dot 0 also
 * returns COMPLETE; starting at an arbitrary dot works correctly.
 *
 * **Family 8 — [advanceJoinSequence] start-over in mid-chain:** a wrong tap mid-chain
 * resets, and a fresh valid sequence from the reset dot succeeds.
 *
 * **Family 10 — [arcForStep]:** clock→Canvas arc parameters for the progressive glow.
 * Signature is `arcForStep(fromIndex, direction)` — `toIndex` removed (sweep is always
 * ±30° per direction, making toIndex meaningless). Tests: UNKNOWN returns null; cardinal
 * positions (0/3/6/9/11); CW/CCW sweeps; CW-11-wrap distinct from CCW-from-0.
 * Each test carries a TA1/TA2/TA3 attestation block per the Test Attestation Charter.
 *
 * Rite of the Reaching Hand — Gate 3 (tap-to-join revision, 2026-06-25).
 */
class SealJoinSequenceTest {

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 1: isAdjacent — rotational adjacency
    // ─────────────────────────────────────────────────────────────────────────────

    /** CW-adjacent pair: 0→1. */
    @Test
    fun `isAdjacent — 0 and 1 are adjacent (CW)`() {
        assertTrue(isAdjacent(0, 1))
    }

    /** CCW-adjacent pair: 0→11. */
    @Test
    fun `isAdjacent — 0 and 11 are adjacent (CCW)`() {
        assertTrue(isAdjacent(0, 11))
    }

    /** Ring wrap CW: 11→0. */
    @Test
    fun `isAdjacent — 11 and 0 are adjacent (CW wrap)`() {
        assertTrue(isAdjacent(11, 0))
    }

    /** Ring wrap CCW: 0→11 (already covered above); also 1→0 is CCW. */
    @Test
    fun `isAdjacent — 1 and 0 are adjacent (CCW)`() {
        assertTrue(isAdjacent(1, 0))
    }

    /** Mid-ring CW: 5→6. */
    @Test
    fun `isAdjacent — 5 and 6 are adjacent (CW)`() {
        assertTrue(isAdjacent(5, 6))
    }

    /** Mid-ring CCW: 6→5. */
    @Test
    fun `isAdjacent — 6 and 5 are adjacent (CCW)`() {
        assertTrue(isAdjacent(6, 5))
    }

    /** Diametrically opposite: 0 and 6 are not adjacent. */
    @Test
    fun `isAdjacent — 0 and 6 are not adjacent`() {
        assertFalse(isAdjacent(0, 6))
    }

    /** Two apart: 3 and 5 are not adjacent. */
    @Test
    fun `isAdjacent — 3 and 5 are not adjacent`() {
        assertFalse(isAdjacent(3, 5))
    }

    /** Same index is not adjacent (would be a no-move). */
    @Test
    fun `isAdjacent — same index is not adjacent`() {
        assertFalse(isAdjacent(7, 7))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 2: directionOf
    // ─────────────────────────────────────────────────────────────────────────────

    /** 0→1 is CW. */
    @Test
    fun `directionOf — 0 to 1 is CW`() {
        assertEquals(JoinDirection.CW, directionOf(0, 1))
    }

    /** 0→11 is CCW. */
    @Test
    fun `directionOf — 0 to 11 is CCW`() {
        assertEquals(JoinDirection.CCW, directionOf(0, 11))
    }

    /** 11→0 is CW (wrap). */
    @Test
    fun `directionOf — 11 to 0 is CW (wrap)`() {
        assertEquals(JoinDirection.CW, directionOf(11, 0))
    }

    /** Non-adjacent returns UNKNOWN. */
    @Test
    fun `directionOf — non-adjacent returns UNKNOWN`() {
        assertEquals(JoinDirection.UNKNOWN, directionOf(0, 6))
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 3: advanceJoinSequence — first tap (empty chain)
    // ─────────────────────────────────────────────────────────────────────────────

    /** First tap on empty chain returns APPEND and seeds the chain with [j]. */
    @Test
    fun `advanceJoinSequence — first tap on empty chain returns APPEND and seeds chain`() {
        val initial = JoinSequenceState()
        val (result, newState) = advanceJoinSequence(initial, 5)

        assertEquals(JoinStepResult.APPEND, result)
        assertEquals(listOf(5), newState.chain)
        assertEquals(JoinDirection.UNKNOWN, newState.direction)
    }

    /** First tap at dot 0 seeds chain at 0. */
    @Test
    fun `advanceJoinSequence — first tap at dot 0 seeds chain at 0`() {
        val (result, state) = advanceJoinSequence(JoinSequenceState(), 0)
        assertEquals(JoinStepResult.APPEND, result)
        assertEquals(listOf(0), state.chain)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 4: advanceJoinSequence — direction lock on 2nd tap
    // ─────────────────────────────────────────────────────────────────────────────

    /** Second tap CW (0→1) locks direction CW. */
    @Test
    fun `advanceJoinSequence — second tap CW locks direction CW`() {
        var state = JoinSequenceState()
        state = advanceJoinSequence(state, 0).second  // tap 0
        val (result, newState) = advanceJoinSequence(state, 1)  // tap 1 (CW from 0)

        assertEquals(JoinStepResult.APPEND, result)
        assertEquals(listOf(0, 1), newState.chain)
        assertEquals(JoinDirection.CW, newState.direction)
    }

    /** Second tap CCW (0→11) locks direction CCW. */
    @Test
    fun `advanceJoinSequence — second tap CCW locks direction CCW`() {
        var state = JoinSequenceState()
        state = advanceJoinSequence(state, 0).second  // tap 0
        val (result, newState) = advanceJoinSequence(state, 11)  // tap 11 (CCW from 0)

        assertEquals(JoinStepResult.APPEND, result)
        assertEquals(listOf(0, 11), newState.chain)
        assertEquals(JoinDirection.CCW, newState.direction)
    }

    /** After direction is locked CW, a subsequent valid CW tap appends correctly. */
    @Test
    fun `advanceJoinSequence — locked CW direction correctly appends next CW dot`() {
        var state = JoinSequenceState()
        state = advanceJoinSequence(state, 3).second   // tap 3
        state = advanceJoinSequence(state, 4).second   // tap 4 (CW) → direction locked CW
        val (result, newState) = advanceJoinSequence(state, 5)  // tap 5 (CW)

        assertEquals(JoinStepResult.APPEND, result)
        assertEquals(listOf(3, 4, 5), newState.chain)
        assertEquals(JoinDirection.CW, newState.direction)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 5: advanceJoinSequence — wrong-direction restart
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * After locking CW (0→1→...), tapping CCW (back to 0 from 1) triggers START_OVER.
     * Chain resets to [0]; direction unlocked.
     */
    @Test
    fun `advanceJoinSequence — tapping against locked CW direction triggers START_OVER`() {
        var state = JoinSequenceState()
        state = advanceJoinSequence(state, 0).second  // tap 0
        state = advanceJoinSequence(state, 1).second  // tap 1 → CW locked
        // tap 0 again (moves CCW from 1, against the CW lock)
        val (result, newState) = advanceJoinSequence(state, 0)

        assertEquals(JoinStepResult.START_OVER, result)
        assertEquals(listOf(0), newState.chain)
        assertEquals(JoinDirection.UNKNOWN, newState.direction)
    }

    /**
     * After locking CCW (0→11→10→...), tapping CW (back to 11 from 10) triggers START_OVER.
     */
    @Test
    fun `advanceJoinSequence — tapping against locked CCW direction triggers START_OVER`() {
        var state = JoinSequenceState()
        state = advanceJoinSequence(state, 0).second   // tap 0
        state = advanceJoinSequence(state, 11).second  // tap 11 → CCW locked
        state = advanceJoinSequence(state, 10).second  // tap 10 (valid CCW)
        // tap 11 again (moves CW from 10, against the CCW lock)
        val (result, newState) = advanceJoinSequence(state, 11)

        assertEquals(JoinStepResult.START_OVER, result)
        assertEquals(listOf(11), newState.chain)
        assertEquals(JoinDirection.UNKNOWN, newState.direction)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 6: advanceJoinSequence — non-adjacent restart
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Tapping a non-adjacent dot (skip-one or further) on the 2nd tap triggers
     * START_OVER (direction not yet locked on 2nd tap; non-adjacent is checked via isAdjacent).
     */
    @Test
    fun `advanceJoinSequence — non-adjacent 2nd tap triggers START_OVER`() {
        var state = JoinSequenceState()
        state = advanceJoinSequence(state, 0).second  // tap 0
        // tap 2 (not adjacent to 0: two steps away)
        val (result, newState) = advanceJoinSequence(state, 2)

        assertEquals(JoinStepResult.START_OVER, result)
        assertEquals(listOf(2), newState.chain)
        assertEquals(JoinDirection.UNKNOWN, newState.direction)
    }

    /**
     * Tapping a non-adjacent dot mid-chain with a locked direction triggers START_OVER
     * and resets chain to the tapped dot.
     */
    @Test
    fun `advanceJoinSequence — non-adjacent tap mid-locked-chain triggers START_OVER with new seed`() {
        var state = JoinSequenceState()
        state = advanceJoinSequence(state, 5).second  // tap 5
        state = advanceJoinSequence(state, 6).second  // tap 6 → CW locked
        // tap 8 (two steps ahead, not adjacent under CW: CW from 6 is 7, not 8)
        val (result, newState) = advanceJoinSequence(state, 8)

        assertEquals(JoinStepResult.START_OVER, result)
        assertEquals(listOf(8), newState.chain)
        assertEquals(JoinDirection.UNKNOWN, newState.direction)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 7: advanceJoinSequence — full 12-join COMPLETE
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * A complete CW circuit starting from dot 0 (0→1→2→…→11) returns COMPLETE
     * on the 12th tap.
     */
    @Test
    fun `advanceJoinSequence — full CW circuit from dot 0 returns COMPLETE`() {
        var state = JoinSequenceState()
        var lastResult = JoinStepResult.APPEND

        // Taps 0..11 in order — 12 taps total.
        for (dot in 0..11) {
            val (result, newState) = advanceJoinSequence(state, dot)
            lastResult = result
            state = newState
        }

        assertEquals("12th CW tap must return COMPLETE", JoinStepResult.COMPLETE, lastResult)
        assertEquals("Chain must contain all 12 dots in order", (0..11).toList(), state.chain)
        assertEquals(JoinDirection.CW, state.direction)
    }

    /**
     * A complete CCW circuit starting from dot 0 (0→11→10→…→1) returns COMPLETE
     * on the 12th tap.
     */
    @Test
    fun `advanceJoinSequence — full CCW circuit from dot 0 returns COMPLETE`() {
        var state = JoinSequenceState()
        var lastResult = JoinStepResult.APPEND

        // CCW from 0: 0, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1 — 12 taps.
        val tapOrder = listOf(0, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1)
        for (dot in tapOrder) {
            val (result, newState) = advanceJoinSequence(state, dot)
            lastResult = result
            state = newState
        }

        assertEquals("12th CCW tap must return COMPLETE", JoinStepResult.COMPLETE, lastResult)
        assertEquals("Chain must contain all 12 dots in CCW order", tapOrder, state.chain)
        assertEquals(JoinDirection.CCW, state.direction)
    }

    /**
     * A complete CW circuit starting from an arbitrary dot (dot 7) wraps correctly
     * (7→8→9→10→11→0→1→2→3→4→5→6) and returns COMPLETE.
     */
    @Test
    fun `advanceJoinSequence — full CW circuit from dot 7 wraps and returns COMPLETE`() {
        var state = JoinSequenceState()
        var lastResult = JoinStepResult.APPEND

        // CW from 7: 7, 8, 9, 10, 11, 0, 1, 2, 3, 4, 5, 6 — 12 taps.
        val tapOrder = listOf(7, 8, 9, 10, 11, 0, 1, 2, 3, 4, 5, 6)
        for (dot in tapOrder) {
            val (result, newState) = advanceJoinSequence(state, dot)
            lastResult = result
            state = newState
        }

        assertEquals("12th CW tap from dot 7 must return COMPLETE", JoinStepResult.COMPLETE, lastResult)
        assertEquals("Chain must contain all 12 dots starting at 7", tapOrder, state.chain)
        assertEquals(JoinDirection.CW, state.direction)
    }

    /**
     * 11 taps (one short of a full circuit) return APPEND, not COMPLETE.
     */
    @Test
    fun `advanceJoinSequence — 11 CW taps return APPEND not COMPLETE`() {
        var state = JoinSequenceState()
        var lastResult = JoinStepResult.APPEND

        // Tap 0..10 (11 taps).
        for (dot in 0..10) {
            val (result, newState) = advanceJoinSequence(state, dot)
            lastResult = result
            state = newState
        }

        assertEquals("11th CW tap must return APPEND (not COMPLETE)", JoinStepResult.APPEND, lastResult)
        assertEquals(11, state.chain.size)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 8: advanceJoinSequence — start-over mid-chain and recovery
    // ─────────────────────────────────────────────────────────────────────────────

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 9: advanceJoinSequence — single COMPLETE per ring invariant
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * After a full 12-join COMPLETE, feeding a 13th tap must return APPEND or
     * START_OVER — never a second COMPLETE. Documents the "single COMPLETE per
     * ring" invariant: once the ring is sealed, there are no more dots to join
     * without first resetting; any subsequent tap starts a new chain (length 1
     * from the reset, or appends into the completed chain if direction is locked).
     *
     * The completed [JoinSequenceState] after a full CW circuit from 0 has
     * `chain = [0..11]` (length 12) and `direction = CW`. The next valid CW tap
     * would be dot 0 again (CW from 11 is 0) — which appends to a length-13 chain,
     * returning APPEND (not COMPLETE, since length 13 != 12). A non-adjacent tap
     * resets and returns START_OVER. Neither produces a second COMPLETE.
     *
     * Rite of the Reaching Hand — Gate 3 (tap-to-join revision, 2026-06-25).
     */
    @Test
    fun `advanceJoinSequence — 13th tap after COMPLETE never returns a second COMPLETE`() {
        // Build a complete CW circuit from dot 0 (chain = [0..11], COMPLETE on the 12th tap).
        var state = JoinSequenceState()
        for (dot in 0..11) {
            state = advanceJoinSequence(state, dot).second
        }
        // Sanity: state is the completed-ring state (chain length 12, CW).
        assertEquals(12, state.chain.size)
        assertEquals(JoinDirection.CW, state.direction)

        // 13th tap — valid CW continuation (dot 0, CW from dot 11).
        val (resultValid, _) = advanceJoinSequence(state, 0)
        assertFalse(
            "A 13th tap on a completed ring must NOT return COMPLETE (got $resultValid)",
            resultValid == JoinStepResult.COMPLETE,
        )

        // 13th tap — non-adjacent (dot 5, not CW-adjacent to dot 11).
        val (resultInvalid, resetState) = advanceJoinSequence(state, 5)
        assertEquals(JoinStepResult.START_OVER, resultInvalid)
        assertEquals(listOf(5), resetState.chain)
        assertFalse(
            "START_OVER after a completed ring must NOT return COMPLETE",
            resultInvalid == JoinStepResult.COMPLETE,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Family 10: arcForStep — clock→Canvas angle mapping
    //
    // Tests the pure arc-math helper added for the progressive-glow overlay
    // (Rite of the Reaching Hand — Gate G3, progressive-glow ruling, 2026-06-26).
    //
    // Mapping rule: canvasStartAngle = fromIndex * 30 − 90
    //   CW sweep  = +30°; CCW sweep = −30°.
    //   Cardinal clock positions:
    //     12 o'clock (index  0) → Canvas  −90°
    //      3 o'clock (index  3) → Canvas    0°
    //      6 o'clock (index  6) → Canvas   90°
    //      9 o'clock (index  9) → Canvas  180°
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=0, direction=UNKNOWN); asserts null return.
     *
     * TA2 (user-observable): Before the user taps a second dot (direction not yet locked),
     *   no gold arc appears on the ring — the glow shows only the first dot node with no
     *   connecting arc drawn.
     *
     * TA3 (semantics): Preserves the arcForStep contract that UNKNOWN direction produces no
     *   arc parameters, preventing the composable from drawing a spurious arc on the first tap.
     */
    @Test
    fun `arcForStep — UNKNOWN direction returns null`() {
        val result = arcForStep(fromIndex = 0, direction = JoinDirection.UNKNOWN)
        org.junit.Assert.assertNull("arcForStep must return null for UNKNOWN direction", result)
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=0, direction=CW); asserts startAngle=−90f,
     *   sweepAngle=+30f.
     *
     * TA2 (user-observable): When the user taps dot 0 (12 o'clock) and dot 1 (1 o'clock) in
     *   sequence, the gold arc traces clockwise from the top of the ring — the arc begins at
     *   12 o'clock and sweeps one step rightward. The lit path aligns exactly with the tapped dots.
     *
     * TA3 (semantics): Preserves the clock→Canvas geometric contract: index 0 maps to Canvas
     *   angle −90° (12 o'clock), CW sweep = +30° per step. This is the geometric invariant
     *   for the glow overlay (Rite of the Reaching Hand — Gate G3, progressive-glow ruling).
     */
    @Test
    fun `arcForStep — CW step 0 gives startAngle minus90 sweep plus30`() {
        val (start, sweep) = arcForStep(0, JoinDirection.CW)!!
        assertEquals("CW from 0: start angle must be −90°", -90f, start)
        assertEquals("CW from 0: sweep must be +30°", 30f, sweep)
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=0, direction=CCW); asserts startAngle=−90f,
     *   sweepAngle=−30f.
     *
     * TA2 (user-observable): When the user starts at dot 0 (12 o'clock) and taps CCW to dot 11
     *   (11 o'clock), the gold arc traces counter-clockwise from the top — the arc begins at
     *   12 o'clock and sweeps one step leftward. The lit path aligns with the tapped direction.
     *
     * TA3 (semantics): Preserves the clock→Canvas geometric contract: index 0 maps to Canvas
     *   angle −90°, CCW sweep = −30° per step (Rite of the Reaching Hand — Gate G3).
     */
    @Test
    fun `arcForStep — CCW step from 0 gives startAngle minus90 sweep minus30`() {
        val (start, sweep) = arcForStep(0, JoinDirection.CCW)!!
        assertEquals("CCW from 0: start angle must be −90°", -90f, start)
        assertEquals("CCW from 0: sweep must be −30°", -30f, sweep)
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=3, direction=CW); asserts startAngle=0f,
     *   sweepAngle=+30f.
     *
     * TA2 (user-observable): When the user taps dot 3 (3 o'clock position), the gold arc
     *   begins at the rightmost point of the ring and sweeps one step clockwise — the lit path
     *   aligns visually with the 3 o'clock cardinal position on the sigil.
     *
     * TA3 (semantics): Preserves the clock→Canvas geometric contract: index 3 maps to Canvas
     *   angle 0° (3 o'clock cardinal, the Canvas coordinate origin). (Rite of the Reaching Hand — Gate G3).
     */
    @Test
    fun `arcForStep — CW from 3 startAngle is 0 (3 oclock cardinal)`() {
        val (start, sweep) = arcForStep(3, JoinDirection.CW)!!
        assertEquals("CW from 3: start angle must be 0° (3 o'clock canonical position)", 0f, start)
        assertEquals("CW from 3: sweep must be +30°", 30f, sweep)
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=6, direction=CW); asserts startAngle=90f,
     *   sweepAngle=+30f.
     *
     * TA2 (user-observable): When the user taps dot 6 (6 o'clock / bottom), the gold arc
     *   begins at the bottom of the ring and sweeps clockwise — the lit path aligns with the
     *   6 o'clock cardinal position on the sigil.
     *
     * TA3 (semantics): Preserves the clock→Canvas geometric contract: index 6 maps to Canvas
     *   angle 90° (6 o'clock cardinal). (Rite of the Reaching Hand — Gate G3).
     */
    @Test
    fun `arcForStep — CW from 6 startAngle is 90 (6 oclock cardinal)`() {
        val (start, sweep) = arcForStep(6, JoinDirection.CW)!!
        assertEquals("CW from 6: start angle must be 90° (6 o'clock canonical position)", 90f, start)
        assertEquals("CW from 6: sweep must be +30°", 30f, sweep)
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=9, direction=CW); asserts startAngle=180f,
     *   sweepAngle=+30f.
     *
     * TA2 (user-observable): When the user taps dot 9 (9 o'clock / left), the gold arc begins
     *   at the leftmost point of the ring and sweeps clockwise — the lit path aligns with the
     *   9 o'clock cardinal position on the sigil.
     *
     * TA3 (semantics): Preserves the clock→Canvas geometric contract: index 9 maps to Canvas
     *   angle 180° (9 o'clock cardinal). (Rite of the Reaching Hand — Gate G3).
     */
    @Test
    fun `arcForStep — CW from 9 startAngle is 180 (9 oclock cardinal)`() {
        val (start, sweep) = arcForStep(9, JoinDirection.CW)!!
        assertEquals("CW from 9: start angle must be 180° (9 o'clock canonical position)", 180f, start)
        assertEquals("CW from 9: sweep must be +30°", 30f, sweep)
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=11, direction=CW); asserts startAngle=240f,
     *   sweepAngle=+30f.
     *
     * TA2 (user-observable): When the user taps dot 11 (11 o'clock) and the ring wraps CW to
     *   dot 0 (12 o'clock), the gold arc begins at the 11 o'clock position and sweeps one step
     *   clockwise, correctly crossing the 11→0 modular wrap without any visual gap or misalignment.
     *
     * TA3 (semantics): Preserves the CW 11→0 wrap contract: index 11 maps to Canvas angle 240°;
     *   a +30° sweep from 240° terminates at 270° (≡ −90°, i.e. index 0), correctly encoding
     *   the modular wrap without a special case. (Rite of the Reaching Hand — Gate G3).
     */
    @Test
    fun `arcForStep — CW from 11 startAngle is 240 (CW wrap to 0)`() {
        val (start, sweep) = arcForStep(11, JoinDirection.CW)!!
        assertEquals("CW from 11: start angle must be 240° (11 o'clock = 11*30-90)", 240f, start)
        assertEquals("CW from 11: sweep must be +30°", 30f, sweep)
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=11, direction=CW) — the CW 11→0 wrap —
     *   confirming startAngle=240f, sweepAngle=+30f. Distinct from the CCW-from-0 case
     *   (fromIndex=0, direction=CCW → startAngle=−90f, sweepAngle=−30f).
     *
     * TA2 (user-observable): When the user completes a CW sequence that ends at dot 11 and
     *   wraps to dot 0, the gold arc correctly sweeps from the 11 o'clock position clockwise
     *   to 12 o'clock, completing the ring with no visual break at the wrap point.
     *
     * TA3 (semantics): Preserves the geometric contract that CW from index 11 produces a
     *   distinct, non-degenerate arc (startAngle=240°, sweep=+30°) — covering the CW wrap
     *   boundary case that is categorically different from any CCW step originating at index 0.
     *   (Rite of the Reaching Hand — Gate G3, progressive-glow ruling).
     */
    @Test
    fun `arcForStep — CW wrap 11 to 0 is distinct from CCW from 0`() {
        val cwFrom11 = arcForStep(11, JoinDirection.CW)!!
        val ccwFrom0 = arcForStep(0, JoinDirection.CCW)!!
        assertEquals("CW from 11: start angle must be 240°", 240f, cwFrom11.first)
        assertEquals("CW from 11: sweep must be +30°", 30f, cwFrom11.second)
        assertEquals("CCW from 0: start angle must be −90°", -90f, ccwFrom0.first)
        assertEquals("CCW from 0: sweep must be −30°", -30f, ccwFrom0.second)
        assertFalse(
            "CW from 11 and CCW from 0 must produce different arc parameters",
            cwFrom11 == ccwFrom0,
        )
    }

    /**
     * TA1 (what tested): Calls arcForStep(fromIndex=6, direction=CCW); asserts startAngle=90f,
     *   sweepAngle=−30f.
     *
     * TA2 (user-observable): When the user taps dot 6 (6 o'clock) in a CCW sequence, the gold
     *   arc begins at the bottom of the ring and sweeps counter-clockwise one step — the lit path
     *   aligns with the 6 o'clock cardinal position, sweeping leftward (toward dot 5 / 5 o'clock).
     *
     * TA3 (semantics): Preserves the clock→Canvas geometric contract for CCW sweeps: index 6 maps
     *   to Canvas angle 90°, CCW sweep = −30° per step. (Rite of the Reaching Hand — Gate G3).
     */
    @Test
    fun `arcForStep — CCW from 6 startAngle is 90 sweep is minus30`() {
        val (start, sweep) = arcForStep(6, JoinDirection.CCW)!!
        assertEquals("CCW from 6: start angle must be 90°", 90f, start)
        assertEquals("CCW from 6: sweep must be −30°", -30f, sweep)
    }

    /**
     * A wrong tap at the 6th step resets the chain, and a fresh complete CW
     * sequence from the reset dot succeeds.
     */
    @Test
    fun `advanceJoinSequence — wrong tap mid-chain then valid complete sequence succeeds`() {
        // Build chain 0→1→2→3→4 (5 steps, CW locked).
        var state = JoinSequenceState()
        for (dot in 0..4) {
            state = advanceJoinSequence(state, dot).second
        }
        assertEquals(5, state.chain.size)
        assertEquals(JoinDirection.CW, state.direction)

        // Wrong tap: 7 (not CW-adjacent to 4; CW from 4 is 5).
        val (startOverResult, resetState) = advanceJoinSequence(state, 7)
        assertEquals(JoinStepResult.START_OVER, startOverResult)
        assertEquals(listOf(7), resetState.chain)
        assertEquals(JoinDirection.UNKNOWN, resetState.direction)

        // Now complete a full CW circuit from dot 7.
        state = resetState
        var lastResult = JoinStepResult.APPEND
        val tapOrder = listOf(7, 8, 9, 10, 11, 0, 1, 2, 3, 4, 5, 6)
        // First dot (7) already in chain; feed dots 8..6.
        for (dot in tapOrder.drop(1)) {
            val (result, newState) = advanceJoinSequence(state, dot)
            lastResult = result
            state = newState
        }

        assertEquals("Recovery: full CW circuit from dot 7 must return COMPLETE", JoinStepResult.COMPLETE, lastResult)
    }
}
