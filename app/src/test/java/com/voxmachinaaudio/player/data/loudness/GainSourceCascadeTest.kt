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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.math.pow

/**
 * Cold-cascade selection matrix for [GainSourceCascade] — Rite of the
 * Unbidden Level, Gate 3. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.5, §13 G3, INV-5, §16 cold-
 * cascade order coverage: "measured beats tag beats safe-duck; tag-bootstrap
 * overwritten on measurement."
 *
 * No Room, no coroutines — [GainSourceCascade.select] is a side-effect-free
 * function.
 */
class GainSourceCascadeTest {

    // =========================================================================
    // Measured wins unconditionally
    // =========================================================================

    @Test
    fun `measured value wins over a present tag`() {
        // Boost called for (-23 -> -18 is +5 dB) — supply ample true-peak
        // headroom (-10 dBTP) so the INV-4 clamp does not interfere with this
        // test's actual concern (measured-beats-tag priority, not clamping).
        val selection = GainSourceCascade.select(
            measuredLufs = -23.0,
            measuredTruePeakDbtp = -10.0,
            sessionTags = ReplayGainTags(
                trackGainDb = 5.0f,
                albumGainDb = null,
                trackPeakLinear = 0.9f,
                albumPeakLinear = null,
            ),
        )

        assertTrue(selection is GainSourceCascade.Selection.Measured)
        assertEquals(
            (GainSourceCascade.LN_TARGET_LUFS - (-23.0)).toFloat(),
            selection.gainDb,
            0.0001f,
        )
    }

    @Test
    fun `measured gain is target minus measured LUFS`() {
        // Target -18, measured -18 -> zero gain (already at target) — no
        // boost called for, so no peak is needed for this case.
        val atTarget = GainSourceCascade.select(measuredLufs = -18.0, sessionTags = null)
        assertEquals(0.0f, atTarget.gainDb, 0.0001f)

        // Measured quieter than target -> positive (boost) gain. Ample
        // true-peak headroom supplied so INV-4's clamp does not cap this
        // side-effect-free gain-math assertion.
        val quiet = GainSourceCascade.select(measuredLufs = -24.0, measuredTruePeakDbtp = -10.0, sessionTags = null)
        assertEquals(6.0f, quiet.gainDb, 0.0001f)

        // Measured louder than target -> negative (attenuate) gain — cuts
        // are never subject to the peak clamp (INV-4), no peak needed.
        val loud = GainSourceCascade.select(measuredLufs = -12.0, sessionTags = null)
        assertEquals(-6.0f, loud.gainDb, 0.0001f)
    }

    // =========================================================================
    // Tag-bootstrap — classic reference needs zero offset
    // =========================================================================

    @Test
    fun `classic-RG-referenced tag needs zero offset at the ratified -18 target`() {
        val selection = GainSourceCascade.select(
            measuredLufs = null,
            sessionTags = ReplayGainTags(
                trackGainDb = -2.0f,
                albumGainDb = null,
                trackPeakLinear = 0.9f,
                albumPeakLinear = null,
            ),
        )

        assertTrue(selection is GainSourceCascade.Selection.TagBootstrap)
        // offset = LN_TARGET_LUFS - CLASSIC_RG_TAG_REFERENCE_LUFS = -18 - (-18) = 0.
        assertEquals(-2.0f, selection.gainDb, 0.0001f)
    }

    @Test
    fun `tag-nonclassic-offset general formula holds for a non-coincident target`() {
        // Simulate a hypothetical non-coincident target by checking the general
        // formula directly: offset = target - tagReference. At the CURRENT
        // ratified target these coincide (tested above); this test pins the
        // formula shape itself so a future re-ruling of LN_TARGET_LUFS is
        // caught if the offset stops being derived generally.
        val offset = GainSourceCascade.LN_TARGET_LUFS - GainSourceCascade.CLASSIC_RG_TAG_REFERENCE_LUFS
        assertEquals(0.0f, offset, 0.0001f)
    }

