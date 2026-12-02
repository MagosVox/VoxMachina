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

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.gain.appliedNormalization
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalNormalizationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4 (execution doc §5.5a items 7, 8 and 12): the heretical give-back in [HereticalGainResolver].
 *
 * TA1:
 * - G4-I1: at credit 0 (the default, an explicit 0, a negative credit) every LOUDNESS selection arm (Measured with a bounded boost,
 *   Measured with no valid peak, Measured cut, TagBootstrap, SafeDuck) returns `Selection.gainLinear` bit for bit, and a credit on a
 *   non-Measured arm (TagBootstrap, SafeDuck) is ignored the same way;
 * - above 0 on a Measured selection the gain is the DIGITAL applied level of want + credit, hand-figured per case: a boost is held at
 *   `-TP`, no valid peak grants no boost, a cut is unbounded, and `returnedDb` is the part the credit reached (G4-I5: the figure comes
 *   from the same call that formed the gain);
 * - REPLAYGAIN and NONE carry no credit arm.
 *
 * TA2: a listener who turns BassPrint on under heretical playback with Loudness Normalization gets the level the stage cost handed
 * back, never past the file's own peak, and with no credit nothing changes from today.
 * TA3: arch.DSP.1(d); Returned Level L1-L3 mirrored (the ceiling is the file's `-TP` with no margin, no lever, no duck on this lane).
 */
class HereticalGainCreditTest {

    private val nan = Float.NaN

    private data class Case(
        val name: String,
        val lufs: Double?,
        val tpDbtp: Double?,
        val trackGainDb: Float = Float.NaN,
        val trackPeak: Float = Float.NaN,
        val measured: Boolean,
    )

    private val cases = listOf(
        Case("Measured, boost bounded by a valid peak", lufs = -24.0, tpDbtp = -3.0, measured = true),
        Case("Measured, boost with no valid peak", lufs = -24.0, tpDbtp = null, measured = true),
        Case("Measured, boost with a non-finite peak", lufs = -24.0, tpDbtp = Double.NaN, measured = true),
        Case("Measured, a cut", lufs = -10.0, tpDbtp = -1.0, measured = true),
        Case("Measured, exactly at target", lufs = -18.0, tpDbtp = -1.0, measured = true),
        Case("TagBootstrap with a peak", lufs = null, tpDbtp = null, trackGainDb = -4.0f, trackPeak = 0.9f, measured = false),
        Case("TagBootstrap boost with no peak", lufs = null, tpDbtp = null, trackGainDb = 3.0f, trackPeak = nan, measured = false),
        Case("SafeDuck, nothing measured and no tags", lufs = null, tpDbtp = null, measured = false),
    )

    private fun resolve(c: Case, creditDb: Float?, source: NormalizationSource = NormalizationSource.LOUDNESS) =
        if (creditDb == null) {
            HereticalGainResolver.resolve(source, c.trackGainDb, c.trackPeak, nan, nan, false, true, ReplayGainMode.TRACK, c.lufs, c.tpDbtp)
        } else {
            HereticalGainResolver.resolve(source, c.trackGainDb, c.trackPeak, nan, nan, false, true, ReplayGainMode.TRACK, c.lufs, c.tpDbtp, creditDb)
        }

    private fun selection(c: Case) = GainSourceCascade.select(
        measuredLufs = c.lufs,
        measuredTruePeakDbtp = c.tpDbtp,
        sessionTags = ReplayGainTagParser.fromNativeFloats(c.trackGainDb, nan, c.trackPeak, nan),
    )

    /**
     * TA1: G4-I1, every selection arm, at credit 0 in three spellings (the default, 0f, a negative), compared by raw float bits to
     * `Selection.gainLinear`; `active`, `modeLabel`, `source` and `returnedDb` are today's.
     * TA2: nothing changes from today for a track with no credit.
     * TA3: G4-I1, a short-circuit and not a recomputation.
     */
    @Test
    fun `G4-I1 at credit 0 every selection arm is gainLinear bit for bit`() {
        for (c in cases) {
            val sel = selection(c)
            assertEquals("${c.name}: the arm under test", c.measured, sel is GainSourceCascade.Selection.Measured)
            val expectedBits = sel.gainLinear.toRawBits()
            for (credit in listOf<Float?>(null, 0f, -2f)) {
                val r = resolve(c, credit)
                assertEquals("${c.name} @ credit $credit: linear is Selection.gainLinear bit for bit", expectedBits, r.linear.toRawBits())
                assertEquals("${c.name} @ credit $credit: active is linear != 1", sel.gainLinear != 1.0f, r.active)
                assertEquals("${c.name} @ credit $credit: label", if (sel.gainLinear != 1.0f) "Loudness" else null, r.modeLabel)
                assertEquals(HereticalNormalizationSource.LOUDNESS, r.source)
                assertEquals("${c.name} @ credit $credit: no returned level", 0f, r.returnedDb, 0f)
            }
        }
    }

    /** TA1: a credit on a TagBootstrap or SafeDuck selection is ignored (credit rides on a Measured selection alone). */
    @Test
    fun `a credit on a non-Measured selection changes nothing`() {
        for (c in cases.filter { !it.measured }) {
            val expectedBits = selection(c).gainLinear.toRawBits()
            val r = resolve(c, 4f)
            assertEquals("${c.name}: credit 4 dB on a non-Measured arm", expectedBits, r.linear.toRawBits())
            assertEquals(0f, r.returnedDb, 0f)
        }
    }

    private fun lin(db: Float) = Math.pow(10.0, db.toDouble() / 20.0).toFloat()

    /**
     * TA1: hand-figured Measured cases above 0 (target -18 LUFS; ceiling = -TP):
     * - lufs -20 (want +2), TP -12 (ceiling 12), credit 3: total 5, under the ceiling, applied 5, returned 3;
     * - lufs -24 (want +6), TP -3 (ceiling 3), credit 2: total 8 held at 3, and the dry want 6 is held at 3 too, so returned 0;
     * - lufs -22 (want +4), TP -6 (ceiling 6), credit 5: total 9 held at 6; the dry want 4 stands, so returned 2;
     * - lufs -10 (want -8), credit 3: total -5, a cut, unbounded, returned 3;
     * - lufs -16 (want -2), TP -10, credit 3: total +1, a boost under its ceiling 10, applied 1, returned 3;
     * - lufs -20 (want +2), no valid peak, credit 3: no boost granted: applied 0 (unity), returned 0, and the gain is inactive.
     * TA2: the credit is given back to the loudness the listener hears, up to the file's own peak and no further.
     * TA3: L1-L3 mirrored; G4-I5: `returnedDb` is read from the call that formed the gain.
     */
    @Test
    fun `above 0 a Measured selection is the DIGITAL applied level of want plus credit`() {
        data class H(val lufs: Double, val tp: Double?, val credit: Float, val appliedDb: Float, val returnedDb: Float)
        val table = listOf(
            H(-20.0, -12.0, 3f, 5f, 3f),
            H(-24.0, -3.0, 2f, 3f, 0f),
            H(-22.0, -6.0, 5f, 6f, 2f),
            H(-10.0, -1.0, 3f, -5f, 3f),
            H(-16.0, -10.0, 3f, 1f, 3f),
            H(-20.0, null, 3f, 0f, 0f),
        )
        for (h in table) {
            val c = Case("h", h.lufs, h.tp, measured = true)
            val r = resolve(c, h.credit)
            assertEquals("lufs ${h.lufs} tp ${h.tp} credit ${h.credit}: gain is 10^(applied/20)", lin(h.appliedDb).toRawBits(), r.linear.toRawBits())
            assertEquals("lufs ${h.lufs} tp ${h.tp} credit ${h.credit}: returned level", h.returnedDb, r.returnedDb, 1e-5f)
            assertEquals(lin(h.appliedDb) != 1.0f, r.active)
            assertEquals(HereticalNormalizationSource.LOUDNESS, r.source)
            // G4-I5: the same call, read independently through the display mirror.
            val sel = selection(c) as GainSourceCascade.Selection.Measured
            val applied = appliedNormalization(RgSink.DIGITAL, sel.wantDb, h.credit, sel.ceilingDb, sel.peakValid, 0f, null)
            assertEquals(applied.appliedDb, h.appliedDb, 1e-5f)
            assertEquals(applied.returnedDb, r.returnedDb, 0f)
        }
    }

    /**
     * TA1: no output above the file's ceiling: with a credit far above any room, a valid-peak boost lands exactly on `-TP`
     * (gain 10^(-TP/20), so gain x peak = 1) and never past it; with no valid peak the boost is refused outright.
     * TA2: the file never clips from the give-back. TA3: G4-I4's gain-side half (L3 mirrored).
     */
    @Test
    fun `a boost never passes the file's own peak whatever the credit`() {
        for (tp in listOf(-0.5, -1.0, -3.0, -9.0)) {
            val r = resolve(Case("c", -30.0, tp, measured = true), 20f)
            assertEquals("tp $tp: the boost is held at -TP", lin((-tp).toFloat()).toRawBits(), r.linear.toRawBits())
            assertTrue(r.linear * Math.pow(10.0, tp / 20.0) <= 1.0000001)
        }
        val none = resolve(Case("c", -30.0, null, measured = true), 20f)
        assertEquals("no valid peak: no boost", 1.0f, none.linear, 0f)
        assertFalse(none.active)
    }

    /** TA1: REPLAYGAIN and NONE have no credit arm (Penitent forces REPLAYGAIN: its credit is 0, structurally). */
    @Test
    fun `REPLAYGAIN and NONE ignore the credit`() {
        val c = Case("tags", lufs = -20.0, tpDbtp = -3.0, trackGainDb = -6.0f, trackPeak = 0.9f, measured = true)
        for (source in listOf(NormalizationSource.REPLAYGAIN, NormalizationSource.NONE)) {
            val without = resolve(c, null, source)
            val with = resolve(c, 6f, source)
            assertEquals(without.linear.toRawBits(), with.linear.toRawBits())
            assertEquals(without.active, with.active)
            assertEquals(0f, with.returnedDb, 0f)
        }
        assertNull(resolve(c, 6f, NormalizationSource.NONE).modeLabel)
    }
}
