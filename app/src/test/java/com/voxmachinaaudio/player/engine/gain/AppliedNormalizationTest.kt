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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.data.loudness.GainSourceCascade
import com.voxmachinaaudio.player.data.loudness.HereticalGainResolver
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.tempered.temperedCreditDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Rite of the Returned Level, L2 / L3 / L5 / I3 / I8: the one statement of the normalization law per sink, by behaviour.
 *
 * TA1: [appliedNormalization] over a grid; DIGITAL with credit 0 against a HAND-WRITTEN oracle of the pre-rite selection law
 *   (`raw = -18 - lufs`; a cut stays; a boost is held at `-truePeak`, or at 0 with no valid peak), bit for bit; cuts unbounded;
 *   the HARDWARE bound `min(range.maxDb, max(0, volume))` for a negative setpoint, a positive wMAX range, a positive user
 *   volume and a null range; the credit rule `max(0, -netLevelDb)`; the limit and returned-level reporting.
 * TA2: a listener's level never changes for a track without BassPrint (identity, credit 0), cuts are never held, and a
 *   quiet track near full volume is held at the Feature Unit's own bound rather than lifting it past unity.
 * TA3: lock L2, L3, L5; invariants I1, I3, I8.
 */
class AppliedNormalizationTest {

    /** The pre-rite law, hand-written from the old KDoc: the oracle the new DIGITAL arm must equal at credit 0. */
    private fun oldGainDb(lufs: Double, truePeakDbtp: Double?): Float {
        val raw = (-18.0 - lufs).toFloat()
        if (raw <= 0f) return raw
        val valid = truePeakDbtp != null && truePeakDbtp.isFinite()
        if (!valid) return 0f
        return minOf(raw.toDouble(), -truePeakDbtp!!).toFloat()
    }

    private val lufsGrid = (0..52).map { -42.0 + it * 0.77 }                     // -42 ... -2, quiet to very loud
    private val peakGrid: List<Double?> =
        (0..24).map { -22.0 + it * 1.1 } + listOf(0.0, 0.4, 3.0, null, Double.NaN, Double.POSITIVE_INFINITY) // incl. TP > 0 and no-peak