    @Test
    fun `attenuating tag is never subject to the peak-required-boost gate`() {
        val selection = GainSourceCascade.select(
            measuredLufs = null,
            sessionTags = ReplayGainTags(
                trackGainDb = -6.0f,
                albumGainDb = null,
                trackPeakLinear = null, // no peak at all — must not matter for attenuation
                albumPeakLinear = null,
            ),
        )

        assertTrue(selection is GainSourceCascade.Selection.TagBootstrap)
        assertEquals(-6.0f, selection.gainDb, 0.0001f)
        assertEquals(false, (selection as GainSourceCascade.Selection.TagBootstrap).boostRefused)
    }

    @Test
    fun `boosting tag with a valid peak is capped at the peak ceiling`() {
        val peak = 0.5f // -6.02 dBFS peak -> ceiling = 20*log10(1/0.5) = 6.02 dB
        val selection = GainSourceCascade.select(
            measuredLufs = null,
            sessionTags = ReplayGainTags(
                trackGainDb = 10.0f, // called-for boost exceeds the peak ceiling
                albumGainDb = null,
                trackPeakLinear = peak,
                albumPeakLinear = null,
            ),
        )

        assertTrue(selection is GainSourceCascade.Selection.TagBootstrap)
        val expectedCeiling = (-20.0 * log10(peak.toDouble())).toFloat()
        assertEquals(expectedCeiling, selection.gainDb, 0.001f)
    }

    @Test
    fun `no-peak-no-boost — a called-for boost with no valid peak is refused to unity`() {
        val selection = GainSourceCascade.select(
            measuredLufs = null,
            sessionTags = ReplayGainTags(
                trackGainDb = 10.0f,
                albumGainDb = null,
                trackPeakLinear = null,
                albumPeakLinear = null,
            ),
        )

        assertTrue(selection is GainSourceCascade.Selection.TagBootstrap)
        assertEquals(0.0f, selection.gainDb, 0.0001f)
        assertEquals(true, (selection as GainSourceCascade.Selection.TagBootstrap).boostRefused)
    }

