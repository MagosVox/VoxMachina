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

package com.voxmachinaaudio.player.engine.dsp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin

/**
 * Rite of the Even Interval G1-B, item 4: the IR path on the minimum-phase CASCADE, on a device, through the dispatcher's whole-IR call.
 * [IrResampleRoomInstrumentedTest] owns the OUTPUT ROOM at the largest IR and ratio; this class owns the KERNEL's behaviour on a
 * realistic IR: a synthetic 4096-tap decaying, minimum-phase-ish impulse response (a hard, smooth onset at frame 0 and a band-limited modal
 * tail, every mode under 0.35 of the lower rate) is resampled 44.1 -> 96 kHz and 192 -> 44.1 kHz, mono and stereo, and the output
 * is judged on (a) the EXACT length ceil(frames * P / Q) (I2: nothing dropped, nothing invented -- the dispatcher's room covers the
 * yield), (b) its ONSET (the energy arrives where the input's did: no leading trim cut the IR's first reflection), and (c) its ENERGY
 * in the KERNEL convention (Rite of the Weighed Kernel G1: the dispatcher scales a resampled kernel by source/target, so its tap sum, its in-band gain, is the
 * file's and its energy obeys sum(y^2) * rateOut == sum(x^2) * rateIn, within 0.01 dB). The Dirac-sum tests below weigh that tap sum directly. [LANE] lane.
 */
@RunWith(AndroidJUnit4::class)
class IrResampleKernelInstrumentedTest {

    private companion object {
        const val LANE = "engine"
        const val STATED_FRAMES = 2048
        const val IR_FRAMES = 4096
        /** Energy tolerance (dB): the cascade's passband is flat to 1e-3 dB; the IR's modes sit well inside it. */
        const val ENERGY_TOLERANCE_DB = 0.01
        /** The onset window (seconds): a minimum-phase cascade delays the energy by its (frequency dependent) group delay, a fraction of a millisecond here, and NEVER advances it. */
        const val ONSET_LATE_MAX_S = 0.0005
        const val ONSET_EARLY_MAX_S = 0.00005
        /** Dirac-sum tolerance (relative): the tap sum out versus in, per channel. */
        const val DIRAC_SUM_TOLERANCE = 1e-4
        /** The most energy (relative to the channel's total) allowed beyond Dirac + span. */
        const val DIRAC_TAIL_MAX = 1e-6
        val DIRAC_PAIRS = listOf(48_000 to 96_000, 44_100 to 48_000, 96_000 to 48_000, 192_000 to 44_100)
    }

    private fun dispatcher(): IrResampleDispatcher = NativeIrResampleDispatcher()
    private fun nativeAvailable(): Boolean = runCatching { NativeResamplerBridge.describe(44_100, 48_000, ResamplerFilterMode.MINIMUM_PHASE.nativeValue, 2) }.getOrNull() != null

    @Before
    fun requireNative() {
        assumeTrue("native resampler unavailable on this ABI", nativeAvailable())
    }

    private fun gcd(a: Int, b: Int): Int { var x = a; var y = b; while (y != 0) { val t = x % y; x = y; y = t }; return x }
    private fun yieldFrames(frames: Int, r: Int, rr: Int): Long { val g = gcd(r, rr); val p = (rr / g).toLong(); val q = (r / g).toLong(); return (frames.toLong() * p + q - 1) / q }

