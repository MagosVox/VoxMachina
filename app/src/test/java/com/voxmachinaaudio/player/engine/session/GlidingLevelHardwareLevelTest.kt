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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.session.GlidingSeam.R0
import com.voxmachinaaudio.player.engine.session.GlidingSeam.R6
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

/**
 * Rite of the Gliding Level, G4 step 1 ("The levels") and L4': under HARDWARE the levels gA, gB (and U = max) are formed exactly as the dispatch
 * forms its total (`PlaybackService.kt:6574-6578`): the quantized arm of the one level function. The test compares RATIOS of two levels (the mix's law
 * only ever uses gA / gB), against the ratio of the two dispatch TOTALS, each total worked by hand from `HvcRangeClamp`'s documented law:
 *   zero offset: nearest snap, no ceiling; non-zero offset (even one the ceiling bounds to zero): offset bounded by min(range.max, max(0, setpoint)) - setpoint,
 *   total clamped to [usableMin, ceiling] and snapped to the 0.5 dB grid anchored at usableMin = -60 (rounded DOWN where the nearest grid point is above the ceiling).
 * Each hand total is also cross-checked against the seam's own transcription of the dispatch (`GlidingSeam.dispatchTotalDb`), so a slip in the hand
 * arithmetic cannot pass quietly. Attestation standard: `Doctrine/test_attestation_charter.md`. Governing: `Doctrine/architecture.md` arch.DSP.1 (the
 * DAC's total is quantized and bounded at the dispatch), Heard Level L1'' / L4'.
 */
class GlidingLevelHardwareLevelTest {

    private data class Row(
        val name: String, val setpoint: Float, val range: HvcVolumeRange?, val offA: Float, val offB: Float,
        val totalA: Float, val totalB: Float,
    )

    /** The rows, hand-figured. totalX is the dispatch's landed total in dB. */
    private val rows = listOf(
        // sp -40 on the grid: A zero (nearest snap of -40 = -40); B +6: raw -34, ceiling min(0, max(0,-40)) = 0, room 40, grid (26/0.5 = 52 steps) = -34.
        Row("zero offset against +6 on the grid", -40f, R0, 0f, 6f, -40f, -34f),
        // sp -40.2 off the grid: A zero: nearest snap, (19.8/0.5 = 39.6 -> 40) = -40.0. B +6: raw -34.2, (25.8/0.5 = 51.6 -> 52) = -34.0.
        // The ratio is -6.0 dB; a level formed from the unsnapped offset (B's landed offset 6.2 against A's 0) would read -6.2.
        Row("zero offset against +6 off the grid", -40.2f, R0, 0f, 6f, -40f, -34f),
        // sp -3: A +6 bounded to min(6, 0 - (-3)) = 3, raw 0, total 0. B +2 (not bounded, room 3): raw -1.0, (59/0.5 = 118 steps) = -1.0.
        Row("ceiling engaged against a plain offset", -3f, R0, 6f, 2f, 0f, -1f),
        // (the function's own branch, a RAW offset; the controller bounds first, see the reachable-path test below)
        // sp +2.3 on (-60, +6, 0.5): A zero: nearest snap (62.3/0.5 = 124.6 -> 125) = +2.5, no ceiling. B +3: ceiling min(6, max(0, 2.3)) = 2.3, bounded
        // min(3, 2.3 - 2.3 = 0) = 0 -> the offset is non-zero so it takes the ceiling branch: upper 2.3, (62.3/0.5 = 124.6 -> 125) = 2.5 > 2.3, round DOWN to 124 = +2.0.
        Row("a setpoint off the grid, B bounded to zero by the ceiling", 2.3f, R6, 0f, 3f, 2.5f, 2.0f),
        // No range: the fallback clamp [-60, 0] with no ceiling and no grid. sp -40: A +6 = -34; B +30 = -10.
        Row("null range, inside the fallback", -40f, null, 6f, 30f, -34f, -10f),
        // Null range, B +50: raw +10 is clamped to 0.
        Row("null range, clamped at the fallback's top", -40f, null, 6f, 50f, -34f, 0f),
        // sp -40: A -6 = -46 (28 steps), B +6 = -34.
        Row("a quieter offset against a louder one", -40f, R0, -6f, 6f, -46f, -34f),
        // sp -58: A -6: raw -64 clamps to the usable minimum -60. B zero: nearest snap of -58 = -58 (4 steps).
        Row("the range floor against a zero offset", -58f, R0, -6f, 0f, -60f, -58f),
    )

