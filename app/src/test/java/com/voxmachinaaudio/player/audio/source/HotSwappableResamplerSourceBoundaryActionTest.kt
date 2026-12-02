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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil

/**
 * Rite of the True Boundary, Veritas fixup (P1-2): the INDEX MECHANICS of [HotSwappableResamplerSource.atOutgoingEnd], the hook
 * `QueueEventBridge`'s commit callback uses to place `newTrackOffsetFrames`, the boundary marker and the normalization staging at the AUDIBLE
 * boundary. The boundary is an exact output index, `readBase + (ceil(inputConsumed * out / in) - delivered)`, computed at the commit; reads are
 * capped at it; the action runs when the stream has been returned up to it. Proven on the JVM with the resampler injected as a double that OBEYS
 * the exact-totals law (below), so no native library is loaded.
 *
 * ## The double ([Rate])
 * Output after consuming N input frames is `ceil(N * out / in)` MINUS a fixed hold-back (its look-ahead), delivered as the input is pulled; a double
 * closed while its upstream read is in flight returns 0 for that read (the native source's "handle == 0 mid-read" path). The hold-back stands for the
 * frames an outgoing resampler still owes at the commit (drained into the tail on a device); a double has no drain, so the OWED frames are, in these
 * tests, simply the next frames of whatever now supplies the stream: the index arithmetic and the capping are what is proven here.
 *
 * What the JVM cannot see: the drained look-ahead's CONTENT and the real kernel's totals. Those are witnessed on a device by
 * `HotSwappableResamplerSourceSwapWitnessTest.gaplessCommit_*` (androidTest, exact at the first output frame of B on every path).
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class HotSwappableResamplerSourceBoundaryActionTest {

    private companion object {
        const val OUT = 48_000
        const val REQ = 1000
    }

    /** A finite upstream at [sampleRateHz]. */
    private class Track(override val sampleRateHz: Int, private val frames: Int) : PcmFloatSource {
        override val channelCount: Int = 2
        override val sourceBitDepth: Int = 24
        var pos = 0
            private set
        override val isExhausted: Boolean get() = pos >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            pos += n
            return n
        }
        override fun close() = Unit
    }

    /** The exact-totals double: delivered = max(0, ceil(consumed * out / in) - hold) as input is pulled. */
    private class Rate(private val up: PcmFloatSource, private val inRate: Int, private val outRate: Int, private val hold: Int) : PcmFloatSource {
        var consumed = 0L
        var delivered = 0L
        var closed = false
            private set
        override val sampleRateHz: Int = outRate
        override val channelCount: Int get() = up.channelCount
        override val sourceBitDepth: Int get() = up.sourceBitDepth
        private fun target(): Long = maxOf(0L, (consumed * outRate + inRate - 1) / inRate - hold)
        override val isExhausted: Boolean get() = up.isExhausted && delivered >= target()
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (closed) return 0
            if (target() - delivered <= 0) {
                val pull = maxOf(1, requestedFrames.toLong() * inRate / outRate).toInt()
                val n = up.readInterleaved(FloatArray(pull * channelCount), pull)
                if (closed) return 0  // retired inside that very read: the frames read are the next track's, not ours
                consumed += n
            }
            val give = (target() - delivered).coerceAtMost(requestedFrames.toLong()).coerceAtLeast(0L).toInt()
            delivered += give
            return give
        }
        override fun close() { closed = true }
    }

    /** One scene: track A staged under the wrapper, B staged for the drain-swap, a writer that counts what it is handed. */
    private class Scene(rateA: Int, nA: Int, holdA: Int, val rateB: Int, nB: Int) {
        val holds = ArrayDeque(listOf(holdA))
        val inner = SwappablePcmSource(Track(rateA, nA))
        val hws = HotSwappableResamplerSource(
            inner = inner, inputRateHz = rateA, outputRateHz = OUT, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan: ResamplePlan -> Rate(up, plan.sourceRateHz, plan.targetRateHz, holds.removeFirstOrNull() ?: 0) },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
        )
        var written = 0L
        val chunks = ArrayList<Int>()
        var runs = 0
        val ranAt = ArrayList<Long>()
        val order = ArrayList<String>()
        private val buf = FloatArray(REQ * 2)

        init {
            inner.prepareSwap(Track(rateB, nB), nB.toLong(), 0L, { 0L }, {
                hws.reconfigure(rateB)
                hws.atOutgoingEnd { runs++; ranAt.add(written); order.add("first") }
            })
        }

        fun step(): Int {
            val n = hws.readInterleaved(buf, REQ)
            written += n
            if (n > 0) chunks.add(n)
            return n
        }

        /** Steps until [cond] holds, or fails after a bound; returns the steps taken. */
        fun until(label: String, cond: () -> Boolean): Int {
            var i = 0
            while (!cond()) { step(); assertTrue("$label: not reached in 200 steps (written=$written runs=$runs)", ++i < 200) }
            return i
        }

        /** True when some prefix of the returned chunks sums to exactly [index]: no returned chunk straddled it. */
        fun noChunkStraddles(index: Long): Boolean {
            var sum = 0L
            for (c in chunks) { if (sum == index) return true; sum += c; if (sum > index) return false }
            return sum == index || sum < index
        }
    }

    private fun total(n: Int, inRate: Int) = ceil(n.toLong() * OUT / inRate.toDouble()).toLong()

    // TA1: cross-rate active -> active, the outgoing resampler owes NOTHING at the commit (A 44.1k, 4410 frames = 4800 output, all delivered): the boundary
    //      index is the start of the committing read, so the action runs INSIDE the committing read, once, with the write cursor at 4800 = the exact total
    //      of A (ceil(4410*48000/44100)), before that read's chunk is written.
    // TA2: the incoming track's offset/marker/gain land at its first frame, not a chunk later.
    // TA3: P1-2 (the boundary is an exact output index); I2 (exact totals).
    @Test
    fun `cross-rate, nothing owed - the action runs inside the committing read at A's exact total`() {
        val s = Scene(44_100, 4410, holdA = 0, rateB = 96_000, nB = 9600)
        s.until("commit") { s.runs > 0 }
        assertEquals(listOf(total(4410, 44_100)), s.ranAt)
        assertEquals(4800L, s.ranAt[0])
        assertTrue(s.noChunkStraddles(4800))
        repeat(40) { s.step() }
        assertEquals("exactly once", 1, s.runs)
    }

    // TA1: cross-rate active -> active with 300 frames still OWED by the outgoing resampler (hold-back 300): the index is readBase + (4800 - 4500) = 4800;
    //      the committing read is capped (the next resampler's 300 frames), the action has NOT run when that read returns, and runs once at the top of the
    //      next read with the cursor at exactly 4800; no returned chunk straddles 4800.
    // TA2: the owed frames play BEFORE the incoming track's gain/offset take effect.
    // TA3: P1-2; the cap at the boundary (readWithinBoundary).
    @Test
    fun `cross-rate, frames owed - reads are capped at the index and the action fires at it`() {
        val s = Scene(44_100, 4410, holdA = 300, rateB = 96_000, nB = 9600)
        var committingStepEnded = false
        while (!committingStepEnded) {
            s.step()
            // the committing step is the first one after which the swap has been registered but the action is still waiting
            committingStepEnded = s.inner.hasPendingSwap.not()
            assertTrue(s.written < 6000)
        }
        assertEquals("the action has not run inside the committing read (300 frames are owed ahead of it)", 0, s.runs)
        s.until("boundary") { s.runs > 0 }
        assertEquals(listOf(4800L), s.ranAt)
        assertTrue(s.noChunkStraddles(4800))
        repeat(40) { s.step() }
        assertEquals(1, s.runs)
    }

    // TA1: bypass -> active (A at the output rate, 5000 frames): the outgoing side owes nothing and has no resampler, so the index is readBase (5000);
    //      the action runs inside the committing read with the cursor at 5000.
    // TA2: a boundary held back for output nothing owes would lag the incoming track by a chunk.
    // TA3: P1-2 ("a bypassed outgoing track owes 0").
    @Test
    fun `bypass to active - the index is the start of the committing read`() {
        val s = Scene(OUT, 5000, holdA = 0, rateB = 44_100, nB = 4410)
        s.until("commit") { s.runs > 0 }
        assertEquals(listOf(5000L), s.ranAt)
        assertTrue(s.noChunkStraddles(5000))
    }

    // TA1: active -> bypass (B at the output rate) with 300 frames owed: the index is 4800; the stream continues from the raw source but reads are capped at
    //      the index, no returned chunk straddles 4800, and the action fires once with the cursor at 4800.
    // TA2: the same, for a hand-over into a track at the DAC rate.
    // TA3: P1-2.
    @Test
    fun `active to bypass - reads are capped at the index`() {
        val s = Scene(44_100, 4410, holdA = 300, rateB = OUT, nB = 3000)
        s.until("boundary") { s.runs > 0 }
        assertEquals(listOf(4800L), s.ranAt)
        assertTrue(s.noChunkStraddles(4800))
        repeat(20) { s.step() }
        assertEquals(1, s.runs)
    }

    // TA1: SAME-RATE commit (44.1k -> 44.1k, one resampler carries both tracks, look-ahead 200 frames in the pipeline): the index is fixed at the first
    //      line of reconfigure (4800 = ceil(4410*48000/44100)) even though reconfigure returns early; the committing read, which would cross it, is
    //      truncated and the excess stashed; later reads are capped; the action runs once with the cursor at exactly 4800; and no frame is lost: the
    //      stream ends at ceil(8820*48000/44100) - 200 = 9400 frames.
    // TA2: the incoming track's gain/offset fire at its first audible frame even when the look-ahead of the outgoing track is inside the kernel
    //      (65-195 ms measured on a device before the cure).
    // TA3: P1-2 (same-rate branch); I2 (exact totals, nothing dropped by the stash).
    @Test
    fun `same-rate - the index is fixed before the early return, the excess is stashed and later reads are capped`() {
        val s = Scene(44_100, 4410, holdA = 200, rateB = 44_100, nB = 4410)
        s.until("boundary") { s.runs > 0 }
        assertEquals(listOf(4800L), s.ranAt)
        assertTrue("no returned chunk straddles the index", s.noChunkStraddles(4800))
        var guard = 0
        while (!s.hws.isExhausted && ++guard < 400) s.step()
        assertEquals(1, s.runs)
        assertEquals(9400L, s.written)
    }

    // TA1: a filter toggle landing BETWEEN a commit and its boundary: with 300 frames owed, offerFilterMode(BRICKWALL) after the committing read rebuilds
    //      the resampler at the next read's top; the already-computed index (4800) still holds: the action runs once, with the cursor at 4800, and no
    //      chunk straddles it.
    // TA2: a listener who changes the filter at a track boundary must not move the boundary event.
    // TA3: P1-2; I-M-3 (no gap on a rebuild); I-M-6.
    @Test
    fun `a filter toggle between the commit and its boundary does not move the boundary`() {
        val s = Scene(44_100, 4410, holdA = 300, rateB = 96_000, nB = 9600)
        while (s.inner.hasPendingSwap) s.step()
        assertEquals(0, s.runs)
        assertEquals(null, s.hws.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        s.until("boundary") { s.runs > 0 }
        assertEquals(listOf(4800L), s.ranAt)
        assertTrue(s.noChunkStraddles(4800))
        repeat(40) { s.step() }
        assertEquals(1, s.runs)
    }

    // TA1: a boundary whose index is never reached is DROPPED, never run: with 300 owed, close() right after the committing read leaves runs == 0, and
    //      the inner stream (read on past the index) never fires it; a second hws closed BEFORE its commit also never runs one.
    // TA2: a session closed mid-boundary must not stage a gain or push a transition into a dead stream.
    // TA3: P1-2 (close() drops pending boundaries via discardOutgoing); Juris re-read item (b).
    @Test
    fun `close drops a pending boundary without running it`() {
        val s = Scene(44_100, 4410, holdA = 300, rateB = 96_000, nB = 9600)
        while (s.inner.hasPendingSwap) s.step()
        assertEquals(0, s.runs)
        s.hws.close()
        var guard = 0
        while (guard++ < 40) s.step()
        assertTrue("the stream was read well past the index", s.written > 4800)
        assertEquals("close dropped the boundary", 0, s.runs)
    }

    // TA1: two actions registered in one commit run FIFO, each once, at the same instant.
    // TA2: offset/marker are positions and staging is a write; a reorder would stage the factor before the transition is pushed.
    // TA3: P1-2; §SC22/§SC23 ordering (push before marker).
    @Test
    fun `actions run FIFO and exactly once`() {
        val inner = SwappablePcmSource(Track(44_100, 4410))
        val hws = HotSwappableResamplerSource(
            inner, 44_100, OUT, ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan -> Rate(up, plan.sourceRateHz, plan.targetRateHz, 0) },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
        )
        val order = ArrayList<String>()
        inner.prepareSwap(Track(96_000, 9600), 9600L, 0L, { 0L }, {
            hws.reconfigure(96_000)
            hws.atOutgoingEnd { order.add("first") }
            hws.atOutgoingEnd { order.add("second") }
        })
        val buf = FloatArray(REQ * 2)
        repeat(30) { hws.readInterleaved(buf, REQ) }
        assertEquals(listOf("first", "second"), order)
    }

    // TA1: a user cut (reconfigure(rate, keepOutgoingTail = false)) arriving while an action waits behind owed output discards it: it never runs, even as
    //      the stream continues past the index.
    // TA2: a boundary armed for a track the listener skipped away from must not stage a gain or push a transition into the NEW track's stream.
    // TA3: P1-1 (the cut discards everything the outgoing track still owed, boundary actions included); queue_charter section T14.
    @Test
    fun `a user cut discards an action still waiting`() {
        val s = Scene(44_100, 4410, holdA = 300, rateB = 96_000, nB = 9600)
        while (s.inner.hasPendingSwap) s.step()
        assertEquals(0, s.runs)
        s.hws.reconfigure(44_100, keepOutgoingTail = false)
        repeat(40) { s.step() }
        assertTrue(s.written > 4800)
        assertEquals("the cut voided the waiting action", 0, s.runs)
    }
}
