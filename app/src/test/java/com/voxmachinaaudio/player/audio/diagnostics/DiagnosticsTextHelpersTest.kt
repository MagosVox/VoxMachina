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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [appendNullable] / [appendNan] / [NULL_TOKEN].
 *
 * Rite of the Spoken Silence — Gate 1.
 *
 * TA1 — what these tests test: the null-token helper functions emit the
 *       agreed-upon sentinels for null/NaN values and pass through populated
 *       values via toString().
 * TA2 — user-observable behavior protected: a consumer reading the
 *       Advanced Diagnostics text export sees `(null)` for genuinely-null
 *       fields (never absence, never an empty `key: ` line), `NaN` verbatim
 *       for floating-point NaN values, and the standard `toString()` rendering
 *       for populated values. The silence-is-data doctrine made operational
 *       at the lowest layer.
 * TA3 — semantics preserved: the null-token convention is enforced by the
 *       helpers, not by hand at each call site. Calls that go through these
 *       helpers cannot accidentally omit a key for a null value.
 */
class DiagnosticsTextHelpersTest {

    // -----------------------------------------------------------------------
    // appendNullable — null path
    // -----------------------------------------------------------------------

    @Test
    fun `appendNullable null value emits NULL_TOKEN`() {
        val sb = StringBuilder()
        sb.appendNullable("durationMs", null)
        assertEquals("durationMs: (null)\n", sb.toString())
    }

    /**
     * TA2 (per-test, Magos Juris P3 2026-04-30): list-section lines
     * (`RegimeSelectionSnapshot.selectionLog`, `DeviceQuirkProfile`-style
     * scan logs) appear without a spurious `key: ` prefix when emitted via
     * the empty-key path. A null entry within such a list still emits
     * `(null)` rather than vanishing — silence-is-data still applies on
     * unlabeled lines.
     */
    @Test
    fun `appendNullable null value with empty key emits bare NULL_TOKEN`() {
        val sb = StringBuilder()
        sb.appendNullable("", null)
        assertEquals("(null)\n", sb.toString())
    }

    // -----------------------------------------------------------------------
    // appendNullable — populated path
    // -----------------------------------------------------------------------

    @Test
    fun `appendNullable string value emits toString`() {
        val sb = StringBuilder()
        sb.appendNullable("codec", "FLAC")
        assertEquals("codec: FLAC\n", sb.toString())
    }

    @Test
    fun `appendNullable int value emits toString`() {
        val sb = StringBuilder()
        sb.appendNullable("sampleRateHz", 44100)
        assertEquals("sampleRateHz: 44100\n", sb.toString())
    }

    @Test
    fun `appendNullable boolean value emits toString`() {
        val sb = StringBuilder()
        sb.appendNullable("wakeLockHeld", true)
        assertEquals("wakeLockHeld: true\n", sb.toString())
    }

    /**
     * TA2 (per-test, Magos Juris P3 2026-04-30): a populated list-line
     * (e.g. one entry from `RegimeSelectionSnapshot.selectionLog`) appears
     * as a bare line under its section header, without a spurious `key: `
     * prefix that would visually break list semantics for the consumer.
     */
    @Test
    fun `appendNullable populated value with empty key emits bare value`() {
        val sb = StringBuilder()
        sb.appendNullable("", "log line")
        assertEquals("log line\n", sb.toString())
    }

    // -----------------------------------------------------------------------
    // appendNullable — sequencing
    // -----------------------------------------------------------------------

    @Test
    fun `appendNullable sequenced lines preserve order and newlines`() {
        val sb = StringBuilder()
        sb.appendNullable("a", 1)
        sb.appendNullable("b", null)
        sb.appendNullable("c", "three")
        assertEquals("a: 1\nb: (null)\nc: three\n", sb.toString())
    }

    // -----------------------------------------------------------------------
    // appendNan — Float
    // -----------------------------------------------------------------------

    @Test
    fun `appendNan Float null emits NULL_TOKEN`() {
        val sb = StringBuilder()
        sb.appendNan("trackGainDb", null as Float?)
        assertEquals("trackGainDb: (null)\n", sb.toString())
    }

    @Test
    fun `appendNan Float NaN preserves NaN verbatim`() {
        val sb = StringBuilder()
        sb.appendNan("trackGainDb", Float.NaN)
        assertEquals("trackGainDb: NaN\n", sb.toString())
    }

    @Test
    fun `appendNan Float finite value emits toString`() {
        val sb = StringBuilder()
        sb.appendNan("trackGainDb", -4.2f)
        assertEquals("trackGainDb: -4.2\n", sb.toString())
    }

    @Test
    fun `appendNan Float zero emits zero, not NULL_TOKEN`() {
        // 0.0f is a meaningful value in dB (reference level); must NOT collapse to (null).
        val sb = StringBuilder()
        sb.appendNan("preampDb", 0.0f)
        assertEquals("preampDb: 0.0\n", sb.toString())
    }

    /**
     * Locked projection rule 11: `convolverPeakGainDb = Float.NEGATIVE_INFINITY`
     * (all-zero IR sentinel) renders verbatim as `-Infinity`, never as `(null)`
     * and never as `NaN`. Logis P2 2026-04-30 — the sentinel is a real value,
     * not an absence.
     */
    @Test
    fun `appendNullable Float NEGATIVE_INFINITY renders as -Infinity`() {
        val sb = StringBuilder()
        sb.appendNullable("convolverPeakGainDb", Float.NEGATIVE_INFINITY)
        assertEquals("convolverPeakGainDb: -Infinity\n", sb.toString())
    }

    @Test
    fun `appendNan Float NEGATIVE_INFINITY renders as -Infinity, not NaN`() {
        val sb = StringBuilder()
        sb.appendNan("convolverPeakGainDb", Float.NEGATIVE_INFINITY)
        assertEquals("convolverPeakGainDb: -Infinity\n", sb.toString())
    }

    @Test
    fun `appendNan Float empty key emits bare value`() {
        val sb = StringBuilder()
        sb.appendNan("", 1.5f)
        assertEquals("1.5\n", sb.toString())
    }

    // -----------------------------------------------------------------------
    // appendNan — Double
    // -----------------------------------------------------------------------

    @Test
    fun `appendNan Double null emits NULL_TOKEN`() {
        val sb = StringBuilder()
        sb.appendNan("passbandFactor", null as Double?)
        assertEquals("passbandFactor: (null)\n", sb.toString())
    }

    @Test
    fun `appendNan Double NaN preserves NaN verbatim`() {
        val sb = StringBuilder()
        sb.appendNan("feedbackRateHz", Double.NaN)
        assertEquals("feedbackRateHz: NaN\n", sb.toString())
    }

    @Test
    fun `appendNan Double finite value emits toString`() {
        val sb = StringBuilder()
        sb.appendNan("passbandFactor", 0.95)
        assertEquals("passbandFactor: 0.95\n", sb.toString())
    }

    // -----------------------------------------------------------------------
    // Sentinel constant
    // -----------------------------------------------------------------------

    @Test
    fun `NULL_TOKEN is parenthesised null literal`() {
        assertEquals("(null)", NULL_TOKEN)
    }

    @Test
    fun `UNSET_TOKEN is parenthesised unset literal`() {
        assertEquals("(unset)", UNSET_TOKEN)
    }
}
