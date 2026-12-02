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

// MIRROR: copied from engine/dsp/IrResampleRoomInstrumentedTest.kt per Wayward Rite complete-segregation. Diff on change.
package com.voxmachinaaudio.player.heretical.dsp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Even Interval G2, item 8: the IR dispatcher's OUTPUT ROOM covers the whole yield of the one-call resample of the frames it feeds (G1-C, P-6: the leading frames the room's ceiling(rr) needs, irInputCapFrames),
 * on a device, against the real native cascade ([LANE] lane). The kernel's correctness is the G1-B Testificator's (their IR
 * test); this class owns only the ROOM: the cascade refuses input it has no room to emit for and counts it as dropped (INPUT frames
 * lost; not exposed through the JNI), so a dispatcher whose room is too small returns FEWER output frames than the exact total
 * ceil(frames * P / Q) and the tail of the IR is gone from the convolution. The observable that proves "droppedFrames 0" is therefore
 * the EXACT total: processed + flushed == ceil(frames * P / Q), for the LARGEST IR the dispatcher accepts (the loader's raw cap is
 * MAX_FILE_FRAMES = 262,144 frames per channel) at the largest ratio (44.1 -> 768 kHz, P/Q = 2560/147: a whole yield of 4,565,229 frames, of which the capped call computes 145,381), with frames = the fed frames.
 */
@RunWith(AndroidJUnit4::class)
class HereticalIrResampleRoomInstrumentedTest {

    private companion object {
        const val LANE = "heretical"
        /** The loader's pre-resample cap per channel: ConvolverIrLoader.MAX_FILE_FRAMES. */
        const val LARGEST_IR_FRAMES = 262_144
    }

    private fun dispatcher(): IrResampleDispatcher = NativeIrResampleDispatcher()
    private fun nativeAvailable(): Boolean = runCatching { NativeResamplerBridge.describe(44_100, 48_000, ResamplerFilterMode.MINIMUM_PHASE.nativeValue, 2) }.getOrNull() != null

    @Before
    fun requireNative() {
        assumeTrue("native resampler unavailable on this ABI", nativeAvailable())
    }

    private fun gcd(a: Int, b: Int): Int { var x = a; var y = b; while (y != 0) { val t = x % y; x = y; y = t }; return x }
    private fun yieldFrames(frames: Int, r: Int, rr: Int): Long { val g = gcd(r, rr); val p = (rr / g).toLong(); val q = (r / g).toLong(); return (frames.toLong() * p + q - 1) / q }

    /** A deterministic noise IR (hash), non-zero over its whole length including the last frame, peak well under 1. */
    private fun noiseIr(frames: Int, channels: Int): FloatArray = FloatArray(frames * channels) { i ->
        var h = i * -1640531535
        h = h xor (h ushr 15); h *= 0x2c1b3c6d; h = h xor (h ushr 12)
        (((h and 0xFFFF) / 65535.0 - 0.5) * 0.5).toFloat()
    }

