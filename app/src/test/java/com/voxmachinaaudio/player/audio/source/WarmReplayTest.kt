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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.voxmachinaaudio.player.heretical.transform.InputRing as HereticalRing
import com.voxmachinaaudio.player.heretical.transform.WarmReplay as HereticalWarmReplay

/**
 * Rite of the Even Interval G2: the warm-replay arithmetic and the input-history ring, pure JVM, on BOTH trees (the
 * heretical lane's copy under complete segregation runs the same cases: a drift in either fails here).
 *
 * The arithmetic (WarmReplay KDoc): a pair's ratio R/r in lowest terms is P/Q. Output frame n of either kernel is the
 * signal centred on source time n*Q/P. A successor fed the same input from a source frame f0 that is a MULTIPLE of Q
 * has its phase at zero there, as the outgoing one's was at that frame; it is warm once f0 <= O*Q/P - W (W = its tail,
 * source frames); its first K = O - (f0/Q)*P outputs are discarded, and its output O is the next frame owed.
 *
 * HAND FIGURE (44.1 -> 48 kHz, P/Q = 160/147; O = 100,000, W = 2,800):
 *   m = floor((O*Q - W*P) / (P*Q)) = floor((14,700,000 - 448,000) / 23,520) = floor(605.95) = 605;
 *   f0 = m*Q = 605 * 147 = 88,935;  K = O - m*P = 100,000 - 96,800 = 3,200.
 *   Check: O*Q/P = 91,875 source frames consumed; f0 = 88,935 <= 91,875 - 2,800 = 89,075 (warm), and f0 + Q = 89,082 > 89,075 (the latest such multiple).
 */
class WarmReplayTest {

    /** A plan function and ring factory for one tree, so each case runs on both. */
    private class Tree(
        val name: String,
        val plan: (Long, Int, Int, Int, Long, Long) -> Pair<Long, Long>?,
        val ringFrames: (Int, Int, Int) -> Int,
        val warmFrames: (Double, Double) -> Int,
        val warmFramesMode: (Double, Double, Double, Boolean) -> Int,
        val gcd: (Int, Int) -> Int,
        val newRing: (Int, Int) -> RingOps,
        val constants: List<Any>,
    )

    private interface RingOps {
        val end: Long
        val start: Long
        fun append(src: FloatArray, frames: Int)
        fun copyTo(at: Long, dst: FloatArray, maxFrames: Int): Int
        fun clear()
    }

    private val trees = listOf(
        Tree(
            "engine",
            { o, p, q, w, rs, re -> WarmReplay.plan(o, p, q, w, rs, re)?.let { it.startFrame to it.discardOutputs } },
            WarmReplay::ringFrames, WarmReplay::warmFrames, { d, b, sp, mp -> WarmReplay.warmFrames(d, b, sp, mp) }, WarmReplay::gcd,
            { cap, ch ->
                val r = InputRing(cap, ch)
                object : RingOps {
                    override val end get() = r.end
                    override val start get() = r.start
                    override fun append(src: FloatArray, frames: Int) = r.append(src, frames)
                    override fun copyTo(at: Long, dst: FloatArray, maxFrames: Int) = r.copyTo(at, dst, maxFrames)
                    override fun clear() = r.clear()
                }
            },
            listOf(WarmReplay.ENABLED, WarmReplay.CROSSFADE_ACROSS_CLASSES, WarmReplay.FADE_MIN_MS, WarmReplay.FADE_MAX_MS, WarmReplay.PUMP_CHUNK_FRAMES, WarmReplay.RING_CAP_FRAMES, WarmReplay.RING_CAP_SAMPLES, WarmReplay.RING_SLACK_FRAMES),
        ),
        Tree(
            "heretical",
            { o, p, q, w, rs, re -> HereticalWarmReplay.plan(o, p, q, w, rs, re)?.let { it.startFrame to it.discardOutputs } },
            HereticalWarmReplay::ringFrames, HereticalWarmReplay::warmFrames, { d, b, sp, mp -> HereticalWarmReplay.warmFrames(d, b, sp, mp) }, HereticalWarmReplay::gcd,
            { cap, ch ->
                val r = HereticalRing(cap, ch)
                object : RingOps {
                    override val end get() = r.end
                    override val start get() = r.start
                    override fun append(src: FloatArray, frames: Int) = r.append(src, frames)
                    override fun copyTo(at: Long, dst: FloatArray, maxFrames: Int) = r.copyTo(at, dst, maxFrames)
                    override fun clear() = r.clear()
                }
            },
            listOf(HereticalWarmReplay.ENABLED, HereticalWarmReplay.CROSSFADE_ACROSS_CLASSES, HereticalWarmReplay.FADE_MIN_MS, HereticalWarmReplay.FADE_MAX_MS, HereticalWarmReplay.PUMP_CHUNK_FRAMES, HereticalWarmReplay.RING_CAP_FRAMES, HereticalWarmReplay.RING_CAP_SAMPLES, HereticalWarmReplay.RING_SLACK_FRAMES),
        ),
    )

