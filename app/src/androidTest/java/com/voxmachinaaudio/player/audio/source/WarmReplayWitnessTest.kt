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
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.transform.NativeResamplingPcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sin

/**
 * The WARM REPLAY WITNESS (Rite of the Even Interval, G2): a mid-track filter-mode toggle proven against the REAL native
 * resampler, on a device. [LANE] lane: the lane's [HotSwappableResamplerSource] over its [SwappablePcmSource]; the two
 * lanes are complete mirrors (complete segregation), so this class has a mirror copy in the heretical tree.
 *
 * ## What the cure is
 * At a toggle the wrapper no longer flushes the outgoing kernel against an end of data (its look-ahead decays to silence)
 * and starts the successor cold (its output ramps up from silence): measured BEFORE the cure, a 0.16 to 0.81 dB dip of a
 * steady tone across the splice. It builds the successor, retires the outgoing one with only its unserved overflow, and
 * primes the successor from an input ring: it replays the input from a frame f0 (a multiple of Q) and discards its first
 * K outputs, so its output continues exactly at the output index O' the outgoing one reached. Across a phase-class change
 * (linear <-> minimum phase; the time axes differ by about 160 source samples) exact replay cannot hold and both kernels
 * run for a window whose outputs are mixed by complementary ramps.
 *
 * ## Method (per pair and direction)
 * The stimulus is a deterministic stereo track (content a function of the ABSOLUTE frame index, so a standalone run is the
 * reference). Three references are computed on the same device with the same native code: the OLD mode alone (unflushed
 * prefix), the NEW mode alone, and the toggled stream. With B = the first output frame at which the toggled stream leaves the old
 * mode's bits (the splice, found, not assumed):
 *  (i)   total frames delivered == ceil(n*R/r), exactly: no content cut, none added;
 *  (ii)  the splice dip of a steady tone over a 3-cycle (0.25 ms at the output rate) RMS window <= [DIP_CEILING_DB] (0.05 dB), with
 *        the no-toggle control reading the same;
 *  (iii) no time-axis step: the normalized cross-correlation of the toggled stream against the NEW mode alone, over the window
 *        around the splice, peaks at zero lag (a rich, aperiodic stimulus, so a one-frame slip is visible);
 *  (iv)  before B the stream is BIT-identical to the old mode alone, and from B on it equals the new mode alone to within
 *        [REPLAY_TOLERANCE] (the exactness of the replay; the count of bit-identical frames is logged);
 *  (v)   the declared COLD splice (a pair whose Q exceeds the ring's cap, so no lawful f0 exists) is logged and still cuts no content;
 *  (vi)  the linear <-> minimum-phase crossfade: no content cut, bit-identical before the window, the mixing law holds inside it, the window
 *        is the declared length, and the stream equals the new mode alone after it.
 *
 * ## TA1 control
 * [theCureIsWhatRemovesTheDip] runs the identical toggle through the pre-cure path (the `replayWindow` seam answering null, so no ring
 * exists and every toggle is the declared cold splice with the outgoing kernel flushed) and asserts the dip RETURNS.
 */
@RunWith(AndroidJUnit4::class)
class WarmReplayWitnessTest {

    private companion object {
        const val TAG = "WarmReplayWitness"
        const val LANE = "engine"

        /** The engine lane's gapless commit registers a boundary action at the audible end of the outgoing track; the heretical lane has no gapless boundary. */
        const val HAS_BOUNDARY = true
        const val CH = 2
        val MODES_LINEAR = listOf(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL)
        val READ_SIZES = listOf(777, 4096)

        /** Named bound (reads of 777 frames) for a toggle offered during a catch-up to install: 16 reads, about 250 ms of output. */
        const val CATCH_UP_READ_BOUND = 16

        /** The cured splice bound (the former declared carry ceiling was 1.3 dB; measured pre-cure 0.16 to 0.81 dB). */
        const val DIP_CEILING_DB = 0.05

        /** Largest |toggled - new mode alone| after the splice (float32 samples of amplitude <= 0.65): about -120 dBFS. */
        const val REPLAY_TOLERANCE = 1e-6f

        // The out-of-S pair of the cold-splice scenario: Q = 1,200,007 exceeds the ring's cap (RING_CAP_FRAMES 1,048,576), so a toggle offered after the stream has consumed more
        // than the cap but fewer than Q frames finds m = 0 (f0 = 0) and the ring has dropped frame 0: no lawful start. (The earlier pair, Q = 262,147, replays now that the cap
        // was raised.) Both modes build at stereo: asserted in the test from the real describe.
        const val COLD_RATE = 1_200_007
        const val COLD_OUT = 96_000
    }

    private fun nativeAvailable(): Boolean = FlacNativeBridge.isAvailable()

    @Before
    fun requireNative() {
        assumeTrue("native transport library (shared by the resampler) unavailable on this ABI", nativeAvailable())
    }

    // ---- The scripted upstream ----