    // TA1: (re-bound at G1-C, Regent ruling P-6 / invariant I-C6: the dispatcher no longer resamples the WHOLE IR when its yield exceeds the room's ceiling(rr) -- it feeds
    //   fed = min(IR frames, irInputCapFrames(pair, span, block latency)) with the two figures from the LIVE describe, read here as the dispatcher reads them.) The LARGEST IR the loader accepts
    //   (262,144 frames per channel, stereo and mono) through the REAL dispatcher at 44.1 -> 768 kHz (the largest ratio, P/Q = 2560/147; 8,348 frames fed by the Primus's hand figure) returns EXACTLY
    //   ceil(fed * 2560 / 147) output frames per channel (145,381 at the hand figure; computed in exact integers): nothing of what is fed is dropped, none is invented, and the signal reaches the end
    //   (the last 1% of the output carries energy). The same exact totals for 44.1 -> 384, 96 -> 768 and 192 -> 44.1 kHz (the last fits the convolver whole: fed = 262,144, 60,212 frames).
    //   The two hand figures are pinned as LITERALS (Logis P2-2): 145,381 frames at 44.1 -> 768 kHz (mono and stereo) and 60,212 at 192 -> 44.1 kHz; every case returns at least min(65,536, whole yield)
    //   frames (the convolver is always filled). A null result (a refused build) fails the test: the dispatcher accepts these.
    // TA2: a listener's long IR at a high DAC rate keeps every tap the convolver takes: a room that is too small would silently shorten the reverb it loads. (The whole-IR tail beyond the
    //   convolver's 65,536 taps was never loaded -- the loader truncated it before G1-C too -- so the cap removes no tap a listener heard; IrYieldCapInstrumentedTest proves the kept taps are bit-identical.)
    // TA3: irOutputRoomFrames / irInputCapFrames (IrResampleDispatcher); resampler_cascade.cpp kRingSlackFrames (the 16,384-frame floor of ringSlackFrames(), resampler_cascade.h); the loader's ceiling(rr) cap; I-C6 (P-6, Senioris ruling 2).
    @Test
    fun theLargestIr_atTheLargestRatio_isResampledThroughItsFedFramesWithNothingDropped() {
        val cases = listOf(
            Triple(44_100, 768_000, 2), Triple(44_100, 768_000, 1), Triple(44_100, 384_000, 2),
            Triple(96_000, 768_000, 2), Triple(192_000, 44_100, 2),
        )
        for ((r, rr, ch) in cases) {
            val frames = LARGEST_IR_FRAMES
            val ir = noiseIr(frames, ch)
            val out = dispatcher().resample(ir, ch, r, rr)
            assertNotNull("$LANE $r->$rr ch=$ch: the dispatcher accepts this IR", out)
            out!!
            val d = NativeResamplerBridge.describe(r, rr, ResamplerFilterMode.MINIMUM_PHASE.nativeValue, ch)
            assertNotNull("$LANE $r->$rr ch=$ch: describe", d)
            val fed = minOf(frames.toLong(), irInputCapFrames(r, rr, d!!.spanSourceFrames, d.blockLatencySourceFrames, ceiling(rr))).toInt()
            val want = yieldFrames(fed, r, rr)
            assertEquals("$LANE $r->$rr ch=$ch: exact total (nothing dropped)", want, (out.size / ch).toLong())
            // Logis P2-2: the live-figure arithmetic is not checked only against itself -- HAND FIGURES where the record fixes them, and the convolver is always filled.
            if (r == 44_100 && rr == 768_000) assertEquals("$LANE 44.1->768 ch=$ch: the hand figure (8,348 fed -> ceil(21,370,880 / 147))", 145_381L, (out.size / ch).toLong())
            if (r == 192_000 && rr == 44_100) assertEquals("$LANE 192->44.1 ch=$ch: fed whole -> ceil(38,535,168 / 640)", 60_212L, (out.size / ch).toLong())
            assertTrue("$LANE $r->$rr ch=$ch: at least min(ceiling(rr), whole yield) frames", (out.size / ch).toLong() >= minOf(ceiling(rr).toLong(), yieldFrames(frames, r, rr)))
            println("IrResampleRoom $LANE $r->$rr ch=$ch: fed $fed of $frames, out ${out.size / ch} frames")
            val n = out.size / ch
            var tailEnergy = 0.0
            for (i in (n - n / 100) until n) for (c in 0 until ch) { val v = out[i * ch + c].toDouble(); tailEnergy += v * v }
            assertTrue("$LANE $r->$rr ch=$ch: the IR's tail reaches the output (energy $tailEnergy)", tailEnergy > 0.0)
        }
    }