    // TA1: the hand figure above: plan(100000, 160, 147, 2800, ringStart = 60000, ringEnd = 91875) = (f0 88,935, K 3,200); f0 is a multiple of Q (88,935 = 605 * 147); the warm bound and its maximality hold
    //   (88,935 <= 89,075 < 89,082). The control that makes a wrong formula fail: replacing W by 0 gives f0 = floor(91875/147)*147 = 625*147 = 91,875 (K = 0), different from the above.
    // TA2: a listener who toggles the filter hears the old filter's stream continue in the new one, sample for sample after the discarded K.
    // TA3: WarmReplay.plan (G2 warm replay), both trees.
    @Test
    fun `the plan reproduces the hand figure and the latest warm multiple of Q`() {
        for (t in trees) {
            assertEquals(t.name, 88_935L to 3_200L, t.plan(100_000, 160, 147, 2_800, 60_000, 91_875))
            assertEquals(t.name + " W=0", 91_875L to 0L, t.plan(100_000, 160, 147, 0, 60_000, 91_875))
        }
    }

    // TA1: before the stream's first Q frames the plan clamps to f0 = 0 (the successor's cold start IS the true start): O = 1,000, W = 2,800 gives (0, K = 1,000) with the ring starting at 0.
    //   A ring that has already dropped frame 0 makes that start unlawful: null (a declared cold splice). Likewise a ring whose start is past f0 (ringStart 89,000 > 88,935), a ring that ends
    //   before f0 (ringEnd 88,000), and the out-of-S pair 2,000,003 -> 96,000 (Q = 2,000,003, P = 96,000) once past the first Q frames, where no multiple of Q lies in a 131,072-frame ring: null.
    //   Invalid input (p or q <= 0, O < 0, ringEnd <= 0) is null.
    // TA2: where no lawful replay start exists the toggle is a DECLARED cold splice, never a guessed one.
    // TA3: WarmReplay.plan null contract; the declared-cold-splice rule.
    @Test
    fun `the plan clamps to the stream start and declares null where no lawful start exists`() {
        for (t in trees) {
            assertEquals(t.name, 0L to 1_000L, t.plan(1_000, 160, 147, 2_800, 0, 919))
            assertNull(t.name, t.plan(1_000, 160, 147, 2_800, 10, 919))
            assertNull(t.name, t.plan(100_000, 160, 147, 2_800, 89_000, 91_875))
            assertNull(t.name, t.plan(100_000, 160, 147, 2_800, 60_000, 88_000))
            assertNull(t.name + " out-of-S", t.plan(48_000L * 40, 96_000, 2_000_003, 2_800, 100_000, 100_000 + 131_072))
            assertNull(t.name, t.plan(100, 0, 147, 0, 0, 10))
            assertNull(t.name, t.plan(100, 160, 0, 0, 0, 10))
            assertNull(t.name, t.plan(-1, 160, 147, 0, 0, 10))
            assertNull(t.name, t.plan(100, 160, 147, 0, 0, 0))
        }
    }