    /**
     * TA1 (what tested): For each hand row, the dispatch's two totals (hand-figured and cross-checked against the seam's transcription) and the ratio of the
     *   two levels the one level function gives for the same offsets, setpoint and range: gA / gB == 10^((totalA - totalB) / 20) to a relative 1e-4. Rows: zero
     *   against +6 on the grid (-6 dB); the same off the grid, sp -40.2 (-6.0 dB, NOT -6.2); the ceiling engaged against a plain offset (+1 dB); the setpoint +2.3 off
     *   the 0.5 grid with B's offset bounded to zero by the ceiling (+0.5 dB: A's nearest snap +2.5 against B's floor snap +2.0); a null range, inside the
     *   fallback (-24 dB) and past it (-34 dB); a quieter offset against a louder (-12 dB); the range floor (-2 dB).
     * TA2 (user-observable): On a DAC with its own volume, the mix glides by exactly the step the DAC will make at the edge, to the DAC's own grid and ceiling:
     *   there is no leftover step at the end of the crossfade and no overshoot where the DAC cannot go.
     * TA3 (semantics): Lock G4 step 1, "gA, gB and U ... formed exactly as the dispatch forms its total"; Conductus v7 P2-4 (a non-zero offset, even one the
     *   ceiling bounds to zero, takes the ceiling and the floor snap; a zero offset takes the nearest snap). Fails if the level is formed from the unquantized offset,
     *   from `landedNormalizationDb` (which returns a zero offset unchanged) or with the zero test taken after the bound.
     */
    @Test
    fun `the HARDWARE levels ratio is the ratio of the dispatch landed totals, row by row`() {
        for (r in rows) {
            assertEquals("${r.name}: hand total A against the dispatch's law", r.totalA, GlidingSeam.dispatchTotalDb(r.setpoint, r.offA, r.range), 1e-4f)
            assertEquals("${r.name}: hand total B against the dispatch's law", r.totalB, GlidingSeam.dispatchTotalDb(r.setpoint, r.offB, r.range), 1e-4f)
            val gA = GlidingSeam.hardwareLevel(r.offA, r.setpoint, r.range).toDouble()
            val gB = GlidingSeam.hardwareLevel(r.offB, r.setpoint, r.range).toDouble()
            val want = 10.0.pow((r.totalA - r.totalB) / 20.0)
            assertTrue("${r.name}: gA / gB ${gA / gB} against hand $want", abs(gA / gB - want) <= want * 1e-4)
        }
    }

    /**
     * TA1 (what tested): The off-grid discriminator on its own: sp -40.2 on (-60, 0, 0.5), A at offset 0 and B at +6: the totals are -40.0 and -34.0, so gA / gB is
     *   10^(-6/20) = 0.50119, and it is NOT 10^(-6.2/20) = 0.48977 (what the unsnapped offsets would give: B's landed offset 6.2 against A's 0). The two differ by 2.3%.
     * TA2 (user-observable): With the volume knob between two DAC steps, the glide does not leave a 0.2 dB step at the crossfade's end when the DAC changes.
     * TA3 (semantics): Lock G4 step 1 and Conductus v7 P2-4 (a zero offset takes the nearest snap). Fails if the level reads the offset instead of the dispatch total.
     */
    @Test
    fun `an off-grid setpoint reads the snapped totals, not the raw offsets`() {
        val ratio = GlidingSeam.hardwareLevel(0f, -40.2f, R0).toDouble() / GlidingSeam.hardwareLevel(6f, -40.2f, R0).toDouble()
        assertEquals(10.0.pow(-6.0 / 20.0), ratio, 5e-5)
        assertNotEquals("not the unsnapped ratio", 10.0.pow(-6.2 / 20.0), ratio, 5e-3)
    }

