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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.common.PassageStretchPlan
import com.voxmachinaaudio.player.common.TempoStretch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A beat-matched crossfade between two resampled tracks: the real [HotSwappableResamplerSource] feeds the real
 * assembler and host, and the host is armed from the source's own end-of-outgoing action, as the placement is. The
 * resampler itself is a double obeying the exact-totals law (N input frames give ceil(N * out / in) output frames)
 * whose output frame k is a known value per track, so no native library is loaded.
 */
class PassageStretchResamplerTest {

    private val out = 48_000
    private val chunk = PassageSeam.RIG_CHUNK
    private val spec = StreamSpec(
        sampleRateHz = out, channelCount = 2, subslotSize = 3, bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 294,
    )

    private fun a(k: Int) = ((k % 997) + 1) / 4000f
    private fun b(k: Int) = -((k % 991) + 1) / 4000f

    private class Track(override val sampleRateHz: Int, private val frames: Int) : PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var pos = 0
        override val isExhausted: Boolean get() = pos >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            pos += n
            return n
        }
        override fun close() = Unit
    }

    private inner class Rate(
        private val up: PcmFloatSource, private val inRate: Int, private val inFrames: Int, private val sample: (Int) -> Float,
    ) : PcmFloatSource {
        private var consumed = 0L
        private var delivered = 0L
        private var closed = false
        override val sampleRateHz = out
        override val channelCount = 2
        override val sourceBitDepth = 24
        private fun total() = (consumed * out + inRate - 1) / inRate
        override val isExhausted: Boolean get() = up.isExhausted && delivered >= total()
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (closed) return 0
            if (total() <= delivered) {
                // Never past its own track, then a one-frame probe that meets the end and commits the swap. The probe's
                // frame is the next track's, which the real kernel hands to its successor; this double drops it, and
                // the 2:1 ratio of the incoming track rounds it away.
                val pull = minOf(maxOf(1L, requestedFrames.toLong() * inRate / out), maxOf(1L, inFrames - consumed)).toInt()
                val n = up.readInterleaved(FloatArray(pull * 2), pull)
                // Retired inside that very read: the frames are the next track's, not this one's.
                if (closed) return 0
                consumed += n
            }
            val give = (total() - delivered).coerceAtMost(requestedFrames.toLong()).coerceAtLeast(0L).toInt()
            for (i in 0 until give) {
                target[2 * i] = sample((delivered + i).toInt())
                target[2 * i + 1] = -target[2 * i]
            }
            delivered += give
            return give
        }
        override fun close() { closed = true }
    }

    private fun sample24(bytes: ByteArray, frame: Int): Int {
        val o = frame * 6
        return (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or (bytes[o + 2].toInt() shl 16)
    }

    /**
     * TA1: 132300 frames at 44.1 kHz (144000 after resampling), then a 96 kHz track (96000 after), both at 48 kHz out,
     *   under a plan; asserts the arm comes with exactly A's resampled total read and h of it held, the outgoing frames
     *   before the mix are untouched, mix frame j is the stretched held tail against the incoming track's frame j from
     *   j = 0, the rest is the incoming track from frame span, and nothing is lost or duplicated.
     * TA2: a matched crossfade between files of other rates than the output starts the next track on the first mixed
     *   frame and plays out the whole of the first.
     * TA3: local contract: the held tail and the incoming frames are both post-resampler; the resampler's place in the
     *   source shifts neither.
     */
    @Test
    fun `between two resampled tracks the incoming one enters at mix frame zero`() {
        val totalA = 144_000
        val totalB = 96_000
        val config = PassageSeam.configFor(48_000L, out, seconds = 1).copy(
            outgoingDurationFrames = totalA.toLong(), nextDurationFrames = totalB.toLong(),
            beats = beatsOf(0.5, 0.0, 0.525, 0.0),
        )
        val inner = SwappablePcmSource(Track(44_100, 132_300))
        val source = HotSwappableResamplerSource(
            inner = inner, inputRateHz = 44_100, outputRateHz = out, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan: ResamplePlan ->
                if (plan.sourceRateHz == 44_100) Rate(up, 44_100, 132_300, ::a) else Rate(up, 96_000, 192_000, ::b)
            },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
        )
        val rig = PassageSeam.newHost(2, out)
        val asm = FloatPayloadAssembler(
            source = source, spec = spec, framesPerChunk = chunk, bitPerfect = true,
            eqProcessorProvider = { null }, ledger = IntegrityLedger(16),
        )
        PassageSeam.attach(asm, rig)

        val packed = java.io.ByteArrayOutputStream()
        var written = 0
        var writtenAtArm = -1
        var held = -1
        var span = -1
        inner.prepareSwap(Track(96_000, 192_000), totalB.toLong(), 0L, { 0L }, {
            source.reconfigure(96_000)
            source.atOutgoingEnd {
                assertTrue("the plan still holds at the arm", rig.host.planHolds())
                writtenAtArm = written
                held = rig.held
                span = rig.arm()
            }
        })
        assertTrue(rig.host.engage(config, 1_000_000 * 6, 6, totalA.toLong()))
        val h = rig.host.plannedStretch!!.heldFrames
        assertEquals(1.05, rig.host.plannedStretch!!.stretch, 1e-12)

        val buf = ByteArray(chunk * 6)
        var guard = 0
        while (guard++ < 5_000) {
            val r = asm.assembleChunk(chunk, buf)
            if (r is AssembleResult.Exhausted) break
            if (r is AssembleResult.Produced) {
                packed.write(r.packed.bytes, 0, r.framesProduced * 6)
                written += r.framesProduced
            }
        }
        assertEquals(h, held)
        assertEquals(totalA - h, writtenAtArm)
        assertEquals(PassageStretchPlan.spanFor(h.toLong(), 1.05).toInt(), span)
        assertEquals(totalA - h + totalB, written)

        val tail = FloatArray(h * 2) { val v = a(totalA - h + it / 2); if (it % 2 == 0) v else -v }
        val stretched = FloatArray(span * 2)
        TempoStretch(2, out).apply {
            begin({ from, n, into -> System.arraycopy(tail, from * 2, into, 0, n * 2) }, h, span, h.toDouble(), 24_000.0)
            val slice = FloatArray(chunk * 2)
            var at = 0
            while (at < span) {
                val n = render(slice, chunk)
                System.arraycopy(slice, 0, stretched, at * 2, n * 2)
                at += n
            }
        }
        val bytes = packed.toByteArray()
        val full = 8_388_608.0
        for (k in 0 until written) {
            val j = k - (totalA - h)
            val expected: Double = when {
                j < 0 -> a(k).toDouble()
                j < span -> PassageSeam.oracle(stretched[2 * j], b(j), j, span, 1f)
                else -> b(j).toDouble()
            }
            val got = sample24(bytes, k) / full
            if (kotlin.math.abs(got - expected) > 3.0 / full) assertEquals("frame $k (mix $j)", expected, got, 3.0 / full)
        }
    }
}