    // TA1: the invariants over a sweep: for the pairs 44.1->48, 48->44.1, 96->44.1, 88.2->96, 44.1->192 and W in {0, 1, 777, 2800, 9999}, O from 50,000 to 250,000 in steps of 4,321 (a ring that holds
    //   [0, ceil(O*Q/P)]): the plan exists; f0 % Q == 0; K = O - (f0/Q)*P >= 0; the successor is warm (f0 <= O*Q/P - W, checked in exact integers: f0*P <= O*Q - W*P); f0 is the LATEST such multiple
    //   ((f0+Q)*P > O*Q - W*P); and K <= W*P/Q + P (the documented bound, a few thousand frames).
    // TA2: every toggle position, every pair of S, is an exact continuation.
    // TA3: WarmReplay.plan arithmetic.
    @Test
    fun `the plan's invariants hold across pairs, tails and positions`() {
        val pairs = listOf(44_100 to 48_000, 48_000 to 44_100, 96_000 to 44_100, 88_200 to 96_000, 44_100 to 192_000)
        for (t in trees) for ((r, rr) in pairs) {
            val g = t.gcd(r, rr)
            val p = rr / g
            val q = r / g
            for (w in intArrayOf(0, 1, 777, 2_800, 9_999)) {
                var o = 50_000L
                while (o <= 250_000L) {
                    val consumed = (o * q + p - 1) / p
                    val plan = t.plan(o, p, q, w, 0, consumed)
                    assertNotNull("${t.name} $r->$rr O=$o W=$w", plan)
                    val (f0, k) = plan!!
                    assertEquals(0L, f0 % q)
                    assertTrue(k >= 0)
                    assertEquals(o - (f0 / q) * p, k)
                    assertTrue("warm: f0*P <= O*Q - W*P", f0 * p <= o * q - w.toLong() * p)
                    assertTrue("latest: (f0+Q)*P > O*Q - W*P", (f0 + q) * p > o * q - w.toLong() * p)
                    assertTrue("K=$k <= W*P/Q + P", k <= w.toLong() * p / q + p)
                    o += 4_321
                }
            }
        }
    }

    // TA1: ringFrames(maxWarm, Q, channels) = 2*maxWarm + Q + 2048 under the cap: (2800, 147, 2) = 5600 + 147 + 2048 = 7,795; capped at 1,048,576 frames, and by 2^24 samples for wide layouts
    //   (16 channels: 1,048,576; 32 channels: 524,288); channels 0 is treated as 1. warmFrames rounds the tail up and floors at 0: (1000.2, 1800.5) = ceil(2800.7) = 2,801; (-5, 0) = 0; (1000.0, 1800.0) = 2,800.
    //   gcd(44100, 48000) = 300 (so P/Q = 160/147), gcd(96000, 44100) = 300, gcd(7, 0) = 7. The constants are pinned at their landed values.
    // TA2: the ring is large enough for one toggle and never an unbounded allocation.
    //   DECLARED (Even Interval G2, the in-S cap removed): RING_CAP_FRAMES is 1,048,576 so that EVERY pair of S has a lawful replay; the worst S ring, 705.6 -> 8 kHz, is 902,770 frames = 902,770 * 2 channels * 4 bytes = 7,222,160 bytes
    //   (7.22 MB stereo), asserted below as arithmetic; a ring beyond the cap is the declared cold splice.
    // TA3: WarmReplay.ringFrames / warmFrames / gcd / constants.
    @Test
    fun `ring sizing, tails, gcd and the landed constants`() {
        for (t in trees) {
            assertEquals(7_795, t.ringFrames(2_800, 147, 2))
            assertEquals(202_195, t.ringFrames(100_000, 147, 2))           // 200,000 + 147 + 2,048: under the cap now
            assertEquals(1_048_576, t.ringFrames(600_000, 147, 2))         // capped at 2^20 frames
            assertEquals(1_048_576, t.ringFrames(600_000, 147, 8))
            assertEquals(1_048_576, t.ringFrames(600_000, 147, 16))        // 16 * 2^20 samples = the sample cap exactly
            assertEquals(524_288, t.ringFrames(600_000, 147, 32))          // wide layouts shrink the frame count (2^24 samples)
            assertEquals(2 * 10 + 5 + 2_048, t.ringFrames(10, 5, 0))
            assertEquals(2_801, t.warmFrames(1_000.2, 1_800.5))
            assertEquals(0, t.warmFrames(-5.0, 0.0))
            assertEquals("minimum phase: the span is the window when it exceeds D + B", 3_501, t.warmFramesMode(0.0, 1_000.2, 3_500.5, true))
            assertEquals("linear phase ignores the span", 2_801, t.warmFramesMode(1_000.2, 1_800.5, 9_999.0, false))
            assertEquals("minimum phase never goes below D + B", 2_801, t.warmFramesMode(1_000.2, 1_800.5, 10.0, true))
            assertEquals(2_800, t.warmFrames(1_000.0, 1_800.0))
            assertEquals(300, t.gcd(44_100, 48_000))
            assertEquals(300, t.gcd(96_000, 44_100))
            assertEquals(7, t.gcd(7, 0))
            assertEquals(listOf<Any>(true, true, 10, 150, 1_024, 1_048_576, 1 shl 24, 2_048), t.constants)
        }
    }