    /**
     * TA1 (what tested): The level function's own branch, driven with a RAW non-zero offset. Setpoint +2.3 on (-60, +6, 0.5): a raw offset +3 takes the ceiling branch (total +2.0, rounded
     *   down), a zero offset the nearest snap (+2.5), so gA(zero) / gB(+3) = 10^(0.5/20) = 1.0593. This is the function's contract for an offset handed to it unbounded. It is NOT the path
     *   the dispatch or the controller feed it: `appliedOf` bounds the heard offset BEFORE the dispatch's zero test (see the next test), so a track the ceiling bounds to zero arrives here as zero.
     * TA2 (user-observable): None directly: this row guards the function's two branches against each other; the listener-visible case is the next test.
     * TA3 (semantics; DECLARED NARROWER than the lock row "A non-zero offset bounded to zero by the ceiling taking the ceiling branch", which is unreachable as written: Juris P1-2):
     *   Heard Level L2 (Returned Level). Fails if the function's non-zero branch loses the ceiling or its floor snap.
     */
    @Test
    fun `a raw non-zero offset takes the ceiling branch in the level function`() {
        val ratio = GlidingSeam.hardwareLevel(0f, 2.3f, R6).toDouble() / GlidingSeam.hardwareLevel(3f, 2.3f, R6).toDouble()
        assertEquals(10.0.pow(0.5 / 20.0), ratio, 1e-4)
        assertTrue("not unity: the branches differ", abs(ratio - 1.0) > 1e-2)
    }

    /**
     * TA1 (what tested): The reachable path, through a REAL controller (HARDWARE, ReplayGain, setpoint +2.3 on (-60, +6, 0.5)). Track A at +0 dB and track B at +3 dB. For B the resolver
     *   bounds the heard offset first: ceiling min(6, max(0, 2.3)) = 2.3, room 2.3 - 2.3 = 0, so min(3, 0) = 0 (hand-figure, as `HeardLevelWindowTest` pins +2 on a +6 DAC). The dispatch's zero test
     *   then sees ZERO for both tracks: both take the nearest snap, (62.3 / 0.5 = 124.6 -> 125) = +2.5, a landed offset 2.5 - 2.3 = 0.2 dB each. So `passageLevelLinear(R6)` is the same for both
     *   tracks and the ratio is exactly 1.0 (the DAC is not stepped between them, and the mix does not glide).
     * TA2 (user-observable): Two tracks whose offsets the DAC's own ceiling both flattens to nothing never glide against a DAC step that will not happen.
     * TA3 (semantics): Lock G4 step 1 as the code realizes it (Juris P1-2: the lock's "even one the ceiling bounds to zero takes the ceiling" reads the offset before `appliedOf`'s bound, which the
     *   code never does; the Regent's cure keeps the code). Fails if the level reads the unbounded offset, which would give 10^(0.5/20) here.
     */
    @Test
    fun `an offset the ceiling bounds to zero reaches the dispatch as zero, so the ratio through the controller is one`() {
        val q = PassageEdgeQueue()
        val gc = GlidingSeam.controller(q, setpointDb = 2.3f)
        GlidingSeam.live(gc, 0.0)
        val a = gc.passageLevelLinear(R6)
        GlidingSeam.live(gc, 3.0)
        val b = gc.passageLevelLinear(R6)
        assertEquals("the resolver bounds B to zero", 0f, gc.heardHardwareNormalizationDb(2.3f, R6), 1e-5f)
        assertEquals("ratio 1.0", 1.0, a.toDouble() / b.toDouble(), 1e-6)
        assertEquals("both land +0.2 dB: lin(0.2)", GlidingSeam.lin(0.2), a, 1e-4f)
    }

    /**
     * TA1 (what tested): The dispatch keeps the four statements the levels are formed from, verbatim and in order (`PlaybackService`, the Returned Level's block):
     *   `boundNormalization` from `rgOffsetDb != 0f` (the heard offset before bounding), the ceiling, the bounded offset, `clampAndSnap`. And the offset is read from
     *   the engine's heard path, `engine.heardNormalizationGainDbForHvc(db, range)`.
     * TA2 (user-observable): The DAC lands where the mix expected: a changed total on one side would be a step at every crossfade's edge.
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves presence and order, not behaviour): Lock G4 step 1, "formed exactly as the dispatch forms its total
     *   (`:6575-6578`)". Fails if the dispatch's total is changed without the level function following.
     */
    @Test
    fun `the dispatch total keeps the four statements the levels are formed from`() {
        val svc = GlidingSeam.flat(GlidingSeam.source("service/PlaybackService.kt"))
        var at = 0
        for (t in GlidingSeam.Tokens.DISPATCH_TOTAL) at = GlidingSeam.idx(svc, t, at) + t.length
        GlidingSeam.idx(svc, GlidingSeam.Tokens.DISPATCH_READ)
    }
}
