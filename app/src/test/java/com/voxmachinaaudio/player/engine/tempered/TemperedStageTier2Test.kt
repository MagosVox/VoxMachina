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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.KotlinRealFft
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.TruePeakInterpolator
import com.voxmachinaaudio.player.audio.tempered.PunchFollower
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tier 2 inside the stage (G3d, cure A; execution doc §5.4-3): the divider's gate, the cold transient, the residue, the net level.
 * TA1: the envelope `A` the divider is fed after a mid-track reset stays within `P_A + √2·P_full·R(gate)`; tier 2 from rest and from any state
 * never exceeds `σ·‖h‖₁·(P_A + √2·P_full·R(gate))` (one test per corner); the synthesis's power at and above a third-octave over the corner
 * is at least 40 dB under its in-band power on every source-bearing kind at every corner (the ruled reading; one test per corner); the net
 * level the resolver shows is the level the meter reads on the stage's output within 0.1 dB, the scan's `P_A` is the stage's own divider's peak,
 * and the stage's tier 2 is σ times the production synthesiser (the scan/stage seam the removed hysteresis-landing test used to guard).
 * TA2: the sub-octave never overshoots the headroom the bound reserved for it, never leaves a splatter above the corner, and the level
 * the listener is shown is the level heard.
 * TA3: ratio ≤ 1 against the bound's own tier-2 term; residue ≤ -40 dB; net level within 0.1 dB; stage tier 2 within 2e-6 of σ·synthesiser.
 */
