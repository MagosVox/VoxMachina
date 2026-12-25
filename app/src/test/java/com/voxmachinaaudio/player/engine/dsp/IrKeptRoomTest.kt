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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Rite of the Stated Room G2 (F-WR2 (a): the cut is stated), SR-I5, re-derived by the Rite of the Anchored Ceiling G1 (the cap is the room's rate-aware ceiling, 131,072 at every rate up to 384 kHz and 65,536 at 768 kHz): no room is shorter than its file
 * without the readout saying so. Pure JVM pins of `irKeptRoom(fileFrames, originalRateHz, taps, finalRateHz)` and of the
 * words `IrKeptRoom.keptOfFileLabel()`.
 *
 * ORACLE DISCIPLINE (attestation charter, no self-oracled expectation). Production decides "cut" with `irYieldFrames`, the
 * dispatcher's own yield. These tests never call it as the oracle. Every expected value is a hand figure in a comment, and the
 * grid and loader tests below derive the expectation with [trueYield], the test's own un-reduced ceil(n * rr / r) (no gcd, so
 * it shares nothing with the dispatcher's reduced P/Q), and with the closed form n* = floor(cap(rr) * r / rr), the longest file
 * whose whole yield still fits the cap. cap(rr) is the test's own formula, [capAt]: min(131,072, floor(65,536 * 768,000 / rr)), never the production function.
 *
 * The kept length a real load stores is min(whole yield, cap(rr)) (the dispatcher feeds the leading portion that reaches
 * the ceiling; the loader's copyOf keeps no more). So a cut is exactly "whole yield > cap(rr)".
 *
 * HAND FIGURES (yield of n frames at r -> rr is ceil(n * rr / r)):
 * - The cap (hand): 192k, 96k, 48k, 44.1k all 131,072 (the clamp; the formula gives 262,144 at 192k, 524,288 at 96k); 768k 65,536.
 * - 48k x 40,000 frames -> 192k (P/Q = 4): yield 160,000 > 131,072, cut. Kept 131,072 / 192,000 = 0.682667 s; file 40,000 / 48,000 = 0.833333 s.
 * - 48k x 200,000 -> 48k: yield 200,000 > 131,072, cut. Kept 131,072 / 48,000 = 2.730667 s; file 200,000 / 48,000 = 4.166667 s.
 * - 48k -> 96k (P/Q = 2): 65,536 frames -> 131,072 (the boundary, fits whole); 65,537 -> 131,074 (cut by two frames, kept 131,072).
 * - 192k -> 48k (P/Q = 1/4): 524,288 frames -> 131,072 (fits exactly); 524,289 -> ceil(131,072.25) = 131,073 (cut). 96k -> 48k (P/Q = 1/2): 262,144 -> 131,072 (fits); 262,145 -> 131,073 (cut).
 * - 48k -> 768k (P/Q = 16): 4,096 frames -> 65,536 (fits the 768 kHz ceiling exactly); 4,097 -> 65,552 (cut).
 * - 44.1k -> 48k (P/Q = 160/147): 147 * 131,072 = 19,267,584. 160 * 120,422 = 19,267,520 < 19,267,584, so 120,422 frames -> ceil(131,071.93) = 131,072 (fits).
 *   160 * 120,423 = 19,267,680 > 19,267,584, so 120,423 -> ceil(131,072.61) = 131,073 (cut). One frame is the whole difference.
 * - 48k -> 44.1k (P/Q = 147/160): 160 * 131,072 = 20,971,520. 147 * 142,663 = 20,971,461 < 20,971,520, so 142,663 -> ceil(131,071.6) = 131,072 (fits);
 *   147 * 142,664 = 20,971,608 > 20,971,520, so 142,664 -> ceil(131,072.2) = 131,073 (cut).
 *   (A line compared by seconds-with-a-tolerance would hang its verdict on rounding; the yield cannot.)
 */
class IrKeptRoomTest {

    private companion object {
        /** The test's OWN ceiling formula (never the production function): min(131,072, floor(65,536 * 768,000 / rr)). */
        fun capAt(rr: Int): Int = minOf(131_072L, 65_536L * 768_000L / rr).toInt()
        val RATES = listOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000, 705_600, 768_000)

        /** The test's own exact yield: ceil(n * rr / r), un-reduced (no gcd), Long arithmetic. */
        fun trueYield(n: Int, r: Int, rr: Int): Long = (n.toLong() * rr + r - 1) / r

        /** The kept length a real load stores: the whole yield, held at the ceiling of the target rate. */
        fun keptTaps(n: Int, r: Int, rr: Int): Int = minOf(trueYield(n, r, rr), capAt(rr).toLong()).toInt()
    }

    private fun room(fileFrames: Int, r: Int, taps: Int, rr: Int): IrKeptRoom {
        val kept = irKeptRoom(fileFrames, r, taps, rr)
        assertNotNull("room for $fileFrames @ $r -> $rr, taps $taps", kept)
        return kept!!
    }

    // TA1: an IR whose whole yield fits the cap states nothing: 48k x 4,096 -> 48k (yield 4,096, kept 4,096); 44.1k x 4,096 -> 48k (yield ceil(655,360 / 147) = 4,459, kept 4,459);
    //   48k x 1 frame -> 48k (yield 1, kept 1); 192k x 262,144 -> 44.1k (yield 60,212, kept 60,212, the longest loader-lawful file at the harshest downsample).
    // TA2: a short headphone-correction IR never gets a "kept ... of ..." line it did not earn.
    // TA3: SR-I5 (the converse: no false line). Mutation: cut = taps < fileFrames (ignoring rate) -> 44.1 -> 48 reads cut (4,459 > 4,096) or the 192 -> 44.1 case reads cut -> a pin fails.
    @Test
    fun `an IR under the cap at its rate states no cut`() {
        assertFalse(room(4_096, 48_000, 4_096, 48_000).cut)
        assertFalse(room(4_096, 44_100, 4_459, 48_000).cut)
        assertFalse(room(1, 48_000, 1, 48_000).cut)
        assertFalse(room(262_144, 192_000, 60_212, 44_100).cut)
    }

    // TA1: 48k x 40,000 frames at a 192k session: yield 160,000 > 131,072, so cut; kept 131,072 / 192,000 = 0.682667 s, file 40,000 / 48,000 = 0.833333 s; ms 682.67 and 833.33;
    //   the words "683 ms of 833 ms".
    // TA2: the Regent reads exactly what the cap took from his room: both durations, kept first.
    // TA3: SR-I5; F-WR2 (a). Mutations: durations swapped, taps / originalRate, fileFrames / finalRate -> a pin fails.
    @Test
    fun `a 48k IR of 40000 frames at 192k is cut and states 683 ms of 833 ms`() {
        val r = room(40_000, 48_000, capAt(192_000), 192_000)
        assertTrue(r.cut)
        assertEquals(0.682667, r.keptSeconds, 1e-6)
        assertEquals(0.833333, r.fileSeconds, 1e-6)
        assertEquals(682.667, r.keptMs, 1e-3)
        assertEquals(833.333, r.fileMs, 1e-3)
        assertEquals("683 ms of 833 ms", r.keptOfFileLabel())
    }

    // TA1: 48k x 80,000 frames (1.666667 s) at 96k: yield 160,000 > 131,072, cut; kept 131,072 / 96,000 = 1.365333 s -> "1365"; file 80,000 / 48,000 = 1.666667 s -> "1667".
    //   (The words pin "683 ms of 1250 ms" of the Stated Room campaign stays in the label test below, built from seconds directly.) And 48k x 60,000 frames at 96k (yield 120,000 <= 131,072) is NOT cut.
    // TA2: the example the card shows the listener is the one the law wrote.
    // TA3: F-WR2 (a) words; Linguistica's "Kept" row value.
    @Test
    fun `a 48k IR of 80000 frames at 96k reads 1365 ms of 1667 ms, and 60000 frames states nothing`() {
        val r = room(80_000, 48_000, capAt(96_000), 96_000)
        assertTrue(r.cut)
        assertEquals("1365 ms of 1667 ms", r.keptOfFileLabel())
        assertFalse(room(60_000, 48_000, 120_000, 96_000).cut)
    }

    // TA1: the equal-rate path with a file over the cap: 48k x 200,000 -> 48k, yield 200,000 > 131,072: cut; kept 131,072 / 48,000 = 2.730667 s, file 4.166667 s -> "2731 ms of 4167 ms".
    //   Equal rate, file exactly at the cap: 131,072 frames -> yield 131,072, kept 131,072: no line; one frame more (131,073) cut.
    // TA2: the cut is stated even when no resample ran (the loader's copyOf to the ceiling is a cut site of its own).
    // TA3: SR-I5, the loader's equal-rate cut site. Mutation: the predicate runs only when originalRate != finalRate -> the first pin fails.
    @Test
    fun `the equal-rate path states the cut of a file over the cap, and only over it`() {
        val over = room(200_000, 48_000, capAt(48_000), 48_000)
        assertTrue(over.cut)
        assertEquals("2731 ms of 4167 ms", over.keptOfFileLabel())
        assertFalse(room(131_072, 48_000, capAt(48_000), 48_000).cut)
        assertTrue(room(131_073, 48_000, capAt(48_000), 48_000).cut)
    }

    // TA1: the exact boundary, where the whole yield equals the ceiling: 48k x 65,536 -> 96k (yield 131,072) no line; 65,537 (yield 131,074) cut; the downsample 192k x 524,288 -> 48k (yield
    //   exactly 131,072) no line; 524,289 (ceil(131,072.25) = 131,073) cut; 96k x 262,144 -> 48k (yield 131,072) no line, 262,145 (ceil(131,072.5) = 131,073) cut; and at 768 kHz, where the ceiling is
    //   65,536: 48k x 4,096 -> 768k (yield 65,536) no line, 4,097 (yield 65,552) cut.
    // TA2: a file that fits to the frame is not accused; a file one frame too long is.
    // TA3: SR-I5, boundary (off-by-one both ways). Mutations: `taps <= yield` (the exact fits read cut), `taps < yield - 1` or a one-frame tolerance (the first-frame-over reads clean) -> a pin fails.
    //   (The campaign's "one-frame tolerance" for resampled lengths is not needed: the cascade's total is exact, so the yield is the whole question.)
    @Test
    fun `the exact boundary states no line and one frame more states the cut`() {
        assertFalse("48k x 65,536 -> 96k", room(65_536, 48_000, capAt(96_000), 96_000).cut)
        assertTrue("48k x 65,537 -> 96k", room(65_537, 48_000, capAt(96_000), 96_000).cut)
        assertFalse("192k x 524,288 -> 48k", room(524_288, 192_000, capAt(48_000), 48_000).cut)
        assertTrue("192k x 524,289 -> 48k", room(524_289, 192_000, capAt(48_000), 48_000).cut)
        assertFalse("96k x 262,144 -> 48k", room(262_144, 96_000, capAt(48_000), 48_000).cut)
        assertTrue("96k x 262,145 -> 48k", room(262_145, 96_000, capAt(48_000), 48_000).cut)
        assertFalse("48k x 4,096 -> 768k", room(4_096, 48_000, capAt(768_000), 768_000).cut)
        assertTrue("48k x 4,097 -> 768k", room(4_097, 48_000, capAt(768_000), 768_000).cut)
    }

    // TA1: downsampling. 192k x 100,000 frames -> 48k: yield ceil(100,000 / 4) = 25,000 <= 131,072: no line (the file is long, the room it makes at 48k is short). 192k x 800,000 (not
    //   loader-lawful, the pure function takes it) -> 200,000 > 131,072: cut; kept 131,072 / 48,000 = 2.730667 s of 800,000 / 192,000 = 4.166667 s -> "2731 ms of 4167 ms".
    //   96k x 400,000 -> 48k: yield 200,000, cut; kept 2.730667 s, file 400,000 / 96,000 = 4.166667 s.
    // TA2: a long file is not accused when downsampling shortens it under the cap; it is when even the downsampled length outruns it.
    // TA3: SR-I5 (rate-aware: the yield, not the raw frame count, is the comparand). Mutation: compare fileFrames to taps -> the 100,000-frame case reads cut -> a pin fails.
    @Test
    fun `downsampling compares the yield, not the file's frame count`() {
        assertFalse(room(100_000, 192_000, 25_000, 48_000).cut)
        val long = room(800_000, 192_000, capAt(48_000), 48_000)
        assertTrue(long.cut)
        assertEquals("2731 ms of 4167 ms", long.keptOfFileLabel())
        assertTrue(room(400_000, 96_000, capAt(48_000), 48_000).cut)
    }

    // TA1: the fractional ratios at the boundary (ceiling 131,072). 44.1k -> 48k (160/147): 120,422 frames -> 131,072 (160 * 120,422 = 19,267,520 < 147 * 131,072 = 19,267,584): NO line; 120,423 -> 131,073
    //   (19,267,680 > 19,267,584): cut. 48k -> 44.1k (147/160): 142,663 -> ceil(20,971,461 / 160) = ceil(131,071.6) = 131,072: NO line; 142,664 -> ceil(131,072.2) = 131,073: cut.
    //   Also 44.1k -> 48k at 120,421 -> 19,267,360 / 147 = 131,070.9 -> yield 131,071, kept 131,071: no line (the kept kernel is the whole yield).
    // TA2: a rounding wobble can neither accuse a file that fits to the frame nor excuse one frame lost. The file is 1.4 ms or so either side of the cut and the verdict flips exactly at the frame.
    // TA3: SR-I5; "the 44.1k <-> 48k fractional ratios show the yield arithmetic is exact". Mutations: a Double comparison of seconds, a floor instead of a ceil in the yield (60,211 reads 65,535 -> clean for
    //   a file at 131,072 -> still clean, but 120,423 floors to 131,072 -> reads clean, a missed cut) -> a pin fails.
    @Test
    fun `the 44_1k and 48k fractional ratios flip at exactly one frame`() {
        assertFalse("44.1 -> 48 at 120,422", room(120_422, 44_100, 131_072, 48_000).cut)
        assertTrue("44.1 -> 48 at 120,423", room(120_423, 44_100, 131_072, 48_000).cut)
        assertFalse("44.1 -> 48 at 120,421", room(120_421, 44_100, 131_071, 48_000).cut)
        assertFalse("48 -> 44.1 at 142,663", room(142_663, 48_000, 131_072, 44_100).cut)
        assertTrue("48 -> 44.1 at 142,664", room(142_664, 48_000, 131_072, 44_100).cut)
    }

    // TA1: the closed form n* = floor(cap(rr) * r / rr) is the longest file whose whole yield fits (ceil(n rr / r) <= cap(rr) <=> n rr <= cap(rr) r). Over EVERY ordered pair of 17 session rates
    //   (8k .. 768k, equal rates included, 289 pairs): the file of n* frames (taps = its whole yield) states no cut, and the file of n* + 1 frames (taps held at cap(rr)) states a cut. For
    //   example 8k -> 768k: cap 65,536, n* = floor(65,536 / 96) = 682, yield 65,472 (fits), 683 -> 65,568 (cut); 768k -> 8k: cap 131,072, n* = 131,072 * 96 = 12,582,912.
    // TA2: no rate pair, however awkward its reduced ratio, gives a false line below the boundary or a missed line at it.
    // TA3: SR-I5 over the rate space; independent oracle (closed form + un-reduced yield, not the dispatcher's). Mutations: any rounding error in P/Q (swapped P and Q, a truncated quotient) -> a pair fails.
    @Test
    fun `every rate pair flips at its own boundary frame`() {
        for (r in RATES) for (rr in RATES) {
            val cap = capAt(rr)
            val nStar = (cap.toLong() * r / rr).toInt()
            assertTrue("n* positive $r -> $rr", nStar >= 1)
            assertTrue("n* fits $r -> $rr", trueYield(nStar, r, rr) <= cap)
            assertTrue("n* + 1 does not fit $r -> $rr", trueYield(nStar + 1, r, rr) > cap)
            val fits = room(nStar, r, keptTaps(nStar, r, rr), rr)
            assertFalse("no line at n* = $nStar, $r -> $rr", fits.cut)
            val over = room(nStar + 1, r, keptTaps(nStar + 1, r, rr), rr)
            assertTrue("a line at n* + 1 = ${nStar + 1}, $r -> $rr", over.cut)
        }
    }

    // TA1: the predicate agrees with the REAL loader. A WAV of n mono frames is loaded through the real ConvolverIrLoader with a dispatcher that returns the TRUE yield (ceil(n * rr / r) frames, from
    //   trueYield, not a canned length; the loader's own cap then keeps the ceiling of the target rate). The loaded ConvolverIr's own keptRoom() is cut for: 48k x 40,000 -> 192k (taps 131,072 of yield 160,000); 48k x 200,000 -> 48k
    //   (the equal-rate copy, taps 131,072); 48k x 65,537 -> 96k; 44.1k x 120,423 -> 48k; 48k x 142,664 -> 44.1k; 48k x 4,097 -> 768k (taps 65,536 of 65,552). And NOT cut for: 48k x 4,096 -> 48k; 48k x 65,536 -> 96k;
    //   44.1k x 120,422 -> 48k; 48k x 142,663 -> 44.1k; 192k x 100,000 -> 48k (taps 25,000); 48k x 4,096 -> 768k (yield exactly 65,536). Each case's taps is the hand figure: min(yield, the ceiling).
    // TA2: the line the card states is derived from what the loader really stored, not from a number the test chose for it; a cut site the loader moves cannot drift away from the predicate unseen.
    // TA3: SR-I5, the loader seam (rawSamples, originalRateHz, taps, finalRateHz as the loader fills them). Mutation: the loader keeps fewer or more than min(yield, ceiling) -> a taps pin fails; the
    //   predicate reads rawSamples.size without dividing by channels -> not caught at mono (see the stereo case below, which is).
    @Test
    fun `the predicate agrees with the real loader driven by the true yield`() {
        data class Case(val rate: Int, val frames: Int, val target: Int, val expectedTaps: Int, val cut: Boolean)
        val cases = listOf(
            Case(48_000, 40_000, 192_000, 131_072, true),   // yield 160,000
            Case(48_000, 200_000, 48_000, 131_072, true),   // equal rate, copyOf to the ceiling
            Case(48_000, 65_537, 96_000, 131_072, true),    // yield 131,074
            Case(44_100, 120_423, 48_000, 131_072, true),   // yield 131,073
            Case(48_000, 142_664, 44_100, 131_072, true),   // yield 131,073
            Case(48_000, 4_097, 768_000, 65_536, true),     // yield 65,552 against the 768 kHz ceiling 65,536
            Case(48_000, 4_096, 48_000, 4_096, false),      // yield 4,096
            Case(48_000, 65_536, 96_000, 131_072, false),   // yield 131,072 exactly
            Case(44_100, 120_422, 48_000, 131_072, false),  // yield 131,072 (131,071.93 rounded up)
            Case(48_000, 142_663, 44_100, 131_072, false),  // yield 131,072 (131,071.6 rounded up)
            Case(48_000, 4_096, 768_000, 65_536, false),    // yield 65,536 exactly at 768 kHz
            Case(192_000, 100_000, 48_000, 25_000, false),  // yield 25,000
        )
        for (c in cases) {
            val loader = ConvolverIrLoader(TrueYieldDispatcher(), FakeIrPeakGainMeasurer())
            val bytes = WavBuilder.pcm16(c.rate, 1, ShortArray(c.frames) { 1 })
            val result = loader.load(bytes, "case", null, c.target, 1)
            val ir = (result as ConvolverIrLoader.LoadResult.Success).ir
            val label = "${c.frames} @ ${c.rate} -> ${c.target}"
            assertEquals("$label taps", c.expectedTaps, ir.taps)
            assertEquals("$label raw frames", c.frames, ir.rawSamples.size / ir.channels)
            val kept = ir.keptRoom()
            assertNotNull("$label keptRoom", kept)
            assertEquals("$label cut", c.cut, kept!!.cut)
        }
    }

    // TA1: a STEREO file's frame count is its samples / 2: 48k stereo x 40,000 frames (rawSamples 80,000 floats) at 192k states the same 683 ms of 833 ms as the mono file (131,072 / 192,000 s kept), not "of 417 ms".
    // TA2: a stereo room is not mistaken for half its length.
    // TA3: SR-I5, the channel division in ConvolverIr.keptRoom(). Mutation: rawSamples.size without / channels -> the label reads 1667 ms and cut -> fails.
    @Test
    fun `a stereo file's frame count divides the samples by two`() {
        val loader = ConvolverIrLoader(TrueYieldDispatcher(), FakeIrPeakGainMeasurer())
        val bytes = WavBuilder.pcm16(48_000, 2, ShortArray(80_000) { 1 })
        val ir = (loader.load(bytes, "stereo", null, 192_000, 2) as ConvolverIrLoader.LoadResult.Success).ir
        assertEquals(80_000, ir.rawSamples.size)
        assertEquals("683 ms of 833 ms", ir.keptRoom()!!.keptOfFileLabel())
    }

    // TA1: a figure that is not positive has nothing to state: irKeptRoom(0, ...), (fileFrames -1), originalRate 0, taps 0, finalRate -1 -> null.
    // TA2: no division by zero and no line out of a corrupt carry.
    // TA3: SR-I5 (defensive floor).
    @Test
    fun `a non-positive figure states nothing`() {
        assertNull(irKeptRoom(0, 48_000, 100, 48_000))
        assertNull(irKeptRoom(-1, 48_000, 100, 48_000))
        assertNull(irKeptRoom(100, 0, 100, 48_000))
        assertNull(irKeptRoom(100, 48_000, 0, 48_000))
        assertNull(irKeptRoom(100, 48_000, 100, -1))
    }

    // TA1: the words. Unit is chosen by the FILE's duration so the pair shares it: under 10 s whole milliseconds, 10 s and over tenths of a second.
    //   9.9996 s file, 1.0 s kept -> 1000 ms of 9999.6 ms, which rounds to "1000 ms of 10000 ms" (stays in ms: file < 10.0 s); 10.0 s file with 1.365333 s kept -> "1.4 s of 10.0 s";
    //   20 s file, 12.34 s kept -> "12.3 s of 20.0 s"; 682.667 ms -> "683" (half-up on .667).
    // TA2: the pair is always comparable at a glance, kept first, one unit.
    // TA3: Linguistica's words; precision stated in the formatter.
    @Test
    fun `the label chooses one unit by the file's duration`() {
        assertEquals("1000 ms of 10000 ms", IrKeptRoom(true, 1.0, 9.9996).keptOfFileLabel())
        assertEquals("1.4 s of 10.0 s", IrKeptRoom(true, 65_536.0 / 48_000.0, 10.0).keptOfFileLabel())
        assertEquals("12.3 s of 20.0 s", IrKeptRoom(true, 12.34, 20.0).keptOfFileLabel())
        assertEquals("683 ms of 1250 ms", IrKeptRoom(true, 65_536.0 / 96_000.0, 1.25).keptOfFileLabel())
    }

    // TA1: a one-frame cut never reads equal. 48k x 131,073 frames at 48k, kept 131,072: kept 2730.6667 ms, file 2730.6875 ms; whole milliseconds print "2731" and "2731" and one decimal "2730.7" and "2730.7", so the precision rises
    //   to two decimals: "2730.67 ms of 2730.69 ms". The loop is bounded: kept == file exactly (a cut that is not one, a corrupt carry) stops at 6 decimals instead of looping:
    //   IrKeptRoom(true, 1.0, 1.0) -> "1000.000000 ms of 1000.000000 ms". Seconds branch: kept 10.00 s of 10.04 s file prints "10.0 s of 10.0 s" at one decimal, rises to "10.00 s of 10.04 s".
    // TA2: a stated cut never reads "1365 ms of 1365 ms", which would be the readout failing to say what it says.
    // TA3: SR-I5 words; bounded loop (no hang).
    @Test
    fun `a cut of a frame or two raises the precision until the two differ`() {
        val oneFrame = room(131_073, 48_000, capAt(48_000), 48_000)
        assertTrue(oneFrame.cut)
        assertEquals("2730.67 ms of 2730.69 ms", oneFrame.keptOfFileLabel())
        assertEquals("1000.000000 ms of 1000.000000 ms", IrKeptRoom(true, 1.0, 1.0).keptOfFileLabel())
        assertEquals("10.00 s of 10.04 s", IrKeptRoom(true, 10.00, 10.04).keptOfFileLabel())
    }

    // TA1: the label is locale-proof. With the JVM default locale GERMANY (decimal comma) the one-frame label still reads "2730.67 ms of 2730.69 ms" (Locale.ROOT).
    // TA2: a listener on a comma locale reads the same figure the export carries.
    // TA3: Linguistica; export parity. The locale is restored in a finally.
    @Test
    fun `the label does not follow the device locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("2730.67 ms of 2730.69 ms", room(131_073, 48_000, capAt(48_000), 48_000).keptOfFileLabel())
            assertEquals("12.3 s of 20.0 s", IrKeptRoom(true, 12.34, 20.0).keptOfFileLabel())
        } finally {
            Locale.setDefault(saved)
        }
    }

    // TA1: the dispatcher's own arithmetic (irYieldFrames, the one the loader's cap and the predicate both use) equals the test's un-reduced ceil(n * rr / r) on every ordered pair of the 17 rates
    //   for n in {1, 2, 3, 4,096, 32,769, 60,211, 60,212, 71,331, 71,332, 262,144}; and the hand figures 160,000 (48k x 40,000 -> 192k), 65,538 (48k x 32,769 -> 96k), 65,537 (44.1k x 60,212 -> 48k).
    // TA2: the predicate's yardstick is the very yield the resampler delivers (the cascade's total is exact, I2), not a second opinion that could drift.
    // TA3: SR-I5; Wayward/IrYieldCapTest TA1 (the dispatcher's yield is pinned to hand figures there too). Mutation: floor in irYieldFrames, a swapped P/Q -> a pair fails.
    @Test
    fun `the dispatcher's yield equals the test's own on every rate pair`() {
        for (r in RATES) for (rr in RATES) for (n in listOf(1, 2, 3, 4_096, 32_769, 60_211, 60_212, 71_331, 71_332, 262_144))
            assertEquals("$n @ $r -> $rr", trueYield(n, r, rr), irYieldFrames(n, r, rr))
        assertEquals(160_000L, irYieldFrames(40_000, 48_000, 192_000))
        assertEquals(65_538L, irYieldFrames(32_769, 48_000, 96_000))
        assertEquals(65_537L, irYieldFrames(60_212, 44_100, 48_000))
    }

    // TA1: SOURCE PIN. In ui/components/RenderPipelineCard.kt the "Kept" PipelineRow is shown from `irKeptRoom(` and ONLY under a `.cut` check
    //   (`if (room != null && room.cut)` precedes `PipelineRow("Kept", room.keptOfFileLabel())`); in ui/screens/dsp/ConvolverSubSection.kt the suffix is built under `.takeIf { it.cut }` from the playing room, else `ir.keptRoom()`,
    //   and reads " · <label> kept". POSITIVE CONTROLS: the same check fails on a planted body that shows the row without the `.cut` guard.
    // TA2: a room that is not cut never shows the line (the guard is what the predicate tests prove right); and the screen and the card state the same words from one function.
    // TA3: SR-I1-style single source (one function for the card, the screen and the export); SR-I5. Declared limit: a structural pin, not a render.
    @Test
    fun `the card and the DSP screen show the line only under the cut check, from one function`() {
        fun strip(t: String) = t.replace(Regex("/\\*.*?\\*/",RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
        fun cardGuarded(text: String): Boolean {
            val row = text.indexOf("PipelineRow(\"Kept\", room.keptOfFileLabel())")
            if (row < 0) return false
            val guard = text.lastIndexOf("room.cut", row)
            val derive = text.lastIndexOf("irKeptRoom(", row)
            return derive >= 0 && guard > derive
        }
        assertTrue("control: guarded row passes",
            cardGuarded("val room = irKeptRoom(a, b, c, d)\nif (room != null && room.cut) {\nPipelineRow(\"Kept\", room.keptOfFileLabel())\n}"))
        assertTrue("control: an unguarded row fails",
            !cardGuarded("val room = irKeptRoom(a, b, c, d)\nif (room != null) {\nPipelineRow(\"Kept\", room.keptOfFileLabel())\n}"))
        val root = listOf(java.io.File("app/src/main"), java.io.File("src/main")).firstOrNull { it.isDirectory }
        if (root == null) { println("SKIPPED LOUDLY: app/src/main not on disk from ${System.getProperty("user.dir")}"); return }
        fun src(rel: String) = strip(java.io.File(root, "java/com/voxmachinaaudio/player/$rel").readText().replace("\r\n", "\n"))
        assertTrue("RenderPipelineCard: the Kept row sits under the cut check, after irKeptRoom(", cardGuarded(src("ui/components/RenderPipelineCard.kt")))
        val screen = src("ui/screens/dsp/ConvolverSubSection.kt")
        assertTrue("ConvolverSubSection: suffix under the cut check", screen.contains("(if (playing != null) playing.kept else ir.keptRoom())?.takeIf { it.cut }"))
        assertTrue("ConvolverSubSection: suffix reads ' · <label> kept'", screen.contains("\" · \${it.keptOfFileLabel()} kept\""))
    }

    // ------------------------------------------------------------------------------------------------------------------------------------------------------
    // Rite of the Stated Room G3, P2-2 ("X of X kept" made unreachable, SR-I8). Both durations are printed on the KEPT kernel's rate base: kept = taps / finalRate,
    // file = irYieldFrames(fileFrames, originalRate, finalRate) / finalRate. The cut is `taps < yield`, two integers, so the two figures differ by at least one
    // sample period 1/finalRate (>= 1.302 microseconds at 768 kHz), which the precision rise (to 6 decimals) always resolves.
    // ------------------------------------------------------------------------------------------------------------------------------------------------------

    // TA1: the file's duration is the YIELD at the final rate, not fileFrames / originalRate. 44.1k x 4,096 frames at a 48k session: yield ceil(4,096 x 160 / 147) = ceil(4,458.2) = 4,459 (655,360 / 147 = 4,458.2), kept whole at 4,459 taps:
    //   keptSeconds 4,459 / 48,000 = 0.0928958 s (92.8958 ms) and fileSeconds the SAME 4,459 / 48,000 (the old figure 4,096 / 44,100 = 92.8798 ms would differ). cut false. And a cut one: 48k x 40,000 -> 192k: file 160,000 / 192,000 = 0.833333 s.
    // TA2: a whole room's two durations are one fact; a cut room's are measured on one clock.
    // TA3: SR-I8; production item 3. Mutation: fileSeconds = fileFrames / originalRate -> 92.8798 ms, the pin fails.
    @Test
    fun `the file's duration is its yield at the kept kernel's rate`() {
        val whole = room(4_096, 44_100, 4_459, 48_000)
        assertFalse(whole.cut)
        assertEquals(0.0928958333, whole.keptSeconds, 1e-9)
        assertEquals(0.0928958333, whole.fileSeconds, 1e-9)
        assertEquals(92.8958333, whole.fileMs, 1e-6)
        val cut = room(40_000, 48_000, 131_072, 192_000)
        assertEquals(0.8333333333, cut.fileSeconds, 1e-9)
    }

    // TA1: THE SWEEP, regenerated at the NEW ceiling cap(rr) = min(131,072, floor(65,536 x 768,000 / rr)) (the test's own capAt). For every ordered pair (r = the file's rate, rr = the session rate) of the 17 rates, the smallest file n whose whole yield passes the cap is
    //   n = floor(cap x r / rr) + 1 (ceil(n rr / r) > cap <=> n rr > cap r); it is a lawful file only if n <= 262,144 (MAX_FILE_FRAMES), so the pairs whose n is larger (a downsample whose first cut file is longer than the loader reads) are skipped, and the loop asserts
    //   that the lawful pairs are many (>= 150 of 289). For each: the kept kernel is the cap (taps = cap), so cut is TRUE; keptSeconds = cap / rr and fileSeconds = trueYield / rr to 1e-12 (the test's own un-reduced yield); the file figure differs from the old
    //   n / r by LESS than one sample period 1/rr (ceil adds under one output frame); the file is longer than the kept by at least 1/rr; and the label's two printed numbers DIFFER (parsed from "A <unit> of B <unit>", one unit).
    //   Hand examples: 8k -> 8k: cap 131,072, n = 131,073, kept 16.384 s, file 16.384125 s. 48k -> 96k: cap 131,072, n = 65,537, yield 131,074, kept 1.365333 s, file 1.365354 s. 12k -> 22.05k: cap 131,072, n = floor(131,072 x 12,000 / 22,050) + 1
    //   = floor(71,331.7) + 1 = 71,332, yield ceil(71,332 x 1.8375) = ceil(131,072.55) = 131,073.
    // TA2: no stated cut, at any pair of rates, ever reads "X of X".
    // TA3: SR-I8 across the rate space; Logis P1-1 (regenerated at the new ceiling). Mutations: the old figure n / r on the file side (the sample-period bound fails here, and the pinned cases below fail), a precision cap too low -> a pair prints equal.
    @Test
    fun `every cut prints two different figures at every rate pair`() {
        var covered = 0
        for (r in RATES) for (rr in RATES) {
            val cap = capAt(rr)
            val firstCut = cap.toLong() * r / rr + 1
            if (firstCut > 262_144L) continue
            val n = firstCut.toInt()
            covered++
            val label = "$n @ $r -> $rr"
            val y = trueYield(n, r, rr)
            assertTrue("$label: the yield passes the cap", y > cap)
            assertTrue("$label: n - 1 does not", n == 1 || trueYield(n - 1, r, rr) <= cap)
            val room = room(n, r, cap, rr)
            assertTrue("$label: cut", room.cut)
            assertEquals("$label kept", cap.toDouble() / rr, room.keptSeconds, 1e-12)
            assertEquals("$label file", y.toDouble() / rr, room.fileSeconds, 1e-12)
            assertTrue("$label: the file figure is within one sample period of the old n / r", Math.abs(room.fileSeconds - n.toDouble() / r) < 1.0 / rr)
            assertTrue("$label: the file is longer than the kept by a sample period", room.fileSeconds - room.keptSeconds >= 1.0 / rr - 1e-12)
            val printed = Regex("""^(\S+) (ms|s) of (\S+) (ms|s)$""").matchEntire(room.keptOfFileLabel())
            assertNotNull("$label: label shape '${room.keptOfFileLabel()}'", printed)
            val (kept, unitA, file, unitB) = printed!!.destructured
            assertEquals("$label: one unit", unitA, unitB)
            assertTrue("$label: the two printed figures differ: '${room.keptOfFileLabel()}'", kept != file)
            assertTrue("$label: the file prints larger", file.toDouble() > kept.toDouble())
        }
        assertTrue("the sweep covers the lawful pairs, got $covered", covered >= 150)
    }

    // TA1: THE 768 kHz PIN. 768,000 Hz file of 65,537 frames at a 768,000 Hz session: cap 65,536 (65,536 x 768,000 / 768,000), yield 65,537 (equal rate), cut. kept 65,536 / 768,000 = 0.08533333 s = 85.33333 ms; file 65,537 / 768,000 = 85.33464 ms.
    //   whole ms "85" and "85"; one decimal "85.3" and "85.3"; two decimals "85.33" and "85.33" (85.33464 rounds down); three decimals "85.333" and "85.335" (85.33464 rounds up): the first distinct precision is three, the label reads "85.333 ms of 85.335 ms".
    //   The two figures are 1/768,000 s = 1.302 microseconds apart.
    // TA2: the worst case of the sweep, stated.
    // TA3: SR-I8 worst case (production item 3: "Worst case, 768 kHz").
    @Test
    fun `the 768 kHz worst case reads 85_333 ms of 85_335 ms`() {
        val r = room(65_537, 768_000, capAt(768_000), 768_000)
        assertEquals(65_536, capAt(768_000))
        assertTrue(r.cut)
        assertEquals(85.33333, r.keptMs, 1e-4)
        assertEquals(85.33464, r.fileMs, 1e-4)
        assertEquals("85.333 ms of 85.335 ms", r.keptOfFileLabel())
    }

    // TA1: A PAIR WHOSE OLD FIGURE PRINTED EQUAL, so the test discriminates the cure. A 12,000 Hz file of 71,332 frames in a 22,050 Hz session: cap 131,072, yield ceil(71,332 x 22,050 / 12,000) = ceil(131,072.55) = 131,073 (71,331 -> 131,071: the yield skips 131,072), cut.
    //   kept 131,072 / 22,050 = 5.9443084 s = 5,944.3084 ms; NEW file 131,073 / 22,050 = 5,944.3537 ms: whole ms "5944" and "5944" (equal), one decimal "5944.3" and "5944.4": the label reads "5944.3 ms of 5944.4 ms".
    //   OLD file figure 71,332 / 12,000 = 5.9443333 s = 5,944.3333 ms, which at one decimal prints "5944.3", EQUAL to the kept figure "5944.3" (the old label would have gone on to two decimals, "5944.31 ms of 5944.33 ms", a figure on a different clock from the kept one).
    //   The control below states that equality with the test's own formatter. Also the seconds branch: an 8,000 Hz file of 131,073 frames in an 8,000 Hz session: kept 16.384 s, file 16.384125 s; one to three decimals print "16.4", "16.38", "16.384" for both,
    //   the fourth distinguishes: "16.3840 s of 16.3841 s" (1 / 8,000 = 125 microseconds apart, against the 1 microsecond bound of the sixth decimal).
    // TA2: the readout never mixes two clocks; it never reads equal.
    // TA3: SR-I8; Logis P1-1 ("one pair whose old fileFrames / originalRate figure printed equal"). Mutation: fileSeconds = fileFrames / originalRate -> "5944.31 ms of 5944.33 ms" -> the pin fails.
    @Test
    fun `a pair whose old file figure printed equal to the kept one now reads distinct figures on one clock`() {
        val r = room(71_332, 12_000, capAt(22_050), 22_050)
        assertEquals(131_072, capAt(22_050))
        assertEquals("the yield skips 131,072", 131_073L, trueYield(71_332, 12_000, 22_050))
        assertEquals(131_071L, trueYield(71_331, 12_000, 22_050))
        assertTrue(r.cut)
        assertEquals(5944.3084, r.keptMs, 1e-3)
        assertEquals(5944.3537, r.fileMs, 1e-3)
        assertEquals("5944.3 ms of 5944.4 ms", r.keptOfFileLabel())
        // The control: the OLD file figure, 71,332 / 12,000 s, prints equal to the kept figure at this label's own precision (one decimal).
        val oldFileMs = 71_332.0 / 12_000.0 * 1000.0
        assertEquals("5944.3", String.format(Locale.ROOT, "%.1f", oldFileMs))
        assertEquals("5944.3", String.format(Locale.ROOT, "%.1f", r.keptMs))

        val s = room(131_073, 8_000, capAt(8_000), 8_000)
        assertTrue(s.cut)
        assertEquals(16.384, s.keptSeconds, 1e-9)
        assertEquals(16.384125, s.fileSeconds, 1e-9)
        assertEquals("16.3840 s of 16.3841 s", s.keptOfFileLabel())
    }

    // TA1: THE EXPORT'S durations ride the same base: the export derives its milliseconds with irKeptRoom, so a cut room of 12,000 Hz x 71,332 frames in 22,050 Hz at 131,072 taps gives file ms = yield / finalRate x 1000 = 131,073 / 22.05 = 5,944.3537 and kept 5,944.3084.
    // (The export text itself is pinned in DiagnosticsTextExporterTest; this pins that the one function states one clock.)
    // TA3: SR-I8 and the export parity (production item 3 "The export's convolverFileMs takes the same base").
    @Test
    fun `the room's export milliseconds are on the kept kernel's clock`() {
        val r = room(71_332, 12_000, 131_072, 22_050)
        assertEquals(5944.3537, r.fileMs, 1e-3)
        assertEquals(5944.3084, r.keptMs, 1e-3)
        assertTrue("the file is longer than the kept by at least a sample period (45.35 microseconds = 0.04535 ms)", r.fileMs - r.keptMs >= 0.04535 - 1e-4)
    }

    /** A dispatcher that returns the TRUE yield: ceil(n * rr / r) frames per channel, from [trueYield], never a canned length. */
    private class TrueYieldDispatcher : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? {
            if (sourceRate == targetRate) return samples.copyOf()
            val frames = trueYield(samples.size / channels, sourceRate, targetRate)
            return FloatArray(Math.toIntExact(frames) * channels) { 0.5f }
        }
    }
}
