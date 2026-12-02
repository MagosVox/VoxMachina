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

package com.voxmachinaaudio.player.audio.dsd

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Unfolded Descent, G2-A: the REAL-ART witness of the chunked loop. A real [DsdToPcmSource] over the real native decimator
 * ([DsdDecimatorBridge], the shipped `libvoxmachina_secundus_transport.so`) is fed by a scripted [DsdByteReader] (no file, no USB), so the host-JVM
 * proofs of the state machine (DsdToPcmSourceStateMachineTest, a FAKE decimator) are tied to the real core: trim, flush, seek, room sizing
 * and the exact frame count, N * R / 8 bytes per channel -> N frames, on a short-read script. Also drives the bridge directly for the typed
 * refusals (-2 room, -1 call, a refused build).
 *
 * Cannot live in `test/`: the bridge is JNI. Runs on the LG G8 when the Regent calls for the device (never on the Samsung).
 * MIRROR: `heretical/dsd/DsdToPcmSourceChunkedLoopNativeWitnessTest.kt` is the same file with the package changed.
 * Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
@RunWith(AndroidJUnit4::class)
class DsdToPcmSourceChunkedLoopNativeWitnessTest {

    /** All-ones planar stream (a constant +1 DC step out of the 0x55 seed background), `perChannel` bytes, with a per-call byte cap script. */
    private class StepReader(
        override val channelCount: Int,
        override val dsdRate: DsdRate,
        private val perChannel: Int,
        private val caps: IntArray,
    ) : DsdByteReader {
        override val dsdRateHz: Long = dsdRate.bitRateHz
        override val isSeekable = true
        private var pos = 0
        private var call = 0
        override val isExhausted: Boolean get() = pos >= perChannel
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val cap = if (call < caps.size) caps[call] else Int.MAX_VALUE
            call++
            val n = minOf(bytesPerChannel, cap, perChannel - pos)
            for (c in 0 until channelCount) for (i in 0 until n) output[c * n + i] = 0xFF.toByte()   // stride = the returned count
            pos += n
            return n
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
            pos = dsdByteOffsetPerChannel.toInt().coerceIn(0, perChannel)
            return pos.toLong()
        }
        override fun close() = Unit
    }

    private val capScript = intArrayOf(4096, 1000, 3, 4096, 1, 4096, 777)
    private val cases = listOf(
        DsdRate.DSD64 to 352_800, DsdRate.DSD128 to 705_600, DsdRate.DSD256 to 705_600,
        DsdRate.DSD512 to 705_600, DsdRate.DSD1024 to 705_600, DsdRate.DSD2048 to 705_600,
    )

    /** Drains in 509-frame reads; asserts no read returns 0 before exhaustion; returns all interleaved samples. */
    private fun drain(src: DsdToPcmSource): FloatArray {
        val ch = src.channelCount
        val buf = FloatArray(509 * ch)
        val all = ArrayList<FloatArray>()
        var calls = 0
        while (calls++ < 1_000_000) {
            val n = src.readInterleaved(buf, 509)
            assertTrue("a read returned $n frames before the source was exhausted", n > 0 || src.isExhausted)
            if (n > 0) all.add(buf.copyOf(n * ch))
            if (src.isExhausted) break
        }
        assertTrue("the source never exhausted", src.isExhausted)
        val out = FloatArray(all.sumOf { it.size })
        var p = 0
        for (a in all) { System.arraycopy(a, 0, out, p, a.size); p += a.size }
        return out
    }

    private fun windowMean(samples: FloatArray, ch: Int, channel: Int, fromFrame: Int, frames: Int): Double {
        var s = 0.0
        for (f in fromFrame until fromFrame + frames) s += samples[f * ch + channel]
        return s / frames
    }

    // TA1: for each of DSD64..DSD2048 (stereo), a real DsdToPcmSource over a StepReader of N = 20_000 frames' worth of bytes (N * R / 8 per channel) with a short-read script (4096, 1000, 3, 4096, 1, ...)
    //      is drained in 509-frame reads; asserts the total is EXACTLY 20_000 frames, no read returns 0 before exhaustion, the stream is the +1 DC level in the middle (mean of a 256-frame window
    //      mid-stream within 0.01 of 1.0, clear of the head ramp and the flush decay), the first delivered frame sits on the step's half-amplitude (0.2..0.8: the leading delay was trimmed so the
    //      step lands at output frame 0), and the last delivered frame is already on the falling edge (below 0.995: the flush delivered the tail instead of dropping it).
    // TA2: a DSD file of any rate plays for exactly its duration: the first sample is the file's first sample, not 100 frames of filter ramp, the end is not clipped, and nothing pauses at a short read.
    // TA3: Rite of the Unfolded Descent I2 (exact count and alignment; real core), I5(c) (no refill during trim or flush read as EOF), G2-A trim/flush/EOF/room contracts against the real native core.
    @Test
    fun everyRate_deliversExactlyNFrames_trimmedAndFlushed_onAShortReadScript() {
        val n = 20_000
        for ((rate, outHz) in cases) {
            val bpf = (rate.bitRateHz / outHz).toInt() / 8
            val src = DsdToPcmSource(StepReader(2, rate, n * bpf, capScript), DsdBitOrder.MSB_FIRST, outHz)
            val s = drain(src)
            src.close()
            assertEquals("${rate.name}: exact frame count", n, s.size / 2)
            for (ch in 0..1) {
                val mid = windowMean(s, 2, ch, n / 2 - 128, 256)
                assertEquals("${rate.name} ch$ch: mid-stream DC level", 1.0, mid, 0.01)
                val first = s[ch].toDouble()
                assertTrue("${rate.name} ch$ch: first frame $first is on the step (trimmed)", first in 0.2..0.8)
                val last = s[(n - 1) * 2 + ch].toDouble()
                assertTrue("${rate.name} ch$ch: last frame $last decays (flushed, not cut)", last < 0.995)
            }
        }
    }

    // TA1: DSD64 (352800 Hz), 20_000 frames: drains to exhaustion, then seeks to frame 8_000 (the reader aligns exactly) and drains again; asserts actualSeekFrame == 8000, isExhausted is false right after
    //      the seek, the second pass delivers exactly 12_000 frames (the trim is re-armed and the tail flushed again), its mid window is the +1 level; then seeks MID-DRAIN (after a few reads of a third pass) to
    //      frame 1_000 and drains: exactly 19_000 frames.
    // TA2: scrubbing the seek bar of a DSD track, including right after it ended or part-way through, resumes at the chosen point and plays to the end, with no leftover tail of the old position and no early stop.
    // TA3: G2-A "seekTo clears flush and trim state; trim re-armed at start and on seek" (F-UD-G: the transient after a seek is accepted); I2(c) (the first output after a seek is the frame actualSeekFrame reports).
    @Test
    fun seekAfterEndAndMidDrain_rearmsTrimAndFlushesAgain_withExactCounts() {
        val n = 20_000
        val src = DsdToPcmSource(StepReader(2, DsdRate.DSD64, n, capScript), DsdBitOrder.MSB_FIRST, 352_800)
        assertEquals(n, drain(src).size / 2)

        src.seekTo(8_000)
        assertEquals(8_000L, src.actualSeekFrame)
        assertTrue("a seek clears exhaustion", !src.isExhausted)
        val second = drain(src)
        assertEquals(12_000, second.size / 2)
        assertEquals(1.0, windowMean(second, 2, 0, 6_000, 256), 0.01)

        src.seekTo(0)
        val buf = FloatArray(509 * 2)
        repeat(5) { assertTrue(src.readInterleaved(buf, 509) > 0) }
        src.seekTo(1_000)
        assertEquals(1_000L, src.actualSeekFrame)
        assertEquals(19_000, drain(src).size / 2)
        src.close()
    }

    // TA1: DSD2048 -> 705600 (ratio 128, the largest trim), a track of 100 frames (exactly 100 * 16 bytes per channel) shorter than the 167-frame trim: drains and asserts exactly 100 frames arrive.
    // TA2: a very short DSD clip plays its whole length.
    // TA3: G2-A "trim carried ... into the flush (the short-track case)"; I2(a) against the real core's real trim.
    @Test
    fun trackShorterThanTheTrim_deliversExactlyItsOwnFrames() {
        val src = DsdToPcmSource(StepReader(2, DsdRate.DSD2048, 100 * 16, intArrayOf(7, 100, 5)), DsdBitOrder.MSB_FIRST, 705_600)
        assertEquals(100, drain(src).size / 2)
        src.close()
    }

    // TA1: drives the real bridge directly (DSD64 -> 352800, stereo): a process call whose room is framesFor - 1 throws DsdDecimatorRoomRefusedException (native -2) and consumed nothing (the same call with
    //      room == framesFor then yields exactly framesFor frames); a byte count that is not whole channels throws DsdDecimatorCallRefusedException (native -1); a process call after flush began throws
    //      DsdDecimatorCallRefusedException; the two exception classes are distinct and neither message is the pre-rite pin text; reset() makes process lawful again.
    // TA2: a native refusal is reported as itself in the field log (a sizing defect or a call fault), never as a memory pin failure that did not happen, and a refusal never silently drops DSD content.
    // TA3: Rite of the Unfolded Descent G2-A "-2 and -1 map to distinct typed exceptions"; Law A3; native contract of dsd_decimator.h (-2 consumes nothing, flush is terminal until reset).
    @Test
    fun bridge_roomAndCallRefusalsAreDistinctTypedExceptions() {
        val bridge = DsdDecimatorBridge(2_822_400, 352_800, 2)
        try {
            val bytes = ByteArray(2 * 64) { 0x69 }
            val out = FloatArray(2 * 80)
            val need = bridge.framesFor(bytes.size)
            assertEquals(64, need)
            try {
                bridge.process(bytes, bytes.size, out, need - 1)
                fail("a room below framesFor must be refused")
            } catch (e: DsdDecimatorRoomRefusedException) {
                assertTrue(!(e.message ?: "").contains("pin"))
            }
            assertEquals("a refused call consumed nothing: the same call at framesFor yields exactly framesFor", need, bridge.process(bytes, bytes.size, out, need))

            try {
                bridge.process(bytes, bytes.size - 1, out, need)
                fail("bytes that are not whole channels must be refused")
            } catch (e: DsdDecimatorCallRefusedException) {
                assertTrue(e !is DsdDecimatorRoomRefusedException)
            }

            assertTrue(bridge.flush(out, 80) >= 0)
            try {
                bridge.process(bytes, bytes.size, out, need)
                fail("process after the flush began must be refused")
            } catch (e: DsdDecimatorCallRefusedException) {
                assertEquals("process", e.call)
            }
            bridge.reset()
            assertEquals(need, bridge.process(bytes, bytes.size, out, need))
        } finally {
            bridge.close()
        }
    }

    // TA1: constructing the real bridge with a pairing no plan covers (DSD64 -> 705600), with 0 channels, and with 1025 channels throws DsdDecimatorBuildRefusedException carrying the native refusal code
    //      (rate pair = 5, channels = 2) with a "not played" sentence; no handle is leaked (a lawful build right after still succeeds).
    // TA2: a DSD file the decimator was never designed for is skipped with a clear card; it never becomes a silent track of zeros.
    // TA3: Rite of the Unfolded Descent G2-A (typed refusal at construction, handle 0 + nativeRefusalForRates); I3's neighbour: construction is by rate pair, never by ratio alone.
    @Test
    fun bridge_refusedBuildIsTypedWithTheNativeRefusalCode() {
        for ((rateHz, outHz, channels, code) in listOf(
            listOf(2_822_400, 705_600, 2, DsdDecimatorBuildRefusedException.REFUSAL_RATE_PAIR),
            listOf(2_822_400, 352_800, 0, DsdDecimatorBuildRefusedException.REFUSAL_CHANNELS),
            listOf(2_822_400, 352_800, 1_025, DsdDecimatorBuildRefusedException.REFUSAL_CHANNELS),
        )) {
            try {
                DsdDecimatorBridge(rateHz, outHz, channels).close()
                fail("$rateHz -> $outHz x$channels must be refused")
            } catch (e: DsdDecimatorBuildRefusedException) {
                assertEquals("$rateHz -> $outHz x$channels", code, e.refusal)
                assertTrue(e.message ?: "", (e.message ?: "").endsWith("so it was not played."))
            }
        }
        DsdDecimatorBridge(2_822_400, 352_800, 2).close()
    }
}
