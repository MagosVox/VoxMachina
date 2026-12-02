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

package com.voxmachinaaudio.player.ui.screens.eq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * JVM unit tests for [NumpadState] pure-function reducers.
 *
 * All tests run without the Compose runtime — the reducers are pure functions
 * taking and returning [NumpadState] data classes.
 *
 * Campaign: Rite of Open Import — Gate 2 (VoxNumpad).
 */
class VoxNumpadReducerTest {

    // ── Helper ────────────────────────────────────────────────────────────────

    private fun seedState(readout: String = "1.5") =
        NumpadState(readout = readout, firstKeyPress = true)

    private fun typedState(readout: String) =
        NumpadState(readout = readout, firstKeyPress = false)

    // ── onDigit ───────────────────────────────────────────────────────────────

    /**
     * TA1: onDigit replaces seeded value on firstKeyPress.
     * TA2: User opening a dialog pre-seeded with an existing value; first digit press
     *      starts fresh input rather than appending to the seed.
     * TA3: Preserves the "first digit replaces" convention from calculator semantics.
     */
    @Test
    fun `numpad_firstDigitReplacesSeededValue`() {
        val state = seedState("1.5")
        val result = onDigit(state, 7)
        assertEquals("7", result.readout)
        assertFalse(result.firstKeyPress)
    }

    /**
     * TA1: onDigit appends after firstKeyPress is cleared.
     * TA2: Subsequent digit presses build the value incrementally.
     * TA3: Preserves append-after-replace convention.
     */
    @Test
    fun `numpad_subsequentKeysAppend`() {
        val state = typedState("7")
        val result = onDigit(onDigit(state, 5), 0)
        assertEquals("750", result.readout)
    }

    /**
     * TA1: onDigit appends after leading '-' when readout is bare dash.
     * TA2: User typing a negative value: '-' key first, then digits build the magnitude.
     * TA3: Preserves sign + digit ordering invariant.
     */
    @Test
    fun `numpad_digitAppendsAfterLeadingDash`() {
        val state = typedState("-")
        val result = onDigit(state, 5)
        assertEquals("-5", result.readout)
    }

    // ── onPlus ────────────────────────────────────────────────────────────────

    /**
     * TA1: onPlus on firstKeyPress replaces seeded value with empty positive readout.
     * TA2: User pressing '+' first signals positive sign intent; magnitude starts fresh.
     * TA3: rev3 set-sign semantics — first '+' press = empty readout.
     */
    @Test
    fun `numpad_firstPlusKey_replacesWithEmptyPositive`() {
        val state = seedState("-5.0")
        val result = onPlus(state)
        assertEquals("", result.readout)
        assertFalse(result.firstKeyPress)
    }

    /**
     * TA1: onMinus on firstKeyPress replaces seeded value with bare '-'.
     * TA2: User pressing '-' first signals negative sign intent; magnitude follows.
     * TA3: rev3 set-sign semantics — first '-' press = bare '-' waiting for digits.
     */
    @Test
    fun `numpad_firstMinusKey_replacesWithBareDash`() {
        val state = seedState("5.0")
        val result = onMinus(state)
        assertEquals("-", result.readout)
        assertFalse(result.firstKeyPress)
    }

    /**
     * TA1: Set-sign semantics — idempotent round-trip through +/-/+/-/+.
     * TA2: User pressing sign keys multiple times; sign flips correctly and is idempotent.
     * TA3: Subsequent '+' strips leading '-'; subsequent '-' adds leading '-'.
     *      Pressing the same sign twice is a no-op.
     *      Sequence: type '7', '-', '-', '+', '+' → readouts: "7", "-7", "-7", "7", "7".
     */
    @Test
    fun `numpad_signKeysSetSign_idempotentRoundTrip`() {
        var s = onDigit(seedState(), 7)              // "7"
        assertEquals("7", s.readout)

        s = onMinus(s)                               // "-7"
        assertEquals("-7", s.readout)

        s = onMinus(s)                               // "-7" (idempotent)
        assertEquals("-7", s.readout)

        s = onPlus(s)                                // "7"
        assertEquals("7", s.readout)

        s = onPlus(s)                                // "7" (idempotent)
        assertEquals("7", s.readout)
    }

    // ── onDecimal ────────────────────────────────────────────────────────────

    /**
     * TA1: onDecimal on firstKeyPress inserts "0.".
     * TA2: User pressing '.' immediately — starts decimal with leading zero.
     * TA3: No bare '.' without leading digit is ever the readout.
     */
    @Test
    fun `numpad_decimal_firstPressYieldsZeroDot`() {
        val result = onDecimal(seedState("1.5"))
        assertEquals("0.", result.readout)
        assertFalse(result.firstKeyPress)
    }