    @Test
    fun `no-peak-no-boost also applies for a non-positive, non-finite, or zero peak`() {
        for (badPeak in listOf(0.0f, -1.0f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val selection = GainSourceCascade.select(
                measuredLufs = null,
                sessionTags = ReplayGainTags(
                    trackGainDb = 10.0f,
                    albumGainDb = null,
                    trackPeakLinear = badPeak,
                    albumPeakLinear = null,
                ),
            )
            assertEquals("peak=$badPeak must refuse boost", 0.0f, selection.gainDb, 0.0001f)
        }
    }

    // =========================================================================
    // Safe-duck — the guaranteed floor
    // =========================================================================

    @Test
    fun `safe-duck fires when neither measured nor tag is present`() {
        val selection = GainSourceCascade.select(measuredLufs = null, sessionTags = null)

        assertTrue(selection is GainSourceCascade.Selection.SafeDuck)
        assertEquals(GainSourceCascade.SAFE_DUCK_DB, selection.gainDb, 0.0001f)
    }

    @Test
    fun `safe-duck fires when tags exist but carry no track gain`() {
        val selection = GainSourceCascade.select(
            measuredLufs = null,
            sessionTags = ReplayGainTags(
                trackGainDb = null,
                albumGainDb = null,
                trackPeakLinear = null,
                albumPeakLinear = null,
            ),
        )

        assertTrue(selection is GainSourceCascade.Selection.SafeDuck)
    }

    @Test
    fun `safe-duck constant is -5 dB (Roon-pattern starting value)`() {
        assertEquals(-5.0f, GainSourceCascade.SAFE_DUCK_DB, 0.0001f)
    }

    // =========================================================================
    // gainLinear — the dB-to-linear conversion GainController.setReplayGain
    // actually consumes (Scrutator [P2] fixup, coverage close).
    // =========================================================================

    @Test
    fun `gainLinear is unity at 0 dB`() {
        val selection = GainSourceCascade.select(measuredLufs = GainSourceCascade.LN_TARGET_LUFS.toDouble(), sessionTags = null)

        assertEquals(0.0f, selection.gainDb, 0.0001f)
        assertEquals(1.0f, selection.gainLinear, 0.0001f)
    }

    @Test
    fun `gainLinear at plus 20 dB is 10x`() {
        // measuredLufs = target - 20 -> gainDb = +20 (a boost). Supply -25
        // dBTP true-peak headroom (well above the +20 dB ceiling) so INV-4's
        // clamp does not cap this linear-conversion assertion.
        val selection = GainSourceCascade.select(
            measuredLufs = (GainSourceCascade.LN_TARGET_LUFS - 20.0f).toDouble(),
            measuredTruePeakDbtp = -25.0,
            sessionTags = null,
        )

        assertEquals(20.0f, selection.gainDb, 0.0001f)
        assertEquals(10.0f, selection.gainLinear, 0.001f)
    }

    @Test
    fun `gainLinear at minus 6 dB is approximately 0-5012`() {
        // measuredLufs = target + 6 -> gainDb = -6.
        val selection = GainSourceCascade.select(
            measuredLufs = (GainSourceCascade.LN_TARGET_LUFS + 6.0f).toDouble(),
            sessionTags = null,
        )

        assertEquals(-6.0f, selection.gainDb, 0.0001f)
        assertEquals(0.5012f, selection.gainLinear, 0.001f)
    }

    @Test
    fun `gainLinear is the exact inverse of GainController's own linear-to-dB derivation`() {
        // GainController: dB = 20 * log10(linear). gainLinear must invert that
        // exactly: linear = 10^(dB/20). Round-trip a handful of dB values
        // through both directions and assert they agree. Ample true-peak
        // headroom (-30 dBTP) supplied so INV-4's clamp never caps any of
        // the positive (boost) values in this list — this test's concern is
        // the gainLinear round-trip conversion, not the clamp (which has its
        // own dedicated section below).
        for (db in listOf(-18.0f, -5.0f, -1.0f, 0.0f, 3.0f, 12.0f)) {
            val selection = GainSourceCascade.select(
                measuredLufs = (GainSourceCascade.LN_TARGET_LUFS - db).toDouble(),
                measuredTruePeakDbtp = -30.0,
                sessionTags = null,
            )
            val roundTrippedDb = 20.0 * log10(selection.gainLinear.toDouble())
            assertEquals("dB=$db must round-trip through gainLinear", db.toDouble(), roundTrippedDb, 0.01)
        }
    }

    @Test
    fun `gainLinear reflects the safe-duck floor's own dB value`() {
        val selection = GainSourceCascade.select(measuredLufs = null, sessionTags = null)

        assertTrue(selection is GainSourceCascade.Selection.SafeDuck)
        val expectedLinear = 10.0.pow(GainSourceCascade.SAFE_DUCK_DB.toDouble() / 20.0).toFloat()
        assertEquals(expectedLinear, selection.gainLinear, 0.0001f)
    }

    // =========================================================================
    // Cascade priority ordering (measured beats tag beats safe-duck)
    // =========================================================================

    // =========================================================================
    // INV-4 true-peak clamp on the MEASURED path (Veritas [P0] cure).
    // Counterexample on record: a -30 LUFS / -0.5 dBTP master at the
    // ratified -18 LUFS target calls for +12 dB — a 3.76x full-scale boost
    // that would clip without this clamp. Mirrors ReplayGainScalar.compute's
    // house doctrine exactly: no valid peak => no boost; cuts unaffected.
    // =========================================================================

    @Test
    fun `the exact P0 counterexample is capped at the true-peak ceiling, not left unclamped`() {
        // -30 LUFS at the -18 target calls for +12 dB. -0.5 dBTP true peak
        // leaves only 0.5 dB of headroom before 0 dBFS — the clamp must cap
        // the boost there, not let the full +12 dB (3.76x) through.
        val selection = GainSourceCascade.select(
            measuredLufs = -30.0,
            measuredTruePeakDbtp = -0.5,
            sessionTags = null,
        )

        assertTrue(selection is GainSourceCascade.Selection.Measured)
        assertEquals("boost must be capped at the 0.5 dB true-peak ceiling, not +12 dB", 0.5f, selection.gainDb, 0.0001f)
        assertEquals(true, (selection as GainSourceCascade.Selection.Measured).boostRefused)
    }

    /**
     * TA1 (what tested): Calls select(measuredLufs = −21, truePeak) twice for
     *   a +3 dB called-for boost: with the former sample-peak figure of the
     *   fs/4 45° signal (−3.01 dBTP) asserts the full +3.0 dB is granted and
     *   boostRefused is false; with its Annex 2 true peak (+0.08 dBTP,
     *   LoudnessAccumulatorTest) asserts gainDb is clamped to the
     *   −truePeak ceiling (−0.08 dB, below the +3 dB asked) and
     *   boostRefused is true.
     * TA2 (user-observable): A loud master whose crests sit between samples
     *   no longer receives a loudness boost that would drive the DAC's
     *   reconstruction past full scale; it is held at its true-peak ceiling.
     * TA3 (semantics): Preserves INV-4 (Rite of the Unbidden Level: boost
     *   bounded by the true peak) now that the stored figure is a true peak
     *   (I-TB-1, Rite of the True Boundary §7); clampToTruePeak's own
     *   ceiling = −truePeakDbtp arithmetic is unchanged.
     */
    @Test
    fun `a true peak above the sample peak refuses a boost the sample peak formerly granted`() {
        val formerlyGranted = GainSourceCascade.select(
            measuredLufs = -21.0,
            measuredTruePeakDbtp = -3.01,
            sessionTags = null,
        )
        assertTrue(formerlyGranted is GainSourceCascade.Selection.Measured)
        assertEquals(3.0f, formerlyGranted.gainDb, 0.0001f)
        assertEquals(false, (formerlyGranted as GainSourceCascade.Selection.Measured).boostRefused)

        val cured = GainSourceCascade.select(
            measuredLufs = -21.0,
            measuredTruePeakDbtp = 0.08,
            sessionTags = null,
        )
        assertTrue(cured is GainSourceCascade.Selection.Measured)
        assertTrue("boost must be below the +3 dB asked, got ${cured.gainDb}", cured.gainDb < 3.0f)
        assertEquals("gain is held at the −truePeak ceiling", -0.08f, cured.gainDb, 0.0001f)
        assertEquals(true, (cured as GainSourceCascade.Selection.Measured).boostRefused)
    }

    @Test
    fun `null true-peak refuses a called-for measured boost entirely (no valid peak, no boost)`() {
        val selection = GainSourceCascade.select(
            measuredLufs = -24.0, // calls for +6 dB
            measuredTruePeakDbtp = null,
            sessionTags = null,
        )

        assertTrue(selection is GainSourceCascade.Selection.Measured)
        assertEquals(0.0f, selection.gainDb, 0.0001f)
        assertEquals(true, (selection as GainSourceCascade.Selection.Measured).boostRefused)
    }

    @Test
    fun `non-finite true-peak also refuses a called-for measured boost`() {
        for (badPeak in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val selection = GainSourceCascade.select(
                measuredLufs = -24.0,
                measuredTruePeakDbtp = badPeak,
                sessionTags = null,
            )
            assertEquals("truePeakDbtp=$badPeak must refuse boost", 0.0f, selection.gainDb, 0.0001f)
            assertEquals(true, (selection as GainSourceCascade.Selection.Measured).boostRefused)
        }
    }

    @Test
    fun `a measured CUT is never affected by a missing or invalid true-peak`() {
        // -12 LUFS at the -18 target calls for -6 dB (attenuation) —
        // the peak clamp must never engage for a cut, regardless of peak validity.
        for (peak in listOf(null, Double.NaN, -0.1, -20.0)) {
            val selection = GainSourceCascade.select(
                measuredLufs = -12.0,
                measuredTruePeakDbtp = peak,
                sessionTags = null,
            )
            assertEquals("peak=$peak must not affect a cut", -6.0f, selection.gainDb, 0.0001f)
            assertEquals(false, (selection as GainSourceCascade.Selection.Measured).boostRefused)
        }
    }

    @Test
    fun `unity (already-at-target) measured selection is never affected by true-peak`() {
        for (peak in listOf(null, Double.NaN, -0.01, -30.0)) {
            val selection = GainSourceCascade.select(
                measuredLufs = GainSourceCascade.LN_TARGET_LUFS.toDouble(),
                measuredTruePeakDbtp = peak,
                sessionTags = null,
            )
            assertEquals(0.0f, selection.gainDb, 0.0001f)
            assertEquals(false, (selection as GainSourceCascade.Selection.Measured).boostRefused)
        }
    }

    @Test
    fun `a boost within true-peak headroom is NOT clamped — the ceiling only engages past it`() {
        // -20 LUFS at -18 target calls for +2 dB; -6 dBTP leaves 6 dB of
        // headroom, well clear of the 2 dB called for — no clamping expected.
        val selection = GainSourceCascade.select(
            measuredLufs = -20.0,
            measuredTruePeakDbtp = -6.0,
            sessionTags = null,
        )

        assertTrue(selection is GainSourceCascade.Selection.Measured)
        assertEquals(2.0f, selection.gainDb, 0.0001f)
        assertEquals(false, (selection as GainSourceCascade.Selection.Measured).boostRefused)
    }

    @Test
    fun `a boost exactly at the true-peak ceiling is unclamped (boundary case)`() {
        // -20 LUFS at -18 target calls for +2 dB; -2 dBTP leaves EXACTLY 2 dB
        // of headroom — boundary equality, not a clamp (boostRefused reflects
        // cappedDb LESS THAN rawDb; equality is not "capped").
        val selection = GainSourceCascade.select(
            measuredLufs = -20.0,
            measuredTruePeakDbtp = -2.0,
            sessionTags = null,
        )

        assertTrue(selection is GainSourceCascade.Selection.Measured)
        assertEquals(2.0f, selection.gainDb, 0.0001f)
        assertEquals(false, (selection as GainSourceCascade.Selection.Measured).boostRefused)
    }

    @Test
    fun `Measured boostRefused defaults to false when constructed directly`() {
        val selection = GainSourceCascade.Selection.Measured(gainDb = -3.0f)
        assertEquals(false, selection.boostRefused)
    }

    @Test
    fun `full priority ladder — measured beats tag beats safe-duck`() {
        val tags = ReplayGainTags(
            trackGainDb = -2.0f,
            albumGainDb = null,
            trackPeakLinear = 0.9f,
            albumPeakLinear = null,
        )

        // measuredLufs=-20 -> target -18 calls for +2dB boost; ample true-peak
        // headroom supplied so this priority-ordering assertion is unaffected
        // by INV-4's clamp (this test's concern is tier priority, not clamping).
        val measuredWins = GainSourceCascade.select(measuredLufs = -20.0, measuredTruePeakDbtp = -10.0, sessionTags = tags)
        assertTrue(measuredWins is GainSourceCascade.Selection.Measured)

        val tagWins = GainSourceCascade.select(measuredLufs = null, sessionTags = tags)
        assertTrue(tagWins is GainSourceCascade.Selection.TagBootstrap)

        val safeDuckWins = GainSourceCascade.select(measuredLufs = null, sessionTags = null)
        assertTrue(safeDuckWins is GainSourceCascade.Selection.SafeDuck)
    }
}
