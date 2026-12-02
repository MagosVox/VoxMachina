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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplePlan
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Anchored Ceiling, campaign close, B1 (the Errant's P2-6, held by the trace; this is its pin): on the HERETICAL lane, a filter-mode toggle on the
 * [HotSwappableResamplerSource] DURING the room's decay writes the same frame count as no toggle; the loop does not break early.
 *
 * DECLARED SEAMS (the HereticalRoomTailAdmissionTest shapes): the real [HereticalStreamingSession.start] under Robolectric over the real AudioTrack sink; the REAL
 * [HereticalDspChainSource] (its owed tail armed by reflection when its upstream first ends: 1,024 + 131,072 - 1 = 132,095 frames, a 131,072-tap room); above it
 * the REAL heretical [HotSwappableResamplerSource] (48 kHz -> 96 kHz), whose kernel is a FAKE through its `resamplerFactory` seam: an exact 2x upsampler with no
 * latency and no flush ([Doubler]), since NativeResamplingPcmSource is JNI. LIMIT, stated: the warm replay (`planReplay`) requires the outgoing kernel to be a
 * NativeResamplingPcmSource, so with a fake every toggle is the DECLARED COLD SPLICE; the replay's discard-debt arm (`if (discardDebt > 0L) return 0`, the 0 read
 * the Errant named) is not reachable on the JVM. That arm is witnessed on the G8 by HereticalRoomTailFilterToggleInstrumentedTest with the real native resampler.
 *
 * Hand figures: content 10,000 frames at 48 kHz -> 20,000 at 96 kHz; tail 132,095 -> 264,190; total 284,190 written. Target = 20,000 + 96,000 (duration + 1 s at
 * the output rate). Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalRoomTailFilterToggleTest {

    private val inRate = 48_000
    private val outRate = 96_000

    /** [frames] content frames, then the end; arms the chain's countdown by reflection when it first reports its end (the admission test's Upstream). */
    private inner class Upstream(private var frames: Int, private val armTo: Int) : PcmFloatSource {
        lateinit var chain: HereticalDspChainSource
        private var armed = false
        override val sampleRateHz = inRate
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean
            get() {
                val ended = frames == 0
                if (ended && !armed) {
                    armed = true
                    chain.javaClass.getDeclaredField("tailRemaining").also { it.isAccessible = true }.setInt(chain, armTo)
                }
                return ended
            }
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(frames, requestedFrames)
            java.util.Arrays.fill(target, 0, n * 2, 0.25f)
            frames -= n
            return n
        }
        override fun close() {}
    }

    /** An exact 2x upsampler, stereo: each input frame gives two output frames; an odd request carries one frame to the next read. No latency, no flush. */
    private class Doubler(private val upstream: PcmFloatSource, val plan: ResamplePlan) : PcmFloatSource {
        private var carry: FloatArray? = null
        private val tmp = FloatArray(8_192 * 2)
        override val sampleRateHz: Int get() = plan.targetRateHz
        override val channelCount: Int get() = upstream.channelCount
        override val sourceBitDepth: Int get() = upstream.sourceBitDepth
        override val isExhausted: Boolean get() = carry == null && upstream.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            var out = 0
            carry?.let { if (requestedFrames > 0) { target[0] = it[0]; target[1] = it[1]; out = 1; carry = null } }
            val wantIn = minOf((requestedFrames - out + 1) / 2, 8_192)
            val n = if (wantIn > 0) upstream.readInterleaved(tmp, wantIn) else 0
            for (i in 0 until n) for (k in 0 until 2) {
                val l = tmp[i * 2]; val r = tmp[i * 2 + 1]
                if (out < requestedFrames) { target[out * 2] = l; target[out * 2 + 1] = r; out++ } else carry = floatArrayOf(l, r)
            }
            return out
        }
        override fun close() { upstream.close() }
    }

    /** The loop's byte source over the resampler's float output (16-bit stereo); counts frames, and offers the toggle once when [toggleAt] frames have been pulled. */
    private class Bytes(val outer: HotSwappableResamplerSource, val toggleAt: Long) : HereticalAudioSource {
        var frames = 0L
        var offeredAt = -1L
        private val tmp = FloatArray(4096 * 2)
        override val isExhausted: Boolean get() = outer.isExhausted
        override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
            if (toggleAt >= 0 && offeredAt < 0 && frames >= toggleAt) { offeredAt = frames; outer.offerFilterMode(ResamplerFilterMode.BRICKWALL) }
            val n = outer.readInterleaved(tmp, minOf(maxBytes / 4, 4096))
            if (n <= 0) return 0
            frames += n
            return n * 4
        }
        override fun close() {}
    }

    private class Run(val written: Long, val outcome: SessionOutcome?, val kernels: Int, val appliedAt: Long, val offeredAt: Long)

    private fun run(toggleAt: Long): Run {
        val upstream = Upstream(10_000, 132_095)
        val chain = HereticalDspChainSource(upstream, null, null, null, null)
        upstream.chain = chain
        var kernels = 0
        val resampler = HotSwappableResamplerSource(
            inner = chain, inputRateHz = inRate, outputRateHz = outRate, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan -> kernels++; Doubler(up, plan) },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
            replayWindow = { _, _, _, _ -> 1_000 },
            stageExecutor = java.util.concurrent.Executor { it.run() },
        )
        val bytes = Bytes(resampler, toggleAt)
        var appliedAt = -1L
        resampler.onFilterModeApplied = { _, _ -> appliedAt = bytes.frames }
        val sink = HereticalAudioTrackSink(
            format = HereticalAudioFormat(outRate, AudioFormat.ENCODING_PCM_16BIT, 4096), preferredDevice = null, onRoutingChanged = { _, _ -> },
        )
        val session = HereticalStreamingSession(
            sink = sink, source = bytes, targetFrames = 20_000L + 96_000L, sampleRateHz = outRate, wakeLock = null,
            diagnosticSnapshot = HereticalDiagnosticsSnapshot(
                codec = null, sampleRateHz = outRate, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake", profile = null,
                isDsdSource = false, dsdRateLabel = null, dsdFrequencyHz = 0L, sourceFormatLabel = "FLAC", sourceBitsPerSample = 16,
            ),
            dispatchEvent = { }, sessionSource = chain,
        )
        session.start()
        return Run(bytes.frames, session.terminalOutcome(), kernels, appliedAt, bytes.offeredAt)
    }

    /**
     * TA1 (what tested): the no-toggle baseline writes 20,000 + 264,190 = 284,190 frames and COMPLETES with one kernel built. With a toggle MATHEMATICAL -> BRICKWALL
     *   offered once 150,000 frames have been pulled (inside the decay: the content ends at 20,000 and the decay runs to 284,190): a second kernel is built, the mode is
     *   applied at a frame count strictly inside the decay (20,000 < applied < 284,190), the loop writes the SAME 284,190 frames and COMPLETES.
     * TA2 (user-observable): changing the resampler's filter while the room is ringing out at the end of a track does not cut the ring-out short.
     * TA3 (semantics): B1 / the Errant's P2-6 at the lowest layer the JVM reaches (the cold splice; see the class comment for the warm arm's device witness).
     */
    @Test
    fun `a filter toggle during the decay writes the same frames as no toggle`() {
        val base = run(-1L)
        assertEquals(284_190L, base.written)
        assertEquals(SessionOutcome.COMPLETED, base.outcome)
        assertEquals(1, base.kernels)
        val toggled = run(150_000L)
        assertTrue("the toggle was offered in the decay (${toggled.offeredAt})", toggled.offeredAt in 20_001L until 284_190L)
        assertEquals("a successor kernel was built", 2, toggled.kernels)
        assertTrue("the mode was applied inside the decay (${toggled.appliedAt})", toggled.appliedAt in 20_001L until 284_190L)
        assertEquals("the same frames as no toggle", base.written, toggled.written)
        assertEquals(SessionOutcome.COMPLETED, toggled.outcome)
    }
}