    // TA1: the WORST ring of S (705.6 -> 8 kHz: widest warm window 449,920 source frames, Q = 882) is whatever the PRODUCTION formula says, on both trees: ringFrames(449_920, 882, 2) == 2 * 449,920 + 882 + 2,048 = 902,770 frames,
    //   under RING_CAP_FRAMES (1,048,576), and 902,770 frames * 2 channels * 4 bytes = 7,222,160 bytes (7.22 MB stereo). A regression of the formula (a dropped slack, the cap lowered below this ring, the channel clamp) fails here.
    //   The cap itself: a window beyond it (ringFrames(10,000,000, 882, 2)) is clamped to exactly RING_CAP_FRAMES.
    // TA2: every pair of S has a lawful replay (the ring is big enough) at a bounded memory cost, and the rare pair beyond the cap is a declared cold splice rather than an unbounded allocation.
    // TA3: WarmReplay.ringFrames / RING_CAP_FRAMES (the in-S cap removed, Even Interval G2); both trees.
    @Test
    fun `the worst in-S ring is the production formula, under the cap, about 7 MB at stereo`() {
        for (t in trees) {
            val worst = t.ringFrames(449_920, 882, 2)
            assertEquals(t.name, 902_770, worst)
            assertTrue(t.name, worst <= (t.constants[5] as Int))
            assertEquals(t.name, 7_222_160L, worst.toLong() * 2 * 4)
            assertEquals(t.name + " cap", t.constants[5] as Int, t.ringFrames(10_000_000, 882, 2))
        }
    }

    private fun frames(from: Long, count: Int): FloatArray = FloatArray(count * 2) { i -> (from + i / 2).toFloat() * (if (i % 2 == 0) 1f else -1f) }

    // TA1: the ring (capacity 8 frames, stereo; frame n holds (+n, -n)): append 5 -> end 5, start 0, copyTo(1, 4 frames) returns frames 1..4 in order; append 6 more (wraps) -> end 11, start 3, copyTo(3, 8)
    //   returns exactly frames 3..10 (the wrap is seamless), copyTo(2) is 0 (dropped) and copyTo(11) is 0 (not yet arrived); a chunk LARGER than the capacity (20 frames, 11..30) keeps only its last 8 (23..30),
    //   end 31, start 23, and the held content is those frames; clear() restarts the axis at 0 (end 0, start 0). An empty append changes nothing.
    // TA2: the replay feeds the successor the very input the outgoing kernel consumed, frame for frame.
    // TA3: InputRing.append / copyTo / start / end / clear, both trees.
    @Test
    fun `the input ring holds the last capacity frames on an absolute axis, across wraps and oversize chunks`() {
        for (t in trees) {
            val r = t.newRing(8, 2)
            r.append(frames(0, 5), 5)
            assertEquals(5L, r.end); assertEquals(0L, r.start)
            val out = FloatArray(16)
            assertEquals(4, r.copyTo(1, out, 4))
            assertEquals(frames(1, 4).toList(), out.copyOf(8).toList())

            r.append(frames(5, 6), 6)
            assertEquals(11L, r.end); assertEquals(3L, r.start)
            assertEquals(8, r.copyTo(3, out, 8))
            assertEquals(frames(3, 8).toList(), out.toList())
            assertEquals(0, r.copyTo(2, out, 8))
            assertEquals(0, r.copyTo(11, out, 8))

            r.append(frames(11, 20), 20)
            assertEquals(31L, r.end); assertEquals(23L, r.start)
            assertEquals(8, r.copyTo(23, out, 8))
            assertEquals(frames(23, 8).toList(), out.toList())

            r.append(FloatArray(0), 0)
            assertEquals(31L, r.end)
            r.clear()
            assertEquals(0L, r.end); assertEquals(0L, r.start)
        }
    }
}
