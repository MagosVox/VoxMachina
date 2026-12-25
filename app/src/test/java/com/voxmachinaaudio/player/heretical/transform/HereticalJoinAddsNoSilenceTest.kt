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

package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.session.HereticalDspChainSource
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.SwappablePcmSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * With every effect off, what stands between two songs at a join: the second song's chain (the empty effects wrapper over its
 * decoder), the source swap and the resampler wrapper. A click on the second song's first frame must come out directly after the
 * first song's last frame.
 *
 * The only fake is the resampler kernel (the native one does not load on the JVM) and the decoders. The kernel here is 1:1 and
 * holds nothing back, so these tests prove the order and count of frames through the wrapper's own switching, NOT the native
 * kernel's look-ahead, flush or ratio across a rate change: those are witnessed on a device
 * (HereticalHotSwappableResamplerSourceSwapWitnessTest).
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalJoinAddsNoSilenceTest {

    private class Song(private val left: FloatArray, override val sampleRateHz: Int) : PcmFloatSource {
        private var at = 0
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted: Boolean get() = at >= left.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, left.size - at)
            for (i in 0 until n) { target[i * 2] = left[at + i]; target[i * 2 + 1] = -left[at + i] }
            at += n
            return n
        }
        override fun close() {}
    }

    private class OneToOne(private val up: PcmFloatSource, private val plan: ResamplePlan) : PcmFloatSource by up {
        override val sampleRateHz: Int get() = plan.targetRateHz
        override fun close() {}
    }

    private val tailOfA = FloatArray(5_000) { 0.25f + (it % 97) / 1000f } // never zero
    private val headOfB = FloatArray(3_000) { if (it == 0) 0.9f else 0.125f }

    private fun chain(rate: Int, left: FloatArray) = HereticalDspChainSource(Song(left, rate), null, null, null, null)

    private fun join(rateA: Int, rateB: Int, chunk: Int): FloatArray {
        val swap = SwappablePcmSource(chain(rateA, tailOfA))
        val resampler = HotSwappableResamplerSource(
            inner = swap, inputRateHz = rateA, outputRateHz = OUT, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan -> OneToOne(up, plan) },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
            replayWindow = { _, _, _, _ -> null },
            stageExecutor = java.util.concurrent.Executor { it.run() },
        )
        swap.prepareSwap(chain(rateB, headOfB), headOfB.size.toLong(), 0L, { 0L }, { resampler.reconfigure(rateB) })
        val out = ArrayList<Float>()
        val buf = FloatArray(chunk * 2)
        var reads = 0
        while (!resampler.isExhausted && reads++ < 10_000) {
            val n = resampler.readInterleaved(buf, chunk)
            for (i in 0 until n) out.add(buf[i * 2])
        }
        return out.toFloatArray()
    }

    private fun assertBackToBack(rateA: Int, rateB: Int) {
        // 4096 is the session's chunk (A ends inside one); 1000 ends A exactly on a chunk edge.
        for (chunk in intArrayOf(4096, 1000)) {
            val out = join(rateA, rateB, chunk)
            assertEquals("$rateA->$rateB chunk $chunk: the second song's click", tailOfA.size, out.indexOfFirst { it == 0.9f })
            assertArrayEquals("$rateA->$rateB chunk $chunk", tailOfA + headOfB, out, 0f)
        }
    }

    /**
     * TA1: two songs at the output rate (no kernel on either side), B staged in the swap; the output is A then B, sample for sample.
     * TA2: at the join of two songs no silence is heard and no instant of either is missing.
     * TA3: local contract: a join adds, drops and repeats no frame; Doctrine/BUFFER_INGRESS_CHARTER.md (end of stream is an empty
     *   read from an exhausted source).
     */
    @Test
    fun `no silence between two songs at the output rate`() = assertBackToBack(OUT, OUT)

    /**
     * TA1: two songs sharing a source rate below the output rate (one kernel kept across the join).
     * TA2: two tracks of one album at 44.1 kHz run together on a 48 kHz output.
     * TA3: as above; the same-rate branch of the resampler wrapper keeps its kernel.
     */
    @Test
    fun `no silence between two songs that share a resampled rate`() = assertBackToBack(44_100, 44_100)

    /**
     * TA1: the source rate changes at the join: resampled to resampled, resampled to direct, direct to resampled.
     * TA2: songs of different sample rates run together with the second song's first instant intact.
     * TA3: as above. LIMIT: kernel look-ahead and flush are native (see the class comment).
     */
    @Test
    fun `no silence between two songs of different rates`() {
        assertBackToBack(44_100, 88_200)
        assertBackToBack(44_100, OUT)
        assertBackToBack(OUT, 44_100)
    }

    private companion object {
        const val OUT = 48_000
    }
}