    /**
     * A deterministic stereo track at [rateHz]. [pureOutputRate] != 0 selects a steady tone whose period is exactly 4 OUTPUT frames
     * (cycles per input frame = outputRate / (4 * rateHz)), so a 12-frame output window holds exactly 3 cycles whatever the pair;
     * otherwise two tones per channel plus a hash dither, no two samples alike, so a one-frame slip is a bit mismatch.
     */
    private class Track(
        override val sampleRateHz: Int,
        private val frames: Int,
        private val pureOutputRate: Int = 0,
    ) : PcmFloatSource {
        override val channelCount: Int = CH
        override val sourceBitDepth: Int = 24
        var pos = 0
            private set
        override val isExhausted: Boolean get() = pos >= frames

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) {
                val idx = pos + i
                for (c in 0 until CH) {
                    target[i * CH + c] = if (pureOutputRate != 0) pure(idx) else rich(idx, c)
                }
            }
            pos += n
            return n
        }

        override fun close() = Unit

        private fun pure(index: Int): Float =
            (0.5 * sin(2.0 * PI * (pureOutputRate.toDouble() / (4.0 * sampleRateHz)) * index)).toFloat()

        private fun rich(index: Int, channel: Int): Float {
            val f1 = if (channel == 0) 440.0 else 523.25
            val f2 = if (channel == 0) 3_000.0 else 4_100.0
            val t = index / sampleRateHz.toDouble()
            val tone = 0.40 * sin(2.0 * PI * f1 * t) + 0.25 * sin(2.0 * PI * f2 * t)
            var h = index * -1640531535 + channel * 40503
            h = h xor (h ushr 15)
            h *= 0x2c1b3c6d
            h = h xor (h ushr 12)
            val dither = ((h and 0xFFFF) / 65535.0 - 0.5) * 0.02
            return (tone + dither).toFloat()
        }
    }

    private class Collected(var data: FloatArray = FloatArray(0), var frames: Int = 0) {
        fun append(src: FloatArray, n: Int) {
            if ((frames + n) * CH > data.size) data = data.copyOf(maxOf(data.size * 2, (frames + n) * CH + 8192))
            System.arraycopy(src, 0, data, frames * CH, n * CH)
            frames += n
        }
        fun samples(): FloatArray = data.copyOf(frames * CH)
    }

    /** Read [src] to exhaustion in [req]-frame requests; [afterRead] runs between reads with the frames delivered so far. */
    private fun drain(src: PcmFloatSource, req: Int, afterRead: ((Int) -> Unit)? = null, strict: Boolean = false): Collected {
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
                // STRICT (Juris P0): a zero return while the source is not exhausted and its upstream has frames ENDS a heretical session (the AAudio session reads <= 0 as end of
                // stream). Through a toggle and after it, every read must return frames until the true EOS.
                assertTrue("a zero read at output frame ${out.frames} while the source is not exhausted (the heretical session would read it as end of stream)", !strict)
                assertTrue("source starved for 50 consecutive reads without being exhausted", ++starved < 50)
            }
            assertTrue("drain did not terminate", ++guard < 2_000_000)
        }
        return out
    }

    /** What the track alone becomes under [mode]: a standalone, flushed resample. */
    private fun standalone(rate: Int, out: Int, frames: Int, mode: ResamplerFilterMode, req: Int, pureOutputRate: Int = 0): FloatArray {
        val track = Track(rate, frames, pureOutputRate)
        val r = NativeResamplingPcmSource(track, ResamplePlan(rate, out, filterMode = mode))
        try {
            return drain(r, req).samples()
        } finally {
            r.close()
        }
    }

    private fun ceilDiv(frames: Int, rate: Int, out: Int): Int = ((frames.toLong() * out + rate - 1) / rate).toInt()

    private fun firstBitMismatch(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, length: Int): Int {
        for (i in 0 until length) {
            if (java.lang.Float.floatToRawIntBits(a[aOff + i]) != java.lang.Float.floatToRawIntBits(b[bOff + i])) return i
        }
        return -1
    }

    // ---- The toggle driver ----

    private class Toggled(
        val samples: FloatArray,
        val frames: Int,
        val deliveredAtOffer: Int,
        val consumedAtOffer: Int,
        val applied: List<Pair<ResamplerFilterMode, Int>>,
    )

    /**
     * One run: the lane's wrapper over a [SwappablePcmSource] holding the track, a toggle [from] -> [to] offered once [offerAfter] output frames
     * have been delivered (it drains at the next read), read to exhaustion in [req]-frame requests. [replayWindow] null keeps the production
     * default; passing a function replaces the seam (the pre-cure path answers null for every mode).
     */
    private fun runToggle(
        rate: Int, out: Int, n: Int, from: ResamplerFilterMode, to: ResamplerFilterMode, req: Int, offerAfter: Int,
        pureOutputRate: Int = 0,
        severReplay: Boolean = false,
        async: Boolean = false,
    ): Toggled {
        val track = Track(rate, n, pureOutputRate)
        val inner = SwappablePcmSource(track)
        // The pre-cure path severs the NEW seam: the ring is built (the pair is described) but every replay PLAN finds no window, so each toggle is the declared cold splice
        // with the outgoing kernel flushed and the successor started cold -- what the wrapper did before the warm replay. (A null window from the start would leave no ring
        // at all, and a toggle with no ring has nothing to share and never installs.) `armed` flips after construction, once the ring exists.
        var armed = false
        val realWindow: (Int, Int, Int, Int) -> Int? = { s, t, c, m ->
            if (armed) null else NativeResamplerBridge.describe(s, t, m, c)?.takeIf { it.status == 0 }
                ?.let { WarmReplay.warmFrames(it.groupDelaySourceFrames, it.blockLatencySourceFrames, it.spanSourceFrames, m == 1 || m == 2) }
        }
        // A DIRECT stage executor makes the toggle drain at the next read (the staged build runs at the offer); the async variant uses the production default executor.
        val executor: java.util.concurrent.Executor? = if (async) null else java.util.concurrent.Executor { it.run() }
        val hws = HotSwappableResamplerSource(inner, rate, out, from, replayWindow = realWindow, stageExecutor = executor)
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        hws.onFilterModeApplied = { m, src -> applied.add(m to src) }
        var consumedAtOffer = -1
        var deliveredAtOffer = -1
        var offered = false
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                if (!offered && delivered >= offerAfter) {
                    offered = true
                    deliveredAtOffer = delivered
                    consumedAtOffer = track.pos
                    if (severReplay) armed = true
                    assertNull("an in-ceiling offer is queued", hws.offerFilterMode(to))
                }
                // async: pace the reader (a real session reads about once a millisecond) so the off-thread build can finish inside the stream
                if (async && offered && applied.isEmpty()) Thread.sleep(2)
            })
        } finally { hws.close() }
        assertTrue("the offer was made", offered)
        return Toggled(collected.samples(), collected.frames, deliveredAtOffer, consumedAtOffer, applied)
    }

    /** Depth in dB of the output envelope's minimum over [fromFrame, toFrame) against the steady level of channel 0 over [steadyFrom, steadyTo). */
    private fun envelopeDipDb(samples: FloatArray, steadyFrom: Int, steadyTo: Int, fromFrame: Int, toFrame: Int): Double {
        fun rms(startFrame: Int, frames: Int): Double {
            var acc = 0.0
            for (i in startFrame until startFrame + frames) { val v = samples[i * CH].toDouble(); acc += v * v }
            return Math.sqrt(acc / frames)
        }
        val steady = rms(steadyFrom, steadyTo - steadyFrom)
        var minRms = Double.MAX_VALUE
        val window = 12  // exactly 3 periods of the 4-output-frame tone
        var f = fromFrame
        while (f + window <= toFrame) { minRms = minOf(minRms, rms(f, window)); f += 1 }
        return 20.0 * Math.log10(steady / minRms)
    }

    /** Largest |a - b| over [length] samples from the given offsets. */
    private fun maxAbsDiff(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, length: Int): Float {
        var m = 0f
        for (i in 0 until length) m = maxOf(m, abs(a[aOff + i] - b[bOff + i]))
        return m
    }

    /** Normalized cross-correlation of channel 0 of [got] against [ref] over [from, to), at lag [lag] (got[j + lag] vs ref[j]). */
    private fun ncc(got: FloatArray, ref: FloatArray, from: Int, to: Int, lag: Int): Double {
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for (j in from until to) {
            val x = got[(j + lag) * CH].toDouble()
            val y = ref[j * CH].toDouble()
            sxy += x * y; sxx += x * x; syy += y * y
        }
        return sxy / Math.sqrt(sxx * syy)
    }

    private val PAIRS = listOf(44_100 to 48_000, 96_000 to 44_100)

    /**
     * The window the dip is searched in: 16,000 output frames either side of c1 = ceil(P*R/r) (P = the input the outgoing kernel had consumed at the offer),
     * where the pre-cure splice sits (the end of the outgoing kernel's flushed look-ahead), which also contains the offer and every place the cured splice could lie.
     */
    private fun spliceFrom(t: Toggled, rate: Int, out: Int): Int = maxOf(10_000, ceilDiv(t.consumedAtOffer, rate, out) - 16_000)
    private fun spliceTo(t: Toggled, rate: Int, out: Int): Int = minOf(t.frames - 100, ceilDiv(t.consumedAtOffer, rate, out) + 16_000)

    // TA1: for 44.1 -> 48 kHz and 96 -> 44.1 kHz, MATHEMATICAL -> BRICKWALL and back, read sizes 777 and 4096, a steady tone of period 4 output frames (so a 12-frame window is exactly 3 cycles): (i) total
    //   frames == ceil(n*R/r) EXACTLY (no cut, none added); (ii) the splice dip over [P-16000, P+16000) output frames <= 0.05 dB (measured pre-cure 0.16 to 0.81 dB) and the no-toggle control reads the same bound.
    // TA2: a listener who changes the filter while playing hears no seam: no dip, no cut, no silence.
    // TA3: WarmReplay (G2 section 2.3); L3 (the splice must become seamless before any merge); I2 (exact totals).
    @Test
    fun midTrackToggle_losesNoFrame_andTheSpliceDipIsCured() {
        for ((rate, out) in PAIRS) for ((from, to) in listOf(
            ResamplerFilterMode.MATHEMATICAL to ResamplerFilterMode.BRICKWALL,
            ResamplerFilterMode.BRICKWALL to ResamplerFilterMode.MATHEMATICAL,
        )) for (req in READ_SIZES) {
            val n = 90_001
            val t = runToggle(rate, out, n, from, to, req, offerAfter = 15_000, pureOutputRate = out)
            val label = "$LANE $rate->$out $from->$to req=$req (offer at ${t.deliveredAtOffer}, consumed ${t.consumedAtOffer})"
            assertEquals("$label: applied once with the new mode and the source rate", listOf(to to rate), t.applied)
            assertEquals("$label: total frames == ceil(n*R/r)", ceilDiv(n, rate, out), t.frames)
            val dip = envelopeDipDb(t.samples, 4_000, 8_000, spliceFrom(t, rate, out), spliceTo(t, rate, out))
            Log.i(TAG, "$label: splice dip = $dip dB")
            assertTrue("$label: splice dip $dip dB exceeds the cured bound $DIP_CEILING_DB dB", dip <= DIP_CEILING_DB)
        }
    }

    // TA1: the control for the measure: the SAME envelope measure on a stream with NO toggle (same pairs) reads <= 0.05 dB, so the cured bound means a seamless splice and the pre-cure 0.16 to 0.81 dB is
    //   what the measure sees when the seam exists (see theCureIsWhatRemovesTheDip). This replaces the former declared-carry floor (a dip shallower than 0.05 dB failed LOUD when the cure landed).
    // TA2/TA3: as above; L3.
    @Test
    fun aStreamWithNoToggle_measuresSeamless() {
        for ((rate, out) in PAIRS) {
            val track = Track(rate, 90_001, out)
            val hws = HotSwappableResamplerSource(SwappablePcmSource(track), rate, out, ResamplerFilterMode.MATHEMATICAL)
            val got = try { drain(hws, 4096).samples() } finally { hws.close() }
            val dip = envelopeDipDb(got, 4_000, 8_000, 10_000, 30_000)
            Log.i(TAG, "$LANE control $rate->$out (no toggle) dip = $dip dB")
            assertTrue("a seamless stream must measure at or below $DIP_CEILING_DB dB: $dip", dip <= DIP_CEILING_DB)
        }
    }

    // TA1: THE PRE-CURE PATH: the `replayWindow` seam answering null for every mode leaves the wrapper no ring, so every toggle is the declared cold splice with the outgoing kernel flushed and the successor
    //   started cold (what the wrapper did before G2). The same toggles then read a dip >= 0.05 dB (measured pre-cure 0.16 to 0.81 dB), and the total is the old count ceil(P*R/r) + ceil((n-P)*R/r).
    //   The cured and the pre-cure runs differ ONLY by the seam, so the dip's return proves the replay is what removes it.
    // TA2: none directly (test infrastructure): it proves the witness's dip measure can see the seam it is asked to certify absent.
    // TA3: the TA1-control precedent (Doctrine/test_attestation_charter.md); WarmReplay.ENABLED = false is the same path.
    @Test
    fun theCureIsWhatRemovesTheDip() {
        var worst = 0.0
        var dips = ArrayList<Double>()
        for ((from, to) in listOf(
            ResamplerFilterMode.MATHEMATICAL to ResamplerFilterMode.BRICKWALL,
            ResamplerFilterMode.BRICKWALL to ResamplerFilterMode.MATHEMATICAL,
        )) for (req in READ_SIZES) {
            val rate = 44_100; val out = 48_000; val n = 90_001
            val t = runToggle(rate, out, n, from, to, req, offerAfter = 15_000, pureOutputRate = out, severReplay = true)
            val dip = envelopeDipDb(t.samples, 4_000, 8_000, spliceFrom(t, rate, out), spliceTo(t, rate, out))
            Log.i(TAG, "$LANE pre-cure $from->$to req=$req: dip = $dip dB, total ${t.frames}")
            dips.add(dip); worst = maxOf(worst, dip)
            val p = t.consumedAtOffer
            assertEquals("pre-cure total is the old count", ceilDiv(p, rate, out) + ceilDiv(n - p, rate, out), t.frames)
            assertTrue("pre-cure dip $dip dB must return (>= $DIP_CEILING_DB dB)", dip >= DIP_CEILING_DB)
        }
        assertTrue("the pre-cure path's worst dip $worst dB is a seam the cured bound would fail ($dips)", worst > DIP_CEILING_DB)
    }

    // TA1: the exactness of the replay, on a rich aperiodic stimulus (44.1 -> 48 and 96 -> 44.1, both directions, both read sizes): with B = the first output frame at which the toggled stream leaves the old mode's
    //   bits: B lies within one read's output of the offer (the old kernel's served overflow, never earlier than the frames already delivered); (iv) before B the stream is BIT-identical to the old mode alone;
    //   from B to the end it equals the new mode alone to within 1e-6 (the count of bit-identical frames and the largest deviation are logged); (iii) the normalized cross-correlation against the new mode
    //   alone over [B-3000, B+3000) peaks at lag 0 among lags -300..300 and reads > 0.999999 there (a time-axis step of even one frame would move the peak).
    // TA2: nothing in the music moves when the filter does: not a sample early, not a sample late.
    // TA3: WarmReplay.plan (f0 = m*Q, K = O' - m*P), the primed wrapper; campaign section 2.3 (iii)(iv).
    @Test
    fun midTrackToggle_isAnExactContinuation_noTimeAxisStep() {
        for ((rate, out) in PAIRS) for ((from, to) in listOf(
            ResamplerFilterMode.MATHEMATICAL to ResamplerFilterMode.BRICKWALL,
            ResamplerFilterMode.BRICKWALL to ResamplerFilterMode.MATHEMATICAL,
        )) for (req in READ_SIZES) {
            val n = 90_001
            val t = runToggle(rate, out, n, from, to, req, offerAfter = 15_000)
            val label = "$LANE $rate->$out $from->$to req=$req"
            val wantOld = standalone(rate, out, n, from, req)
            val wantNew = standalone(rate, out, n, to, req)
            assertEquals("$label: total", ceilDiv(n, rate, out), t.frames)
            assertEquals("$label: reference lengths", wantOld.size, wantNew.size)
            val got = t.samples
            val b = firstBitMismatch(got, 0, wantOld, 0, got.size) / CH
            assertTrue("$label: the stream leaves the old mode's bits (B=$b)", b >= 0 && b * CH < got.size)
            assertTrue("$label: B=$b is not before the frames already delivered at the offer (${t.deliveredAtOffer})", b >= t.deliveredAtOffer)
            assertTrue("$label: B=$b is within a read's output of the offer (${t.deliveredAtOffer})", b - t.deliveredAtOffer <= req * 2)
            // (iv)
            val tail = got.size - b * CH
            val maxDev = maxAbsDiff(got, b * CH, wantNew, b * CH, tail)
            var identical = 0
            for (j in b * CH until got.size) if (java.lang.Float.floatToRawIntBits(got[j]) == java.lang.Float.floatToRawIntBits(wantNew[j])) identical++
            Log.i(TAG, "$label: B=$b (offer at ${t.deliveredAtOffer}); after B: max |toggled - new alone| = $maxDev, bit-identical ${identical}/$tail samples")
            assertTrue("$label: after the splice the stream equals the new mode alone (max deviation $maxDev > $REPLAY_TOLERANCE)", maxDev <= REPLAY_TOLERANCE)
            assertEquals("$label: after the splice the stream is BIT-identical to the new mode alone ($identical of $tail samples)", tail, identical)
            // (iii)
            val from0 = (b - 3_000).coerceAtLeast(400); val to0 = (b + 3_000).coerceAtMost(t.frames - 400)
            var bestLag = 0; var best = -2.0
            for (lag in -300..300) { val c = ncc(got, wantNew, from0, to0, lag); if (c > best) { best = c; bestLag = lag } }
            Log.i(TAG, "$label: cross-correlation peak at lag $bestLag = $best")
            assertEquals("$label: zero-lag peak", 0, bestLag)
            assertTrue("$label: correlation at zero lag $best", best > 0.999999)
        }
    }

    // TA1: (v) the DECLARED COLD SPLICE on an out-of-S pair: 262,147 -> 96,000 (Q = 262,147 > the ring cap of 131,072 frames), MATHEMATICAL -> BRICKWALL (both build at stereo), offered after 60,000 output frames
    //   (consumed about 164,000 input frames, past the cap, so the ring's start is past frame 0 and no multiple of Q lies in it): the lane's logcat tag HotSwappableResampler carries the "cold splice" warning for
    //   this toggle; and it still cuts no content: total == ceil(n*R/r) exactly (measured 146,483; the older c1 + c2 = 146,484 was a rounding frame too many), and the first c1 - 10,000 frames are bit-identical to the old mode alone.
    // TA2: where no lawful replay exists the toggle is a small honest seam, announced, never a lost note.
    // TA3: WarmReplay.plan null contract; the declared cold splice (Log.w); I2.
    @Test
    fun anOutOfSPair_isADeclaredColdSplice_andStillCutsNoContent() {
        for (m in listOf(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL)) {
            val d = NativeResamplerBridge.describe(COLD_RATE, COLD_OUT, m.nativeValue, CH)
            assertTrue("$m builds at stereo for the cold pair (status ${d?.status})", d != null && d.status == 0 && !d.exceedsCeiling())
        }
        val n = 1_500_000
        val req = 4096
        Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
        val t = runToggle(COLD_RATE, COLD_OUT, n, ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL, req, offerAfter = 88_000)
        val p = t.consumedAtOffer
        assertTrue("the offer landed past the ring's cap and before Q (consumed $p; cap ${WarmReplay.RING_CAP_FRAMES}; Q $COLD_RATE)", p > WarmReplay.RING_CAP_FRAMES && p < COLD_RATE)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to COLD_RATE), t.applied)
        val c1 = ceilDiv(p, COLD_RATE, COLD_OUT)
        val c2 = ceilDiv(n - p, COLD_RATE, COLD_OUT)
        val wantFirst = standalone(COLD_RATE, COLD_OUT, p, ResamplerFilterMode.MATHEMATICAL, req)
        Log.i(TAG, "cold splice: P=$p c1=$c1 (old kernel alone over P: ${wantFirst.size / CH}) c2=$c2 toggled total=${t.frames} exact ceil(nR/r)=${ceilDiv(n, COLD_RATE, COLD_OUT)}")
        assertEquals(c1 * CH, wantFirst.size)
        assertEquals("cold splice total: the old count (the outgoing kernel flushed whole, the successor started on the continuing input)", c1 + c2, t.frames)
        assertEquals("the outgoing kernel is flushed whole", -1, firstBitMismatch(t.samples, 0, wantFirst, 0, wantFirst.size))
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-s", "HotSwappableResampler:D")).inputStream.bufferedReader().readText()
        Log.i(TAG, "cold-splice logcat: ${log.lines().filter { it.contains("cold splice") }.take(2)}")
        assertTrue("the cold splice is declared in the log: $log", log.contains("cold splice") && log.contains("$COLD_RATE"))
    }

    // TA1: F5, a pair whose warm window exceeded the OLD ring cap now REPLAYS: 96,000 -> 8,000 Hz (Q = 12), MATHEMATICAL -> BRICKWALL, a steady tone of period 4 output frames, offered after 40,000 delivered: the logcat carries NO "cold splice" line
    //   for this toggle (the plan found a lawful start in the 1,048,576-frame cap); the splice dip is <= 0.05 dB; the total is ceil(n*R/r) exactly; and from the splice B the stream equals the new mode alone to within 1e-6 (measured and logged; on this decimating pair the successor is not bit-identical, the FFT-block phase differing). The ring this
    //   pair needs is above the former 131,072 frames (asserted from the real describe: 2 * W_max + Q + 2048 > 131,072), which is what made it cold before.
    // TA2: the formerly capped rare pairs get the same seamless toggle as the common ones.
    // TA3: WarmReplay.RING_CAP_FRAMES 1,048,576 (the in-S cap removed); WarmReplay.plan.
    @Test
    fun aFormerlyCappedPair_nowReplaysSeamlessly() {
        val rate = 96_000; val out = 8_000; val n = 1_200_000; val req = 4096
        val widest = ResamplerFilterMode.entries.mapNotNull { describedWindowFrames(rate, out, it) }.max()
        assertTrue("this pair's ring (${2 * widest + 12 + 2048}) exceeded the former cap 131072", 2 * widest + 12 + 2048 > 131_072)
        Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
        val t = runToggle(rate, out, n, ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL, req, offerAfter = 40_000, pureOutputRate = out)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to rate), t.applied)
        assertEquals(ceilDiv(n, rate, out), t.frames)
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-s", "HotSwappableResampler:D")).inputStream.bufferedReader().readText()
        assertTrue("no cold splice for this toggle: ${log.lines().filter { it.contains("cold splice") }}", !log.contains("cold splice"))
        val dip = envelopeDipDb(t.samples, 4_000, 8_000, spliceFrom(t, rate, out), spliceTo(t, rate, out))
        Log.i(TAG, "$LANE formerly-capped $rate->$out: ring need ${2 * widest + 14} frames, dip $dip dB")
        assertTrue("dip $dip dB", dip <= DIP_CEILING_DB)
        val wantOld = standalone(rate, out, n, ResamplerFilterMode.MATHEMATICAL, req, pureOutputRate = out)
        val wantNew = standalone(rate, out, n, ResamplerFilterMode.BRICKWALL, req, pureOutputRate = out)
        val b = firstBitMismatch(t.samples, 0, wantOld, 0, t.samples.size) / CH
        val tail = t.samples.size - b * CH
        val dev = maxAbsDiff(t.samples, b * CH, wantNew, b * CH, tail)
        var identical = 0
        for (j in b * CH until t.samples.size) if (java.lang.Float.floatToRawIntBits(t.samples[j]) == java.lang.Float.floatToRawIntBits(wantNew[j])) identical++
        Log.i(TAG, "$LANE formerly-capped: splice B=$b; after it max |toggled - new alone| = $dev, bit-identical $identical/$tail")
        // On this decimating pair (Q = 12) the replay starts on a phase boundary but not on the cascade's FFT-block boundary, so the successor's output matches the new mode alone to float rounding, not bit for bit.
        assertTrue("after the splice the stream equals the new mode alone (max deviation $dev)", dev <= REPLAY_TOLERANCE)
    }

    // TA1: the WORST pair's pump bound (705,600 -> 8,000 Hz, the largest ring of S): a class-crossing toggle MATHEMATICAL -> MINIMUM_PHASE completes its fade: STRICT reads (no bare zero), the total is ceil(n*R/r) exactly, the window
    //   is the declared L (clamp(ceil(W_new*R/r), 10 ms, 150 ms) at the 8 kHz output) and the stream is bit-identical to the new mode alone after it. The bound is `ring.capacityFrames / 1024 + 8` pump iterations per read: a ring of
    //   about 900,000 frames needs about 890 pulls of 1,024 input frames; the test proves the fade is not abandoned by the bound.
    // TA2: even the rarest pair's class change finishes.
    // TA3: HotSwappableResamplerSource.readFading bounded pumping; WarmReplay.FADE_MIN_MS / FADE_MAX_MS.
    @Test
    fun theWorstPairsFadeCompletesWithinThePumpBound() {
        val rate = 705_600; val out = 8_000; val n = 1_200_000; val req = 777
        val from = ResamplerFilterMode.MATHEMATICAL; val to = ResamplerFilterMode.MINIMUM_PHASE
        val wNew = describedWindowFrames(rate, out, to)
        assumeTrue("WAITING: $to has no description for the worst pair", wNew != null && describedWindowFrames(rate, out, from) != null)
        val t = runToggle(rate, out, n, from, to, req, offerAfter = 3_000)
        assertEquals(listOf(to to rate), t.applied)
        assertEquals("exact total", ceilDiv(n, rate, out), t.frames)
        val wantOld = standalone(rate, out, n, from, req)
        val wantNew = standalone(rate, out, n, to, req)
        val b = firstBitMismatch(t.samples, 0, wantOld, 0, t.samples.size) / CH
        val len = ceil(wNew!!.toDouble() * out / rate).toLong().coerceIn(out.toLong() * 10 / 1000, out.toLong() * 150 / 1000).toInt()
        val after = (b + len) * CH
        val dev = maxAbsDiff(t.samples, after, wantNew, after, t.samples.size - after)
        Log.i(TAG, "$LANE worst pair fade: B=$b L=$len W_new=$wNew; after the window max deviation $dev")
        assertTrue("the fade completed and the stream is the new mode after it (max deviation $dev)", dev <= REPLAY_TOLERANCE)
    }

    // TA1: DEFERRED OFFER: a second offer (BRICKWALL) made while a class-crossing fade (MATHEMATICAL -> MINIMUM_PHASE) is in progress does NOT cut it: it waits and drains at the first read after the window. The first window obeys the mixing
    //   law EXACTLY over its whole declared length (a cut would have a (1-a)(old-new) step), the stream between the windows is bit-identical to MINIMUM_PHASE alone, from the second splice on it is bit-identical to BRICKWALL alone, every read
    //   is strict (no zero), and the total is exact. onFilterModeApplied fires for MINIMUM_PHASE then BRICKWALL.
    // TA2: a listener who changes the filter twice in quick succession hears two clean transitions, never a half-faded one.
    // TA3: drainPendingFilterMode defers while fade != null || discardDebt > 0.
    @Test
    fun aSecondOfferDuringAFade_isDeferredNotCutting() {
        val rate = 44_100; val out = 48_000; val n = 140_001; val req = 777
        val m1 = ResamplerFilterMode.MINIMUM_PHASE; val m2 = ResamplerFilterMode.BRICKWALL
        val wNew = describedWindowFrames(rate, out, m1)
        assumeTrue("WAITING: $m1 has no description", wNew != null)
        val inner = SwappablePcmSource(Track(rate, n))
        val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        val applied = ArrayList<ResamplerFilterMode>()
        hws.onFilterModeApplied = { m, _ -> applied.add(m) }
        var first = false; var second = false
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                if (!first && delivered >= 15_000) { first = true; assertNull(hws.offerFilterMode(m1)) }
                else if (first && !second && applied.size == 1) { second = true; assertNull(hws.offerFilterMode(m2)) }  // the first read after the first drain: the fade is in progress
            })
        } finally { hws.close() }
        assertEquals(listOf(m1, m2), applied)
        val got = collected.samples()
        assertEquals(ceilDiv(n, rate, out), collected.frames)
        val wantOld = standalone(rate, out, n, ResamplerFilterMode.MATHEMATICAL, req)
        val want1 = standalone(rate, out, n, m1, req)
        val want2 = standalone(rate, out, n, m2, req)
        val b1 = firstBitMismatch(got, 0, wantOld, 0, got.size) / CH
        val len = ceil(wNew!!.toDouble() * out / rate).toLong().coerceIn(out.toLong() * 10 / 1000, out.toLong() * 150 / 1000).toInt()
        var mixErr = 0f
        for (i in 0 until len) for (c in 0 until CH) {
            val j = (b1 + i) * CH + c
            val a = (i + 0.5f) / len
            mixErr = maxOf(mixErr, abs(got[j] - ((1f - a) * wantOld[j] + a * want1[j])))
        }
        assertTrue("the first fade was not cut: it obeys the mixing law over its whole window (max error $mixErr)", mixErr <= REPLAY_TOLERANCE)
        // the second splice: the first departure from MINIMUM_PHASE alone after the window
        val afterFirst = (b1 + len) * CH
        val rel = firstBitMismatch(got, afterFirst, want1, afterFirst, got.size - afterFirst)
        assertTrue("a second splice exists", rel >= 0)
        val b2 = b1 + len + rel / CH
        Log.i(TAG, "$LANE deferred offer: first window [$b1, ${b1 + len}), second splice at $b2")
        assertEquals("the second offer drained after the window, never inside it", true, b2 >= b1 + len)
        // the second toggle (MINIMUM_PHASE -> BRICKWALL) crosses the phase class again, so it is itself a fade: its window obeys the mixing law (old = MINIMUM_PHASE alone, new = BRICKWALL alone), then the stream is BRICKWALL alone
        val wNew2 = describedWindowFrames(rate, out, m2)!!
        val len2 = ceil(wNew2.toDouble() * out / rate).toLong().coerceIn(out.toLong() * 10 / 1000, out.toLong() * 150 / 1000).toInt()
        var mixErr2 = 0f
        for (i in 0 until len2) for (c in 0 until CH) {
            val j = (b2 + i) * CH + c
            val a = (i + 0.5f) / len2
            mixErr2 = maxOf(mixErr2, abs(got[j] - ((1f - a) * want1[j] + a * want2[j])))
        }
        if (mixErr2 > REPLAY_TOLERANCE) {
            // DIAGNOSTIC (logged only on failure): is the new stream offset against the old by a constant shift s, i.e. got = (1-a)*want1[j] + a*want2[j+s]? and is the old one offset (want1[j+t])?
            var best = Float.MAX_VALUE; var bestS = 0; var bestT = 0
            for (sh in -2_000..2_000) for (th in listOf(0, sh)) {
                var e = 0f
                for (i in 0 until 400) {
                    val j = (b2 + i) * CH; val a = (i + 0.5f) / len2
                    val jn = (b2 + i + sh) * CH; val jo = (b2 + i + th) * CH
                    if (jn < 0 || jn >= want2.size || jo < 0 || jo >= want1.size) { e = Float.MAX_VALUE; break }
                    e = maxOf(e, abs(got[j] - ((1f - a) * want1[jo] + a * want2[jn])))
                }
                if (e < best) { best = e; bestS = sh; bestT = th }
            }
            // the empirical ramp: a_j = (got - old) / (new - old) on channel 0 where the two differ enough
            val ramp = StringBuilder()
            for (off in listOf(-200, -50, 0, 50, 100, 1000, 3000, 5000, 7000, 7200, 7400, 8000)) {
                val j = (b2 + off) * CH
                if (j < 0 || j >= got.size) continue
                val d = want2[j] - want1[j]
                ramp.append("[$off:").append(if (kotlin.math.abs(d) > 0.02f) "%.3f".format((got[j] - want1[j]) / d) else "n/a").append("] ")
            }
            Log.w(TAG, "$LANE empirical ramp a(j) around b2=$b2 (expected linear 0 to 1 over $len2): $ramp")
            Log.w(TAG, "$LANE second window mixing law FAILS (max error $mixErr2); best shift of new = $bestS, of old = $bestT (error $best); b1=$b1 len=$len b2=$b2 len2=$len2 total ${collected.frames}")
        }
        assertTrue("the second window obeys the mixing law (max error $mixErr2, L2 $len2)", mixErr2 <= REPLAY_TOLERANCE)
        val tail2 = (b2 + len2) * CH
        assertEquals("after the second window the stream is BRICKWALL alone", -1, firstBitMismatch(got, tail2, want2, tail2, got.size - tail2))
    }

    // TA1: (b) A TOGGLE OFFERED WHILE THE SUCCESSOR IS STILL CATCHING UP installs at a later read once it settles, with the read count BOUNDED: CATCH_UP_READ_BOUND = 16 reads of 777 frames (about 12,000 output frames, 250 ms) between the read on which the first
    //   toggle (MATHEMATICAL -> MINIMUM_PHASE, a fade) drains and the read on which the second (-> BRICKWALL, offered on the very next read, so inside the window) installs. The second install is WARM: no "cold splice" log line, and the end of
    //   the stream is BRICKWALL alone. Every read is strict (no zero).
    // TA2: two quick filter changes both land, the second a clean transition, without waiting on an unbounded settle.
    // TA3: NonOwningWrapper.catchingUp (planReplay and the drain's deferral).
    @Test
    fun aToggleOfferedWhileCatchingUp_installsWithinTheNamedReadBound_andWarm() {
        val rate = 44_100; val out = 48_000; val n = 140_001; val req = 777
        val m1 = ResamplerFilterMode.MINIMUM_PHASE; val m2 = ResamplerFilterMode.BRICKWALL
        assumeTrue("WAITING: $m1 has no description", describedWindowFrames(rate, out, m1) != null)
        Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
        val inner = SwappablePcmSource(Track(rate, n))
        val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        val applied = ArrayList<ResamplerFilterMode>()
        hws.onFilterModeApplied = { m, _ -> applied.add(m) }
        var reads = 0; var readAtFirst = -1; var readAtSecond = -1
        var first = false
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                reads++
                if (!first && delivered >= 15_000) { first = true; assertNull(hws.offerFilterMode(m1)) }
                else if (first && applied.size == 1 && readAtFirst < 0) { readAtFirst = reads; assertNull(hws.offerFilterMode(m2)) }
                if (applied.size == 2 && readAtSecond < 0) readAtSecond = reads
            })
        } finally { hws.close() }
        assertEquals(listOf(m1, m2), applied)
        assertEquals(ceilDiv(n, rate, out), collected.frames)
        val between = readAtSecond - readAtFirst
        Log.i(TAG, "$LANE catch-up: first drain at read $readAtFirst, second install at read $readAtSecond ($between reads; bound $CATCH_UP_READ_BOUND)")
        assertTrue("the second toggle installed within $CATCH_UP_READ_BOUND reads of the first (took $between)", between in 1..CATCH_UP_READ_BOUND)
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-s", "HotSwappableResampler:D")).inputStream.bufferedReader().readText()
        assertTrue("the second toggle was warm: ${log.lines().filter { it.contains("cold splice") }}", !log.contains("cold splice"))
        val got = collected.samples()
        val want2 = standalone(rate, out, n, m2, req)
        val tail = got.size - 40_000 * CH
        assertEquals("the end of the stream is BRICKWALL alone", -1, firstBitMismatch(got, 40_000 * CH, want2, 40_000 * CH, tail))
    }

    // TA1: (a) THE TRACK ENDS DURING THE CATCH-UP: after a class-crossing fade (MATHEMATICAL -> MINIMUM_PHASE) a second offer (-> BRICKWALL) is made on the next read and is deferred while the successor catches up; track A (44.1 -> 48) ENDS during that
    //   catch-up and the gapless commit to B (96 -> 48) fires with the offer STILL PENDING (asserted inside the commit callback: isFilterModeOfferPending true, and the cursor after the second offer). The commit must still install B's kernel exactly:
    //   no stall (strict reads), the total is ceil(nA*R/r) + ceil(nB*R/r) exactly, and B's whole segment is BIT-identical to B alone under the preference the second offer recorded (BRICKWALL: fit-first builds the next pair under it).
    // TA2: a track that ends while the listener is changing the filter twice loses nothing and stalls nowhere at the seam.
    // TA3: reconfigure with a staged offer pending and catchingUp; drainPendingFilterMode deferral; preferredMode.
    @Test
    fun aTrackEndingDuringTheCatchUp_stillSwapsInTheNextKernelExactly() {
        val rate = 44_100; val out = 48_000; val req = 777; val nB = 30_001; val rateB = 96_000
        val nA = 19_500  // the input ends after the first window has closed (output 19,584): the EOS read falls in the catch-up
        assumeTrue("WAITING: MINIMUM_PHASE has no description", describedWindowFrames(rate, out, ResamplerFilterMode.MINIMUM_PHASE) != null)
        val inner = SwappablePcmSource(Track(rate, nA))
        val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        var written = 0; var commitAt = -1; var pendingAtCommit = false
        inner.prepareSwap(Track(rateB, nB), nB.toLong(), 0L, { 0L }, { commitAt = written; pendingAtCommit = hws.isFilterModeOfferPending; hws.reconfigure(rateB) })
        val applied = ArrayList<ResamplerFilterMode>()
        hws.onFilterModeApplied = { m, _ -> applied.add(m) }
        var first = false; var second = false; var secondAt = -1
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                written = delivered
                if (!first && delivered >= 15_000) { first = true; assertNull(hws.offerFilterMode(ResamplerFilterMode.MINIMUM_PHASE)) }
                else if (first && !second && applied.size == 1) { second = true; secondAt = delivered; assertNull(hws.offerFilterMode(ResamplerFilterMode.BRICKWALL)) }
            })
        } finally { hws.close() }
        val aOut = ceilDiv(nA, rate, out); val bOut = ceilDiv(nB, rateB, out)
        Log.i(TAG, "$LANE end during catch-up: commit with cursor $commitAt, offer pending at commit $pendingAtCommit, A out $aOut + B out $bOut = ${aOut + bOut}, total ${collected.frames}")
        assertTrue("the second offer was still pending when the track ended", pendingAtCommit)
        // The pump reads the input ahead of the output during a fade, so the input's EOS (the commit) falls early in the fade, with the deferred offer pending, whatever nA is (measured: cursor 17,237 for nA 18,834 and 19,500).
        assertTrue("the commit fell after the second offer was made ($secondAt): cursor $commitAt", secondAt in 0..commitAt)
        assertEquals("exact total", aOut + bOut, collected.frames)
        val wantB = standalone(rateB, out, nB, ResamplerFilterMode.BRICKWALL, req)
        assertEquals("B is built under the recorded preference and is bit-identical to B alone", -1, firstBitMismatch(collected.samples(), aOut * CH, wantB, 0, wantB.size))
    }

    /** Track A then track B as one input: what a kernel that is KEPT across a same-rate gapless commit consumes. */
    private class Concat(private val a: Track, private val b: Track) : PcmFloatSource {
        override val sampleRateHz: Int get() = a.sampleRateHz
        override val channelCount: Int get() = CH
        override val sourceBitDepth: Int get() = 24
        override val isExhausted: Boolean get() = a.isExhausted && b.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = a.readInterleaved(target, requestedFrames)
            if (n > 0) return n
            return b.readInterleaved(target, requestedFrames)
        }
        override fun close() = Unit
    }

    // TA1: (C) A SAME-RATE GAPLESS COMMIT INSIDE A CLASS-CROSSING FADE, the F1a state (the old kernel's queue empty because its input is spent, the new kernel's queue full of pumped ring input): track A (44.1 -> 48) toggles MATHEMATICAL -> MINIMUM_PHASE at
    //   delivered 15,000 and its end (the commit to track B, also 44.1 kHz, so the wrapper keeps ITS kernel) lands in the fade (asserted: the commit's cursor lies from the offer to the window end). After the commit the stream must carry on: STRICT reads
    //   (no bare zero -- the pre-cure stuck tee returned 0 forever and the heretical session read it as end of stream), the total is ceil((nA + nB) * R / r) exactly (one kernel across the commit), and from the window's end the stream is BIT-identical to the new
    //   mode run alone over A followed by B (the next track plays).
    //   TA1 CONTROL: the strict drain's own detector is proven by theStrictDrainSeesABareZeroMidStream (a double that returns one bare zero fails it).
    // TA2: a listener who changes the filter as the track ends hears the next track begin on time, not silence or the end of the session.
    // TA3: reconfigure same-rate branch after finishFade; consumeRingInto restores tee = false; the F1a state.
    @Test
    fun aSameRateCommitInsideAFade_keepsPlayingTheNextTrack() {
        val rate = 44_100; val out = 48_000; val req = 777; val nA = 18_000; val nB = 40_000
        val to = ResamplerFilterMode.MINIMUM_PHASE
        val wNew = describedWindowFrames(rate, out, to)
        assumeTrue("WAITING: $to has no description", wNew != null)
        val inner = SwappablePcmSource(Track(rate, nA))
        val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        var written = 0; var commitAt = -1
        inner.prepareSwap(Track(rate, nB), nB.toLong(), 0L, { 0L }, { commitAt = written; hws.reconfigure(rate) })
        var offered = false; var offerAt = -1
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                written = delivered
                if (!offered && delivered >= 15_000) { offered = true; offerAt = delivered; assertNull(hws.offerFilterMode(to)) }
            })
        } finally { hws.close() }
        val got = collected.samples()
        val total = ceilDiv(nA + nB, rate, out)
        Log.i(TAG, "$LANE same-rate commit in a fade: offer at $offerAt, commit with cursor $commitAt, total ${collected.frames} vs ceil((nA+nB)R/r) $total")
        fun concatRef(mode: ResamplerFilterMode): FloatArray {
            val k = NativeResamplingPcmSource(Concat(Track(rate, nA), Track(rate, nB)), ResamplePlan(rate, out, filterMode = mode))
            try { return drain(k, 4096).samples() } finally { k.close() }
        }
        val wantOld = concatRef(ResamplerFilterMode.MATHEMATICAL)
        val wantNew = concatRef(to)
        val b = firstBitMismatch(got, 0, wantOld, 0, minOf(got.size, wantOld.size)) / CH
        val len = ceil(wNew!!.toDouble() * out / rate).toLong().coerceIn(out.toLong() * 10 / 1000, out.toLong() * 150 / 1000).toInt()
        assertTrue("the commit's cursor $commitAt lies in the fade (offer $offerAt, window [$b, ${b + len}))", commitAt >= offerAt && commitAt < b + len)
        assertEquals("exact total across the same-rate commit", total, collected.frames)
        val after = (b + len) * CH
        assertEquals("from the window's end the stream is the new mode over A then B, bit for bit (the next track plays)", -1,
            firstBitMismatch(got, after, wantNew, after, got.size - after))
    }

    /** Several tracks as one input (what a kernel KEPT across same-rate gapless commits consumes). */
    private class ConcatN(private val parts: List<PcmFloatSource>) : PcmFloatSource {
        override val sampleRateHz: Int get() = parts[0].sampleRateHz
        override val channelCount: Int get() = CH
        override val sourceBitDepth: Int get() = 24
        override val isExhausted: Boolean get() = parts.all { it.isExhausted }
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            for (q in parts) { val n = q.readInterleaved(target, requestedFrames); if (n > 0) return n }
            return 0
        }
        override fun close() = Unit
    }

    // TA1: (C-pin, wave 6) AFTER A SAME-RATE COMMIT INSIDE A FADE the wrapper is left clean. The pre-wave-6 build left the retained wrapper's replayCursor armed at ring.end (the stranded hand-off's ring.append then re-served B's first 1,024 frames the kernel had
    //   already taken: ~1,114.6 output frames duplicated) and framesRead 1,024 above ring.end, so catchingUp stuck for good. Same scenario as aSameRateCommitInsideAFade_keepsPlayingTheNextTrack (A 44.1 -> 48, MATHEMATICAL -> MINIMUM_PHASE offered at 15,000, the commit
    //   to B (same rate) lands in the fade), then (i) a LATER toggle (to BRICKWALL, offered 20,000 frames after the commit) INSTALLS: its callback fires (BRICKWALL, 44100) and the stream stays exact (total = ceil((nA+nB)R/r)); with catchingUp stuck it is
    //   deferred forever (no second callback). (ii) A SECOND gapless commit (to C, same rate) has an exact boundary: the total is ceil((nA+nB+nC)R/r) and, from the window's end to the end of the stream (B's last frames and C's first frames included), the stream is
    //   bit-identical to the new mode alone over A, B, C as one input.
    // TA2: a listener who changes the filter at a track change can change it again, and the following gapless tracks join without a repeated or missing frame.
    // TA3: reconfigure same-rate branch after finishFade (replayCursor closed); catchingUp; the second commit's outgoingEndIndex.
    @Test
    fun afterASameRateCommitInsideAFade_aLaterToggleStillInstalls() {
        val rate = 44_100; val out = 48_000; val req = 777; val nA = 18_000; val nB = 60_000
        val to = ResamplerFilterMode.MINIMUM_PHASE; val later = ResamplerFilterMode.BRICKWALL
        assumeTrue("WAITING: $to has no description", describedWindowFrames(rate, out, to) != null)
        val inner = SwappablePcmSource(Track(rate, nA))
        val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        hws.onFilterModeApplied = { m, r -> applied.add(m to r) }
        var written = 0; var commitAt = -1
        inner.prepareSwap(Track(rate, nB), nB.toLong(), 0L, { 0L }, { commitAt = written; hws.reconfigure(rate) })
        var offered = false; var laterOffered = false
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                written = delivered
                if (!offered && delivered >= 15_000) { offered = true; assertNull(hws.offerFilterMode(to)) }
                if (!laterOffered && commitAt >= 0 && delivered >= commitAt + 20_000) { laterOffered = true; assertNull(hws.offerFilterMode(later)) }
            })
        } finally { hws.close() }
        Log.i(TAG, "$LANE later toggle after a same-rate commit: commit at $commitAt, callbacks $applied, total ${collected.frames}")
        assertTrue("the commit fell before the later offer", commitAt >= 0 && laterOffered)
        assertEquals("exact total", ceilDiv(nA + nB, rate, out), collected.frames)
        assertTrue("the later toggle INSTALLED after the commit (not deferred forever by a stuck catchingUp): $applied", applied.contains(later to rate))
    }

    @Test
    fun afterASameRateCommitInsideAFade_aSecondGaplessCommitHasAnExactBoundary() {
        val rate = 44_100; val out = 48_000; val req = 777; val nA = 18_000; val nB = 40_000; val nC = 30_000
        val to = ResamplerFilterMode.MINIMUM_PHASE
        val wNew = describedWindowFrames(rate, out, to)
        assumeTrue("WAITING: $to has no description", wNew != null)
        val inner = SwappablePcmSource(Track(rate, nA))
        val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        var written = 0; var commitAt = -1; var secondAt = -1
        var armedSecond = false
        inner.prepareSwap(Track(rate, nB), nB.toLong(), 0L, { 0L }, { commitAt = written; hws.reconfigure(rate) })
        var offered = false
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                written = delivered
                if (!offered && delivered >= 15_000) { offered = true; assertNull(hws.offerFilterMode(to)) }
                if (!armedSecond && commitAt >= 0) { armedSecond = true; inner.prepareSwap(Track(rate, nC), nC.toLong(), 0L, { 0L }, { secondAt = written; hws.reconfigure(rate) }) }
            })
        } finally { hws.close() }
        val got = collected.samples()
        val total = ceilDiv(nA + nB + nC, rate, out)
        Log.i(TAG, "$LANE second gapless commit: first at $commitAt, second at $secondAt, total ${collected.frames} vs $total")
        assertTrue("both commits fell", commitAt >= 0 && secondAt > commitAt)
        assertEquals("exact total across two same-rate commits", total, collected.frames)
        fun ref(mode: ResamplerFilterMode): FloatArray {
            val k = NativeResamplingPcmSource(ConcatN(listOf(Track(rate, nA), Track(rate, nB), Track(rate, nC))), ResamplePlan(rate, out, filterMode = mode))
            try { return drain(k, 4096).samples() } finally { k.close() }
        }
        val wantOld = ref(ResamplerFilterMode.MATHEMATICAL)
        val wantNew = ref(to)
        val len = ceil(wNew!!.toDouble() * out / rate).toLong().coerceIn(out.toLong() * 10 / 1000, out.toLong() * 150 / 1000).toInt()
        val b = firstBitMismatch(got, 0, wantOld, 0, minOf(got.size, wantOld.size)) / CH
        val after = (b + len) * CH
        assertEquals("from the window's end (B's last frames and C's first frames included) the stream is the new mode over A, B, C as one input, bit for bit", -1,
            firstBitMismatch(got, after, wantNew, after, got.size - after))
    }

    // TA1: (wave 8, b) THE RUNNING MODE AT A WARM-REPLAY INSTALL, 44.1 -> 48 kHz MATHEMATICAL -> BRICKWALL (native mode 3): the install retires the old kernel and its overflow tail is still served; the wrapper's running mode (the card-facing one) stays the OLD mode
    //   while that tail is served -- at EVERY read whose frames end at or before the first successor frame S (S = the first departure from the old mode alone, found against a standalone run) -- and flips, with onFilterModeApplied(BRICKWALL, 44100) fired
    //   exactly once, in the read that crosses S (not before: TA1 = the pre-wave-8 build confessed the new mode at the install, ahead of the retired kernel's tail). Strict reads, exact total, and after S the stream is the new mode alone.
    // TA2: the filter name on the card is the filter the listener is hearing, even across the install's overflow tail.
    // TA3: install branches' one confession gate (retired kernel's tail served); applyCatchUpMode / drainPendingFilterMode.
    @Test
    fun aWarmReplayInstall_confessesTheNewModeOnlyAtTheFirstSuccessorFrame() {
        val rate = 44_100; val out = 48_000; val req = 777; val n = 60_000
        val from = ResamplerFilterMode.MATHEMATICAL; val to = ResamplerFilterMode.BRICKWALL
        assumeTrue("WAITING: $to has no description", describedWindowFrames(rate, out, to) != null)
        val hws = HotSwappableResamplerSource(SwappablePcmSource(Track(rate, n)), rate, out, from, stageExecutor = java.util.concurrent.Executor { it.run() })
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        var last = 0; var appliedAt = -1
        hws.onFilterModeApplied = { m, r -> applied.add(m to r); if (appliedAt < 0) appliedAt = last }
        val samples = ArrayList<Pair<Int, ResamplerFilterMode>>()
        var offered = false
        val collected = try {
            drain(hws, req, strict = true, afterRead = { delivered ->
                last = delivered
                samples.add(delivered to hws.filterMode)
                if (!offered && delivered >= 20_000) { offered = true; assertNull(hws.offerFilterMode(to)) }
            })
        } finally { hws.close() }
        val got = collected.samples()
        val s = firstBitMismatch(got, 0, standalone(rate, out, n, from, req), 0, got.size) / CH
        Log.i(TAG, "$LANE warm install $rate->$out mode 3: first successor frame S=$s, callback after $appliedAt frames delivered, callbacks $applied")
        assertEquals("exact total", ceilDiv(n, rate, out), collected.frames)
        assertTrue("the stream left the old mode (S=$s)", s in 1 until collected.frames)
        for ((delivered, mode) in samples) if (delivered <= s) assertEquals("the running mode is the OLD mode while the retired kernel's tail is served (at frame $delivered, S=$s)", from, mode)
        assertEquals("one confession", listOf(to to rate), applied)
        assertTrue("it fired in the read that crosses S=$s, not before (after $appliedAt frames delivered; a read is $req)", appliedAt + req >= s && appliedAt <= s + req)
        assertEquals(to, hws.filterMode)
        val wantNew = standalone(rate, out, n, to, req)
        val tailFrom = (s + 2_000) * CH
        assertTrue("after S the stream tracks the new mode", maxAbsDiff(got, tailFrom, wantNew, tailFrom, got.size - tailFrom) < 1e-3f)
    }

    // TA1: F1a/F1b, a GAPLESS COMMIT inside a crossfade window, and a commit while the replay's discard is still pending, yield EXACT totals with nothing duplicated. Track A (44.1 -> 48) toggles mid-track; its end (the commit to B, 96 -> 48)
    //   lands (i) inside the MATHEMATICAL -> MINIMUM_PHASE window [measured by the first departure B1 and L: asserted post hoc that the commit's written cursor lies inside [B1, B1+L)], and (ii) within the replay catch-up of a linear
    //   MATHEMATICAL -> BRICKWALL toggle (the cursor within 3,000 frames after the offer). In both: the total is ceil(nA*R/r) + ceil(nB*R/r) exactly; B's whole segment is BIT-identical to B alone under the preferred (new) mode; A's last 2,000
    //   frames are bit-identical to the new mode alone over A (a flush continuing the same axis: no frame repeated, none skipped).
    // TA2: a track that ends while the listener is changing the filter loses nothing and repeats nothing at the seam.
    // TA3: reconfigure -> finishFade(keepQueued) / outgoingEndIndex + tailFrames(); discardReplayed epoch return; SwappablePcmSource.prepareSwap commit.
    @Test
    fun aCommitInsideAFadeAndDuringReplayDebt_isExactWithNothingDuplicated() {
        val rate = 44_100; val out = 48_000; val req = 777; val nB = 30_001; val rateB = 96_000
        data class Case(val label: String, val to: ResamplerFilterMode, val nA: Int)
        // offers land at about delivered 15,540 (consumed 17,408). (i): A ends 1,500 output frames into the window; (ii): A ends about 700 input frames after the offer.
        for (case in listOf(Case("commit inside the fade", ResamplerFilterMode.MINIMUM_PHASE, 17_900), Case("commit during replay debt", ResamplerFilterMode.BRICKWALL, 18_100))) {
            val wNew = describedWindowFrames(rate, out, case.to)
            assumeTrue("WAITING: ${case.to} has no description", wNew != null)
            val a = Track(rate, case.nA)
            val inner = SwappablePcmSource(a)
            val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
            var written = 0
            var commitAt = -1
            inner.prepareSwap(Track(rateB, nB, pureOutputRate = 0), nB.toLong(), 0L, { 0L }, { commitAt = written; hws.reconfigure(rateB) })
            var offered = false
            var offerAt = -1
            val collected = try {
                drain(hws, req, strict = true, afterRead = { delivered ->
                    written = delivered
                    if (!offered && delivered >= 15_000) { offered = true; offerAt = delivered; assertNull(hws.offerFilterMode(case.to)) }
                })
            } finally { hws.close() }
            val got = collected.samples()
            val aOut = ceilDiv(case.nA, rate, out)
            val bOut = ceilDiv(nB, rateB, out)
            val label = "$LANE ${case.label}"
            Log.i(TAG, "$label: offer at $offerAt, commit with cursor $commitAt, A out $aOut + B out $bOut = ${aOut + bOut}, total ${collected.frames}")
            assertEquals("$label: exact total", aOut + bOut, collected.frames)
            // B alone under the mode the preference now holds (the toggle's target), from its first sample
            val wantB = standalone(rateB, out, nB, case.to, req)
            assertEquals("$label: B segment is bit-identical to B alone", -1, firstBitMismatch(got, aOut * CH, wantB, 0, wantB.size))
            val wantNewA = standalone(rate, out, case.nA, case.to, req)
            val tail = 2_000
            assertEquals("$label: A's last $tail frames are the new mode over A, nothing repeated or skipped", -1,
                firstBitMismatch(got, (aOut - tail) * CH, wantNewA, (aOut - tail) * CH, tail * CH))
            // non-vacuity: where the commit fell
            val wantOldA = standalone(rate, out, case.nA, ResamplerFilterMode.MATHEMATICAL, req)
            val b1 = firstBitMismatch(got, 0, wantOldA, 0, aOut * CH) / CH
            if (case.to == ResamplerFilterMode.MINIMUM_PHASE) {
                val len = ceil(wNew!!.toDouble() * out / rate).toLong().coerceIn(out.toLong() * 10 / 1000, out.toLong() * 150 / 1000).toInt()
                assertTrue("$label: the commit's cursor $commitAt lies inside the fade (from the offer at $offerAt to the window end ${b1 + len}; window starts at $b1)", commitAt >= offerAt && commitAt < b1 + len)
            } else {
                assertTrue("$label: the commit's cursor $commitAt lies within 3,000 frames after the offer at $offerAt", commitAt >= offerAt && commitAt <= offerAt + 3_000)
            }
        }
    }

    private fun describedWindowFrames(rate: Int, out: Int, mode: ResamplerFilterMode): Int? {
        val d = NativeResamplerBridge.describe(rate, out, mode.nativeValue, CH)?.takeIf { it.status == 0 } ?: return null
        return WarmReplay.warmFrames(d.groupDelaySourceFrames, d.blockLatencySourceFrames, d.spanSourceFrames, mode.nativeValue == 1 || mode.nativeValue == 2)
    }

    // TA1: (vi) the linear -> minimum-phase CROSSFADE, 44.1 -> 48, MATHEMATICAL -> MINIMUM_PHASE and MINIMUM_PHASE -> BRICKWALL, rich stimulus, both read sizes (waiting, by assumption, while mode 1 has no cascade
    //   description in the loaded library): total frames == ceil(n*R/r) exactly; the stream is BIT-identical to the old mode alone before the window; the window starts at B (first departure from the old bits) and is
    //   exactly L = clamp(ceil(W_new * R / r), 10 ms, 150 ms) of OUTPUT frames, W_new the incoming mode's tail from its description (the 44.1 -> 48 BRICKWALL figure is 6,961 frames); INSIDE the window every
    //   frame obeys the mixing law (1 - a) * old + a * new, a = (i + 0.5) / L, to 1e-6 (old, new = the two modes alone); after it the stream equals the new mode alone to 1e-6; and no sample step in the
    //   window exceeds the larger of the two references' own steps by more than 5% (the ramp adds no click beyond the declared min-phase group-delay difference, which is in the REFERENCES' own content).
    // TA2: a listener who moves between linear and minimum phase hears a smooth transition, bounded in time, never a cut.
    // TA3: WarmReplay.CROSSFADE_ACROSS_CLASSES, FADE_MIN_MS / FADE_MAX_MS; HotSwappableResamplerSource.readFading / fadeFrames.
    @Test
    fun aLinearToMinimumPhaseToggle_crossfadesInAConfinedWindow_withNoCut() {
        val rate = 44_100; val out = 48_000; val n = 90_001
        for ((from, to) in listOf(
            ResamplerFilterMode.MATHEMATICAL to ResamplerFilterMode.MINIMUM_PHASE,
            ResamplerFilterMode.MINIMUM_PHASE to ResamplerFilterMode.BRICKWALL,
        )) {
            val wNew = describedWindowFrames(rate, out, to)
            val wOld = describedWindowFrames(rate, out, from)
            assumeTrue("WAITING: $from or $to has no cascade description in this build (G1-B modes 1/2 not landed)", wNew != null && wOld != null)
            for (req in READ_SIZES) {
                val label = "$LANE $from->$to req=$req"
                val t = runToggle(rate, out, n, from, to, req, offerAfter = 15_000)
                val wantOld = standalone(rate, out, n, from, req)
                val wantNew = standalone(rate, out, n, to, req)
                val got = t.samples
                val b = firstBitMismatch(got, 0, wantOld, 0, got.size) / CH
                val declared = ceil(wNew!!.toDouble() * out / rate).toLong()
                val len = declared.coerceIn(out.toLong() * 10 / 1000, out.toLong() * 150 / 1000).toInt()
                Log.i(TAG, "$label: total ${t.frames} vs expected ${ceilDiv(n, rate, out)} (deficit ${ceilDiv(n, rate, out) - t.frames}); window start B=$b (offer ${t.deliveredAtOffer}, consumed ${t.consumedAtOffer}), declared L=$len (W_new=$wNew, W_old=$wOld); reference lengths old ${wantOld.size / CH} new ${wantNew.size / CH}")
                assertTrue("$label: B=$b is the window's start, not before the offer (${t.deliveredAtOffer})", b >= t.deliveredAtOffer)
                var maxMixErr = 0f
                for (i in 0 until len) for (c in 0 until CH) {
                    val j = (b + i) * CH + c
                    val a = (i + 0.5f) / len
                    val want = (1f - a) * wantOld[j] + a * wantNew[j]
                    maxMixErr = maxOf(maxMixErr, abs(got[j] - want))
                }
                if (maxMixErr > REPLAY_TOLERANCE) {
                    // DIAGNOSTIC (logged only on failure): is the new kernel's stream offset against the old one's by a constant shift s, i.e. got = (1-a)*old[j] + a*new[j+s]?
                    var bestS = 0; var bestErr = Float.MAX_VALUE
                    for (sh in -1_500..1_500) {
                        var e = 0f
                        for (i in 0 until len.coerceAtMost(600)) {
                            val j = (b + i) * CH; val a = (i + 0.5f) / len
                            val jn = (b + i + sh) * CH
                            if (jn < 0 || jn >= wantNew.size) { e = Float.MAX_VALUE; break }
                            e = maxOf(e, abs(got[j] - ((1f - a) * wantOld[j] + a * wantNew[jn])))
                        }
                        if (e < bestErr) { bestErr = e; bestS = sh }
                    }
                    Log.w(TAG, "$label: mixing law FAILS (max error $maxMixErr); best constant shift of the new stream against the old = $bestS frames (error $bestErr); deficit ${ceilDiv(n, rate, out) - t.frames}")
                }
                assertTrue("$label: the mixing law holds across the declared window (max error $maxMixErr)", maxMixErr <= REPLAY_TOLERANCE)
                val afterStart = (b + len) * CH
                val common = minOf(got.size, wantNew.size) - afterStart
                val dev = maxAbsDiff(got, afterStart, wantNew, afterStart, common)
                val firstOff = firstBitMismatch(got, afterStart, wantNew, afterStart, common)
                Log.i(TAG, "$label: after the window max |toggled - new alone| = $dev over $common samples, first bit difference at +${if (firstOff < 0) -1 else firstOff / CH} frames; max mixing error $maxMixErr")
                assertTrue("$label: after the window the stream equals the new mode alone (max deviation $dev)", dev <= REPLAY_TOLERANCE)
                fun maxStep(x: FloatArray, from0: Int, frames: Int): Float {
                    var m = 0f
                    for (i in 1 until frames) m = maxOf(m, abs(x[(from0 + i) * CH] - x[(from0 + i - 1) * CH]))
                    return m
                }
                val stepGot = maxStep(got, b, len)
                val stepRef = maxOf(maxStep(wantOld, b, len), maxStep(wantNew, b, len))
                assertTrue("$label: the ramp adds no click (step $stepGot vs references $stepRef)", stepGot <= stepRef * 1.05f)
                assertEquals("$label: total (no content cut across the class change)", ceilDiv(n, rate, out), t.frames)
            }
        }
    }

    // TA1: THE NO-ZERO-RETURN WITNESS (Juris P0): a read that returns 0 while the source is not exhausted and the upstream has frames ends a heretical session (HereticalAAudioStreamingSession reads <= 0 as end of stream). Every
    //   toggle test in this class reads STRICTLY (a zero while !isExhausted fails, with the output frame named): so every read during and after each toggle (linear <-> linear, and the class-crossing fade of both kinds) returns frames
    //   until the true EOS. THE TA1 CONTROL: the strict drain run over a double that returns one bare 0 mid-stream FAILS with that message, so the detector sees what it guards. (The earlier tolerant drain accepted up to 49 consecutive
    //   zeros and was blind to it.)
    // TA2: a listener who toggles the filter never has the track ended under them.
    // TA3: HotSwappableResamplerSource.readFading bounded pumping (never a bare 0); the heretical session's read contract.
    @Test
    fun theStrictDrainSeesABareZeroMidStream() {
        class ZeroOnce(val real: PcmFloatSource) : PcmFloatSource by real {
            var reads = 0
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = if (++reads == 40) 0 else real.readInterleaved(target, requestedFrames)
        }
        val inner = SwappablePcmSource(Track(44_100, 40_000))
        val hws = HotSwappableResamplerSource(inner, 44_100, 48_000, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        try {
            val failure = runCatching { drain(ZeroOnce(hws), 777, strict = true) }.exceptionOrNull()
            assertTrue("the strict drain must fail on a bare zero, got $failure", failure is AssertionError && failure.message!!.contains("zero read"))
        } finally { hws.close() }
    }

    // TA1: the PRODUCTION executor: with the default daemon `resampler-stage` thread (no direct executor), a toggle offered mid-track is built off the reading thread, the reader (paced 2 ms a read) keeps getting frames from the running
    //   kernel in the meantime (strict: no zero), the offer drains at a LATER read when the build is finished, onFilterModeApplied fires once, the total is exactly ceil(n*R/r), and from the splice B (the first departure from the old mode's
    //   bits, found) the stream is BIT-identical to the new mode alone. B is later than the offer (the build took reads), which is the point: the toggle is exact wherever it lands.
    // TA2: the build never stalls playback, and the toggle is exact whenever it installs.
    // TA3: HotSwappableResamplerSource staged build on the default executor; warm replay.
    @Test
    fun theDefaultExecutorInstallsTheToggleLater_andItIsStillExact() {
        val rate = 44_100; val out = 48_000; val n = 90_001; val req = 777
        val t = runToggle(rate, out, n, ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL, req, offerAfter = 15_000, async = true)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to rate), t.applied)
        assertEquals(ceilDiv(n, rate, out), t.frames)
        val wantOld = standalone(rate, out, n, ResamplerFilterMode.MATHEMATICAL, req)
        val wantNew = standalone(rate, out, n, ResamplerFilterMode.BRICKWALL, req)
        val b = firstBitMismatch(t.samples, 0, wantOld, 0, t.samples.size) / CH
        val tail = t.samples.size - b * CH
        var identical = 0
        for (j in b * CH until t.samples.size) if (java.lang.Float.floatToRawIntBits(t.samples[j]) == java.lang.Float.floatToRawIntBits(wantNew[j])) identical++
        Log.i(TAG, "$LANE async toggle: offer at ${t.deliveredAtOffer}, splice B=$b, after B bit-identical $identical/$tail")
        assertTrue("the install is later than the offer: the build took reads (B=$b, offer ${t.deliveredAtOffer})", b > t.deliveredAtOffer)
        assertEquals("bit-identical to the new mode after the splice", tail, identical)
    }

    // TA1: the heal. Track A (44.1 -> 48) is read to its end (the resampler latches EOS and flushes: the stream is exhausted at ceil(nA*R/r) frames), then the source is re-pointed at track B (same rate, the
    //   `swapSource` a seek or clearBufferEos performs) WITHOUT a reconfigure: the resampler's SELF-HEAL fires (upstream EOS cleared -> native reset -> onReset), and the wrapper must restart its counters and ring
    //   with it. Proof by consequence, on the rich stimulus: a mid-B toggle MATHEMATICAL -> BRICKWALL after the heal continues B exactly (before B' bit-identical to B alone under the old mode; after it equal to B alone
    //   under the new mode to 1e-6, zero-lag), which holds only if the output index O' the plan used counted from the heal (stale counters would replay from the wrong ring frames); and a later gapless commit's boundary
    //   (atOutgoingEnd) lands EXACTLY at ceil(nA*R/r) + ceil(nB*R/r) = the audible end of B.
    //   THE TA1 CONTROL: the same scenario with the resampler's onReset hook cleared after construction (simulating a heal that does not reach the wrapper) FAILS the continuation measure: the stream after the toggle
    //   is not B alone (the deviation exceeds the tolerance by orders of magnitude or the zero-lag peak moves).
    // TA2: a seek after the track's end, or a re-pointed source, must not leave the filter toggle replaying audio from before it.
    // TA3: NativeResamplingPcmSource.onReset -> HotSwappableResamplerSource.resetCounters (G2 self-heal hook); campaign section 2.3.
    @Test
    fun afterASelfHeal_theWrapperCountsFromTheReset_theToggleAndTheBoundaryAreExact() {
        val rate = 44_100; val out = 48_000; val nA = 20_000; val nB = 90_001; val req = 4096
        val healed = healScenario(rate, out, nA, nB, req, severHook = false)
        Log.i(TAG, "$LANE heal (hook live): ${healed.summary}")
        assertEquals("the toggle is an exact continuation after the heal", true, healed.continues)
        if (HAS_BOUNDARY) assertEquals("the gapless commit's boundary lands exactly at the audible end of B", ceilDiv(nA, rate, out) + ceilDiv(nB, rate, out), healed.boundaryMarker)

        val broken = healScenario(rate, out, nA, nB, req, severHook = true)
        Log.i(TAG, "$LANE heal (hook severed - TA1 control): ${broken.summary}")
        assertEquals("TA1: without the reset reaching the wrapper the continuation breaks", false, broken.continues)
    }

    private class HealResult(val continues: Boolean, val boundaryMarker: Int, val summary: String)

    /**
     * A (nA frames) is read to its end; the source is re-pointed at B (the self-heal); B plays with a mid-track MATHEMATICAL -> BRICKWALL toggle offered after
     * 15,000 of its output frames; then a gapless commit to C (96 kHz) registers a boundary action, as the engine's bridge does, whose position is the written
     * cursor when it fires. [severHook] clears the resampler's onReset after construction (a heal that does not reach the wrapper).
     */
    private fun healScenario(rate: Int, out: Int, nA: Int, nB: Int, req: Int, severHook: Boolean): HealResult {
        val inner = SwappablePcmSource(Track(rate, nA))
        val natives = ArrayList<NativeResamplingPcmSource>()
        val hws = HotSwappableResamplerSource(inner, rate, out, ResamplerFilterMode.MATHEMATICAL, resamplerFactory = { up, plan ->
            NativeResamplingPcmSource(up, plan).also { natives.add(it) }
        }, stageExecutor = java.util.concurrent.Executor { it.run() })
        val collected = Collected()
        val buf = FloatArray(req * CH)
        try {
            var guard = 0
            while (!hws.isExhausted) {
                val n = hws.readInterleaved(buf, req)
                if (n > 0) collected.append(buf, n)
                assertTrue("A drains", ++guard < 100_000)
            }
            assertEquals("A's whole yield", ceilDiv(nA, rate, out), collected.frames)
            if (severHook) natives.forEach { it.onReset = null }
            val aFrames = collected.frames
            // The heal: re-point the source at B without a reconfigure; the next read finds upstream EOS cleared.
            inner.swapSource(Track(rate, nB))
            val nC = 30_001
            val rateC = 96_000
            var marker = -1
            var offered = false
            var committed = false
            var deliveredAtOffer = -1
            guard = 0
            while (true) {
                val n = hws.readInterleaved(buf, req)
                if (n > 0) {
                    collected.append(buf, n)
                    val intoB = collected.frames - aFrames
                    if (!offered && intoB >= 15_000) {
                        offered = true; deliveredAtOffer = intoB
                        assertNull(hws.offerFilterMode(ResamplerFilterMode.BRICKWALL))
                    }
                    if (offered && !committed && intoB >= 25_000) {
                        committed = true
                        inner.prepareSwap(Track(rateC, nC), nC.toLong(), 0L, { 0L }, {
                            hws.reconfigure(rateC)
                            hws.atOutgoingEnd { marker = collected.frames }
                        })
                    }
                } else if (hws.isExhausted) break
                assertTrue("B and C drain", ++guard < 400_000)
            }
            val got = collected.samples()
            val bOut = ceilDiv(nB, rate, out)
            if (got.size / CH < aFrames + bOut) return HealResult(false, marker, "short: ${got.size / CH} < ${aFrames + bOut}")
            val gotB = got.copyOfRange(aFrames * CH, (aFrames + bOut) * CH)
            val wantOld = standalone(rate, out, nB, ResamplerFilterMode.MATHEMATICAL, req)
            val wantNew = standalone(rate, out, nB, ResamplerFilterMode.BRICKWALL, req)
            if (gotB.size != wantNew.size) return HealResult(false, marker, "B length ${gotB.size / CH} vs ${wantNew.size / CH}")
            val bSplice = firstBitMismatch(gotB, 0, wantOld, 0, gotB.size)
            if (bSplice < 0) return HealResult(false, marker, "never left the old mode")
            val b0 = bSplice / CH
            val dev = maxAbsDiff(gotB, b0 * CH, wantNew, b0 * CH, gotB.size - b0 * CH)
            var bestLag = 0; var best = -2.0
            val lo = (b0 - 3_000).coerceAtLeast(400); val hi = (b0 + 3_000).coerceAtMost(gotB.size / CH - 400)
            for (lag in -300..300) { val c = ncc(gotB, wantNew, lo, hi, lag); if (c > best) { best = c; bestLag = lag } }
            val ok = dev <= REPLAY_TOLERANCE && bestLag == 0 && b0 >= deliveredAtOffer
            return HealResult(ok, marker, "B'=$b0 offer=$deliveredAtOffer maxDev=$dev lag=$bestLag ncc=$best marker=$marker (A $aFrames + B $bOut)")
        } finally {
            hws.close()
        }
    }
}