    @Test
    fun `DIGITAL with credit 0 equals the old selection gain and linear bit for bit across the grid`() {
        var n = 0
        for (lufs in lufsGrid) for (tp in peakGrid) {
            val sel = GainSourceCascade.select(measuredLufs = lufs, measuredTruePeakDbtp = tp, sessionTags = null)
                as GainSourceCascade.Selection.Measured
            val oldDb = oldGainDb(lufs, tp)
            // the selection's own capped gainDb is unchanged (I8's premise)
            assertEquals("gainDb unchanged lufs=$lufs tp=$tp", oldDb.toRawBits(), sel.gainDb.toRawBits())
            val applied = appliedNormalization(RgSink.DIGITAL, sel.wantDb, 0f, sel.ceilingDb, sel.peakValid, 0f, null)
            assertEquals("DIGITAL applied lufs=$lufs tp=$tp", oldDb.toRawBits(), applied.appliedDb.toRawBits())
            assertEquals(0f, applied.returnedDb, 0f)
            // and the linear the controller derives from it is the old gainLinear, bit for bit
            val gc = GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> })
            gc.setLoudnessLevel(LoudnessLevel(1L, sel.wantDb, 0f, sel.ceilingDb, sel.peakValid, creditable = true)) { 0f }
            assertEquals("linear lufs=$lufs tp=$tp", sel.gainLinear.toRawBits(), gc.loudnessLinear.toRawBits())
            n++
        }
        assertTrue("grid walked: $n", n > 1400)
    }

    @Test
    fun `DIGITAL limit reports NONE for a cut, NO_PEAK without a peak and PEAK_CEILING at the file's peak`() {
        assertEquals(NormalizationLimit.NONE, appliedNormalization(RgSink.DIGITAL, -6f, 0f, 3f, true, 0f, null).limit)
        val noPeak = appliedNormalization(RgSink.DIGITAL, 4f, 0f, 0f, false, 0f, null)
        assertEquals(0f, noPeak.appliedDb, 0f)
        assertEquals(NormalizationLimit.NO_PEAK, noPeak.limit)
        val held = appliedNormalization(RgSink.DIGITAL, 6f, 0f, 2.5f, true, 0f, null)
        assertEquals(2.5f, held.appliedDb, 0f)
        assertEquals(NormalizationLimit.PEAK_CEILING, held.limit)
        val free = appliedNormalization(RgSink.DIGITAL, 2f, 0f, 2.5f, true, 0f, null)
        assertEquals(2f, free.appliedDb, 0f)
        assertEquals(NormalizationLimit.NONE, free.limit)
    }

    @Test
    fun `cuts are unbounded on DIGITAL whatever the ceiling, with and without credit`() {
        assertEquals(-30f, appliedNormalization(RgSink.DIGITAL, -30f, 0f, 0f, false, 0f, null).appliedDb, 0f)
        assertEquals(-30f, appliedNormalization(RgSink.DIGITAL, -30f, 0f, NO_CEILING_DB, true, 0f, null).appliedDb, 0f)
        // want + credit still a cut: unbounded (ceiling 0 does not touch it)
        val r = appliedNormalization(RgSink.DIGITAL, -10f, 4f, 0f, true, 0f, null)
        assertEquals(-6f, r.appliedDb, 0f)
        assertEquals(4f, r.returnedDb, 0f)
        assertEquals(NormalizationLimit.NONE, r.limit)
    }

    @Test
    fun `a credit is returned in full under the ceiling, partly at it, and not at all with no peak`() {
        val full = appliedNormalization(RgSink.DIGITAL, 1f, 1.5f, 6f, true, 0f, null)
        assertEquals(2.5f, full.appliedDb, 1e-6f)
        assertEquals(1.5f, full.returnedDb, 1e-6f)
        val partial = appliedNormalization(RgSink.DIGITAL, 2f, 4f, 3f, true, 0f, null)
        assertEquals(3f, partial.appliedDb, 0f)
        assertEquals("only the part the ceiling allows reached the listener", 1f, partial.returnedDb, 1e-6f)
        assertEquals(NormalizationLimit.PEAK_CEILING, partial.limit)
        val none = appliedNormalization(RgSink.DIGITAL, -3f, 5f, 0f, false, 0f, null)
        assertEquals("no valid peak: the sum is a boost, held at 0", 0f, none.appliedDb, 0f)
        assertEquals("from the want alone (-3) up to the held 0", 3f, none.returnedDb, 1e-6f)
        assertEquals(NormalizationLimit.NO_PEAK, none.limit)
    }

    @Test
    fun `DISABLED applies nothing`() {
        val r = appliedNormalization(RgSink.DISABLED, 5f, 2f, 9f, true, -10f, HvcVolumeRange(-60f, 0f, 1f))
        assertEquals(0f, r.appliedDb, 0f)
        assertEquals(NormalizationLimit.NONE, r.limit)
    }

    // ---- HARDWARE: ceilHw = min(range.maxDb, max(0, volumeDb)); applied = min(total, ceilHw - volumeDb) ----

    private val range0 = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.5f)
    private val rangePositive = HvcVolumeRange(usableMinDb = -60f, maxDb = 12f, resDb = 0.5f)

    @Test
    fun `HARDWARE at a low setpoint grants the whole boost, at a high one only the headroom to unity`() {
        assertEquals(10f, appliedNormalization(RgSink.HARDWARE, 10f, 0f, 0f, false, -30f, range0).appliedDb, 0f)
        val near = appliedNormalization(RgSink.HARDWARE, 10f, 0f, 0f, false, -5f, range0)
        assertEquals("headroom to 0 dB", 5f, near.appliedDb, 0f)
        assertEquals(NormalizationLimit.HARDWARE_BOUND, near.limit)
        val atMax = appliedNormalization(RgSink.HARDWARE, 10f, 0f, 0f, false, 0f, range0)
        assertEquals(0f, atMax.appliedDb, 0f)
        assertEquals("the file's ceiling is not the unit's: a no-peak file is named by the unit's bound on HARDWARE", NormalizationLimit.HARDWARE_BOUND, atMax.limit)
    }

    @Test
    fun `HARDWARE with a positive wMAX range never lifts the unit above unity`() {
        // setpoint -3, range max +12: ceilHw = min(12, max(0,-3)=0) = 0, so a +20 want is held at +3
        val r = appliedNormalization(RgSink.HARDWARE, 20f, 0f, 0f, false, -3f, rangePositive)
        assertEquals(3f, r.appliedDb, 0f)
        assertEquals(NormalizationLimit.HARDWARE_BOUND, r.limit)
    }

    @Test
    fun `HARDWARE never raises a positive user volume, only lowers it`() {
        // setpoint +6 (range max +12): ceilHw = 6, headroom 0: a boost is refused entirely, a cut passes
        val boost = appliedNormalization(RgSink.HARDWARE, 5f, 0f, 0f, false, 6f, rangePositive)
        assertEquals(0f, boost.appliedDb, 0f)
        val cut = appliedNormalization(RgSink.HARDWARE, -4f, 0f, 0f, false, 6f, rangePositive)
        assertEquals(-4f, cut.appliedDb, 0f)
        assertEquals(NormalizationLimit.NONE, cut.limit)
        // a setpoint above the range's own maximum: ceilHw = range.maxDb, so even a unity want is lowered to the maximum
        val above = appliedNormalization(RgSink.HARDWARE, 0f, 0f, 0f, false, 9f, HvcVolumeRange(-60f, 4f, 0.5f))
        assertEquals(-5f, above.appliedDb, 0f)
    }

    @Test
    fun `HARDWARE with a null range carries no bound`() {
        val r = appliedNormalization(RgSink.HARDWARE, 7.5f, 0f, 0f, false, -1f, null)
        assertEquals(7.5f, r.appliedDb, 0f)
        assertEquals(NormalizationLimit.NONE, r.limit)
    }

    @Test
    fun `HARDWARE returned credit is the part the unit allows`() {
        // want 4 + credit 3 = 7 at setpoint -5 (range max 0): allowed 5; without the credit 4 is allowed: 1 dB returned
        val r = appliedNormalization(RgSink.HARDWARE, 4f, 3f, 0f, false, -5f, range0)
        assertEquals(5f, r.appliedDb, 0f)
        assertEquals(1f, r.returnedDb, 1e-6f)
        assertEquals(NormalizationLimit.HARDWARE_BOUND, r.limit)
    }

    @Test
    fun `HARDWARE setpoint plus applied never exceeds the unit's own bound on a grid (I1)`() {
        for (vol in listOf(-59.5f, -30f, -10f, -0.5f, 0f, 3f, 6f, 11f)) for (rng in listOf(range0, rangePositive)) for (want in listOf(-12f, 0f, 2f, 9f, 30f)) {
            val applied = appliedNormalization(RgSink.HARDWARE, want, 0f, 0f, false, vol, rng).appliedDb
            val ceilHw = minOf(rng.maxDb, maxOf(0f, vol))
            assertTrue("never above the want: vol=$vol max=${rng.maxDb} want=$want applied=$applied", applied <= want + 1e-6f)
            // a boost: the commanded value lands at or below the bound; a cut passes (the commanded value is then lower still)
            assertTrue("vol=$vol max=${rng.maxDb} want=$want applied=$applied", vol + applied <= maxOf(ceilHw, vol) + 1e-4f)
        }
    }

    // ---- the credit rule ----

    private fun tempered(net: Double) = TemperedResolution.Tempered(
        liftDb = 6.0, shelfGain = 2.0, boundLinear = 1.0, headroomLinear = 1.0, netLevelDb = net, reachesTarget = true, tiers = emptySet(),
    )

    @Test
    fun `credit is max(0, -netLevelDb) of a running stage only`() {
        assertEquals(4.2f, temperedCreditDb(tempered(-4.2)), 1e-6f)
        assertEquals("a net gain earns nothing (F2: losses only)", 0f, temperedCreditDb(tempered(1.5)), 0f)
        assertEquals(0f, temperedCreditDb(tempered(0.0)), 0f)
        assertEquals("an identity resolution earns nothing", 0f, temperedCreditDb(TemperedResolution.Identity(IdentityReason.NOT_MEASURED)), 0f)
        assertEquals("a failed join (null) earns nothing", 0f, temperedCreditDb(null), 0f)
        assertEquals("a non-finite net earns nothing", 0f, temperedCreditDb(tempered(Double.NaN)), 0f)
        assertEquals(0f, temperedCreditDb(tempered(Double.NEGATIVE_INFINITY)), 0f)
    }

    // ---- I8: the heretical resolver's output is bit-identical (it reads the capped Selection.gainLinear) ----

    @Test
    fun `I8 HereticalGainResolver LOUDNESS output equals the hand-written old law bit for bit`() {
        for (lufs in lufsGrid) for (tp in peakGrid) {
            val out = HereticalGainResolver.resolve(
                normalizationSource = NormalizationSource.LOUDNESS,
                trackGainDb = Float.NaN, trackPeak = Float.NaN, albumGainDb = Float.NaN, albumPeak = Float.NaN,
                isOpus = false, rgEnabled = false, rgMode = ReplayGainMode.TRACK,
                measuredLufs = lufs, measuredTruePeakDbtp = tp,
            )
            val expected = 10.0.pow(oldGainDb(lufs, tp).toDouble() / 20.0).toFloat()
            assertEquals("lufs=$lufs tp=$tp", expected.toRawBits(), out.linear.toRawBits())
        }
    }

    @Test
    fun `I8 a tag-bootstrap selection keeps its capped gainDb (the new fields sit beside it)`() {
        val tags = ReplayGainTags(trackGainDb = 7.0f, albumGainDb = null, trackPeakLinear = 0.5f, albumPeakLinear = null)
        val sel = GainSourceCascade.select(measuredLufs = null, measuredTruePeakDbtp = null, sessionTags = tags)
            as GainSourceCascade.Selection.TagBootstrap
        val ceiling = (-20.0 * kotlin.math.log10(0.5)).toFloat()           // 6.0206 dB: the file's own peak
        assertEquals("the uncapped want", 7.0f, sel.wantDb, 1e-6f)
        assertEquals("gainDb stays the peak-capped value", ceiling, sel.gainDb, 1e-4f)
        assertEquals(ceiling, sel.ceilingDb, 1e-4f)
        assertTrue(sel.peakValid)
        assertFalse(sel is GainSourceCascade.Selection.Measured)
    }

    @Test
    fun `a SafeDuck selection carries no ceiling and a cut`() {
        val sel = GainSourceCascade.select(measuredLufs = null, measuredTruePeakDbtp = null, sessionTags = null)
        assertTrue(sel is GainSourceCascade.Selection.SafeDuck)
        assertEquals(NO_CEILING_DB, sel.ceilingDb, 0f)
        assertEquals(sel.gainDb, sel.wantDb, 0f)
    }
}