    /**
     * TA1: onDecimal never doubles; second press is no-op.
     * TA2: Pressing '.' twice only inserts one decimal point.
     * TA3: Exactly one '.' in readout at all times.
     */
    @Test
    fun `numpad_decimal_neverDoubles`() {
        val s = typedState("1.")
        val result = onDecimal(s)
        assertEquals("1.", result.readout)
    }

    /**
     * TA1: onDecimal on empty readout inserts "0.".
     * TA2: '.' on empty field produces valid decimal prefix.
     * TA3: Readout never starts with bare '.'.
     */
    @Test
    fun `numpad_decimal_onEmptyReadoutYieldsZeroDot`() {
        val result = onDecimal(typedState(""))
        assertEquals("0.", result.readout)
    }

    /**
     * TA1: onDecimal on bare '-' produces "-0.".
     * TA2: Negative decimal entry: '-' then '.' gives "-0." correctly.
     * TA3: Sign is preserved when decimal is inserted on bare '-'.
     */
    @Test
    fun `numpad_decimal_onBareDashYieldsNegativeZeroDot`() {
        val result = onDecimal(typedState("-"))
        assertEquals("-0.", result.readout)
    }

    // ── onBackspace ──────────────────────────────────────────────────────────

    /**
     * TA1: onBackspace drops last character.
     * TA2: User correcting entry by pressing backspace.
     * TA3: Each press removes exactly one trailing character.
     */
    @Test
    fun `numpad_backspace_dropsLastChar`() {
        val result = onBackspace(typedState("123"))
        assertEquals("12", result.readout)
    }

    /**
     * TA1: onBackspace on empty readout is no-op.
     * TA2: Pressing backspace on empty field does nothing.
     * TA3: Readout never underflows below empty.
     */
    @Test
    fun `numpad_backspace_noOpOnEmpty`() {
        val result = onBackspace(typedState(""))
        assertEquals("", result.readout)
    }

    // ── onClear ──────────────────────────────────────────────────────────────

    /**
     * TA1: onClear resets readout to empty and firstKeyPress to false.
     * TA2: Pressing 'C' clears the field; subsequent presses append rather than replace.
     * TA3: After C, the seeded-value-replace convention does not re-apply.
     */
    @Test
    fun `numpad_clear_resetsToEmptyAndClearsFirstKeyPress`() {
        val state = seedState("15.0")
        val cleared = onClear(state)
        assertEquals("", cleared.readout)
        assertFalse(cleared.firstKeyPress)

        // Next digit appends, does not replace
        val after = onDigit(cleared, 9)
        assertEquals("9", after.readout)
    }

    // ── resolveCommit ─────────────────────────────────────────────────────────

    /**
     * TA1: resolveCommit returns null when firstKeyPress is true (dialog-open-no-edit).
     * TA2: User opens dialog, sees seeded value, presses OK without editing — treated as cancel.
     *      Protects imported out-of-envelope band values from silent re-clamping.
     * TA3: Forge World rev5 [P1-A] closure — firstKeyPress == true on confirm = cancel-equivalent.
     */
    @Test
    fun `numpad_dialogOpenNoEdit_okIsCancelEquivalent`() {
        val state = NumpadState(readout = "-15.0", firstKeyPress = true)
        val result = resolveCommit(state)
        assertNull(result)
    }

    /**
     * TA1: resolveCommit returns null for empty readout.
     * TA2: User clears field and confirms — treated as cancel.
     * TA3: Empty commit is always cancel-equivalent.
     */
    @Test
    fun `numpad_emptyCommit_isCancelEquivalent`() {
        val state = NumpadState(readout = "", firstKeyPress = false)
        assertNull(resolveCommit(state))
    }

    /**
     * TA1: resolveCommit returns null for bare '-'.
     * TA2: User pressed '-' but no digits — no value to commit.
     * TA3: Bare '-' is cancel-equivalent per §G2.6 edge cases.
     */
    @Test
    fun `numpad_bareDashCommit_isCancelEquivalent`() {
        val state = NumpadState(readout = "-", firstKeyPress = false)
        assertNull(resolveCommit(state))
    }

    /**
     * TA1: resolveCommit returns null for bare '.'.
     * TA2: User pressed decimal but no digits — no parseable value.
     * TA3: Bare '.' is cancel-equivalent.
     */
    @Test
    fun `numpad_bareDotCommit_isCancelEquivalent`() {
        val state = NumpadState(readout = ".", firstKeyPress = false)
        assertNull(resolveCommit(state))
    }

