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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executor

/**
 * Real JNI witness: in-memory planar DSD bytes feed the production DSD decimator,
 * SwappablePcmSource and native resampler. Scripted ends replace file/USB I/O only.
 * The callback reproduces QueueEventBridge's DSD PCM ordering, proven
 * independently on the production path by CodaSeekProductionPathRigTest. This test does not instantiate that bridge.
 */
@RunWith(AndroidJUnit4::class)
class DsdPcmDrainSwapNativeWitnessTest {
    @Before fun requireNative() {
        assertTrue("native library required; a skipped witness is not evidence", FlacNativeBridge.isAvailable())
    }

    private class Bits(override val dsdRate: DsdRate, private val bytes: Int, private val seed: Int) : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = dsdRate.bitRateHz
        override val isSeekable = false
        private var pos = 0
        override val isExhausted get() = pos >= bytes
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val n = minOf(bytesPerChannel, bytes - pos)
            for (c in 0..1) for (i in 0 until n) {
                var h = (pos + i + seed + c * 137) * -1640531535
                h = h xor (h ushr 13)
                output[c * n + i] = h.toByte()
            }
            pos += n
            return n
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() = Unit
    }

    private fun source(rate: Int, seed: Int): DsdToPcmSource = DsdToPcmSource(
        Bits(if (rate == 352_800) DsdRate.DSD64 else DsdRate.DSD128, 65_536, seed),
        targetOutputRateHz = rate,
    )

    private fun converted(n: Int, input: Int, output: Int): Int =
        ((n.toLong() * output + input - 1) / input).toInt()

    private fun drain(src: PcmFloatSource, req: Int, after: (Int) -> Unit = {}): Int {
        val buf = FloatArray(req * 2)
        var total = 0
        var idle = 0
        repeat(100_000) {
            val n = src.readInterleaved(buf, req)
            if (n > 0) { total += n; idle = 0; after(total) }
            else if (src.isExhausted) return total
            else assertTrue("native stream stalled", ++idle < 100)
        }
        error("native stream did not exhaust")
    }

    private data class Result(val frames: Int, val boundary: Int, val commits: Int)

    private fun run(rateA: Int, rateB: Int, output: Int, mode: ResamplerFilterMode, cure: Boolean): Result {
        val a = source(rateA, 17)
        val b = source(rateB, 100_003)
        val sw = SwappablePcmSource(a)
        val wrapper = HotSwappableResamplerSource(sw, rateA, output, mode, stageExecutor = Executor { it.run() })
        var written = 0
        var boundary = -1
        var commits = 0
        if (cure) wrapper.stageForRate(rateB)
        sw.prepareSwap(b, 65_536L, 0L, { 0L }, {
            commits++
            if (cure) wrapper.reconfigure(rateB)
            wrapper.atOutgoingEnd { boundary = written }
        })
        val total = try { drain(wrapper, 777) { written = it } }
        finally { wrapper.close(); sw.close() }
        return Result(total, boundary, commits)
    }

    /**
     * (G2-A re-check: 65536 bytes per channel at ratio 8 are exactly 65536 frames BY CONTRACT now that the cascade's leading delay is trimmed and its tail flushed (I2); the
     * counts below are unchanged and are now exact by construction, where they were exact only because the old single FIR dropped its delay and tail.)
     * TA1: Real DSD64/128 decimators each emit 65536 PCM frames; native drain-swaps
     * in both directions, across four modes and active/bypass outputs, must deliver
     * the sum of the two exact ceil counts and place one boundary at A's output end.
     * TA2: The second DSD track plays for its correct duration and its identity/gain
     * changes when the outgoing audio ends, including bypass-to-resampled advances.
     * TA3: G1-D I-D1/I-D2, queue.TR6 and charter I.1 audio continuity.
     */
    @Test fun dsdIntermediateRateChanges_keepDurationAndAudibleBoundary() {
        for (mode in ResamplerFilterMode.entries) {
            for ((a, b) in listOf(352_800 to 705_600, 705_600 to 352_800)) {
                for (output in listOf(48_000, 192_000, 352_800, 705_600)) {
                    val result = run(a, b, output, mode, cure = true)
                    val aFrames = converted(65_536, a, output)
                    val bFrames = converted(65_536, b, output)
                    val label = "$a->$b output=$output mode=$mode"
                    assertEquals("$label one commit", 1, result.commits)
                    assertEquals("$label full duration", aFrames + bFrames, result.frames)
                    assertEquals("$label audible boundary", aFrames, result.boundary)
                }
            }
        }
    }

    /**
     * TA1: Repeats the real native DSD64-to-128 drain-swap with reconfigure deliberately
     * omitted; the emitted count must differ from the correctly retargeted stream.
     * TA2: Detects the former doubled duration (half speed) of the incoming DSD track.
     * TA3: G1-D I-D1 positive defect control; attestation.TA1 witness sensitivity.
     */
    @Test fun omittedReconfigure_reproducesTheWrongSpeedDefect() {
        val broken = run(352_800, 705_600, 48_000, ResamplerFilterMode.MATHEMATICAL, cure = false)
        val correct = converted(65_536, 352_800, 48_000) + converted(65_536, 705_600, 48_000)
        assertEquals(1, broken.commits)
        assertNotEquals("retained ratio must fail the duration witness", correct, broken.frames)
        assertTrue("the incoming track lasts too long", broken.frames > correct)
    }
}
