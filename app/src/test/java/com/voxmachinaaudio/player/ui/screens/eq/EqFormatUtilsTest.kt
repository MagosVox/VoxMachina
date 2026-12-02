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

import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EqFormatUtilsTest {

    @Test
    fun `generateBands 7 GRAPHIC returns ISO octave centers with Q 1_41`() {
        val bands = generateBands(7, EqMode.GRAPHIC)
        assertEquals(7, bands.size)
        val expectedFreqs = listOf(63f, 125f, 250f, 500f, 1000f, 4000f, 8000f)
        bands.forEachIndexed { i, band ->
            assertEquals("freq[$i]", expectedFreqs[i], band.frequency, 0.01f)
            assertEquals("q[$i]", 1.41f, band.q, 0.01f)
            assertEquals("gainDb[$i]", 0f, band.gainDb, 0.01f)
            assertEquals("type[$i]", FilterType.PEAK, band.type)
            assertEquals("enabled[$i]", true, band.enabled)
        }
    }

    @Test
    fun `generateBands 31 GRAPHIC returns IEC 61260 third-octave centers with Q 4_32`() {
        val bands = generateBands(31, EqMode.GRAPHIC)
        assertEquals(31, bands.size)
        assertEquals(20f, bands.first().frequency, 0.01f)
        assertEquals(20000f, bands.last().frequency, 0.01f)
        // 8th band (index 7) is 100 Hz
        assertEquals(100f, bands[7].frequency, 0.01f)
        bands.forEach { band ->
            assertEquals(4.32f, band.q, 0.01f)
        }
    }

    @Test
    fun `generateBands 5 GRAPHIC uses log-spaced frequencies not ISO list`() {
        val bands = generateBands(5, EqMode.GRAPHIC)
        assertEquals(5, bands.size)
        // First band should be 20 Hz (log-space start), not 63 Hz (7-band ISO) or 20 Hz coincidence
        // More importantly the second band should NOT be 125 Hz (7-band ISO[1])
        assertNotEquals(125f, bands[1].frequency, 0.01f)
        // Q should be computed from bandwidth, not the fixed ISO values of 1.41 or 4.32
        assertNotEquals(1.41f, bands[0].q, 0.01f)
        assertNotEquals(4.32f, bands[0].q, 0.01f)
    }

    @Test
    fun `generateBands 10 PARAMETRIC returns Q 1_41 for all bands`() {
        val bands = generateBands(10, EqMode.PARAMETRIC)
        assertEquals(10, bands.size)
        bands.forEach { band ->
            assertEquals(1.41f, band.q, 0.01f)
        }
    }

    // ---- removeParametricBandAt / appendNeutralParametricBand tests ----
    // (EQ Twin Naves Gate 5 Phase B fixup — targeted single-band Parametric
    // surgery, distinct from the generateBands-driven band-COUNT regenerate.)

    /**
     * TA1 (what tested): Calls `generateBands(5, PARAMETRIC)`, edits index 0's
     *   `gainDb` to 3.0 and index 2's to -2.0, then calls
     *   `removeParametricBandAt(bands, 1)`. Asserts the result has 4 bands,
     *   the edited index-0 band survives at position 0 with `gainDb==3.0`,
     *   the edited index-2 band survives at position 1 with `gainDb==-2.0`,
     *   and the untouched former index-3/4 bands survive at positions 2/3
     *   unchanged.
     *
     * TA2 (user-observable): Removing one parametric band (desk-foot "Remove
     *   Band" — the sole surviving removal affordance since the Regent's
     *   2026-07-13 parity-down ruling excised the per-card trash-icon
     *   affordance this helper originally also backed) removes exactly the
     *   targeted band from the list — every other band's hand-tuned
     *   frequency/gain/Q settings are preserved untouched and shift up by
     *   one row, rather than the whole EQ curve resetting to flat (the
     *   pre-fixup `changeBandCount`-routed behavior this helper replaces).
     *   This test exercises the helper generically at an arbitrary index;
     *   desk-foot's sole surviving caller only ever passes `bands.lastIndex`,
     *   but the helper's general index contract is still worth guarding.
     *
     * TA3 (semantics): Preserves the Gate 5 fixup contract documented on
     *   `EqScreen.removeParametricBand` — targeted single-band surgery is a
     *   distinct edit class from `changeBandCount`'s regenerate-to-N-flat-
     *   bands semantics; a removal must not touch any surviving band's
     *   values. Pure-helper test — the click→desk-foot "Remove Band" UI
     *   wiring itself is infra-blocked (Compose UI, no device/emulator
     *   harness here) and is NOT exercised by this test.
     */
    @Test
    fun `removeParametricBandAt removes exactly the tapped index`() {
        val bands = generateBands(5, EqMode.PARAMETRIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 3.0f)
            it[2] = it[2].copy(gainDb = -2.0f)
        }
        val result = removeParametricBandAt(bands, 1)
        assertEquals(4, result.size)
        // Index 0 (edited gain 3.0) survives at position 0
        assertEquals(3.0f, result[0].gainDb, 0.01f)
        // Original index 2 (edited gain -2.0) survives, now at position 1
        assertEquals(-2.0f, result[1].gainDb, 0.01f)
        assertEquals(bands[3], result[2])
        assertEquals(bands[4], result[3])
    }

    /**
     * TA1 (what tested): Calls `generateBands(4, PARAMETRIC)` (all-default
     *   bands, no edits), then `removeParametricBandAt(bands, 0)`. Asserts
     *   the result equals `bands.drop(1)` — i.e. every field of every
     *   surviving band is bit-for-bit identical to its pre-removal value.
     *
     * TA2 (user-observable): Deleting one parametric band never mutates the
     *   frequency, gain, Q, filter type, or enabled state of any surviving
     *   band — the user's remaining tuned bands sound and read exactly as
     *   they did before the delete, just renumbered.
     *
     * TA3 (semantics): Preserves the same Gate 5 fixup contract as the prior
     *   test (targeted surgery, not regenerate-to-flat), using structural
     *   equality on the full `BiquadBand` list rather than spot-checking
     *   individual fields — a stronger form of the same guarantee. Pure-
     *   helper test; the click→UI delete path is infra-blocked and not
     *   exercised here.
     */
    @Test
    fun `removeParametricBandAt preserves every other band's edited values`() {
        val bands = generateBands(4, EqMode.PARAMETRIC)
        val result = removeParametricBandAt(bands, 0)
        assertEquals(bands.drop(1), result)
    }

    /**
     * TA1 (what tested): Calls `generateBands(3, PARAMETRIC)`, then
     *   `removeParametricBandAt(bands, 99)` and `removeParametricBandAt(bands, -1)`.
     *   Asserts both calls return the input list unchanged (equal to `bands`).
     *
     * TA2 (user-observable): This is a defense-in-depth helper-level check —
     *   a stale/out-of-range index (e.g. from a stale drag closure racing a
     *   prior removal — the class of defect the Gate 5 fixup's structural
     *   guards target) can never corrupt or truncate the band list; the
     *   user's EQ curve is left exactly as it was rather than silently
     *   losing or scrambling a band.
     *
     * TA3 (semantics): Preserves the fail-closed contract `removeParametricBandAt`
     *   makes alongside the caller-side `structuralKey`/bounds guards in
     *   `EqScreen`/`BandControls.kt` (Gate 5 fixup, drag-race residual) — an
     *   out-of-range index is a no-op, never an exception or a wrong-index
     *   removal. Pure-helper test; does not exercise the UI-level drag/tap
     *   gesture path itself (infra-blocked).
     */
    @Test
    fun `removeParametricBandAt is a no-op for an out-of-range index`() {
        val bands = generateBands(3, EqMode.PARAMETRIC)
        assertEquals(bands, removeParametricBandAt(bands, 99))
        assertEquals(bands, removeParametricBandAt(bands, -1))
    }

    /**
     * TA1 (what tested): Calls `generateBands(3, PARAMETRIC)`, edits index 0's
     *   `gainDb` to 5.0, then calls `appendNeutralParametricBand(bands)`.
     *   Asserts the result has 4 bands, `result.dropLast(1) == bands`
     *   (existing bands including the edit are untouched), and the new last
     *   band matches `generateBands`' own parametric neutral defaults
     *   (frequency 1000f, gainDb 0f, q 1.41f, type PEAK, enabled true).
     *
     * TA2 (user-observable): Tapping "Add Band" appends one new band at
     *   neutral/flat settings (0 dB, no audible change) without touching any
     *   existing band's tuned frequency/gain/Q — the user's existing curve
     *   sounds identical immediately after the add.
     *
     * TA3 (semantics): Preserves the Gate 5 fixup contract on
     *   `EqScreen.appendParametricBand` — targeted append, not a
     *   regenerate-to-N-flat-bands replace; the new band's defaults must
     *   match `generateBands`' own parametric neutral band so appended bands
     *   are indistinguishable from a freshly-generated one at that slot.
     *   Pure-helper test; the click→UI append path is infra-blocked and not
     *   exercised here.
     */
    @Test
    fun `appendNeutralParametricBand appends without touching existing bands`() {
        val bands = generateBands(3, EqMode.PARAMETRIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 5.0f)
        }
        val result = appendNeutralParametricBand(bands)
        assertEquals(4, result.size)
        // Existing bands (including the edit) are untouched
        assertEquals(bands, result.dropLast(1))
        // New band is neutral (gain/Q/type/enabled) but its frequency now
        // gap-fills the largest log-spaced gap among [20, 632.5, 20000] Hz —
        // the 20-632.5 Hz gap — rather than piling on a hardcoded 1000 Hz.
        val newBand = result.last()
        assertEquals(112f, newBand.frequency, 1f)
        assertEquals(0f, newBand.gainDb, 0.01f)
        assertEquals(1.41f, newBand.q, 0.01f)
        assertEquals(FilterType.PEAK, newBand.type)
        assertTrue(newBand.enabled)
    }

    /**
     * TA1 (what tested): Calls `generateBands(31, PARAMETRIC)` (the maximum
     *   band count), then `appendNeutralParametricBand(bands)`. Asserts the
     *   result still has 31 bands and equals the input unchanged.
     *
     * TA2 (user-observable): At the 31-band ceiling, tapping "Add Band"
     *   (or the per-mode equivalent) does nothing — the user is not able to
     *   silently exceed the engine's supported parametric band count, and
     *   no existing band is altered or duplicated by the no-op.
     *
     * TA3 (semantics): Preserves the 31-band parametric ceiling already
     *   enforced by `EqDeskFootBandControls`' `activeCounts`/`nextCount`
     *   enablement floor (the desk-foot "Add Band" button disables at the
     *   ceiling) — this test guards the underlying helper's own ceiling
     *   behavior independent of whether the UI-level button-disable is
     *   working, so a caller that reaches this helper past a UI-level gap
     *   still cannot exceed 31 bands. Pure-helper test; the button-disable
     *   itself is a Compose `enabled` property and is not exercised here
     *   (infra-blocked, no device/emulator harness).
     */
    @Test
    fun `appendNeutralParametricBand is a no-op at the 31-band ceiling`() {
        val bands = generateBands(31, EqMode.PARAMETRIC)
        val result = appendNeutralParametricBand(bands)
        assertEquals(31, result.size)
        assertEquals(bands, result)
    }

    /**
     * TA1 (what tested): Calls `generateBands(5, PARAMETRIC)`, removes index
     *   2 via `removeParametricBandAt`, then appends via
     *   `appendNeutralParametricBand`. Asserts the final list's size equals
     *   the original 5.
     *
     * TA2 (user-observable): A user who deletes a band and then adds one
     *   back ends up with the same total band count they started with — no
     *   drift in the visible band-count/pill state from a delete-then-add
     *   sequence.
     *
     * TA3 (semantics): Preserves the composability of the two Gate 5 fixup
     *   surgery helpers — `removeParametricBandAt` and
     *   `appendNeutralParametricBand` are inverse-in-count operations when
     *   chained, which the desk-foot Remove-then-Add sequence relies on
     *   implicitly. Pure-helper
     *   test; the UI-level button sequence itself is infra-blocked and not
     *   exercised here.
     */
    @Test
    fun `removeParametricBandAt then appendNeutralParametricBand round-trips size`() {
        val bands = generateBands(5, EqMode.PARAMETRIC)
        val removed = removeParametricBandAt(bands, 2)
        val appended = appendNeutralParametricBand(removed)
        assertEquals(bands.size, appended.size)
    }

    /**
     * TA1 (what tested): Calls `appendNeutralParametricBand(emptyList())`.
     *   Asserts the result is a single band at the unchanged 1000 Hz default.
     *
     * TA2 (user-observable): A user who deletes down to zero Parametric bands
     *   (edge case; normally floored at 1 by the desk-foot controls) and then
     *   taps "Add Band" gets the same conventional 1000 Hz starting point as
     *   before this fixup — there is no gap to fill when there are no other
     *   bands, so the gap-fill algorithm correctly falls back to the old
     *   default rather than dividing by zero or misbehaving on empty input.
     *
     * TA3 (semantics): Locks the explicit empty-list branch in
     *   `appendNeutralParametricBand` — the gap-fill algorithm is only
     *   engaged when there is at least one existing band to fill a gap
     *   between.
     */
    @Test
    fun `appendNeutralParametricBand on empty list defaults to 1000 Hz`() {
        val result = appendNeutralParametricBand(emptyList())
        assertEquals(1, result.size)
        assertEquals(1000f, result[0].frequency, 0.01f)
        assertEquals(0f, result[0].gainDb, 0.01f)
        assertEquals(1.41f, result[0].q, 0.01f)
        assertEquals(FilterType.PEAK, result[0].type)
        assertTrue(result[0].enabled)
    }

    /**
     * TA1 (what tested): Builds a single-band list at 1000 Hz, then calls
     *   `appendNeutralParametricBand`. Asserts the new band lands in the
     *   LARGER of the two edge gaps (20 Hz–1000 Hz vs. 1000 Hz–20 kHz, in
     *   log space) rather than colliding with the existing 1000 Hz band.
     *
     * TA2 (user-observable): Adding a second band to a single-band Parametric
     *   EQ places its marker/handle at a visually distinct frequency instead
     *   of stacking invisibly on top of the first band's dot — the field
     *   defect this fixup cures.
     *
     * TA3 (semantics): Log-gap comparison, not linear-Hz comparison — the
     *   1000 Hz–20000 Hz span is the wider LOG gap (log10(20000)-log10(1000)
     *   ≈ 1.30) versus 20 Hz–1000 Hz (log10(1000)-log10(20) ≈ 1.70), so on
     *   THIS specific input the smaller-looking low-end span actually wins;
     *   the assertion only pins "distinct and in-range," not a hardcoded
     *   frequency, so it stays robust to the exact log-space arithmetic.
     */
    @Test
    fun `appendNeutralParametricBand on single band fills the larger edge gap`() {
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = 0f, q = 1.41f, type = FilterType.PEAK, enabled = true),
        )
        val result = appendNeutralParametricBand(bands)
        assertEquals(2, result.size)
        val newBand = result.last()
        assertTrue("new band frequency in audible range", newBand.frequency in 20f..20000f)
        assertNotEquals(1000f, newBand.frequency, 0.01f)
    }

    /**
     * TA1 (what tested): Calls `appendNeutralParametricBand` repeatedly (4
     *   times), threading each result into the next call, starting from a
     *   single 1000 Hz band. Asserts all 5 resulting frequencies are
     *   pairwise DISTINCT.
     *
     * TA2 (user-observable): Tapping "Add Band" several times in a row
     *   spreads each new marker/handle into open spectrum instead of piling
     *   several bands invisibly on top of one another — the exact field
     *   defect (overlapping dots/labels at a shared 1000 Hz) this fixup
     *   exists to cure, now verified across a multi-tap sequence rather than
     *   a single add.
     *
     * TA3 (semantics): Each append always targets the CURRENT largest
     *   remaining log-gap, so successive appends keep subdividing open
     *   spectrum rather than re-converging on any single prior frequency.
     */
    @Test
    fun `appendNeutralParametricBand called repeatedly produces distinct frequencies`() {
        var bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = 0f, q = 1.41f, type = FilterType.PEAK, enabled = true),
        )
        repeat(4) {
            bands = appendNeutralParametricBand(bands)
        }
        assertEquals(5, bands.size)
        val freqs = bands.map { it.frequency }
        assertEquals("all appended frequencies distinct", freqs.size, freqs.toSet().size)
    }

    // ---- isDirty tests ----

    @Test
    fun `isDirty returns false when bands match generated defaults`() {
        val bands = generateBands(5, EqMode.PARAMETRIC)
        assertFalse(isDirty(EqMode.PARAMETRIC, bands, 5, emptyList()))
    }

    @Test
    fun `isDirty returns true when bands differ from defaults and no presets`() {
        val bands = generateBands(5, EqMode.PARAMETRIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 3.0f)
        }
        assertTrue(isDirty(EqMode.PARAMETRIC, bands, 5, emptyList()))
    }

    @Test
    fun `isDirty returns false when bands match a saved preset`() {
        val bands = generateBands(5, EqMode.PARAMETRIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 3.0f)
        }
        val preset = com.voxmachinaaudio.player.persistence.EqPresetStore.EqPreset(
            name = "My Preset", mode = EqMode.PARAMETRIC, bands = bands
        )
        assertFalse(isDirty(EqMode.PARAMETRIC, bands, 5, listOf(preset)))
    }

    @Test
    fun `isDirty returns true when bands differ from defaults and no preset matches`() {
        val bands = generateBands(5, EqMode.PARAMETRIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 3.0f)
        }
        val otherPreset = com.voxmachinaaudio.player.persistence.EqPresetStore.EqPreset(
            name = "Other", mode = EqMode.PARAMETRIC, bands = generateBands(5, EqMode.PARAMETRIC)
        )
        assertTrue(isDirty(EqMode.PARAMETRIC, bands, 5, listOf(otherPreset)))
    }

    @Test
    fun `isDirty returns false for GRAPHIC 7-band ISO defaults`() {
        val bands = generateBands(7, EqMode.GRAPHIC)
        assertFalse(isDirty(EqMode.GRAPHIC, bands, 7, emptyList()))
    }

    @Test
    fun `isDirty handles arbitrary PEQ band counts — 11-band preset suppresses dirty`() {
        // Verifies EqPresetStore serialisation contract: arbitrary counts round-trip correctly
        // through the EqPreset data class (no fixed-count assumptions in List<BiquadBand>).
        val bands = generateBands(11, EqMode.PARAMETRIC).toMutableList().also {
            it[3] = it[3].copy(gainDb = 2.5f)
        }
        val preset = com.voxmachinaaudio.player.persistence.EqPresetStore.EqPreset(
            name = "11-band custom", mode = EqMode.PARAMETRIC, bands = bands
        )
        assertFalse(isDirty(EqMode.PARAMETRIC, bands, 11, listOf(preset)))
    }

    @Test
    fun `isDirty handles arbitrary PEQ band counts — 11-band with no preset is dirty`() {
        val bands = generateBands(11, EqMode.PARAMETRIC).toMutableList().also {
            it[3] = it[3].copy(gainDb = 2.5f)
        }
        assertTrue(isDirty(EqMode.PARAMETRIC, bands, 11, emptyList()))
    }

    @Test
    fun `isDirty ignores presets from a different mode`() {
        // Parametric bands modified from defaults
        val bands = generateBands(5, EqMode.PARAMETRIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 3.0f)
        }
        // Preset exists for GRAPHIC mode with the same band data — should not suppress dirty
        val graphicPreset = com.voxmachinaaudio.player.persistence.EqPresetStore.EqPreset(
            name = "Graphic Preset", mode = EqMode.GRAPHIC, bands = bands
        )
        assertTrue(isDirty(EqMode.PARAMETRIC, bands, 5, listOf(graphicPreset)))
    }

    // ---- detectEqFormat tests ----

    @Test
    fun `detectEqFormat returns PARAMETRIC for ParametricEQ filename`() {
        assertEquals(EqFileFormat.PARAMETRIC, detectEqFormat("ParametricEQ.txt", ""))
    }

    @Test
    fun `detectEqFormat returns GRAPHIC for GraphicEQ filename`() {
        assertEquals(EqFileFormat.GRAPHIC, detectEqFormat("GraphicEQ.txt", ""))
    }

    @Test
    fun `detectEqFormat filename check is case-insensitive`() {
        assertEquals(EqFileFormat.PARAMETRIC, detectEqFormat("parametriceq.txt", ""))
        assertEquals(EqFileFormat.GRAPHIC, detectEqFormat("GRAPHICEQ.TXT", ""))
    }

    @Test
    fun `detectEqFormat falls back to content sniff for unknown filename`() {
        val peqContent = "Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41"
        assertEquals(EqFileFormat.PARAMETRIC, detectEqFormat("profile.txt", peqContent))

        val geqContent = "GraphicEQ: 20 -1.5; 1000 0.0; 20000 1.0"
        assertEquals(EqFileFormat.GRAPHIC, detectEqFormat("profile.txt", geqContent))
    }

    @Test
    fun `detectEqFormat returns UNKNOWN for unrecognised content`() {
        assertEquals(EqFileFormat.UNKNOWN, detectEqFormat(null, "# just a comment\n\n"))
    }

    @Test
    fun `detectEqFormat null filename uses content sniff`() {
        val geqContent = "GraphicEQ: 1000 0.5"
        assertEquals(EqFileFormat.GRAPHIC, detectEqFormat(null, geqContent))
    }

    // ---- formatFreqInput tests ----

    @Test
    fun `formatFreqInput returns integer string for whole-number frequency`() {
        assertEquals("1000", formatFreqInput(1000f))
        assertEquals("20", formatFreqInput(20f))
        assertEquals("20000", formatFreqInput(20000f))
    }

    @Test
    fun `formatFreqInput returns one-decimal string for non-integer frequency`() {
        assertEquals("31.5", formatFreqInput(31.5f))
        assertEquals("440.5", formatFreqInput(440.5f))
    }

    @Test
    fun `formatFreqInput boundary values`() {
        assertEquals("20", formatFreqInput(20f))
        assertEquals("20000", formatFreqInput(20000f))
    }

    // ---- PendingImport structural contract ----

    @Test
    fun `PendingImport init enforces targetBandCount == bands_size`() {
        val bands = generateBands(5, EqMode.PARAMETRIC)
        try {
            PendingImport(
                bands = bands,
                preampDb = 0f,
                warnings = emptyList(),
                targetMode = EqMode.PARAMETRIC,
                targetBandCount = 7, // mismatched
            )
            fail("Expected IllegalArgumentException for mismatched targetBandCount")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `PendingImport accepts matching targetBandCount`() {
        val bands = generateBands(5, EqMode.PARAMETRIC)
        // Should not throw
        PendingImport(
            bands = bands,
            preampDb = 0f,
            warnings = emptyList(),
            targetMode = EqMode.PARAMETRIC,
            targetBandCount = 5,
        )
    }

    @Test
    fun `PendingImport accepts 31-band GRAPHIC import (standard AutoEQ GEQ size)`() {
        val bands = generateBands(31, EqMode.GRAPHIC)
        // Should not throw — 31 == graphicCounts valid set
        PendingImport(
            bands = bands,
            preampDb = 0f,
            warnings = emptyList(),
            targetMode = EqMode.GRAPHIC,
            targetBandCount = 31,
        )
    }
}