    /**
     * TA1: resolveCommit returns the parsed float for a valid parseable readout.
     * TA2: User types a valid value and confirms — value is returned for clamping.
     * TA3: resolveCommit does NOT clamp; caller applies the field's coerceIn.
     */
    @Test
    fun `numpad_validReadout_commitReturnsParsedFloat`() {
        val state = NumpadState(readout = "-7.5", firstKeyPress = false)
        val result = resolveCommit(state)
        assertEquals(-7.5f, result!!, 0.001f)
    }

    /**
     * TA1: resolveCommit does NOT apply range clamping (charter.md §I.2 — policy precedes runtime).
     * TA2: A value outside the manual-edit envelope is passed through — caller applies coerceIn.
     * TA3: Out-of-envelope values survive resolveCommit unclamped.
     */
    @Test
    fun `numpad_resolveCommit_doesNotClamp`() {
        // -15.0 is outside the gain envelope (-12..12), but resolveCommit should NOT clamp.
        val state = NumpadState(readout = "-15.0", firstKeyPress = false)
        val result = resolveCommit(state)
        assertEquals(-15.0f, result!!, 0.001f)
    }

    // ── Headroom-specific ─────────────────────────────────────────────────────

    /**
     * TA1: Headroom positive entry without '-' produces a positive value from resolveCommit.
     * TA2: User enters "5" without pressing '-' in Headroom dialog — readout warns via tint,
     *      and on confirm, positive value is passed to coerceIn(-12f, 0f) = 0f.
     * TA3: Logis P1-J closure — positive Headroom entry silently clamps to 0f via existing
     *      coerceIn; the readout overflow-tint is the user's only pre-confirm signal.
     *      This test verifies the reducer side (resolveCommit) produces +5f,
     *      leaving the caller to apply coerceIn(-12f, 0f) which yields 0f.
     */
    @Test
    fun `numpad_headroom_positiveEntry_resolveCommitGivesPositiveFloat`() {
        // Caller (HeadroomEntryDialog) will coerceIn(-12f, 0f) → 0f
        val state = NumpadState(readout = "5", firstKeyPress = false)
        val result = resolveCommit(state)
        assertEquals(5.0f, result!!, 0.001f)
        // Verifying the caller's clamp produces 0f:
        assertEquals(0f, result.coerceIn(-12f, 0f), 0.001f)
    }

    /**
     * TA1: Headroom negative entry produces committed negative value.
     * TA2: User presses '-' then digits → readout "-5" → confirm → -5f committed.
     * TA3: G2.4 — '-' key visible on Headroom dialog; range -12..0 enforced by the confirm path's coerceIn.
     */
    @Test
    fun `numpad_headroom_negativeKeyMakesNegative`() {
        var s = seedState("-3.0")
        s = onDigit(s, 5)   // replaces seed: "5"
        s = onMinus(s)       // "-5"
        val result = resolveCommit(s)
        assertEquals(-5.0f, result!!, 0.001f)
    }

    // ── VoxDimensions key-size floor ─────────────────────────────────────────

    /**
     * TA1: VoxDimensions.numpadKeySize >= 48.dp at all three buckets (Compact/Regular/Large).
     * TA2: Touch targets are always ≥ 48dp per Geometric Canon regardless of screen class.
     * TA3: G2.5 — numpadKeySize floor preserved across all VoxScreenClass variants.
     */
    @Test
    fun `numpad_voxDimensionsKeySizeFloor48dp_atAllBuckets`() {
        val compact = com.voxmachinaaudio.player.ui.util.VoxDimensions.from(widthDp = 320, heightDp = 700)
        val regular = com.voxmachinaaudio.player.ui.util.VoxDimensions.from(widthDp = 390, heightDp = 844)
        val large = com.voxmachinaaudio.player.ui.util.VoxDimensions.from(widthDp = 430, heightDp = 932)

        assertTrue(
            "Compact numpadKeySize ${compact.numpadKeySize.value} < 48dp",
            compact.numpadKeySize.value >= 48f,
        )
        assertTrue(
            "Regular numpadKeySize ${regular.numpadKeySize.value} < 48dp",
            regular.numpadKeySize.value >= 48f,
        )
        assertTrue(
            "Large numpadKeySize ${large.numpadKeySize.value} < 48dp",
            large.numpadKeySize.value >= 48f,
        )
    }
}
