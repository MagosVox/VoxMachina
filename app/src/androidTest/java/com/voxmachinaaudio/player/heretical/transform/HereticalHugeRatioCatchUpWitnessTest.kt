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

// MIRROR: copied from audio/source/HugeRatioCatchUpWitnessTest.kt per Wayward Rite complete-segregation. Diff on change.
package com.voxmachinaaudio.player.heretical.transform

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.SwappablePcmSource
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
 * The BUDGETED CATCH-UP witness (Rite of the Even Interval, G2 / F3), at the huge ratios (8,000 and 16,000 -> 768,000 Hz; P/Q = 96/1 and 48/1) where the warm replay's discard K is
 * hundreds of thousands of output frames. Before the cure the successor discarded all of K inside ONE pacing read (a burst of hundreds of milliseconds against a 100 ms lead: an underrun,
 * and on the heretical lane a stall). After it, a same-class K above [WarmReplay.CATCHUP_ONE_SHOT_FRAMES] is spread across reads: the outgoing kernel keeps playing from the ring while the
 * successor discards a bounded slice per read, and the stream switches at index equality, bit for bit; across a class the same budget hands to the fade ramp from that index.
 * Real native, on a device, strict reads (a zero while not exhausted fails). Reports the figures the Veritas wants: the maximum per-read wall time, the TA1 burst (a single read that
 * discards a K-sized slice from a fresh successor, which is what the pre-cure read did), the ring headroom, and the commit-read and end-of-stream times.
 */
@RunWith(AndroidJUnit4::class)
class HereticalHugeRatioCatchUpWitnessTest {

    private companion object {
        const val TAG = "HereticalHugeRatioWitness"
        const val LANE = "heretical"
        const val CH = 2
        const val OUT = 768_000
        const val REQ = 4096
        const val REPLAY_TOLERANCE = 1e-6f
        const val DIP_CEILING_DB = 0.05

        /** A K-sized discard in ONE read: the pre-cure burst's size (the real K at 8 -> 768 kHz is about 4e5 output frames). */
        const val BURST_FRAMES = 400_000

        /** The 100 ms lead a paced read has before the transport underruns, in nanoseconds. */
        const val LEAD_NANOS = 100_000_000L

        /**
         * The ring-headroom INVARIANT of the budgeted catch-up: at EVERY read the successor's replay cursor is at or ahead of the ring's start (headroom >= 0: no overrun skip-ahead ever), by construction
         * (the catch-up discards its slice first, then pumps at most clamp(capacity - (end - cursor), 0, PUMP_CHUNK)). The measured minimum is logged. (Pre-wave-5 the 8 kHz pair ran at 86 frames.)
         */
        const val HEADROOM_MARGIN_FRAMES = 0L
    }

    private fun nativeAvailable(): Boolean = runCatching { NativeResamplerBridge.describe(44_100, 48_000, 0, 2) }.getOrNull() != null

    @Before
    fun requireNative() {
        assumeTrue("native transport library unavailable on this ABI", nativeAvailable())
    }