    // TA1: the control that the exact-total measure CAN see a drop, and that the cascade's drop counter sees it too (re-written at G1-C, Logis P2-1: the former body asserted processed + flushed
    //   < want with a room of want / 2, which no kernel could fail -- the output can never exceed the room it is given). 30,000 stereo frames at 44.1 -> 768 kHz have the whole yield
    //   ceil(30,000 * 2,560 / 147) = 522,449 frames (hand figure). (i) BASELINE, a fresh handle with ample room (522,449 + 16,384): one process + a full flush drain return EXACTLY 522,449 frames
    //   and nativeDroppedFrames reads 0. (ii) UNDERSIZED, a fresh handle given ONE process call with room for half the yield (261,224): nativeDroppedFrames reads > 0 (the cascade refused input it
    //   had no room to emit for), and after a full flush drain the TOTAL is EXACTLY ceil((30,000 - dropped) * 2,560 / 147) -- the yield of the accepted prefix (processT refuses the rest of the
    //   call, a suffix) -- and so strictly below 522,449. A kernel that buffered instead of dropping, or a counter that did not count, fails (ii); a measure that could not see a short total fails it too.
    // TA2: protects the room test above from passing vacuously: its exact total is evidence that the dispatcher's room loses nothing ONLY if a too-small room provably shows up as a shorter total
    //   and a non-zero drop count -- the listener-facing harm being a reverb silently shortened at load.
    // TA3: the TA1-control precedent (Doctrine/test_attestation_charter.md); the cascade's refusal contract (resampler_cascade.cpp processT: "refuse the rest rather than overrun or allocate",
    //   counted in droppedFrames, exported by nativeDroppedFrames); I2 (the exact interval) for the baseline.
    @Test
    fun anUndersizedRoom_dropsInput_andTheTotalAndTheCounterSeeIt() {
        val frames = 30_000; val ch = 2; val r = 44_100; val rr = 768_000
        val whole = 522_449L
        assertEquals("hand figure: the whole yield", whole, yieldFrames(frames, r, rr))
        val ir = noiseIr(frames, ch)
        fun drain(handle: Long, out0: Int): Long {
            var total = out0.toLong()
            val scratch = FloatArray(16_384 * ch)
            while (true) { val k = NativeResamplerBridge.nativeFlush(handle, scratch, 16_384); if (k <= 0) break; total += k }
            return total
        }
        val ample = NativeResamplerBridge.nativeCreate(r, rr, ch, ResamplerFilterMode.MINIMUM_PHASE.nativeValue)
        assertTrue("$LANE baseline handle built", ample != 0L)
        try {
            val room = (whole + 16_384).toInt()
            val processed = NativeResamplerBridge.nativeProcess(ample, ir, frames, FloatArray(room * ch), room)
            assertEquals("$LANE baseline: the whole yield with ample room", whole, drain(ample, processed))
            assertEquals("$LANE baseline: nothing dropped", 0L, NativeResamplerBridge.nativeDroppedFrames(ample))
        } finally {
            NativeResamplerBridge.nativeDestroy(ample)
        }
        val small = NativeResamplerBridge.nativeCreate(r, rr, ch, ResamplerFilterMode.MINIMUM_PHASE.nativeValue)
        assertTrue("$LANE undersized handle built", small != 0L)
        try {
            val room = (whole / 2).toInt()
            val processed = NativeResamplerBridge.nativeProcess(small, ir, frames, FloatArray(room * ch), room)
            val dropped = NativeResamplerBridge.nativeDroppedFrames(small)
            assertTrue("$LANE undersized: the drop counter sees the refused input (dropped $dropped)", dropped > 0L)
            val total = drain(small, processed)
            println("IrResampleRoom $LANE undersized: room $room, processed $processed, dropped $dropped input frames, drained total $total of $whole")
            assertEquals("$LANE undersized: the total is the yield of the accepted prefix", yieldFrames(frames - dropped.toInt(), r, rr), total)
            assertTrue("$LANE undersized: the total ($total) is short of the whole yield ($whole)", total < whole)
        } finally {
            NativeResamplerBridge.nativeDestroy(small)
        }
    }
}
