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

package com.voxmachinaaudio.player.audio.source

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.transform.NativeResamplingPcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin

/**
 * The swap witness (Rite of the Even Interval, G1-A act 3 fixup): the drain-swap seam proven against the REAL native
 * resampler, on a device.
 *
 * ## What is built
 * The engine's production wiring, reduced to its scripted ends: a [SwappablePcmSource] holding track A, a
 * [HotSwappableResamplerSource] over it at a fixed output rate, and track B staged with `prepareSwap` whose commit
 * callback calls `reconfigure(rateB)` -- exactly what `QueueEventBridge` registers. The swap therefore happens where it
 * happens in the field: INSIDE the old resampler's own upstream read (tryCommitPending -> onSwapCommitted ->
 * reconfigure, on the pacing thread). The resampler is the real [NativeResamplingPcmSource] (the default factory), over
 * real JNI.
 *
 * ## What is asserted (per scenario, stereo, modes MATHEMATICAL and BRICKWALL, two read sizes)
 * (i)   total frames delivered == ceil(nA*R/rA) + ceil(nB*R/rB), exactly (I2 across the swap);
 * (ii)  the first ceil(nA*R/rA) frames are bit-identical to a standalone [NativeResamplingPcmSource] run of track A
 *       alone, flushed to the end (the outgoing tail is served whole, in order);
 * (iii) the remaining frames are bit-identical to a standalone run of track B alone, so the upstream read that was in
 *       flight at the swap (track B's first frames, read by the outgoing resampler) was not lost; nA is never a
 *       multiple of 1024.
 * Scenarios: active->active across rates (up, then down); active->bypass (rateB == R); bypass->active (rateA == R); a
 * mid-track MATHEMATICAL->BRICKWALL (and reverse) change at a known frame (exact count, outgoing tail whole, and a DECLARED splice dip);
 * a refused offer; the user's cut (T14: cross-rate, same-rate, to-bypass); and the position of the gapless boundary marker.
 *
 * ## TA1 control
 * [aResamplerClosedWithoutDraining_failsTheWitness] runs the identical scenario through a test double that closes the
 * outgoing resampler without draining it (the pre-fix behaviour: look-ahead destroyed unplayed, in-flight read
 * discarded) and asserts the witness's own measures REPORT the deficit. If the witness cannot see the cut, it witnesses
 * nothing.
 */
@RunWith(AndroidJUnit4::class)
class HotSwappableResamplerSourceSwapWitnessTest {

    private companion object {
        const val TAG = "SwapWitness"
        const val OUT = 48_000
        const val CH = 2
        val MODES = listOf(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL)
        val READ_SIZES = listOf(777, 4096)

        // The out-of-S pair of the refusal scenario, BIG_RATE -> BIG_OUT: at STEREO its BRICKWALL working set (37.7 MB,
        // probed with the native describe at two channels) passes the 32 MB ceiling while MATHEMATICAL's (24.8 MB) does
        // not. No pair of S is ever refused, even at 8 channels (ResamplerCeiling.NoPairOfSIsEverRefused), so the pair
        // is outside S; S has none that BRICKWALL refuses and MATHEMATICAL admits at stereo.
        const val BIG_RATE = 2_000_003
        const val BIG_OUT = 96_000
    }

    @Before
    fun requireNative() {
        assumeTrue("native transport library (shared by the resampler) unavailable on this ABI", FlacNativeBridge.isAvailable())
    }

    // ---- The scripted upstream ----

