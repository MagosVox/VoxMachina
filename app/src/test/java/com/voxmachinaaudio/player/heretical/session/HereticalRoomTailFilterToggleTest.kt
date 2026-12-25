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
 * A filter-mode change on the [HotSwappableResamplerSource] while the room rings out at the end of a song, in both stage orders.
 * AudioTrack order: decoder, resampler, effects; the ring-out runs on an ended resampler, which is not read again, so the change
 * neither replays nor cuts it and applies from the next song. AAudio order: decoder, effects, resampler; the ring-out runs through
 * the resampler, which takes the change at once.
 *
 * DECLARED SEAMS: the real [HereticalStreamingSession.start] under Robolectric over the real AudioTrack sink (it also drives the
 * AAudio order: that lane's own loop needs a native sink); the REAL [HereticalDspChainSource], its owed tail armed by reflection when
 * its upstream first ends (1,024 + 131,072 - 1 = 132,095 frames, a 131,072-tap room); the REAL resampler wrapper (48 kHz to 96 kHz),
 * whose kernel is a FAKE ([Doubler]): an exact 2x upsampler with no latency and no flush. LIMIT: the warm replay needs the native
 * kernel, so a change applied here is a cold splice.
 *
 * Hand figures. AudioTrack order: 10,000 content frames become 20,000; the tail is 132,095 at the output rate; total 152,095.
 * AAudio order: the tail is owed at 48 kHz, 264,190 at 96 kHz; total 284,190. Attestation standard:
 * Doctrine/test_attestation_charter.md.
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

    /** Arms the owed tail of the effects above the resampler when the resampler first ends. */
    private class ArmsTail(private val up: PcmFloatSource) : PcmFloatSource by up {
        lateinit var effects: HereticalDspChainSource
        private var armed = false
        override val isExhausted: Boolean
            get() = up.isExhausted.also { ended ->
                if (ended && !armed) {
                    armed = true
                    effects.javaClass.getDeclaredField("tailRemaining").apply { isAccessible = true }.setInt(effects, 132_095)
                }
            }
    }

    /** The loop's byte source over the resampler's float output (16-bit stereo); counts frames, and offers the toggle once when [toggleAt] frames have been pulled. */
    private class Bytes(val outer: PcmFloatSource, val resampler: HotSwappableResamplerSource, val toggleAt: Long) : HereticalAudioSource {
        val samples = ArrayList<Float>()
        var frames = 0L
        var offeredAt = -1L
        private val tmp = FloatArray(4096 * 2)
        override val isExhausted: Boolean get() = outer.isExhausted
        override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
            if (toggleAt >= 0 && offeredAt < 0 && frames >= toggleAt) { offeredAt = frames; resampler.offerFilterMode(ResamplerFilterMode.BRICKWALL) }
            val n = outer.readInterleaved(tmp, minOf(maxBytes / 4, 4096))
            if (n <= 0) return 0
            frames += n
            for (i in 0 until n * 2) samples.add(tmp[i])
            return n * 4
        }
        override fun close() {}
    }

    private class Run(
        val written: Long, val outcome: SessionOutcome?, val kernels: Int, val appliedAt: Long, val offeredAt: Long,
        val samples: List<Float>, val mode: ResamplerFilterMode, val preferred: ResamplerFilterMode,
    )

    private fun run(toggleAt: Long, effectsAfterResampler: Boolean): Run {
        val upstream = Upstream(10_000, if (effectsAfterResampler) 0 else 132_095)
        val inner = HereticalDspChainSource(upstream, null, null, null, null)
        upstream.chain = inner
        var kernels = 0
        val resampler = HotSwappableResamplerSource(
            inner = inner, inputRateHz = inRate, outputRateHz = outRate, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan -> kernels++; Doubler(up, plan) },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
            replayWindow = { _, _, _, _ -> 1_000 },
            stageExecutor = java.util.concurrent.Executor { it.run() },
        )
        val top: PcmFloatSource = if (effectsAfterResampler) {
            val arming = ArmsTail(resampler)
            HereticalDspChainSource(arming, null, null, null, null).also { arming.effects = it }
        } else resampler
        val bytes = Bytes(top, resampler, toggleAt)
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
            dispatchEvent = { }, sessionSource = inner,
        )
        session.start()
        return Run(
            bytes.frames, session.terminalOutcome(), kernels, appliedAt, bytes.offeredAt, bytes.samples,
            resampler.filterMode, resampler.preferredFilterMode,
        )
    }

    /**
     * TA1 (what tested): AudioTrack order. A MATHEMATICAL to BRICKWALL change offered once 50,000 frames have been pulled (inside the
     *   ring-out, 20,000 to 152,095): the same 152,095 frames, sample for sample, as with no change, COMPLETED; the change is never
     *   applied in this song (the running mode stays MATHEMATICAL) and stays the preference.
     * TA2 (user-observable): changing the resampler's filter while a song rings out neither cuts the ring-out nor brings the song's
     *   end back under it; the new filter is heard from the next song.
     * TA3 (semantics): Doctrine/BUFFER_INGRESS_CHARTER.md: an ended stream stays ended.
     */
    @Test
    fun `AudioTrack order - a filter change during the ring-out neither replays nor cuts it`() {
        val base = run(-1L, effectsAfterResampler = true)
        assertEquals(152_095L, base.written)
        assertEquals(SessionOutcome.COMPLETED, base.outcome)
        val toggled = run(50_000L, effectsAfterResampler = true)
        assertTrue("the change was offered in the ring-out (${toggled.offeredAt})", toggled.offeredAt in 20_001L until 152_095L)
        assertEquals(152_095L, toggled.written)
        assertEquals(base.samples, toggled.samples)
        assertEquals(SessionOutcome.COMPLETED, toggled.outcome)
        assertEquals("never applied in this song", -1L, toggled.appliedAt)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, toggled.mode)
        assertEquals(ResamplerFilterMode.BRICKWALL, toggled.preferred)
    }

    /**
     * TA1 (what tested): AAudio order. The no-change run writes 284,190 frames with one kernel. With the change offered at 150,000
     *   (inside the ring-out) a second kernel is built, the mode is applied inside the ring-out, and the same 284,190 frames are
     *   written, COMPLETED.
     * TA2 (user-observable): on this order changing the filter during the ring-out takes effect at once without cutting it short.
     * TA3 (semantics): local contract: a kernel change keeps every owed frame.
     */
    @Test
    fun `AAudio order - a filter toggle during the decay writes the same frames as no toggle`() {
        val base = run(-1L, effectsAfterResampler = false)
        assertEquals(284_190L, base.written)
        assertEquals(SessionOutcome.COMPLETED, base.outcome)
        assertEquals(1, base.kernels)
        val toggled = run(150_000L, effectsAfterResampler = false)
        assertTrue("the toggle was offered in the decay (${toggled.offeredAt})", toggled.offeredAt in 20_001L until 284_190L)
        assertEquals("a successor kernel was built", 2, toggled.kernels)
        assertTrue("the mode was applied inside the decay (${toggled.appliedAt})", toggled.appliedAt in 20_001L until 284_190L)
        assertEquals("the same frames as no toggle", base.written, toggled.written)
        assertEquals(SessionOutcome.COMPLETED, toggled.outcome)
    }
}