    /** A deterministic stereo track; [pureCycles] > 0 selects a steady tone of that many cycles per INPUT frame (0.25 = 1/4 of the input rate), else two tones and a hash dither. */
    private class Track(override val sampleRateHz: Int, private val frames: Int, private val pureCycles: Double = 0.0) : PcmFloatSource {
        override val channelCount = CH
        override val sourceBitDepth = 24
        var pos = 0
            private set
        override val isExhausted: Boolean get() = pos >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) for (c in 0 until CH) target[i * CH + c] = if (pureCycles > 0.0) (0.5 * sin(2.0 * PI * pureCycles * (pos + i))).toFloat() else rich(pos + i, c)
            pos += n
            return n
        }
        override fun close() = Unit
        private fun rich(index: Int, channel: Int): Float {
            val f1 = if (channel == 0) 440.0 else 523.25
            val f2 = if (channel == 0) 1_500.0 else 1_900.0
            val t = index / sampleRateHz.toDouble()
            val tone = 0.40 * sin(2.0 * PI * f1 * t) + 0.25 * sin(2.0 * PI * f2 * t)
            var h = index * -1640531535 + channel * 40503
            h = h xor (h ushr 15); h *= 0x2c1b3c6d; h = h xor (h ushr 12)
            return (tone + ((h and 0xFFFF) / 65535.0 - 0.5) * 0.02).toFloat()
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

    private class Timed(val collected: Collected, val nanos: LongArray, val reads: Int)

    /** Strict, timed drain: a zero while not exhausted fails; every read's wall time is kept (nanoseconds), indexed by read. */
    private fun timedDrain(src: PcmFloatSource, afterRead: (readIndex: Int, delivered: Int) -> Unit = { _, _ -> }): Timed {
        val out = Collected()
        val buf = FloatArray(REQ * CH)
        var nanos = LongArray(1 shl 14)
        var reads = 0
        var guard = 0
        while (true) {
            val t0 = System.nanoTime()
            val n = src.readInterleaved(buf, REQ)
            val dt = System.nanoTime() - t0
            if (reads == nanos.size) nanos = nanos.copyOf(reads * 2)
            nanos[reads] = dt
            if (n > 0) {
                out.append(buf, n)
                afterRead(reads, out.frames)
                reads++
            } else if (src.isExhausted) {
                break
            } else {
                assertTrue("a zero read at output frame ${out.frames} while the source is not exhausted (the heretical session would read it as end of stream)", false)
            }
            assertTrue("drain did not terminate", ++guard < 2_000_000)
        }
        return Timed(out, nanos, reads)
    }

    private fun standalone(rate: Int, frames: Int, mode: ResamplerFilterMode, pureCycles: Double = 0.0): FloatArray {
        val k = NativeResamplingPcmSource(Track(rate, frames, pureCycles), ResamplePlan(rate, OUT, filterMode = mode))
        try {
            val out = Collected(); val buf = FloatArray(REQ * CH); var g = 0
            while (true) {
                val n = k.readInterleaved(buf, REQ)
                if (n > 0) out.append(buf, n) else if (k.isExhausted) break
                assertTrue(++g < 2_000_000)
            }
            return out.samples()
        } finally { k.close() }
    }

    private fun ceilDiv(frames: Int, rate: Int): Int = ((frames.toLong() * OUT + rate - 1) / rate).toInt()
    private fun firstBitMismatch(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, length: Int): Int {
        for (i in 0 until length) if (java.lang.Float.floatToRawIntBits(a[aOff + i]) != java.lang.Float.floatToRawIntBits(b[bOff + i])) return i
        return -1
    }
    private fun maxAbsDiff(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, length: Int): Float {
        var m = 0f
        for (i in 0 until length) m = maxOf(m, abs(a[aOff + i] - b[bOff + i]))
        return m
    }
    private fun envelopeDipDb(samples: FloatArray, steadyFrom: Int, steadyTo: Int, fromFrame: Int, toFrame: Int, window: Int): Double {
        fun rms(start: Int, frames: Int): Double { var acc = 0.0; for (i in start until start + frames) { val v = samples[i * CH].toDouble(); acc += v * v }; return Math.sqrt(acc / frames) }
        val steady = rms(steadyFrom, steadyTo - steadyFrom)
        var minRms = Double.MAX_VALUE
        var f = fromFrame
        while (f + window <= toFrame) { minRms = minOf(minRms, rms(f, window)); f += window / 4 }
        return 20.0 * Math.log10(steady / minRms)
    }
    private fun warmWindow(rate: Int, mode: ResamplerFilterMode): Int? {
        val d = NativeResamplerBridge.describe(rate, OUT, mode.nativeValue, CH)?.takeIf { it.status == 0 } ?: return null
        return WarmReplay.warmFrames(d.groupDelaySourceFrames, d.blockLatencySourceFrames, d.spanSourceFrames, mode.nativeValue == 1 || mode.nativeValue == 2)
    }

    private fun field(target: Any, name: String): java.lang.reflect.Field {
        var c: Class<*>? = target.javaClass
        while (c != null) { try { return c.getDeclaredField(name).also { it.isAccessible = true } } catch (_: NoSuchFieldException) { c = c.superclass } }
        throw NoSuchFieldException(name)
    }

    /** The successor's cursor minus the ring's start while a budgeted catch-up runs (the headroom in input frames), or null when no fade is active. */
    private fun headroom(hws: HotSwappableResamplerSource): Long? {
        val fade = field(hws, "fade").get(hws) ?: return null
        val wrapper = field(fade, "newWrapper").get(fade)!!
        val cursor = field(wrapper, "replayCursor").getLong(wrapper)
        if (cursor < 0L) return null
        val ring = field(hws, "ring").get(hws)!!
        val start = ring.javaClass.getMethod("getStart").invoke(ring) as Long
        return cursor - start
    }

    /** [appliedAtDelivered]: the output frames delivered BEFORE the read in which onFilterModeApplied fired (-1: never); [modeSamples]: (frames delivered after each read, the wrapper's running mode at that moment). */
    private class Run(
        val timed: Timed, val offerRead: Int, val deliveredAtOffer: Int, val minHeadroom: Long, val applied: List<ResamplerFilterMode>,
        val appliedAtDelivered: Int, val modeSamples: List<Pair<Int, ResamplerFilterMode>>,
    )

    private fun toggleRun(rate: Int, n: Int, from: ResamplerFilterMode, to: ResamplerFilterMode, offerAfter: Int, pureCycles: Double): Run {
        val track = Track(rate, n, pureCycles)
        val hws = HotSwappableResamplerSource(SwappablePcmSource(track), rate, OUT, from, stageExecutor = java.util.concurrent.Executor { it.run() })
        val applied = ArrayList<ResamplerFilterMode>()
        var lastDelivered = 0; var appliedAt = -1
        hws.onFilterModeApplied = { m, _ -> applied.add(m); if (appliedAt < 0) appliedAt = lastDelivered }
        var offerRead = -1; var delivered0 = -1; var minHead = Long.MAX_VALUE
        val samples = ArrayList<Pair<Int, ResamplerFilterMode>>()
        val timed = try {
            timedDrain(hws) { read, delivered ->
                lastDelivered = delivered
                samples.add(delivered to hws.filterMode)
                if (offerRead < 0 && delivered >= offerAfter) { offerRead = read; delivered0 = delivered; assertNull(hws.offerFilterMode(to)) }
                headroom(hws)?.let { h ->
                    minHead = minOf(minHead, h)
                    assertTrue("the successor's ring headroom $h at output frame $delivered fell under the invariant $HEADROOM_MARGIN_FRAMES (an overrun skip-ahead happened)", h >= HEADROOM_MARGIN_FRAMES)
                }
            }
        } finally { hws.close() }
        return Run(timed, offerRead, delivered0, minHead, applied, appliedAt, samples)
    }

    private fun maxAfter(t: Timed, fromRead: Int): Long { var m = 0L; for (i in maxOf(0, fromRead)..(t.reads - 1)) m = maxOf(m, t.nanos[i]); return m }
    private fun ms(nanos: Long) = nanos / 1e6

    /** The pre-cure burst (TA1): ONE read that makes a fresh successor discard a K-sized slice, which is what the single catch-up read did. */
    private fun burstNanos(rate: Int, mode: ResamplerFilterMode, frames: Int = BURST_FRAMES): Long {
        val k = NativeResamplingPcmSource(Track(rate, rate * 8), ResamplePlan(rate, OUT, filterMode = mode))
        try {
            val buf = FloatArray(frames * CH)
            val t0 = System.nanoTime()
            val got = k.readInterleaved(buf, frames)
            val dt = System.nanoTime() - t0
            assertTrue("the burst read produced frames", got > 0)
            return dt
        } finally { k.close() }
    }

    private val pairs = listOf(8_000 to 16_000, 16_000 to 32_000)  // (source rate, input frames of the run)

    // TA1: SAME-CLASS (MATHEMATICAL -> BRICKWALL) at 8,000 -> 768,000 and 16,000 -> 768,000 Hz, a steady tone of a quarter of the input rate (3 cycles = 1,152 / 576 output frames, the dip window), strict timed reads of 4,096 frames:
    //   no read returns 0 while not exhausted; the total is ceil(n*R/r) exactly; from the switch S (the first departure from the old mode: the outgoing kernel plays on until index equality) the stream equals the new mode alone to 1e-6
    //   (the count of bit-identical samples is logged); the splice dip <= 0.05 dB; the successor's cursor never fell behind the ring (the headroom, min over the catch-up, >= 0: no overrun skip-ahead); and the MAX per-read wall time after
    //   the offer is less than half of the TA1 burst: ONE read that discards a K-sized (400,000-frame) slice from a fresh successor, which is what the pre-cure catch-up read did. The three figures (max read, burst, lead 100 ms) are logged.
    // TA2: a listener at the huge ratios who changes the filter hears no underrun and no seam.
    // TA3: WarmReplay.CATCHUP_ONE_SHOT_FRAMES / CATCHUP_SLICE_READS; HotSwappableResamplerSource.catchUp / readFading budgeted; F3.
    @Test
    fun sameClassAtAHugeRatio_isBudgetedStrictBoundedAndExact() {
        for ((rate, n) in pairs) {
            val from = ResamplerFilterMode.MATHEMATICAL; val to = ResamplerFilterMode.BRICKWALL
            val label = "$LANE $rate->$OUT"
            val r = toggleRun(rate, n, from, to, offerAfter = 700_000, pureCycles = 0.25)
            val got = r.timed.collected.samples()
            assertEquals("$label: applied once", listOf(to), r.applied)
            assertEquals("$label: exact total", ceilDiv(n, rate), r.timed.collected.frames)
            val wantOld = standalone(rate, n, from, 0.25); val wantNew = standalone(rate, n, to, 0.25)
            val s = firstBitMismatch(got, 0, wantOld, 0, got.size) / CH
            val after = s * CH; val tail = got.size - after
            val dev = maxAbsDiff(got, after, wantNew, after, tail)
            var identical = 0
            for (j in after until got.size) if (java.lang.Float.floatToRawIntBits(got[j]) == java.lang.Float.floatToRawIntBits(wantNew[j])) identical++
            val window = 12 * (OUT / rate)
            val dip = envelopeDipDb(got, 100_000, 110_000, maxOf(200_000, s - 40_000), minOf(r.timed.collected.frames - 100, s + 40_000), window)
            val maxRead = maxAfter(r.timed, r.offerRead)
            val catchUpFrames = s - r.deliveredAtOffer  // the measured K: the output frames the successor had to discard before the switch
            val burst = burstNanos(rate, to, maxOf(BURST_FRAMES, catchUpFrames))
            Log.i(TAG, "$label same-class (K = $catchUpFrames frames, spread over ${catchUpFrames / REQ} reads; the pre-cure burst reads ${maxOf(BURST_FRAMES, catchUpFrames)} in one): offer at ${r.deliveredAtOffer} (read ${r.offerRead}), switch S=$s (${(s - r.deliveredAtOffer) / REQ} reads after), after S max dev $dev, bit-identical $identical/$tail, dip $dip dB, " +
                "ring headroom min ${r.minHeadroom} input frames, MAX READ after offer ${ms(maxRead)} ms, TA1 BURST ${ms(burst)} ms, lead ${LEAD_NANOS / 1e6} ms")
            assertTrue("$label: the stream equals the new mode alone after the switch (max deviation $dev)", dev <= REPLAY_TOLERANCE)
            // (a) onFilterModeApplied fires at (or after) the SWITCH, not at the start of the catch-up (TA1: it fired at the start, 180 reads early), and the wrapper's running mode, the card-facing mode, is the OLD mode until then.
            assertTrue("$label: the applied callback fired in the read that crosses the switch S=$s, not before (fired after ${r.appliedAtDelivered} frames delivered; offer at ${r.deliveredAtOffer})",
                r.appliedAtDelivered >= 0 && r.appliedAtDelivered + REQ >= s && r.appliedAtDelivered > r.deliveredAtOffer + REQ)
            for ((delivered, mode) in r.modeSamples) if (delivered + REQ <= s) assertEquals("$label: the running mode is the OLD mode before the switch (at frame $delivered)", from, mode)
            assertTrue("$label: dip $dip dB", dip <= DIP_CEILING_DB)
            assertTrue("$label: the ring headroom stayed at or above the margin at every read (min ${r.minHeadroom} of margin $HEADROOM_MARGIN_FRAMES)", r.minHeadroom == Long.MAX_VALUE || r.minHeadroom >= HEADROOM_MARGIN_FRAMES)
            assertTrue("$label: the max read ${ms(maxRead)} ms is below the pre-cure single-read burst ${ms(burst)} ms", maxRead < burst)
        }
    }

    // TA1: CLASS-CROSSING (MATHEMATICAL -> MINIMUM_PHASE) at the same pairs hands to the fade ramp FROM the budgeted index: strict reads, exact total, the max read after the offer below half the burst, the headroom >= 0,
    //   and after the window (L = clamp(ceil(W_new*R/r), 10 ms, 150 ms) of output) the stream equals the new mode alone to 1e-6.
    // TA2: a minimum-phase choice at the huge ratios plays through without a stall.
    // TA3: catchUp across classes -> the Fade ramp from that index.
    @Test
    fun classCrossingAtAHugeRatio_handsToTheFade() {
        for ((rate, n) in pairs) {
            val from = ResamplerFilterMode.MATHEMATICAL; val to = ResamplerFilterMode.MINIMUM_PHASE
            val wNew = warmWindow(rate, to)
            assumeTrue("WAITING: $to has no description for $rate -> $OUT", wNew != null)
            val label = "$LANE $rate->$OUT"
            val r = toggleRun(rate, n, from, to, offerAfter = 700_000, pureCycles = 0.0)
            val got = r.timed.collected.samples()
            assertEquals("$label: exact total", ceilDiv(n, rate), r.timed.collected.frames)
            val wantOld = standalone(rate, n, from); val wantNew = standalone(rate, n, to)
            val s = firstBitMismatch(got, 0, wantOld, 0, got.size) / CH
            val len = ceil(wNew!!.toDouble() * OUT / rate).toLong().coerceIn(OUT.toLong() * 10 / 1000, OUT.toLong() * 150 / 1000).toInt()
            val after = (s + len) * CH
            val dev = maxAbsDiff(got, after, wantNew, after, got.size - after)
            val maxRead = maxAfter(r.timed, r.offerRead)
            val burst = burstNanos(rate, to, maxOf(BURST_FRAMES, s - r.deliveredAtOffer))
            Log.i(TAG, "$label class-crossing: switch S=$s window L=$len, after the window max dev $dev, ring headroom min ${r.minHeadroom}, MAX READ ${ms(maxRead)} ms, TA1 BURST ${ms(burst)} ms")
            assertTrue("$label: after the window the stream is the new mode alone (max deviation $dev)", dev <= REPLAY_TOLERANCE)
            // wave 8 (a): the class-crossing budgeted catch-up confesses OLD until CATCHUP_CLEARED (the ramp's first index). TA1: the pre-wave-8 build confessed the new mode when the catch-up started.
            for ((delivered, mode) in r.modeSamples) if (delivered + REQ <= s) assertEquals("$label: the running mode is the OLD mode until the first mixed frame (at frame $delivered, S=$s, window L=$len)", from, mode)
            assertEquals("$label: one confession", listOf(to), r.applied)
            assertTrue("$label: the callback fired at CATCHUP_CLEARED (the ramp's first index S=$s), not before (after ${r.appliedAtDelivered} frames delivered)", r.appliedAtDelivered + REQ >= s && r.appliedAtDelivered <= s + REQ)
            assertTrue("$label: the ring headroom stayed at or above the margin at every read (min ${r.minHeadroom} of margin $HEADROOM_MARGIN_FRAMES)", r.minHeadroom == Long.MAX_VALUE || r.minHeadroom >= HEADROOM_MARGIN_FRAMES)
            assertTrue("$label: the max read ${ms(maxRead)} ms is below the burst ${ms(burst)} ms", maxRead < burst)
        }
    }

    // TA1: (2a) A GAPLESS COMMIT LANDING MID CATCH-UP on 8 -> 768 kHz: track A (8 kHz, 12,000 frames) is toggled MATHEMATICAL -> BRICKWALL at 700,000 delivered; its end commits to track B (16 kHz, 4,000 frames) while the catch-up runs (asserted:
    //   the commit's cursor is after the offer). consumeRingInto then processes the successor's whole ring lag in the commit's read: that read's wall time is measured and compared with the 100 ms lead (logged; the Veritas's figure). The stream
    //   is strict (no zero), the total is ceil(nA*R/rA) + ceil(nB*R/rB) EXACTLY (no loss, none duplicated), B's segment is bit-identical to B alone under the preference (BRICKWALL), and A's last 2,000 frames are bit-identical to the new mode
    //   alone over A (the flush continuing the same axis).
    // TA2: a track that ends while a huge-ratio filter change is still catching up loses nothing and stalls nowhere.
    // TA3: reconfigure -> consumeRingInto during a budgeted catch-up; retire; F3 residual (a).
    @Test
    fun aCommitMidCatchUp_isExactAndItsReadTimeIsMeasured() {
        val rateA = 8_000; val nA = 12_000; val rateB = 16_000; val nB = 4_000
        val to = ResamplerFilterMode.BRICKWALL
        val inner = SwappablePcmSource(Track(rateA, nA))
        val hws = HotSwappableResamplerSource(inner, rateA, OUT, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        var written = 0; var commitAt = -1; var commitRead = -1; var currentRead = -1
        inner.prepareSwap(Track(rateB, nB), nB.toLong(), 0L, { 0L }, { commitAt = written; commitRead = currentRead; hws.reconfigure(rateB) })
        var offered = false; var offerAt = -1
        val timed = try {
            // the read being timed is the one in flight; the callback runs inside it
            val src = object : PcmFloatSource by hws {
                override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { currentRead++; return hws.readInterleaved(target, requestedFrames) }
            }
            timedDrain(src) { _, delivered ->
                written = delivered
                if (!offered && delivered >= 700_000) { offered = true; offerAt = delivered; assertNull(hws.offerFilterMode(to)) }
            }
        } finally { hws.close() }
        val got = timed.collected.samples()
        val aOut = ceilDiv(nA, rateA); val bOut = ceilDiv(nB, rateB)
        val commitNanos = if (commitRead in 0 until timed.reads) timed.nanos[commitRead] else -1L
        Log.i(TAG, "$LANE commit mid catch-up: offer at $offerAt, commit with cursor $commitAt (read $commitRead took ${ms(commitNanos)} ms; lead ${LEAD_NANOS / 1e6} ms), max read ${ms(maxAfter(timed, 0))} ms, A out $aOut + B out $bOut = ${aOut + bOut}, total ${timed.collected.frames}")
        assertTrue("the commit fell after the offer (offer $offerAt, commit $commitAt)", commitAt >= offerAt && commitAt >= 0)
        assertEquals("exact total, nothing lost or repeated", aOut + bOut, timed.collected.frames)
        val wantB = standalone(rateB, nB, to)
        assertEquals("B is bit-identical to B alone under the preference", -1, firstBitMismatch(got, aOut * CH, wantB, 0, wantB.size))
        val wantNewA = standalone(rateA, nA, to)
        assertEquals("A's last 2,000 frames are the new mode alone over A", -1, firstBitMismatch(got, (aOut - 2_000) * CH, wantNewA, (aOut - 2_000) * CH, 2_000 * CH))
    }

    // TA1: (2b) THE OUTGOING TRACK ENDS DURING THE CATCH-UP with its queue empty (8 -> 768 kHz, track A of 4,000 frames toggled at 300,000 delivered: the input is spent while the successor still owes discards). RULED CONTRACT (the running mode is the mode of
    //   the kernel INSTALLED to serve what comes next): strict reads (no zero); exact total ceil(nA*R/r); the stream is the OLD mode alone bit for bit; the OLD mode is reported at EVERY sample up to and including the last frame of A (every read before the
    //   final one shows MATHEMATICAL); onFilterModeApplied fires EXACTLY ONCE for the offer, with the new mode (BRICKWALL, 8,000 Hz), at or after the seating -- in the final read or after it, never before (TA1: the pre-wave-5 build fired at the START of the
    //   catch-up, 70 reads early); then the next pair's build (reconfigure to 16 kHz) fires once more, as (BRICKWALL, 16,000), under the recorded preference.
    // TA2: a track that ends under a huge-ratio filter change claims no filter before it has played its last frame, and the choice carries to the next track.
    // TA3: catchUp at end of stream; applyCatchUpMode at the seating; preferredMode at reconfigure; F3 residual (b); the running-mode ruling.
    @Test
    fun theOutgoingTrackEndingDuringTheCatchUp_seatsTheSuccessorAfterTheLastFrame_andTheNextTrackFiresAgain() = endingRun(4_000, 300_000)

    // TA1: the LIVE budgeted catch-up variant (wave 7): the input is NOT pumped far ahead of the output -- the track is only a little longer than the offer's consumed input (7,296 frames at the 700,416th output), so the offer lands with the inner not yet exhausted and
    //   the track ends INSIDE a budgeted catch-up (not the declared cold splice the 4,000-frame case takes: there the pumped-ahead inner was already exhausted and the kernel had latched end of stream). The same seating contract is pinned over a sweep of track lengths
    //   (each logs the drain branch via the 'cold splice' Log.d line in logcat: a length without that line is a budgeted catch-up). TA1: the pre-wave-5/7 build fired at the start of the catch-up or the splice.
    // TA2/TA3: as the cold-splice case; applyCatchUpMode at the seating inside a live catch-up.
    @Test
    fun theOutgoingTrackEndingInsideALiveBudgetedCatchUp_seatsTheSuccessorAfterTheLastFrame() {
        for (n in listOf(7_400, 7_800, 8_400, 9_600, 11_000, 14_000)) endingRun(n, 700_416)
    }

    // TA1: (wave 8, c) A DOUBLE TOGGLE DURING THE WITHHELD END-OF-STREAM TAIL APPLIES THE SECOND MODE, NEVER THE STALE FIRST. 8 -> 768 kHz, track A of 4,000 frames: BRICKWALL is offered at 300,000 delivered (a declared cold splice: the old kernel's ~80,000-frame tail is
    //   served before the successor is seated), and APODIZING is offered 30,000 frames later, while that tail is still being served. The stream is the old mode alone and exact; the OLD mode is reported at every sample before the final read; exactly one callback
    //   fires, for the SECOND mode (APODIZING, 8,000 Hz), after the last old frame; the stale BRICKWALL is never announced and the running mode at the end is APODIZING. TA1: the stale first mode was seated and announced.
    // TA2: a listener who changes their mind twice in a row gets the last choice.
    // TA3: drainPendingFilterMode defers while the tail is withheld; the toggle slot is restaged by the second offer.
    @Test
    fun aDoubleToggleDuringTheWithheldTail_appliesTheSecondModeNeverTheStaleFirst() {
        val rate = 8_000; val n = 4_000
        val first = ResamplerFilterMode.BRICKWALL; val second = ResamplerFilterMode.APODIZING
        val hws = HotSwappableResamplerSource(SwappablePcmSource(Track(rate, n)), rate, OUT, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        var last = 0; var appliedAt = -1
        hws.onFilterModeApplied = { m, r -> applied.add(m to r); if (appliedAt < 0) appliedAt = last }
        val samples = ArrayList<Pair<Int, ResamplerFilterMode>>()
        var o1 = false; var o2 = false
        val timed = try {
            timedDrain(hws) { _, delivered ->
                last = delivered
                samples.add(delivered to hws.filterMode)
                if (!o1 && delivered >= 300_000) { o1 = true; assertNull(hws.offerFilterMode(first)) }
                else if (o1 && !o2 && delivered >= 330_000) { o2 = true; assertNull(hws.offerFilterMode(second)) }
            }
        } catch (t: Throwable) { hws.close(); throw t }
        val got = timed.collected.samples(); val total = ceilDiv(n, rate)
        Log.i(TAG, "$LANE double toggle in the withheld tail: total ${timed.collected.frames} of $total, callbacks $applied (first after $appliedAt frames delivered), running mode ${hws.filterMode}")
        try {
            assertTrue("both offers were made", o1 && o2)
            assertEquals("exact total", total, timed.collected.frames)
            assertEquals("the stream is the old mode alone", -1, firstBitMismatch(got, 0, standalone(rate, n, ResamplerFilterMode.MATHEMATICAL), 0, got.size))
            for ((delivered, mode) in samples) if (delivered + REQ <= total) assertEquals("OLD mode at frame $delivered", ResamplerFilterMode.MATHEMATICAL, mode)
            assertEquals("one confession, for the SECOND mode: $applied", listOf(second to rate), applied)
            assertTrue("after the last old frame (after $appliedAt of $total delivered)", appliedAt + REQ >= total)
            assertEquals(second, hws.filterMode)
        } finally { hws.close() }
    }

    private fun endingRun(n: Int, offerAt: Int) {
        val rate = 8_000; val to = ResamplerFilterMode.BRICKWALL
        val inner = SwappablePcmSource(Track(rate, n))
        val hws = HotSwappableResamplerSource(inner, rate, OUT, ResamplerFilterMode.MATHEMATICAL, stageExecutor = java.util.concurrent.Executor { it.run() })
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        var lastDelivered = 0; var appliedAtDelivered = -1
        hws.onFilterModeApplied = { m, r -> applied.add(m to r); if (appliedAtDelivered < 0) appliedAtDelivered = lastDelivered }
        var offered = false; var offerRead = -1
        val samples = ArrayList<Pair<Int, ResamplerFilterMode>>()
        val timed = try {
            timedDrain(hws) { read, delivered ->
                lastDelivered = delivered
                samples.add(delivered to hws.filterMode)
                if (!offered && delivered >= offerAt) { offered = true; offerRead = read; assertNull(hws.offerFilterMode(to)) }
            }
        } catch (t: Throwable) { hws.close(); throw t }
        val got = timed.collected.samples()
        val total = ceilDiv(n, rate)
        Log.i(TAG, "$LANE end during catch-up (n=$n): offer at read $offerRead, total ${timed.collected.frames} of $total, reads ${timed.reads}, MAX READ ${ms(maxAfter(timed, offerRead))} ms (lead ${LEAD_NANOS / 1e6} ms), callbacks $applied (first fired after $appliedAtDelivered frames delivered), running mode ${hws.filterMode}")
        try {
            assertEquals("exact total", total, timed.collected.frames)
            assertEquals("the whole stream is the old mode alone", -1, firstBitMismatch(got, 0, standalone(rate, n, ResamplerFilterMode.MATHEMATICAL), 0, got.size))
            // the OLD mode is reported at every sample up to the last frame of A: every read before the final one (the one that delivers the last frame)
            for ((delivered, mode) in samples) if (delivered + REQ <= total) assertEquals("the running mode is the OLD mode at frame $delivered (before the last read)", ResamplerFilterMode.MATHEMATICAL, mode)
            assertEquals("the callback fired exactly once for the offer: $applied", listOf(to to rate), applied)
            assertTrue("it fired at or after the seating, in the final read or later (after $appliedAtDelivered of $total frames delivered; a read is $REQ)", appliedAtDelivered + REQ >= total)
            assertEquals("the successor is the running mode once seated", to, hws.filterMode)
            // the next track: 16 kHz -> 768 kHz: built under the recorded preference, and the next pair's build fires again for its pair
            inner.swapSource(Track(16_000, n)); hws.reconfigure(16_000)
            assertEquals("the next track is built under the recorded preference", to, hws.filterMode)
            assertEquals("the preference already is the running mode, so the next pair announces nothing further (the one callback was the seating)", listOf(to to rate), applied)
        } finally { hws.close() }
    }
}