    /**
     * A deterministic stereo track at [rateHz]: [frames] long, whose content is a function of the ABSOLUTE index
     * (`startIndex + n`) so a slice of one signal can be re-run alone. Two tones per channel plus a hash dither, so no
     * two samples coincide and a one-frame slip is a bit mismatch.
     */
    private class Track(
        override val sampleRateHz: Int,
        private val frames: Int,
        private val startIndex: Int = 0,
        /** A single steady 12 kHz tone (no dither): the stimulus for measuring an envelope, whose RMS over a short window is stable to well under 0.2 dB. */
        private val pure: Boolean = false,
    ) : PcmFloatSource {
        override val channelCount: Int = CH
        override val sourceBitDepth: Int = 24
        var pos = 0
            private set
        var closed = false
            private set
        override val isExhausted: Boolean get() = pos >= frames

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) {
                for (c in 0 until CH) target[i * CH + c] = if (pure) pureSample(startIndex + pos + i) else sample(startIndex + pos + i, c)
            }
            pos += n
            return n
        }

        override fun close() { closed = true }

        companion object {
            fun pureSample(index: Int): Float = (0.5 * sin(2.0 * PI * 12_000.0 * (index / 44_100.0))).toFloat()

            fun sample(index: Int, channel: Int): Float {
                val f1 = if (channel == 0) 440.0 else 523.25
                val f2 = if (channel == 0) 3_000.0 else 4_100.0
                val t = index / 44_100.0  // the same instants whatever the track's rate label: content is index-defined
                val tone = 0.40 * sin(2.0 * PI * f1 * t) + 0.25 * sin(2.0 * PI * f2 * t)
                var h = index * -1640531535 + channel * 40503
                h = h xor (h ushr 15)
                h *= 0x2c1b3c6d
                h = h xor (h ushr 12)
                val dither = ((h and 0xFFFF) / 65535.0 - 0.5) * 0.02
                return (tone + dither).toFloat()
            }
        }
    }

    // ---- The driver ----

    private class Collected(var data: FloatArray = FloatArray(0), var frames: Int = 0) {
        fun append(src: FloatArray, n: Int) {
            if ((frames + n) * CH > data.size) data = data.copyOf(maxOf(data.size * 2, (frames + n) * CH + 8192))
            System.arraycopy(src, 0, data, frames * CH, n * CH)
            frames += n
        }
        fun samples(): FloatArray = data.copyOf(frames * CH)
    }

    /** Read [src] to exhaustion in [req]-frame requests; [afterRead] runs between reads with the frames delivered so far. */
    private fun drain(src: PcmFloatSource, req: Int, afterRead: ((Int) -> Unit)? = null): Collected {
        val out = Collected()
        val buf = FloatArray(req * CH)
        var starved = 0
        var guard = 0
        while (true) {
            val n = src.readInterleaved(buf, req)
            if (n > 0) {
                out.append(buf, n)
                starved = 0
                afterRead?.invoke(out.frames)
            } else if (src.isExhausted) {
                break
            } else {
                assertTrue("source starved for 50 consecutive reads without being exhausted", ++starved < 50)
            }
            assertTrue("drain did not terminate", ++guard < 2_000_000)
        }
        return out
    }

    /** What the track slice alone becomes at [OUT]: a standalone resample (flushed) or, at the output rate, the raw samples. */
    private fun standalone(rate: Int, startIndex: Int, frames: Int, mode: ResamplerFilterMode, req: Int, out: Int = OUT, pure: Boolean = false): FloatArray {
        val track = Track(rate, frames, startIndex, pure)
        if (rate == out) return drain(track, req).samples()
        val r = NativeResamplingPcmSource(track, ResamplePlan(rate, out, filterMode = mode))
        try {
            return drain(r, req).samples()
        } finally {
            r.close()
        }
    }

    private fun ceilDiv(frames: Int, rate: Int): Int = ((frames.toLong() * OUT + rate - 1) / rate).toInt()
    private fun expectedFrames(rate: Int, frames: Int): Int = if (rate == OUT) frames else ceilDiv(frames, rate)

    /** Index of the first sample where [a] and [b] differ bitwise over [length] samples from the given offsets, or -1. */
    private fun firstBitMismatch(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, length: Int): Int {
        for (i in 0 until length) {
            if (java.lang.Float.floatToRawIntBits(a[aOff + i]) != java.lang.Float.floatToRawIntBits(b[bOff + i])) return i
        }
        return -1
    }

    // ---- The scenario runner (a drain-swap) ----

    private class SwapReport(
        val totalFrames: Int,
        val expectedTotal: Int,
        val segmentAFrames: Int,
        val aMismatchAt: Int,
        val bMismatchAt: Int,
        val closedBTrack: Boolean,
    ) {
        val deficit: Int get() = expectedTotal - totalFrames
        override fun toString() = "total=$totalFrames expected=$expectedTotal deficit=$deficit segA=$segmentAFrames " +
            "aMismatch=$aMismatchAt bMismatch=$bMismatchAt"
    }

    private fun runSwap(
        rateA: Int, framesA: Int, rateB: Int, framesB: Int, mode: ResamplerFilterMode, req: Int,
        factory: ((PcmFloatSource, ResamplePlan) -> PcmFloatSource)? = null,
    ): SwapReport {
        val a = Track(rateA, framesA)
        val b = Track(rateB, framesB, startIndex = 1_000_000)  // a different stretch of the signal than A's
        val inner = SwappablePcmSource(a)
        val hws = if (factory == null) {
            HotSwappableResamplerSource(inner, rateA, OUT, mode)
        } else {
            HotSwappableResamplerSource(inner, rateA, OUT, mode, resamplerFactory = factory)
        }
        // QueueEventBridge's wiring: the commit callback reconfigures the wrapper for the next track's rate.
        inner.prepareSwap(b, framesB.toLong(), 0L, { 0L }, { hws.reconfigure(rateB) })
        val out = try { drain(hws, req) } finally { hws.close() }
        val got = out.samples()
        val segA = expectedFrames(rateA, framesA)
        val wantA = standalone(rateA, 0, framesA, mode, req)
        val wantB = standalone(rateB, 1_000_000, framesB, mode, req)
        // The standalone runs ARE the reference; the closed-form count is asserted separately by the caller.
        val aLen = minOf(wantA.size, got.size)
        val aMis = if (wantA.size != segA * CH) -2 else firstBitMismatch(got, 0, wantA, 0, aLen)
        val bAvail = got.size - segA * CH
        val bMis = if (bAvail < 0) -3
        else if (wantB.size != expectedFrames(rateB, framesB) * CH) -2
        else firstBitMismatch(got, segA * CH, wantB, 0, minOf(bAvail, wantB.size))
        return SwapReport(out.frames, segA + expectedFrames(rateB, framesB), segA, aMis, bMis, b.closed)
    }

    private fun assertWitness(label: String, r: SwapReport) {
        Log.i(TAG, "$label: $r")
        // (i) I2 across the swap: not one frame short or over.
        assertEquals("$label: total frames delivered ($r)", r.expectedTotal, r.totalFrames)
        // (ii) the outgoing track's whole tail, in order, bit-identical to track A alone flushed (-1 = identical).
        assertEquals("$label: segment A (the outgoing track) is bit-identical to track A alone, flushed ($r)", -1, r.aMismatchAt)
        // (iii) the in-flight read became the next track's first input: segment B is bit-identical to track B alone.
        assertEquals("$label: segment B (the incoming track) is bit-identical to track B alone ($r)", -1, r.bMismatchAt)
    }

    // ---- (i)-(iii): the drain-swap ----

    // TA1: for 44.1k->48k then 96k->48k, both modes, read sizes 777 and 4096: total frames == ceil(nA*R/rA) + ceil(nB*R/rB) exactly; the first segment is bit-identical to track A alone flushed; the rest bit-identical to track B alone (no in-flight read lost).
    // TA2: a listener at a cross-rate gapless boundary hears the last ~60-150 ms of the outgoing track and the first frames of the next; a cold close of the outgoing resampler would cut the end of one and clip the start of the other.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun crossRateDrainSwap_upThenDown_deliversEveryFrameOfBothTracksBitIdentical() {
        // 44.1k -> 48k (up) then 96k -> 48k (down); nA = 50_000 = 48*1024 + 848, nB = 30_001 = 29*1024 + 305.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(44_100, 50_000, 96_000, 30_001, mode, req)
            assertWitness("up->down $mode req=$req", r)
        }
    }

    // TA1: as the up-then-down case for 88.2k->48k then 44.1k->48k with nA = 44_001 (not a multiple of 1024): exact count, segment A and segment B bit-identical to the standalone runs.
    // TA2: the same listener-audible tail and head, for a down-conversion into an up-conversion.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun crossRateDrainSwap_downThenUp_deliversEveryFrameOfBothTracksBitIdentical() {
        // 88.2k -> 48k (down) then 44.1k -> 48k (up); nA = 44_001 = 42*1024 + 993, nB = 20_483.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(88_200, 44_001, 44_100, 20_483, mode, req)
            assertWitness("down->up $mode req=$req", r)
        }
    }

    // TA1: active (44.1k) then a track AT the output rate: total == ceil(nA*R/rA) + nB exactly; A's tail whole; B's frames (the 1024 the outgoing resampler read in flight included) bit-identical to B raw.
    // TA2: the first 21 ms of a bit-perfect-rate track after a resampled one must not be dropped by the swap.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun activeToBypass_theNextTrackAtTheOutputRate_followsTheTailWithItsRawFramesWhole() {
        // rateB == R: no resampler for B; the 1024 frames the outgoing resampler read in flight are B's first output.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(44_100, 50_000, OUT, 30_001, mode, req)
            assertWitness("active->bypass $mode req=$req", r)
            assertEquals("track B's frames are raw output: total = ceil(nA*R/rA) + nB", ceilDiv(50_000, 44_100) + 30_001, r.totalFrames)
        }
    }

    // TA1: a track at the output rate (raw, no resampler) then a resampled one: total == nA + ceil(nB*R/rB); the raw read that committed the swap is handed to the new resampler as its first input, so segment B equals B alone.
    // TA2: the first frames of the incoming resampled track must be heard, not consumed by the bypassed read that triggered the commit.
    // TA3: the drain-swap seam (SwappablePcmSource commit -> reconfigure on the pacing thread); I2 (no frame lost across a swap); audio continuity (charter I.1); queue_charter section TR6(d).
    @Test
    fun bypassToActive_theRawFirstReadOfTheNextTrackIsItsFirstInput() {
        // rateA == R: A is bypassed raw; the swap read hands B's first frames (at ITS rate) to the new resampler.
        for (mode in MODES) for (req in READ_SIZES) {
            val r = runSwap(OUT, 50_000, 44_100, 30_001, mode, req)
            assertWitness("bypass->active $mode req=$req", r)
            assertEquals("track A is raw output: total = nA + ceil(nB*R/rB)", 50_000 + ceilDiv(30_001, 44_100), r.totalFrames)
        }
    }

    // ---- (i)-(ii) at a mid-track filter change: the splice dip, CURED by the warm replay (Rite of the Even Interval, G2) ----

    /**
     * The splice dip of a mid-track filter change, in dB. BEFORE G2 the outgoing filter was drained against an END of data (its look-ahead decays to silence)
     * and the incoming filter started COLD on the continuing input (its output ramps up from silence), so the output envelope fell below the steady level
     * around the splice: measured 0.77 / 0.53 dB (MATHEMATICAL->BRICKWALL, req 777 / 4096) and 0.16 / 0.81 dB (BRICKWALL->MATHEMATICAL), a DECLARED carry with
     * a ceiling of 1.3 dB and a floor of 0.05 dB that failed LOUD when the cure landed. The cure has landed (the successor replays the input history and
     * continues the outgoing kernel's output index; see WarmReplayWitnessTest for the exactness and the time axis): the bound is now the cured one, 0.05 dB, and
     * the floor is deleted. MEASURE: steady level over the minimum 0.25 ms (3-cycle) RMS envelope of a steady 12 kHz tone across the splice window.
     */
    private val DIP_CEILING_DB = 0.05

    /** Depth in dB of the output envelope's minimum over [fromFrame, toFrame) against the steady level of channel 0 over [steadyFrom, steadyTo). */
    private fun envelopeDipDb(samples: FloatArray, steadyFrom: Int, steadyTo: Int, fromFrame: Int, toFrame: Int): Double {
        fun rms(startFrame: Int, frames: Int): Double {
            var acc = 0.0
            for (i in startFrame until startFrame + frames) { val v = samples[i * CH].toDouble(); acc += v * v }
            return Math.sqrt(acc / frames)
        }
        val steady = rms(steadyFrom, steadyTo - steadyFrom)
        var minRms = Double.MAX_VALUE
        val window = 12  // 0.25 ms at 48 kHz: exactly 3 periods of the 12 kHz stimulus (period 4 frames), so a steady tone has a constant windowed RMS and a narrow dip is not averaged away
        var f = fromFrame
        while (f + window <= toFrame) { minRms = minOf(minRms, rms(f, window)); f += 1 }
        return 20.0 * Math.log10(steady / minRms)
    }

    // TA1: a MATHEMATICAL<->BRICKWALL offer mid-track, 44.1k->48k, read sizes 777 and 4096: onFilterModeApplied fired once with the new mode and the source rate; the total is ceil(n*R/r) EXACTLY (the warm replay's successor
    //      continues the outgoing kernel's output index, so the old count c1 + c2 of the flushed-and-cold splice no longer applies); every frame delivered before the offer is bit-identical to the OLD mode alone; and the splice dip of a
    //      steady 12 kHz tone is <= 0.05 dB (was a declared carry of 0.16-0.81 dB with a 1.3 dB ceiling).
    // TA2: a listener who changes the filter while playing loses no audio and hears no seam.
    // TA3: I-M-3/I-M-6 (hot-swap atomicity, last write wins); WarmReplay (G2); L3 (the splice must become seamless before any merge). The exactness and time axis: WarmReplayWitnessTest.
    @Test
    fun midTrackFilterChange_losesNoFrame_andTheSpliceDipIsCured() {
        for ((from, to) in listOf(
            ResamplerFilterMode.MATHEMATICAL to ResamplerFilterMode.BRICKWALL,
            ResamplerFilterMode.BRICKWALL to ResamplerFilterMode.MATHEMATICAL,
        )) for (req in READ_SIZES) {
            val rate = 44_100
            val n = 90_001
            val track = Track(rate, n, pure = true)
            val inner = SwappablePcmSource(track)
            // a DIRECT stage executor: the staged build runs at the offer, so the toggle drains at the next read
            val hws = HotSwappableResamplerSource(inner, rate, OUT, from, stageExecutor = java.util.concurrent.Executor { it.run() })
            val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
            hws.onFilterModeApplied = { m, src -> applied.add(m to src) }
            var deliveredAtOffer = -1
            var offered = false
            val out = try {
                drain(hws, req) { delivered ->
                    if (!offered && delivered >= 30_000) {
                        offered = true
                        deliveredAtOffer = delivered
                        assertNull("a within-ceiling offer is queued", hws.offerFilterMode(to))
                    }
                }
            } finally { hws.close() }
            val label = "filter $from->$to req=$req (offer at $deliveredAtOffer)"
            assertEquals("$label: onFilterModeApplied fired once with the new mode and the source rate", listOf(to to rate), applied)
            val got = out.samples()
            // (i) nothing cut, nothing added: the whole stream is exactly ceil(n*R/r) frames.
            assertEquals("$label: total frames", ceilDiv(n, rate), out.frames)
            // (ii) every frame already delivered at the offer is the old mode's, bit for bit (the old kernel is not flushed or disturbed).
            val wantOld = standalone(rate, 0, n, from, req, pure = true)
            assertEquals("$label: the old mode's frames are bit-identical up to the offer", -1, firstBitMismatch(got, 0, wantOld, 0, deliveredAtOffer * CH))
            // (iii) the splice is seamless.
            val dip = envelopeDipDb(got, 10_000, 14_000, deliveredAtOffer - 16_000, deliveredAtOffer + 16_000)
            Log.i(TAG, "$label: splice dip = $dip dB")
            assertTrue("$label: splice dip $dip dB exceeds the cured bound $DIP_CEILING_DB dB", dip <= DIP_CEILING_DB)
        }
    }

    // TA1: the SAME measure on a stream with NO filter change (the control): the minimum 3-cycle envelope of the steady tone across the same window (frames 20_000..52_000) sits within 0.05 dB of the steady level, i.e. the metric reads a seamless
    //      stream as seamless; the cured bound above therefore means a seamless splice (and WarmReplayWitnessTest.theCureIsWhatRemovesTheDip shows the same measure reading the pre-cure seam).
    // TA2: a splice measure that reads a dip on a seamless stream would call a cure a regression.
    // TA3: L3 (the splice must become seamless before any merge).
    @Test
    fun aStreamWithNoFilterChange_measuresSeamless_soTheCuredBoundMeansASeamlessSplice() {
        val n = 90_001
        val hws = HotSwappableResamplerSource(SwappablePcmSource(Track(44_100, n, pure = true)), 44_100, OUT, ResamplerFilterMode.MATHEMATICAL)
        val got = try { drain(hws, 4096).samples() } finally { hws.close() }
        val dip = envelopeDipDb(got, 10_000, 14_000, 20_000, 52_000)
        Log.i(TAG, "control (no filter change) dip = $dip dB")
        assertTrue("a seamless stream must measure at or below the cured bound: $dip dB", dip <= DIP_CEILING_DB)
    }

    // ---- (iv) the refused offer ----

    // TA1: a BRICKWALL offer for 2,000,003->96,000 stereo (MATHEMATICAL builds at 24.8 MB, BRICKWALL needs 37.7 MB over the 32 MB ceiling) returns RESAMPLER_MEMORY_CEILING at the offer; no applied or drain-time refused callback; the whole run is bit-identical to MATHEMATICAL alone.
    // TA2: a listener who picks a filter the device cannot hold keeps hearing the running one, uninterrupted, and is told why.
    // TA3: F-RS-G (the 32 MB ceiling is the sole refusal ground, asked by one predicate at the offer); P1-A (typed, never swallowed).
    @Test
    fun anOfferWhoseRebuildPassesTheCeiling_isRefusedTyped_andTheRunningModeIsUnchanged() {
        val n = 1_000_003  // 0.5 s at 2 MHz = 48_000 output frames at 96 kHz
        val req = 4096
        val track = Track(BIG_RATE, n)
        val inner = SwappablePcmSource(track)
        // Built under MATHEMATICAL: within the ceiling at stereo.
        val hws = HotSwappableResamplerSource(inner, BIG_RATE, BIG_OUT, ResamplerFilterMode.MATHEMATICAL)
        var applied = 0
        var refusedAtDrain = 0
        hws.onFilterModeApplied = { _, _ -> applied++ }
        hws.onFilterModeRefused = { _, _ -> refusedAtDrain++ }
        var refusal: AdmissionReason? = null
        var offered = false
        val out = try {
            assertTrue(hws.isResamplerActive)
            drain(hws, req) { delivered ->
                if (!offered && delivered >= 12_000) {
                    offered = true
                    refusal = hws.offerFilterMode(ResamplerFilterMode.BRICKWALL)
                }
            }
        } finally { hws.close() }
        assertTrue(offered)
        assertEquals("the typed refusal returns to the caller", AdmissionReason.RESAMPLER_MEMORY_CEILING, refusal)
        assertEquals("a refused offer never reaches the drain (no applied callback)", 0, applied)
        assertEquals("a refused offer is refused at the offer, not at the drain", 0, refusedAtDrain)
        // The running mode is unchanged: the whole run is bit-identical to MATHEMATICAL alone, with no swap and no cut.
        val want = standalone(BIG_RATE, 0, n, ResamplerFilterMode.MATHEMATICAL, req, BIG_OUT)
        assertEquals("frames", want.size / CH, out.frames)
        assertEquals("the stream is the unchanged MATHEMATICAL run", -1, firstBitMismatch(out.samples(), 0, want, 0, want.size))
    }

    // TA1: POSITIVE CONTROL: a BRICKWALL offer for 44.1k->48k returns null (queued), so the refusal above comes from the pair and not from the offer path.
    // TA2: a pair that fits must never be turned away.
    // TA3: F-RS-G 'in-S never refused'.
    @Test
    fun anOfferWithinTheCeiling_onTheSamePathIsQueuedNotRefused() {
        // POSITIVE CONTROL for the refusal above: the refusal comes from the pair, not from the offer path.
        val track = Track(44_100, 30_000)
        val hws = HotSwappableResamplerSource(SwappablePcmSource(track), 44_100, OUT, ResamplerFilterMode.MATHEMATICAL)
        try {
            assertNull(hws.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        } finally { hws.close() }
    }

    // TA1: with the real describe, constructing the 2,000,003->96,000 pair under BRICKWALL throws ResamplerBuildRefusedException(RESAMPLER_MEMORY_CEILING); the same pair under MATHEMATICAL builds (positive control); a 33-channel source (no handle) throws RESAMPLER_BUILD_FAILED.
    // TA2: a source that cannot be built is a typed skip, never a resampler that reads zeros while reporting itself merely starved.
    // TA3: F-RS-G; P1-A (one construction funnel, typed); E23.
    @Test
    fun theConstructionFunnel_refusesTypedOnDevice_ceilingAndNoHandle() {
        // The out-of-S pair under BRICKWALL at stereo: the policy's describe-based predicate, real JNI.
        val ceiling = runCatching {
            NativeResamplingPcmSource(Track(BIG_RATE, 10), ResamplePlan(BIG_RATE, BIG_OUT, filterMode = ResamplerFilterMode.BRICKWALL))
        }.exceptionOrNull()
        assertTrue("expected a typed refusal, got $ceiling", ceiling is ResamplerBuildRefusedException)
        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, (ceiling as ResamplerBuildRefusedException).reason)
        // POSITIVE CONTROL: the same pair under MATHEMATICAL builds (so the refusal is the mode's, not the pair's).
        NativeResamplingPcmSource(Track(BIG_RATE, 10), ResamplePlan(BIG_RATE, BIG_OUT, filterMode = ResamplerFilterMode.MATHEMATICAL)).close()

        // A build that yields no handle (33 channels: one past the core's kMaxChannels = 32, resampler_cascade.h; describe says
        // invalid-argument, which is not a ceiling refusal, and the working set at 33 channels is far under the ceiling) is a typed RESAMPLER_BUILD_FAILED, never a source that reads zeros.
        val tooWide = object : PcmFloatSource {
            override val sampleRateHz = 44_100
            override val channelCount = 33
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() = Unit
        }
        val failed = runCatching { NativeResamplingPcmSource(tooWide, ResamplePlan(44_100, OUT)) }.exceptionOrNull()
        assertTrue("expected a typed build failure, got $failed", failed is ResamplerBuildRefusedException)
        assertEquals(AdmissionReason.RESAMPLER_BUILD_FAILED, (failed as ResamplerBuildRefusedException).reason)
    }

    // ---- The user's cut (T14): the new track begins at ITS first sample ----

    private class CutReport(
        val deliveredBeforeCut: Int,
        val total: Int,
        val expectedTotal: Int,
        val aPrefixMismatchAt: Int,
        val bMismatchAt: Int,
    ) {
        override fun toString() = "k=$deliveredBeforeCut total=$total expected=$expectedTotal aPrefixMismatch=$aPrefixMismatchAt bMismatch=$bMismatchAt"
    }

    /**
     * The pacing thread's T14 sequence at its two lines: `SwappablePcmSource.swapSource(B)` then `reconfigure(rateB, ...)`. Track A is read for
     * [cutAfter] output frames first; [keepTail] true runs the GAPLESS path's call (the tail is kept: what the pre-fix T14 did), false the user's cut.
     * ARITHMETIC of the expectation: let k = the output frames delivered before the cut (the frames of A actually read: resampled, NOT flushed). A cut
     * discards A's look-ahead, so total = k + ceil(nB*R/rB), and everything after frame k is track B alone from its first sample.
     */
    private fun runCut(rateA: Int, framesA: Int, rateB: Int, framesB: Int, mode: ResamplerFilterMode, req: Int, cutAfter: Int, keepTail: Boolean): CutReport {
        val a = Track(rateA, framesA)
        val b = Track(rateB, framesB, startIndex = 1_000_000)
        val inner = SwappablePcmSource(a)
        val hws = HotSwappableResamplerSource(inner, rateA, OUT, mode)
        val out = Collected()
        try {
            val buf = FloatArray(req * CH)
            while (out.frames < cutAfter) {
                val n = hws.readInterleaved(buf, req)
                assertTrue("track A must still be playing at the cut", n > 0)
                out.append(buf, n)
            }
            val k = out.frames
            inner.swapSource(b)
            if (keepTail) hws.reconfigure(rateB) else hws.reconfigure(rateB, keepOutgoingTail = false)
            var starved = 0
            var guard = 0
            while (true) {
                val n = hws.readInterleaved(buf, req)
                if (n > 0) { out.append(buf, n); starved = 0 }
                else if (hws.isExhausted) break
                else assertTrue("starved after the cut", ++starved < 50)
                assertTrue("drain did not terminate", ++guard < 2_000_000)
            }
            val got = out.samples()
            val wantA = standalone(rateA, 0, framesA, mode, req)
            val wantB = standalone(rateB, 1_000_000, framesB, mode, req)
            val aMis = firstBitMismatch(got, 0, wantA, 0, k * CH)  // A's first k frames: the unflushed prefix of A alone
            val bAvail = got.size - k * CH
            val bMis = if (bAvail < wantB.size) {
                val m = firstBitMismatch(got, k * CH, wantB, 0, bAvail)
                if (m == -1) bAvail else m  // short: report where it ended
            } else firstBitMismatch(got, k * CH, wantB, 0, wantB.size)
            return CutReport(k, out.frames, k + expectedFrames(rateB, framesB), aMis, bMis)
        } finally {
            hws.close()
        }
    }

    private fun assertCutWitness(label: String, r: CutReport) {
        Log.i(TAG, "$label: $r")
        assertEquals("$label: total = (A frames read before the cut, not flushed) + ceil(nB*R/rB) ($r)", r.expectedTotal, r.total)
        assertEquals("$label: A's frames before the cut are A alone, unflushed ($r)", -1, r.aPrefixMismatchAt)
        assertEquals("$label: the output after the cut is bit-identical to track B alone from its first sample ($r)", -1, r.bMismatchAt)
    }

    // TA1: A (44.1k) skipped to B (96k) after k delivered frames: total == k + ceil(nB*R/rB); A's first k frames are the unflushed prefix of A alone; every frame after k is bit-identical to B alone from its first sample (no look-ahead frame of A emitted).
    // TA2: a listener who skips hears the new track from its first sample, not the last ~60-150 ms of the track they skipped.
    // TA3: queue_charter section T14 ('new track audio begins at the first sample of the new track'); P1-1 (the cut discards the outgoing look-ahead).
    @Test
    fun userCut_crossRate_emitsNoFrameOfTheOutgoingLookAheadAndStartsTrackBAtItsFirstSample() {
        // A: 44.1k -> 48k, 200_000 frames; B: 96k -> 48k, 30_001 frames (nB*R/rB = 15_001 rounded up: ceil(30001*48000/96000) = 15001).
        for (mode in MODES) for (req in READ_SIZES) {
            assertCutWitness("cut cross-rate $mode req=$req", runCut(44_100, 200_000, 96_000, 30_001, mode, req, cutAfter = 30_000, keepTail = false))
        }
    }

    // TA1: A (44.1k) skipped to B (44.1k): the resampler is kept across the cut, and the cut resets it; total == k + ceil(nB*R/rB); the output after k is bit-identical to B alone (no pending block or filter history of A, ~83 ms measured pre-fix).
    // TA2: a skip between two tracks of the same rate must not smear the end of the skipped track into the start of the new one.
    // TA3: queue_charter section T14; P1-1 (same-rate branch of reconfigure resets on a cut).
    @Test
    fun userCut_sameRate_carriesNoPendingBlockOrFilterHistoryOfTheOutgoingTrackIntoTrackB() {
        // A and B both 44.1k -> 48k: the resampler is KEPT across the cut, so its pending block / filter history (83 ms measured pre-fix) must be reset.
        for (mode in MODES) for (req in READ_SIZES) {
            assertCutWitness("cut same-rate $mode req=$req", runCut(44_100, 200_000, 44_100, 30_001, mode, req, cutAfter = 30_000, keepTail = false))
        }
    }

    // TA1: A (44.1k) skipped to B at the output rate: total == k + nB; the output after k is B raw, bit-identical, with none of A's tail.
    // TA2: a skip into a track at the DAC rate starts it at its first sample.
    // TA3: queue_charter section T14; P1-1.
    @Test
    fun userCut_toTheOutputRate_bypassesTrackBRawWithNoTailOfA() {
        for (mode in MODES) for (req in READ_SIZES) {
            assertCutWitness("cut active->bypass $mode req=$req", runCut(44_100, 200_000, OUT, 30_001, mode, req, cutAfter = 30_000, keepTail = false))
        }
    }

    // TA1: the same cut scenario through the tail-keeping call reconfigure(rateB) (the gapless path, and the pre-fix early return for the same-rate case) FAILS the witness's own measures: cross-rate total exceeds the expected by the tail (MATH 51782 vs 47769, BRICK 55126 vs 47769) and B mismatches at frame 0; same-rate B mismatches at frame 0.
    // TA2: none directly (test infrastructure): it proves the cut witnesses can see a leaked look-ahead.
    // TA3: P1-1; the TA1-control precedent of aResamplerClosedWithoutDraining_failsTheWitness.
    @Test
    fun theGaplessPathKeepsTheTail_andTheCutWitnessSeesThatAsAFailure() {
        // TA1: the identical cut scenario through the tail-KEEPING call (reconfigure(rateB), the gapless/pre-fix behaviour). The witness's own measures must fail.
        for (mode in MODES) {
            val cross = runCut(44_100, 200_000, 96_000, 30_001, mode, 4096, cutAfter = 30_000, keepTail = true)
            Log.i(TAG, "TA1 cross-rate tail kept $mode: $cross")
            assertTrue("the kept look-ahead adds frames: total ${cross.total} must exceed ${cross.expectedTotal}", cross.total > cross.expectedTotal)
            assertTrue("and track B does not start at its first sample", cross.bMismatchAt != -1)
            val same = runCut(44_100, 200_000, 44_100, 30_001, mode, 4096, cutAfter = 30_000, keepTail = true)
            Log.i(TAG, "TA1 same-rate history kept $mode: $same")
            assertTrue("the same-rate early return carries A's block and history into B: B's head must differ from B alone (bMismatch=${same.bMismatchAt})", same.bMismatchAt != -1)
        }
    }

    // ---- The boundary of a gapless commit lands at the AUDIBLE boundary ----

    private class BoundaryReport(val markerAt: Int, val expectedAt: Int, val cursorAtCommit: Int, val total: Int) {
        val earlyBy: Int get() = expectedAt - markerAt
        override fun toString() = "marker=$markerAt expected(B's first output frame)=$expectedAt cursorAtCommit=$cursorAtCommit earlyBy=$earlyBy total=$total"
    }

    /**
     * QueueEventBridge's commit, reduced to its position-taking: the commit callback reconfigures the wrapper and then takes the write position the offset /
     * boundary marker / normalization staging are placed at. [immediate] true takes it AT THE COMMIT, from the written cursor (the pre-fix placement);
     * false registers it with [HotSwappableResamplerSource.atOutgoingEnd] (the cure). The written cursor is the frames this driver has already handed to its
     * "writer" (framesEmitted); B's first output frame is ceil(nA*R/rA) (the whole outgoing track, tail included, precedes it).
     */
    private fun runBoundary(rateA: Int, framesA: Int, rateB: Int, framesB: Int, mode: ResamplerFilterMode, req: Int, immediate: Boolean): BoundaryReport {
        val a = Track(rateA, framesA)
        val b = Track(rateB, framesB, startIndex = 1_000_000)
        val inner = SwappablePcmSource(a)
        val hws = HotSwappableResamplerSource(inner, rateA, OUT, mode)
        var written = 0
        var markerAt = -1
        var cursorAtCommit = -1
        inner.prepareSwap(b, framesB.toLong(), 0L, { 0L }, {
            hws.reconfigure(rateB)
            cursorAtCommit = written
            if (immediate) markerAt = written else hws.atOutgoingEnd { markerAt = written }
        })
        val out = try { drain(hws, req) { written = it } } finally { hws.close() }
        return BoundaryReport(markerAt, expectedFrames(rateA, framesA), cursorAtCommit, out.frames)
    }

    /**
     * Drives the bridge-shaped commit for each (name, rateA, rateB) over both modes and both read sizes and asserts the marker position is within
     * [toleranceOf] (read size) frames of B's first output frame, which is ceil(nA*R/rA): the whole outgoing track, its drained tail included, precedes it.
     * nA = 50_000 (not a multiple of 1024), nB = 30_001.
     */
    private fun assertBoundaryLands(cases: List<Triple<String, Int, Int>>, toleranceOf: (Int) -> Int) {
        val problems = ArrayList<String>()
        for ((name, rA, rB) in cases) for (mode in MODES) for (req in READ_SIZES) {
            val r = runBoundary(rA, 50_000, rB, 30_001, mode, req, immediate = false)
            Log.i(TAG, "boundary $name $mode req=$req: $r")
            val tolerance = toleranceOf(req)
            if (kotlin.math.abs(r.markerAt - r.expectedAt) > tolerance) {
                problems.add("$name $mode req=$req: marker ${r.markerAt} vs B's first output frame ${r.expectedAt} (off by ${r.markerAt - r.expectedAt}, tolerance $tolerance) [$r]")
            }
        }
        assertTrue("the boundary marker / offset / normalization position must be B's first output frame:\n" + problems.joinToString("\n"), problems.isEmpty())
    }

    // TA1: the bridge-shaped commit (reconfigure then atOutgoingEnd { marker = written cursor }) places the marker exactly at ceil(nA*R/rA), B's first output frame, for up->down, down->up and bypass->active, both modes and both read sizes.
    // TA2: the incoming track's gain, offset and boundary event land when its first frame is audible, not 60-150 ms earlier.
    // TA3: P1-2 (I-HARDWARE-RG-AUDIBLE-BOUNDARY: the audible boundary, not the written cursor at commit); queue_charter TR6(a)/(b).
    @Test
    fun gaplessCommit_crossRate_placesTheBoundaryExactlyAtTheFirstOutputFrameOfTrackB_afterTheTail() {
        assertBoundaryLands(listOf(Triple("up->down", 44_100, 96_000), Triple("down->up", 88_200, 44_100), Triple("bypass->active", OUT, 44_100))) { 0 }
    }

    // TA1: active (44.1k) then a track at the output rate: the marker equals ceil(nA*R/rA). RED as landed: marker 55446 vs 54422 (1024 late: B's in-flight frames are queued behind A's tail and the boundary waits for them).
    // TA2: B's first 21 ms would play before its offset, marker and gain take effect.
    // TA3: P1-2.
    @Test
    fun gaplessCommit_activeToBypass_placesTheBoundaryExactlyAtTheFirstOutputFrameOfTrackB() {
        // B at the output rate: the 1024 frames the outgoing resampler read in flight are B's first OUTPUT frames, queued behind A's tail; the boundary must be
        // at the START of them (ceil(nA*R/rA)), not after them.
        assertBoundaryLands(listOf(Triple("active->bypass", 44_100, OUT))) { 0 }
    }

    // TA1: same-rate commit: the marker equals ceil(nA*R/rA) EXACTLY (earlyBy = 0), both modes and both read sizes. Measured BEFORE the exact-index cure: early by
    //      3140/5270 (MATHEMATICAL) and 7025/9366 (BRICKWALL) frames - the kernel look-ahead sits in the pipeline, not in a drained tail.
    // TA2: the incoming track's gain, offset and boundary event must fire at its audible start, not 65-195 ms before it.
    // TA3: P1-2 (the boundary is an exact output index, computed from the input consumed and the ratio).
    @Test
    fun gaplessCommit_sameRate_placesTheBoundaryExactlyAtTheFirstOutputFrameOfTrackB() {
        // One kernel carries both tracks, so A's look-ahead is in the pipeline, not in a drained tail; the boundary is nonetheless B's first output frame, exactly.
        assertBoundaryLands(listOf(Triple("same-rate", 44_100, 44_100))) { 0 }
    }

    // TA1: the pre-fix placement (position taken at the commit from the written cursor) is early by at least 1000 frames (measured 5270 MATHEMATICAL, 9366 BRICKWALL at read size 4096).
    // TA2: none directly (test infrastructure): it proves the boundary witnesses see the pre-fix placement.
    // TA3: P1-2; TA1-control precedent.
    @Test
    fun theWrittenCursorPlacement_missesTheBoundaryByTheOutgoingFramesStillOwed() {
        // TA1: the pre-fix placement (position taken at the commit from the written cursor) is EARLY by the frames the outgoing track still owed -- the witness's own
        // measure must report it. Cross-rate: the committing read's A frames plus the drained look-ahead (about 80 ms = 3_800+ frames).
        for (mode in MODES) {
            val r = runBoundary(44_100, 50_000, 96_000, 30_001, mode, 4096, immediate = true)
            Log.i(TAG, "TA1 pre-fix placement $mode: $r")
            assertTrue("the pre-fix marker must be early by at least the look-ahead (earlyBy=${r.earlyBy})", r.earlyBy >= 1_000)
        }
    }

    // ---- TA1: the witness must see the cut ----

    /** Closes the outgoing resampler WITHOUT draining it, and is opaque to the wrapper's hand-back of the in-flight read. */
    private class NoDrain(private val real: NativeResamplingPcmSource) : PcmFloatSource by real

    // TA1: a double that closes the outgoing resampler without draining (the pre-fix behaviour) produces a deficit of at least the in-flight read plus 1000 frames and a bit mismatch in segment A or B.
    // TA2: none directly (test infrastructure): it proves the drain-swap witnesses can see a cut tail.
    // TA3: the TA1-control precedent (Doctrine/test_attestation_charter.md); I2.
    @Test
    fun aResamplerClosedWithoutDraining_failsTheWitness() {
        val doubleFactory: (PcmFloatSource, ResamplePlan) -> PcmFloatSource = { up, plan ->
            NoDrain(NativeResamplingPcmSource(up, plan))
        }
        for (mode in MODES) {
            val r = runSwap(44_100, 50_000, 96_000, 30_001, mode, 4096, doubleFactory)
            Log.i(TAG, "no-drain double $mode: $r")
            // The deficit is the cut: A's look-ahead (never flushed: measured 2971 frames MATHEMATICAL, 6971 BRICKWALL on the
            // G8) plus B's first 1024 input frames (read in flight, then discarded: 1024 * 48000 / 96000 = 512 output frames).
            val inFlightBOutputFrames = 1024 * OUT / 96_000
            assertTrue("deficit ${r.deficit} must exceed the in-flight read ($inFlightBOutputFrames) plus a look-ahead of at least 1000 frames",
                r.deficit >= inFlightBOutputFrames + 1_000)
            assertTrue("and the witness's bit comparison also fails (segment A and/or B)", r.aMismatchAt != -1 || r.bMismatchAt != -1)
        }
    }
}