    /**
     * The synthetic IR: h[n] = rise(n) * exp(-n / 700) * (1 + 0.4 * sum of 24 modes a_k sin(2 pi f_k n / rate + phi_k) / 3) -- a hard, SMOOTH onset (the direct sound: rise(n) = sin^2(pi n / (2 W)) over
     * W = 8 rate / lowerRate frames, so its spectrum ends well inside the lower Nyquist; a single-frame delta would be broadband and the conversion would rightly take the part above the
     * lower Nyquist away) and a decaying modal tail, every mode f_k below 0.35 of [lowerRate] (inside the cascade's flat passband whichever way the conversion goes). The second channel uses
     * other phases. Deterministic (a fixed recurrence, no RNG).
     */
    private fun syntheticIr(rate: Int, lowerRate: Int, channels: Int): FloatArray {
        val out = FloatArray(IR_FRAMES * channels)
        val riseFrames = 8.0 * rate / lowerRate
        for (c in 0 until channels) {
            var seed = 0x2545F491L + 977L * c
            fun next(): Double { seed = (seed * 6364136223846793005L + 1442695040888963407L); return ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) }
            val f = DoubleArray(24) { (0.02 + 0.33 * next()) * lowerRate }
            val a = DoubleArray(24) { 0.2 + 0.8 * next() }
            val ph = DoubleArray(24) { 2.0 * PI * next() }
            for (n in 0 until IR_FRAMES) {
                var tail = 0.0
                for (k in 0 until 24) tail += a[k] * sin(2.0 * PI * f[k] * n / rate + ph[k])
                val rise = if (n >= riseFrames) 1.0 else sin(PI * n / (2.0 * riseFrames)).let { it * it }
                out[n * channels + c] = (rise * exp(-n / 700.0) * (1.0 + 0.4 * tail / 3.0)).toFloat()
            }
        }
        return out
    }

    private class Stats(val energy: Double, val t1: Double, val t5: Double, val t50: Double)

    /** Energy (sum of squares over all channels) and the times (seconds) at which 1 %, 5 % and 50 % of it have arrived. */
    private fun stats(x: FloatArray, channels: Int, rate: Int): Stats {
        val frames = x.size / channels
        var total = 0.0
        val frameEnergy = DoubleArray(frames)
        for (i in 0 until frames) {
            var e = 0.0
            for (c in 0 until channels) { val v = x[i * channels + c].toDouble(); e += v * v }
            frameEnergy[i] = e
            total += e
        }
        var acc = 0.0
        var t1 = -1.0
        var t5 = -1.0
        var t50 = -1.0
        for (i in 0 until frames) {
            acc += frameEnergy[i]
            if (t1 < 0 && acc >= 0.01 * total) t1 = i.toDouble() / rate
            if (t5 < 0 && acc >= 0.05 * total) t5 = i.toDouble() / rate
            if (t50 < 0 && acc >= 0.50 * total) t50 = i.toDouble() / rate
        }
        return Stats(total, t1, t5, t50)
    }

    private fun check(r: Int, rr: Int, ch: Int) {
        val lower = minOf(r, rr)
        val ir = syntheticIr(r, lower, ch)
        val out = dispatcher().resample(ir, ch, r, rr)
        assertNotNull("$LANE $r->$rr ch=$ch: the dispatcher accepts a 4096-frame IR", out)
        out!!
        // (a) the exact length (nothing dropped: the dispatcher's output room covers the whole yield)
        assertEquals("$LANE $r->$rr ch=$ch: exact total", yieldFrames(IR_FRAMES, r, rr), (out.size / ch).toLong())
        assertTrue("$LANE $r->$rr ch=$ch: output is finite", out.all { it.isFinite() })
        val si = stats(ir, ch, r)
        val so = stats(out, ch, rr)
        // (c) energy, in the class KDoc's kernel convention
        val ratio = (so.energy * rr.toDouble()) / (si.energy * r.toDouble())
        val db = 10.0 * log10(ratio)
        println("IrResampleKernel $LANE $r->$rr ch=$ch frames=${out.size / ch} energy=${"%.5f".format(db)} dB t1 ${"%.3f".format(si.t1 * 1e3)}->${"%.3f".format(so.t1 * 1e3)} ms t5 ${"%.3f".format(si.t5 * 1e3)}->${"%.3f".format(so.t5 * 1e3)} ms t50 ${"%.3f".format(si.t50 * 1e3)}->${"%.3f".format(so.t50 * 1e3)} ms")
        assertEquals("$LANE $r->$rr ch=$ch: energy (kernel convention, tap sum kept)", 0.0, db, ENERGY_TOLERANCE_DB)
        // (b) onset: the IR's energy arrives where it did -- never earlier than the input's by more than 0.05 ms, never later by more than 0.5 ms
        for ((name, ti, to) in listOf(Triple("1 % energy", si.t1, so.t1), Triple("5 % energy", si.t5, so.t5), Triple("50 % energy", si.t50, so.t50))) {
            val d = to - ti
            assertTrue("$LANE $r->$rr ch=$ch: $name arrives ${d * 1e3} ms from the input's (window -${ONSET_EARLY_MAX_S * 1e3} .. +${ONSET_LATE_MAX_S * 1e3} ms): the onset moved", d >= -ONSET_EARLY_MAX_S && d <= ONSET_LATE_MAX_S)
        }
    }

    // TA1: a synthetic 4096-frame decaying minimum-phase-ish IR (hard onset at frame 0, band-limited modal tail under 0.35 of the lower rate), mono and stereo, at 44.1 -> 96 kHz and
    //   192 -> 44.1 kHz through the REAL dispatcher's whole-IR call on the device: (a) the output has EXACTLY ceil(4096 * P / Q) frames per channel (I2; nothing dropped, so the dispatcher's output
    //   room covers the yield); (b) the energy of the IR arrives where it did -- the times at which 1 %, 5 % and 50 % of the energy have arrived differ from the input's by at
    //   most -0.05 .. +0.5 ms (a minimum-phase cascade delays the IR by its small group delay, never advances it; a leading trim of a symmetric centre, which the minimum-phase stages do not have,
    //   would advance it by 4 ms and more); (c) the energy, in the class KDoc's kernel convention, is within 0.01 dB.
    // TA2: a listener's convolver IR keeps its first reflection and its level through the rate conversion at load: the direct sound must not be cut or moved earlier than it was, and the
    //   reverb must not come out louder or quieter than it was designed.
    // TA3: invariant I2 (exact interval) and I9 (the minimum-phase anchor is the onset, delayIn 0) on the IR path; Rite of the Weighed Kernel G1 (WK-I1); G1-B contract "both IrResampleDispatchers now run on the cascade"; the
    //   Primus's room (irOutputRoomFrames) is exercised by (a).
    @Test
    fun aSyntheticDecayingIr_keepsItsLengthItsOnsetAndItsEnergy_at441To96() {
        for (ch in 1..2) check(44_100, 96_000, ch)
    }

    @Test
    fun aSyntheticDecayingIr_keepsItsLengthItsOnsetAndItsEnergy_at192To441() {
        for (ch in 1..2) check(192_000, 44_100, ch)
    }

    // TA1: POSITIVE CONTROL of the onset and energy measures: the same IR delayed by 40 samples at 44.1 kHz (0.9 ms) and the same IR scaled by 1.02 (0.17 dB) are each OUTSIDE the
    //   windows (-0.05 .. +0.5 ms) and (+-0.01 dB) that `check` applies, measured against the undisturbed IR by the same `stats` -- so a green result above is not a measure that cannot see a shifted or rescaled IR.
    // TA2: none directly (test infrastructure).
    // TA3: the PositiveControl_ precedent (withoutReset_staleContentServed_demonstratesHazard).
    @Test
    fun positiveControl_theOnsetAndEnergyMeasuresSeeAShiftedAndARescaledIr() {
        val ir = syntheticIr(44_100, 44_100, 1)
        val shifted = FloatArray(ir.size)
        for (i in 40 until ir.size) shifted[i] = ir[i - 40]
        val a = stats(ir, 1, 44_100)
        val b = stats(shifted, 1, 44_100)
        assertTrue("a 40-sample delay must leave the onset window: ${(b.t1 - a.t1) * 1e3} ms", (b.t1 - a.t1) > ONSET_LATE_MAX_S)
        val scaled = FloatArray(ir.size) { ir[it] * 1.02f }
        val c = stats(scaled, 1, 44_100)
        assertTrue("a 0.17 dB rescale must leave the energy window", abs(10.0 * log10(c.energy / a.energy)) > ENERGY_TOLERANCE_DB)
    }

    // --- Rite of the Weighed Kernel G1: the Dirac-sum tests ---

    private class DiracCase(val signal: FloatArray, val positions: IntArray, val amps: FloatArray, val spanFrames: Int, val tailStartSource: Int)

    /** Stereo Dirac signal: channel 0 amplitude 1.0 at frame 64, channel 1 amplitude -0.5 at frame 97; padded by ceil(span) + 1024 frames, within the input cap. */
    private fun diracCase(r: Int, rr: Int): DiracCase {
        val d = NativeResamplerBridge.describe(r, rr, ResamplerFilterMode.MINIMUM_PHASE.nativeValue, 2)
        assertNotNull("$LANE describe $r->$rr", d)
        val span = Math.ceil(d!!.spanSourceFrames).toInt()
        val positions = intArrayOf(64, 97)
        val amps = floatArrayOf(1.0f, -0.5f)
        val frames = positions.max() + span + 1024
        val cap = irInputCapFrames(r, rr, d.spanSourceFrames, d.blockLatencySourceFrames, ceiling(rr))
        assertTrue("$LANE $r->$rr: Dirac input $frames frames within the input cap $cap", frames.toLong() <= cap)
        val sig = FloatArray(frames * 2)
        for (c in 0 until 2) sig[positions[c] * 2 + c] = amps[c]
        println("DiracSum $LANE $r->$rr span=${d.spanSourceFrames} frames=$frames cap=$cap")
        return DiracCase(sig, positions, amps, span, positions.max() + span)
    }

    private fun channelSum(x: FloatArray, c: Int): Double { var s = 0.0; var i = c; while (i < x.size) { s += x[i].toDouble(); i += 2 }; return s }
    private fun channelEnergy(x: FloatArray, c: Int, fromFrame: Int, toFrame: Int): Double {
        var e = 0.0
        for (f in fromFrame until minOf(toFrame, x.size / 2)) { val v = x[f * 2 + c].toDouble(); e += v * v }
        return e
    }

    /** The raw cascade, no scale: create(MINIMUM_PHASE), one process into exact yield + 16,384, flush until 0, destroy (the IrYieldCap reference's shape). */
    private fun rawNoScale(x: FloatArray, r: Int, rr: Int): FloatArray {
        val frames = x.size / 2
        val room = (yieldFrames(frames, r, rr) + 16_384L).toInt()
        val handle = NativeResamplerBridge.nativeCreate(r, rr, 2, ResamplerFilterMode.MINIMUM_PHASE.nativeValue)
        assertTrue("$LANE raw $r->$rr: handle built", handle != 0L)
        try {
            val out = FloatArray(room * 2)
            var total = NativeResamplerBridge.nativeProcess(handle, x, frames, out, room)
            val scratch = FloatArray(4_096 * 2)
            while (true) {
                val k = NativeResamplerBridge.nativeFlush(handle, scratch, minOf(4_096, room - total))
                if (k <= 0) break
                System.arraycopy(scratch, 0, out, total * 2, k * 2)
                total += k
            }
            assertEquals("$LANE raw $r->$rr: nothing dropped", 0L, NativeResamplerBridge.nativeDroppedFrames(handle))
            return out.copyOf(total * 2)
        } finally {
            NativeResamplerBridge.nativeDestroy(handle)
        }
    }

    // TA1: a stereo Dirac (ch0 +1.0 at frame 64, ch1 -0.5 at frame 97, zero elsewhere, padded by ceil(describe.spanSourceFrames) + 1024 frames and kept within irInputCapFrames) goes through the REAL
    //   dispatcher's whole-IR call at 48 -> 96, 44.1 -> 48, 96 -> 48 and 192 -> 44.1 kHz on the device. Per channel, sum(out) equals sum(in) within 1e-4 relative, and the
    //   output energy past (Dirac + span) source frames, converted to output frames, is under 1e-6 of the channel's total, so a cut tail cannot pose as a failed cure.
    // TA2: a listener's convolver IR keeps the file's own level whichever way the rate conversion goes: the reverb is not louder when the IR is resampled up, nor quieter when it is resampled down
    //   (+0.74 dB at 44.1 -> 48 before the cure), and its Peak row and spectrum chart read the file's level.
    // TA3: Rite of the Weighed Kernel invariant WK-I1 (the kernel convention, per the class KDoc); campaign section 3 Gate 1 Dirac-sum test.
    @Test
    fun aDirac_keepsItsTapSumPerChannel_throughTheDispatcher() {
        for ((r, rr) in DIRAC_PAIRS) {
            val dc = diracCase(r, rr)
            val out = dispatcher().resample(dc.signal, 2, r, rr)
            assertNotNull("$LANE $r->$rr: the dispatcher accepts the Dirac", out)
            out!!
            assertTrue("$LANE $r->$rr: output is finite", out.all { it.isFinite() })
            val tailStart = Math.ceil(dc.tailStartSource.toDouble() * rr / r).toInt()
            for (c in 0 until 2) {
                val sIn = channelSum(dc.signal, c)
                val sOut = channelSum(out, c)
                val rel = abs(sOut - sIn) / abs(sIn)
                val tail = channelEnergy(out, c, tailStart, Int.MAX_VALUE)
                val total = channelEnergy(out, c, 0, Int.MAX_VALUE)
                println("DiracSum $LANE $r->$rr ch$c sumIn=$sIn sumOut=$sOut rel=$rel tailEnergy/total=${tail / total}")
                assertTrue("$LANE $r->$rr ch$c: tap sum $sOut vs input $sIn (relative error $rel > $DIRAC_SUM_TOLERANCE)", rel <= DIRAC_SUM_TOLERANCE)
                assertTrue("$LANE $r->$rr ch$c: tail energy ${tail / total} of total beyond Dirac + span exceeds $DIRAC_TAIL_MAX (a cut or ringing tail)", tail <= DIRAC_TAIL_MAX * total)
            }
        }
    }

    // TA1: POSITIVE CONTROL of the Dirac-sum test: the same four Dirac signals through the raw NativeResamplerBridge (create / process / flush, NO multiply) have sum(out) / sum(in) per channel within 1e-3
    //   (relative) of rateOut / rateIn (the cascade's interpolation gain) and OUTSIDE the 1e-4 tap-sum tolerance of 1 (at 44.1 -> 48 kHz that is +0.74 dB), and the tail measure is under its bound, so the
    //   failure of the uncured path is the level and not a cut tail.
    // TA2: guards the Dirac-sum test from passing blind: if the measure could not see the unscaled resample's level error, a listener's convolver could stay louder (up to 0.74 dB at 44.1 -> 48) or
    //   quieter (about 12 dB at 192 -> 44.1) than the file's own IR while the test read green.
    // TA3: the PositiveControl_ precedent (withoutReset_staleContentServed_demonstratesHazard); WK-I1 (the cure is what moves the sum, not the measure).
    @Test
    fun positiveControl_theDiracSumSeesTheUnscaledResample() {
        for ((r, rr) in DIRAC_PAIRS) {
            val dc = diracCase(r, rr)
            val raw = rawNoScale(dc.signal, r, rr)
            val tailStart = Math.ceil(dc.tailStartSource.toDouble() * rr / r).toInt()
            for (c in 0 until 2) {
                val ratio = channelSum(raw, c) / channelSum(dc.signal, c)
                val want = rr.toDouble() / r.toDouble()
                println("DiracSum control $LANE $r->$rr ch$c raw sumOut/sumIn=$ratio want=$want")
                assertEquals("$LANE $r->$rr ch$c: the raw cascade's tap-sum ratio is rateOut/rateIn", 1.0, ratio / want, 1e-3)
                assertTrue("$LANE $r->$rr ch$c: the raw ratio $ratio must FAIL the tap-sum tolerance $DIRAC_SUM_TOLERANCE", abs(ratio - 1.0) > DIRAC_SUM_TOLERANCE)
                val tail = channelEnergy(raw, c, tailStart, Int.MAX_VALUE)
                val total = channelEnergy(raw, c, 0, Int.MAX_VALUE)
                assertTrue("$LANE $r->$rr ch$c: the raw tail ${tail / total} is under $DIRAC_TAIL_MAX, so the failure is the level", tail <= DIRAC_TAIL_MAX * total)
            }
        }
    }

    // --- Rite of the Stated Room G1, Test (c): one file, one peak-gain figure at every session rate ---

    /**
     * A 48 kHz mono IR of [STATED_FRAMES] frames, deterministic. [diracLed]: a unit Dirac at frame 0 followed by a decaying band-limited modal tail (six modes under 0.35 of 48 kHz); otherwise a RESONANT IR: the same modes with a smooth
     * onset (sin^2 rise over 8 frames, so its spectrum ends inside the lower Nyquist) and no Dirac. Either way max|H| sits at a resonance, well inside the passband.
     */
    private fun statedRoomIr(diracLed: Boolean): FloatArray {
        val f = doubleArrayOf(900.0, 2300.0, 4100.0, 6700.0, 9800.0, 13500.0)
        val a = doubleArrayOf(1.0, 0.8, 0.6, 0.9, 0.5, 0.7)
        val ph = doubleArrayOf(0.3, 1.1, 2.0, 0.7, 2.9, 1.6)
        return FloatArray(STATED_FRAMES) { n ->
            var tail = 0.0
            for (k in f.indices) tail += a[k] * sin(2.0 * PI * f[k] * n / 48_000.0 + ph[k])
            val decay = exp(-n / 500.0)
            val v = if (diracLed) {
                if (n == 0) 1.0 else 0.35 * decay * tail / 3.0
            } else {
                (if (n >= 8) 1.0 else sin(PI * n / 16.0).let { it * it }) * decay * tail / 3.0
            }
            v.toFloat()
        }
    }

    private fun tapPeakDb(x: FloatArray): Double = 20.0 * log10(x.maxOf { abs(it) }.toDouble())

    private fun statedRoomFigure(x: FloatArray): Double = NativeIrPeakGainMeasurer().measure(x, 1, 48_000)!!.db.toDouble()

    // TA1: [androidTest] a 48 kHz mono IR (a unit Dirac, a Dirac-led modal IR, and a resonant IR with a smooth onset; 2,048 frames) is resampled through the PRODUCTION NativeIrResampleDispatcher to 96, 192, 384 and 768 kHz, capped at MAX_TAPS frames as the loader
    //   caps, and measured by the production NativeIrPeakGainMeasurer: each reads within 0.1 dB of the 48 kHz figure (SR-I2). POSITIVE CONTROL in the same loop: the OLD figure, the tap peak max|h| in dB, falls by more than 10 dB at 192 kHz and above (a x4
    //   kernel resample divides every tap by 4: -12.04 dB), so the 0.1 dB result is not a measure that cannot see the rate; the figures are printed.
    // TA2: a listener's room file reads one Peak gain, whatever sample rate the DAC runs at; before the cure it read about 12 dB lower at 192 kHz than at 48.
    // TA3: Stated Room G1 Test (c), SR-I2, Rite of the Weighed Kernel WK-I1 (the dispatcher keeps the file's tap sum, so the in-band gain is the file's).
    @Test
    fun aFilesPeakGainIsTheSameAtEverySessionRate_andTheTapPeakIsNot() {
        for ((name, ir) in listOf("Dirac" to FloatArray(STATED_FRAMES).also { it[0] = 1f }, "Dirac-led" to statedRoomIr(true), "resonant" to statedRoomIr(false))) {
            val base = statedRoomFigure(ir)
            val baseTap = tapPeakDb(ir)
            println("StatedRoom $name 48000 figure=$base tapPeak=$baseTap")
            assertTrue("$name: the 48 kHz figure is finite", base.isFinite())
            for (rate in listOf(96_000, 192_000, 384_000, 768_000)) {
                val out = dispatcher().resample(ir, 1, 48_000, rate)
                assertNotNull("$name 48000->$rate: the dispatcher accepts the IR", out)
                val kept = out!!.copyOf(minOf(out.size, ceiling(rate)))
                val fig = statedRoomFigure(kept)
                val tap = tapPeakDb(kept)
                println("StatedRoom $name $rate figure=$fig tapPeak=$tap")
                assertEquals("$name 48000->$rate: the peak gain moved with the rate (SR-I2)", base, fig, 0.1)
                if (rate >= 192_000) assertTrue("$name 48000->$rate: positive control, the tap peak fell ${baseTap - tap} dB (must exceed 10)", baseTap - tap > 10.0)
            }
        }
    }
}
