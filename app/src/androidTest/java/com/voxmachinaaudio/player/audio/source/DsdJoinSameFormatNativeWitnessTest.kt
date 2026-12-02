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
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdContinuationTicket
import com.voxmachinaaudio.player.audio.dsd.DsdJoinHost
import com.voxmachinaaudio.player.audio.dsd.DsdJoinKey
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Rite of the Unfolded Descent, G2-B (contract 11.10 item 8, G8 leg): a REAL same-format join on real ART with the real native decimator. A real [DsdToPcmSource] over scripted readers (the file I/O replaced only),
 * the real [BufferedDsdPcmPipeline] producer with its [DsdJoinHost], the real ring marker and the real [SwappablePcmSource] continuation. Compile-checked on the host; RUN LATER ON THE LG G8 (never the Samsung).
 *
 * TA1: track A (300_000 bytes per channel of DSD64 = 300_000 frames at 352.8 kHz, longer than L_min) is joined to track B (100_000 bytes; its reader's indices continue A's) through a ticket; asserts (1) the commit fires with the
 *      consumer at EXACTLY A's frame count (300_000, the boundary index), (2) the whole stream read across the join equals, sample for sample, the stream of ONE non-joined real decimator over the 400_000-byte concatenation
 *      (frame-exact continuity), (3) the stream ends after 400_000 frames. The scripted readers return planar short and long reads.
 * TA2: a listener hears the second DSD track begin on the sample after the first ends, the filter continuous across the join, on the device's real native decimator.
 * TA3: I5 (a) on the real core through the real pipeline; contract 11.10 items 3, 5 and 8.
 */
@RunWith(AndroidJUnit4::class)
class DsdJoinSameFormatNativeWitnessTest {
    @Before fun requireNative() {
        assertTrue("native library required; a skipped witness is not evidence", FlacNativeBridge.isAvailable())
    }

    private class Bits(private val bytes: Int, private val indexBase: Int, private val cap: Int) : DsdByteReader {
        override val channelCount = 2
        override val dsdRate = DsdRate.DSD64
        override val dsdRateHz = DsdRate.DSD64.bitRateHz
        override val isSeekable = false
        private var pos = 0
        override val isExhausted get() = pos >= bytes
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val n = minOf(bytesPerChannel, cap, bytes - pos)
            for (c in 0..1) for (i in 0 until n) {
                var h = (indexBase + pos + i + 17 + c * 137) * -1640531535
                h = h xor (h ushr 13)
                output[c * n + i] = h.toByte()
            }
            pos += n
            return n
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() = Unit
    }

    private val lenA = 300_000
    private val lenB = 100_000

    private fun whole(): FloatArray {
        val src = DsdToPcmSource(Bits(lenA + lenB, 0, 4096), DsdBitOrder.MSB_FIRST, 352_800)
        val out = ArrayList<Float>()
        val buf = FloatArray(4096 * 2)
        while (!src.isExhausted) { val n = src.readInterleaved(buf, 4096); for (i in 0 until n * 2) out.add(buf[i]) }
        src.close()
        return out.toFloatArray()
    }

    @Test fun sameFormatJoin_isFrameExactAndPlacesTheBoundaryAtTheOutgoingFrameCount() {
        val crossing = SwappableDsdByteSource(Bits(lenA, 0, 3000))
        val decimator = DsdToPcmSource(crossing, DsdBitOrder.MSB_FIRST, 352_800, holdPermitted = true)
        val key = DsdJoinKey(crossing.dsdRateHz, 2)
        val host = DsdJoinHost(key, decimator, crossing)
        val pipeline = BufferedDsdPcmPipeline.wrap(
            upstream = decimator, format = SourceFormat(352_800, 2, 32), join = host,
        )
        val sw = SwappablePcmSource(pipeline.source)
        pipeline.producerThread.start()
        try {
            assertTrue(pipeline.readyLatch.await(10, TimeUnit.SECONDS))
            val ticket = DsdContinuationTicket(Bits(lenB, lenA, 5000), key) { sw.isStagedGenerationCurrent() }
            var consumed = 0L
            var committedAt = -1L
            // The swappable first, the producer host second (the ticket guard reads the swappable fields).
            assertTrue(sw.stageContinuation(ticket, lenB.toLong(), 1L, { 1L }, onSwapCommitted = { committedAt = consumed }))
            assertTrue(host.stage(ticket))
            val out = ArrayList<Float>()
            val buf = FloatArray(2048 * 2)
            val deadline = System.nanoTime() + 60_000L * 1_000_000
            while (!sw.isExhausted) {
                assertTrue("the join never ended", System.nanoTime() < deadline)
                val n = sw.readInterleaved(buf, 2048)
                if (n == 0) { Thread.sleep(1); continue }
                for (i in 0 until n * 2) out.add(buf[i])
                consumed += n
            }
            assertEquals("the boundary is at A's frame count", lenA.toLong(), committedAt)
            assertEquals((lenA + lenB).toLong(), consumed)
            assertArrayEquals("frame-exact continuity against one decimator over the concatenation", whole(), out.toFloatArray(), 0f)
        } finally {
            pipeline.stopAndJoin(2_000)
            sw.close()
        }
    }
}