class TemperedStageTier2Test : TemperedStageTestBase() {
    /**
     * On the production synthesiser unit with the production gate, the envelope `A` the divider is fed after a mid-track
     * reset never exceeds `P_A + √2·P_full·R(gate)` (the cold fronts alone overshoot `P_A` by up to the Errant's 0.9 dB
     * on the band-centre tone, reported as the ungated excess beside it). The unit is driven as the stage drives it: the
     * source and both branches run on the signal, the divider is fed zeros for the gate's frames ([SubOctaveSynthesiser.processGated]).
     */
    @Test
    fun `the gated divider envelope after a mid-track reset stays within P_A plus the gate residual`() {
        var worstGated = Double.NEGATIVE_INFINITY
        var worstUngated = Double.NEGATIVE_INFINITY
        var at = ""
        for (fs in intArrayOf(44_100, 48_000, 192_000)) {
            val gates = TemperedProcessor(2, fs).synthesisGateFrames
            for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
                val x = stress(StageStress.BAND_TONE_FADE_IN, fs, STAGE_BAND_FADE_S + 2.0, corner)
                val frames = x.size / 2
                val p = peaks(x, fs, corner)
                val allowed = p.a + Math.sqrt(2.0) * p.full * TemperedConstants.DIVIDER_GATE_TAIL_L1
                val gate = gates[cornerIndex(corner)]
                val unit = SubOctaveSynthesiser(corner, fs)
                val cold = SubOctaveSynthesiser(corner, fs)
                for (phase in 0 until 24) {
                    val start = phaseStart(StageStress.BAND_TONE_FADE_IN, frames, fs, phase, 24)
                    unit.reset()
                    cold.reset()
                    var gated = 0.0
                    var ungated = 0.0
                    for (i in start until frames) {
                        val v = x[2 * i].toDouble()
                        cold.process(v)
                        ungated = max(ungated, cold.envelope)
                        if (i - start < gate) {
                            unit.processGated(v)
                            assertEquals("inside the gate the divider sees nothing", 0.0, unit.envelope, 0.0)
                        } else {
                            unit.process(v)
                            gated = max(gated, unit.envelope)
                        }
                    }
                    val g = db(gated / allowed)
                    if (g > worstGated) { worstGated = g; at = "fs=$fs corner=$corner phase=$phase" }
                    worstUngated = max(worstUngated, db(ungated / p.a))
                }
            }
        }
        println("TemperedStageTiersTest divider gate: the envelope fed to the divider after a mid-track reset, worst ${"%.3f".format(worstGated)} dB re P_A + √2·P_full·R(gate) ($at); " +
            "the cold fronts ungated, worst ${"%.3f".format(worstUngated)} dB re P_A (REPORTED, the Errant's overshoot)")
        assertTrue("the gated divider envelope stays within P_A + √2·P_full·R(gate): $worstGated dB at $at", worstGated <= 0.0)
    }

    /**
     * Tier 2 from rest and from any state never exceeds its term in the bound (§5.4-3): the source band, the quadrature pair, the divider
     * and the post-filter from rest never exceed `σ·‖h‖₁·P_A` (`|out| ≤ A` through the ℓ1 argument), and from any state after a reset,
     * run with the production gate, never exceed `σ·‖h‖₁·(P_A + √2·P_full·R(gate))`. σ = 1 suffices, it scales both sides.
     */
    private fun coldTransient(corner: Double) {
        var worst = 0.0
        var at = ""
        val tail = TemperedConstants.DIVIDER_GATE_TAIL_L1
        val l1 = TemperedConstants.POST_FILTER_L1_SUPREMUM[cornerIndex(corner)]
        for (fs in intArrayOf(8_000, 44_100, 48_000, 96_000, 192_000, 768_000)) {
            val seconds = secondsAt(fs)
            val gate = TemperedProcessor(2, fs).synthesisGateFrames[cornerIndex(corner)]
            for (kind in onsetSet) {
                val x = stress(kind, fs, seconds, corner)
                val frames = x.size / 2
                val p = peaks(x, fs, corner)
                val synth = Array(2) { SubOctaveSynthesiser(corner, fs) }
                var peak = 0.0
                for (i in x.indices) peak = max(peak, abs(synth[i % 2].process(x[i].toDouble())))
                val ratio = peak / (l1 * p.a)
                if (ratio > worst) { worst = ratio; at = "fs=$fs corner=$corner $kind from rest" }
                val allowed = l1 * (p.a + Math.sqrt(2.0) * p.full * tail)
                for (phase in 0 until 16) {
                    val start = (frames * (0.2 + 0.6 * phase / 16.0)).toInt()
                    for (s in synth) s.reset()
                    var after = 0.0
                    for (i in start * 2 until x.size) {
                        val unit = synth[i % 2]
                        val v = x[i].toDouble()
                        val y = if ((i - start * 2) / 2 < gate) unit.processGated(v) else unit.process(v)
                        after = max(after, abs(y))
                    }
                    val r = after / allowed
                    if (r > worst) { worst = r; at = "fs=$fs corner=$corner $kind phase=$phase" }
                }
            }
        }
        println("TemperedStageTier2Test tier 2 cold transient, corner ${corner.toInt()}: worst |synth| / its bound = $worst at $at")
        assertTrue("tier 2's transient is within its term in B (else it would ride the fade, §5.4): $worst at $at", worst <= 1.0)
    }

    @Test fun `tier 2 from rest and from any state never exceeds its term in the bound at corner 50`() = coldTransient(50.0)
    @Test fun `tier 2 from rest and from any state never exceeds its term in the bound at corner 63`() = coldTransient(63.0)
    @Test fun `tier 2 from rest and from any state never exceeds its term in the bound at corner 80`() = coldTransient(80.0)
    @Test fun `tier 2 from rest and from any state never exceeds its term in the bound at corner 100`() = coldTransient(100.0)

    /**
     * The residue is read spectrally (declared, G3b): the synthesis's power at and above a third-octave over `f_corner` against its
     * power in `[f_T, f_corner)`, by [KotlinRealFft] under a 4-term Blackman-Harris window over the last power-of-two frames of the
     * output, on EVERY source-bearing kind at the corner, at 44.1, 48 and 192 kHz. The reading is the Regent's of 2026-11-13 ("nothing
     * above the corner" is read from a third-octave above it); the older reading, from `f_corner` up, is reported beside it. On the steady
     * set, whose 60 Hz lies below the source band and reaches it only through the band-pass's skirt, there is no in-band synthesis to
     * normalise against: the power above the third-octave line is held to -40 dB re `P_A`. The assertion is -40 dB, never loosened.
     */
    private fun residueAt(corner: Double, rates: IntArray = intArrayOf(44_100, 48_000, 192_000)) {
        var worstResidue = Double.NEGATIVE_INFINITY
        var worstSteady = Double.NEGATIVE_INFINITY
        var worstFromCorner = Double.NEGATIVE_INFINITY
        val perKind = StringBuilder()
        var at = ""
        var atSteady = ""
        for (fs in rates) {
            for (kind in StageStress.entries.filter { it !in gateSet }) { // the gate kind has no 100/125 Hz reference
                val x = stress(kind, fs, 1.5, corner)
                val pA = peaks(x, fs, corner).a
                val synth = SubOctaveSynthesiser(corner, fs)
                val left = DoubleArray(x.size / 2)
                for (i in left.indices) left[i] = synth.process(x[2 * i].toDouble())
                val (inBand, aboveCorner, aboveThird) = spectralPowers(left, fs, corner)
                if (kind in steadySet) {
                    val n = fftLength(left.size)
                    val residue = 10 * log10(aboveThird / (windowPower(n) * pA * pA / 2.0))
                    if (residue > worstSteady) { worstSteady = residue; atSteady = "fs=$fs $kind" }
                    if (fs == 48_000) perKind.append(" $kind=${"%.1f".format(residue)}(re P_A)")
                } else {
                    val residue = 10 * log10(aboveThird / inBand)
                    worstFromCorner = max(worstFromCorner, 10 * log10(aboveCorner / inBand))
                    if (residue > worstResidue) { worstResidue = residue; at = "fs=$fs $kind" }
                    if (fs == 48_000) perKind.append(" $kind=${"%.1f".format(residue)}")
                }
            }
        }
        println("TemperedStageTier2Test residue, corner ${corner.toInt()} (from a third-octave over it): worst re in-band $worstResidue dB ($at); " +
            "from the corner up (REPORTED) $worstFromCorner; steady set worst re P_A $worstSteady dB ($atSteady); per kind at 48 kHz:$perKind")
        assertTrue("residue above a third-octave over f_corner ≤ -40 dB on every source-bearing kind at corner $corner: $worstResidue at $at", worstResidue <= -40.0)
        assertTrue("the steady set's power above a third-octave over f_corner ≤ -40 dB re P_A at corner $corner: $worstSteady at $atSteady", worstSteady <= -40.0)
    }

    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 50`() = residueAt(50.0)
    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 63`() = residueAt(63.0)
    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 80`() = residueAt(80.0)
    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 100`() = residueAt(100.0)

    // The ruled reading also holds at the family's extremes (Veritas, G3d): the 8 kHz pair carries the worst quadrature error (0.508°) and
    // 768 kHz is the densest grid; the common rates stay in the tests above, so none of them runs past the 30 s ceiling.
    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 50, 8 and 768 kHz`() = residueAt(50.0, intArrayOf(8_000, 768_000))
    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 63, 8 and 768 kHz`() = residueAt(63.0, intArrayOf(8_000, 768_000))
    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 80, 8 and 768 kHz`() = residueAt(80.0, intArrayOf(8_000, 768_000))
    @Test fun `the synthesis residue above a third-octave over the corner is at least 40 dB down on every kind at corner 100, 8 and 768 kHz`() = residueAt(100.0, intArrayOf(8_000, 768_000))

    /**
     * The skirt kind (the Concillium's finding, the Regent's ruling "Read vs input", G3d round two): a single tone on the source band's
     * upper SKIRT, where the band-pass has already rolled off (corner 100: 252 Hz; 80: 202 Hz; 63: 159 Hz, just under the band's top edge
     * `2·f_corner·2^(−1/6)` and beyond it), whose octave-down lands at the third-octave line over the corner (126, 101, 79.5 Hz). There is no
     * in-band synthesis to normalise against (the band is the tone's own skirt), so the residue is read against the INPUT tone: the output's
     * power at and above a third-octave over the corner, relative to the input tone's power (same window, same bins), must be at least 40 dB
     * down. Hand figure at corner 100, 252 Hz: the source band's skirt at 252 Hz is about −23.9 dB, the post-filter's response at the halved
     * 126 Hz about −24.1 dB, so the residue is about −48 dB re the input (the corner's sibling skirts are similar). The assertion is the
     * ruled −40 dB, never loosened.
     */
    private fun skirtResidueAt(corner: Double, skirtHz: Double, rates: IntArray = intArrayOf(8_000, 44_100, 48_000, 192_000, 768_000)) {
        var worst = Double.NEGATIVE_INFINITY
        var at = ""
        val amplitude = 0.5
        val perRate = StringBuilder()
        for (fs in rates) {
            val n = (1.5 * fs).toInt()
            val synth = SubOctaveSynthesiser(corner, fs)
            val y = DoubleArray(n) { i -> synth.process(amplitude * sin(2.0 * PI * skirtHz * i / fs)) }
            val (_, _, aboveThird) = spectralPowers(y, fs, corner)
            val bins = fftLength(y.size)
            val residue = 10 * log10(aboveThird / (windowPower(bins) * amplitude * amplitude / 2.0))
            perRate.append(" $fs=${"%.1f".format(residue)}")
            if (residue > worst) { worst = residue; at = "fs=$fs" }
        }
        println("TemperedStageTier2Test skirt residue, corner ${corner.toInt()} (${skirtHz} Hz tone), re the input tone:$perRate; worst $worst dB ($at)")
        assertTrue("the skirt tone's residue above a third-octave over the corner is at least 40 dB under the INPUT at corner $corner: $worst dB at $at", worst <= -40.0)
    }

    @Test fun `the skirt tone's synthesis residue above a third-octave over the corner is at least 40 dB under the input at corner 100`() = skirtResidueAt(100.0, 252.0)
    @Test fun `the skirt tone's synthesis residue above a third-octave over the corner is at least 40 dB under the input at corner 80`() = skirtResidueAt(80.0, 202.0)
    @Test fun `the skirt tone's synthesis residue above a third-octave over the corner is at least 40 dB under the input at corner 63`() = skirtResidueAt(63.0, 159.0)

    private fun fftLength(size: Int): Int {
        var n = 1
        while (n * 2 <= size) n *= 2
        return n
    }

    private fun blackmanHarris(i: Int, n: Int) =
        0.35875 - 0.48829 * cos(2 * PI * i / (n - 1)) + 0.14128 * cos(4 * PI * i / (n - 1)) - 0.01168 * cos(6 * PI * i / (n - 1))

    /** Σ w², the window's power gain on a unit-power signal in the spectrum's sum. */
    private fun windowPower(n: Int): Double {
        var s = 0.0
        for (i in 0 until n) s += blackmanHarris(i, n).let { it * it }
        return s * n / 2.0 // KotlinRealFft's power spectrum sums to n/2·Σ x² over the half spectrum (Parseval, its scaling)
    }

    /**
     * The synthesis's spectral power in `[f_T, corner)`, at or above [corner], and at or above a third-octave over it
     * (`corner·2^(1/3)`): the last power-of-two samples of [y] under a 4-term Blackman-Harris window.
     */
    private fun spectralPowers(y: DoubleArray, fs: Int, corner: Double): Triple<Double, Double, Double> {
        val n = fftLength(y.size)
        val windowed = DoubleArray(n) { i -> y[y.size - n + i] * blackmanHarris(i, n) } // the last n samples: the chain is past its start
        val power = DoubleArray(n / 2 + 1)
        KotlinRealFft(n).powerSpectrumInto(windowed, power)
        var inBand = 0.0
        var above = 0.0
        var aboveThird = 0.0
        val thirdOctaveOver = corner * 2.0.pow(1.0 / 3.0)
        for (k in power.indices) {
            val f = k * fs.toDouble() / n
            when {
                f >= TemperedConstants.SYNTHESIS_FLOOR_HZ && f < corner -> inBand += power[k]
                f >= corner -> above += power[k]
            }
            if (f >= thirdOctaveOver) aboveThird += power[k]
        }
        return Triple(inBand, above, aboveThird)
    }

    /**
     * The net level (execution doc §5.1, §5.4-3): the level the resolver SHOWS (`netLevelDb`, from the stored scalars and the accumulator's
     * own K design) is the level the production meter reads on the stage's own output with every tier acting, within [STAGE_NET_LEVEL_TOL_DB]
     * (0.1 dB), never loosened. A bed that places the corner and leaves the bands below it empty, plus kicks inside the source band.
     */
    private fun netLevelCase(index: Int) {
        val cases = listOf(
            Triple(48_000, listOf(100.0 to 0.15, 125.0 to 0.15, 1000.0 to 0.2, 80.0 to 0.12), 90.0),
            Triple(44_100, listOf(100.0 to 0.15, 125.0 to 0.15, 1000.0 to 0.2), 110.0),
            Triple(96_000, listOf(100.0 to 0.15, 125.0 to 0.15, 1000.0 to 0.2, 80.0 to 0.12, 63.0 to 0.12), 70.0),
            // The 50 Hz corner (Veritas, G3d): 50, 63, 80, 100 and 125 Hz all present, nothing at 40 Hz, so the walk down from 80 Hz stops
            // at the empty 40 Hz band and the source band is the narrowest (its gate the longest, 726 ms).
            Triple(48_000, listOf(100.0 to 0.15, 125.0 to 0.15, 1000.0 to 0.2, 80.0 to 0.12, 63.0 to 0.12, 50.0 to 0.12), 70.0),
        )
        val (fs, tones, f0) = cases[index]
        val x = kickAndTones(fs, 4.0, tones, listOf(0.3, 0.8, 1.3, 1.8, 2.3, 2.8, 3.3), f0, 0.05, 0.3)
        val dry = scan(x, fs)
        val low = dry.lowBand!!
        val entity = LoudnessMeasurementEntity(
            songId = 1L, fingerprint = "f", bitDepth = 24, sampleRate = fs, mimeType = "audio/flac", fileSize = 1L,
            integratedLufs = dry.integratedLoudnessLufs!!, truePeakDbtp = dry.truePeakDbtp!!, measuredAtMs = 1L,
            provenance = LoudnessProvenance.SCANNED,
            lowBandLevelDb = low.lowBandLevelDb, lowCornerHz = low.cornerHz, lowPeakDbtp = low.lowPeakDbtp,
            sourceEnvelopePeakDbtp = low.sourceEnvelopePeakDbtp, scanSampleRateHz = low.scanSampleRateHz, shelfLowCross = low.shelfLowCross, shelfLowPower = low.shelfLowPower,
            shelfLoudnessCross = low.shelfLoudnessCross, shelfLoudnessPower = low.shelfLoudnessPower,
            emptyBand40Db = low.emptyBand40Db, emptyBand50Db = low.emptyBand50Db, emptyBand63Db = low.emptyBand63Db, emptyBand80Db = low.emptyBand80Db,
            synthBand40Db = low.synthBand40Db, synthBand50Db = low.synthBand50Db, synthBand63Db = low.synthBand63Db, synthBand80Db = low.synthBand80Db,
            shapingPeakDbtp = low.shapingPeakDbtp, bandReferenceDb = low.bandReferenceDb,
            shapingLoudnessCross = low.shapingLoudnessCross, shapingShelfLoudnessCross = low.shapingShelfLoudnessCross,
            shapingLoudnessPower = low.shapingLoudnessPower,
            upperPeakDbtp = low.upperPeakDbtp, upperLoudnessCross = low.upperLoudnessCross, upperShelfLoudnessCross = low.upperShelfLoudnessCross,
            upperShapingLoudnessCross = low.upperShapingLoudnessCross, upperLoudnessPower = low.upperLoudnessPower,
        )
        val corner = low.cornerHz!!
        assertTrue("tier 2 is admissible: corner $corner", corner > TemperedConstants.SYNTHESIS_FLOOR_HZ)
        if (index == 3) assertEquals("the case places the corner at 50 Hz", 50.0, corner, 0.0)
        val t = TemperedResolution.resolve(TemperedRow.of(entity), 10, FidelityPolicy.SOURCE_MATCHING, all) as TemperedResolution.Tempered
        assertTrue("every tier acts: a=${t.shelfGain} σ=${t.sigma} k=${t.shapingGain}", t.shelfGain != 0.0 && t.sigma > 0.0 && t.shapingGain > 0.0)
        val y = x.copyOf()
        TemperedProcessor(2, fs).apply { reset(t, fromRest = true, trackFrame = 0L) }.process(y, x.size / 2)
        val wet = scan(y, fs)
        val heard = wet.integratedLoudnessLufs!! - dry.integratedLoudnessLufs!!
        val error = heard - t.netLevelDb
        println("TemperedStageTier2Test net level: fs=$fs corner=$corner a=${"%.3f".format(t.shelfGain)} σ=${"%.3f".format(t.sigma)} k=${"%.4f".format(t.shapingGain)} " +
            "H=${"%.3f".format(t.headroomLinear)} shown=${"%.3f".format(t.netLevelDb)} heard=${"%.3f".format(heard)} dB (error ${"%.3f".format(error)})")
        assertTrue("the output true peak sits within P_full", wet.truePeakDbtp!! <= dry.truePeakDbtp!! + STAGE_NET_MARGIN_DB)
        assertTrue("the shown net level is the level heard, within $STAGE_NET_LEVEL_TOL_DB dB: error $error at fs=$fs corner=$corner", abs(error) <= STAGE_NET_LEVEL_TOL_DB)
        // The scan and the stage run ONE divider (G3d: no hysteresis, so no landing error to bound): the scan's P_A is the peak of the
        // envelope of the very synthesiser the stage runs, per channel, at this corner.
        assertEquals("the scan's P_A is the production divider's envelope peak", db(peaks(x, fs, corner).a), low.sourceEnvelopePeakDbtp!!, 1e-6)
        // And the stage's tier 2 alone is sigma times that synthesiser's output: y - x = σ·synth (the float chain, 2e-6).
        val only = tempered(0.0, t.sigma, 0.0, 1.0, corner, 1.0)
        val z = x.copyOf()
        TemperedProcessor(2, fs).apply { reset(only, fromRest = true, trackFrame = 0L) }.process(z, x.size / 2)
        val units = Array(2) { SubOctaveSynthesiser(corner, fs) }
        var worst = 0.0
        for (i in x.indices) worst = max(worst, abs(z[i].toDouble() - (x[i].toDouble() + t.sigma * units[i % 2].process(x[i].toDouble()))))
        assertTrue("the stage's tier 2 is σ times the production synthesiser: worst $worst", worst <= 2e-6)
    }

    @Test fun `the net level matches the production meter on the stage's own output with every tier acting, 48 kHz`() = netLevelCase(0)
    @Test fun `the net level matches the production meter on the stage's own output with every tier acting, 44_1 kHz`() = netLevelCase(1)
    @Test fun `the net level matches the production meter on the stage's own output with every tier acting, 96 kHz`() = netLevelCase(2)
    @Test fun `the net level matches the production meter on the stage's own output with every tier acting, corner 50 Hz at 48 kHz`() = netLevelCase(3)

    private fun scan(x: FloatArray, fs: Int): LoudnessAccumulator.Result {
        val acc = LoudnessAccumulator(channelCount = 2, sampleRateHz = fs, measureLowBand = true)
        acc.accumulate(x, x.size / 2)
        return acc.finish()
    }


}
