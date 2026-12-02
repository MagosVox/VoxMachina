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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.HereticalChannelLayoutUnsupported
import com.voxmachinaaudio.player.heretical.transform.HereticalTransformationFactory
import com.voxmachinaaudio.player.heretical.transform.MonoToStereoPcmSource
import com.voxmachinaaudio.player.heretical.transform.MultichannelToStereoPcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crusade of the Wayward Rite V.6-D12 — channel-conform reachability (D4b).
 *
 * ## Lesson #11 target
 *
 * The channel-conform sources [MonoToStereoPcmSource] and [MultichannelToStereoPcmSource]
 * were copied at lean-build time (§III.D) but never wired into the session chain.
 * Mono content played at 2× speed (chipmunk effect) and multichannel content was
 * mis-framed. [HereticalTransformationFactory.conformChannels] is the wiring point
 * added at D4b.
 *
 * These tests assert that `conformChannels` produces the correct concrete types for
 * every channel-count case and throws [HereticalChannelLayoutUnsupported] for the
 * unsupported counts. This is the test that would have caught the mono-chipmunk bug
 * at first commit.
 *
 * ## Coverage
 *
 * - mono (1ch) → [MonoToStereoPcmSource], output channelCount == 2
 * - stereo (2ch) → same source reference (pass-through, no allocation)
 * - 3.0 (3ch) → [MultichannelToStereoPcmSource], output channelCount == 2
 * - 5.1 (6ch) → [MultichannelToStereoPcmSource], output channelCount == 2
 * - unsupported counts (4, 5, 7, 8) → [HereticalChannelLayoutUnsupported]
 * - zero channels (0ch) → [HereticalChannelLayoutUnsupported]
 *
 * Origin: Campaign V.6-D12. Companion: [GainStageLivenessTest], [SeekPositionTruthTest],
 * [SnapshotWitnessCompletenessTest], [DsdDspRebuildReachabilityTest].
 */
class ChannelConformReachabilityTest {

    companion object {
        private const val FRAMES_PER_CHUNK = 4096
    }

    // ── Fake PcmFloatSource ───────────────────────────────────────────────────────────

    /**
     * Minimal fake [PcmFloatSource] with a configurable [channelCount].
     * Delegating all reads to silence; only the channel-count metadata matters for
     * the factory's dispatch logic.
     */
    private class FakeSource(
        override val sampleRateHz: Int = 44_100,
        override val channelCount: Int,
        override val sourceBitDepth: Int = 16,
        override val isExhausted: Boolean = false,
    ) : PcmFloatSource {
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }

    // ── Mono → MonoToStereoPcmSource ─────────────────────────────────────────────────

    /**
     * Mono (channelCount == 1) must produce a [MonoToStereoPcmSource] wrapper.
     *
     * If this fails the wiring is missing — mono content will be consumed by the stereo
     * pacing loop at 2× speed with interleaved-frame misalignment (chipmunk effect).
     */
    @Test
    fun mono_conformsToMonoToStereo_andOutputsChannelCount2() {
        val upstream = FakeSource(channelCount = 1)
        val result = HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK)

        assertTrue(
            "conformChannels(mono) must return a MonoToStereoPcmSource — got ${result.javaClass.simpleName}. " +
                "If this fails the channel-conform wiring is missing (Lesson #11 / D4b).",
            result is MonoToStereoPcmSource,
        )
        assertEquals(
            "MonoToStereoPcmSource output channelCount must be 2 — got ${result.channelCount}.",
            2,
            result.channelCount,
        )
    }

    /**
     * Verify that the [MonoToStereoPcmSource]'s upstream is the original source object
     * and not some intermediate wrapper. Ensures no extra wrapping occurs.
     */
    @Test
    fun mono_wrapperUpstreamIsOriginalSource() {
        val upstream = FakeSource(channelCount = 1)
        val result = HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK) as MonoToStereoPcmSource
        assertSame(
            "MonoToStereoPcmSource.upstream must be the original source object — intermediate " +
                "wrapping would add latency and allocation (Concillium perf P0-A).",
            upstream,
            result.upstream,
        )
    }

    // ── Stereo → pass-through ─────────────────────────────────────────────────────────

    /**
     * Stereo (channelCount == 2) must return the SAME source reference with no wrapping.
     *
     * Creating a pass-through wrapper would add a useless allocation per session and is
     * explicitly documented as "returns the SAME source (passthrough)" in the factory KDoc.
     */
    @Test
    fun stereo_returnsExactSameSrcReference() {
        val upstream = FakeSource(channelCount = 2)
        val result = HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK)

        assertSame(
            "conformChannels(stereo) must return the SAME source object — no wrapping should occur. " +
                "Got ${result.javaClass.simpleName}.",
            upstream,
            result,
        )
        assertEquals(
            "Stereo pass-through channelCount must remain 2.",
            2,
            result.channelCount,
        )
    }

    // ── 3.0 (3ch) → MultichannelToStereoPcmSource ────────────────────────────────────

    /**
     * 3.0 surround (channelCount == 3) must produce a [MultichannelToStereoPcmSource]
     * with output channelCount == 2. This is the minimum multichannel case.
     */
    @Test
    fun threeChannel_conformsToMultichannelToStereo_andOutputsChannelCount2() {
        val upstream = FakeSource(channelCount = 3)
        val result = HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK)

        assertTrue(
            "conformChannels(3ch) must return a MultichannelToStereoPcmSource — got ${result.javaClass.simpleName}.",
            result is MultichannelToStereoPcmSource,
        )
        assertEquals(
            "MultichannelToStereoPcmSource output channelCount must be 2 — got ${result.channelCount}.",
            2,
            result.channelCount,
        )
    }

    // ── 5.1 (6ch) → MultichannelToStereoPcmSource ────────────────────────────────────

    /**
     * 5.1 surround (channelCount == 6) must produce a [MultichannelToStereoPcmSource]
     * with output channelCount == 2.
     */
    @Test
    fun sixChannel_conformsToMultichannelToStereo_andOutputsChannelCount2() {
        val upstream = FakeSource(channelCount = 6)
        val result = HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK)

        assertTrue(
            "conformChannels(6ch / 5.1) must return a MultichannelToStereoPcmSource — got ${result.javaClass.simpleName}.",
            result is MultichannelToStereoPcmSource,
        )
        assertEquals(
            "MultichannelToStereoPcmSource output channelCount must be 2.",
            2,
            result.channelCount,
        )
    }

    // ── Unsupported channel counts → HereticalChannelLayoutUnsupported ───────────────

    /**
     * Channel counts with no declared downmix path (4, 5, 7, 8) must throw
     * [HereticalChannelLayoutUnsupported], not crash, not silently corrupt.
     *
     * The factory KDoc documents these as clean refusals: "HereticalChannelLayoutUnsupported
     * → clean refusal". The caller ([HereticalSessionFactory]) catches this and turns it into
     * [SessionRejected] (INV-1 PLAY-or-refuse).
     */
    @Test
    fun unsupportedChannelCounts_throwHereticalChannelLayoutUnsupported() {
        // 4ch: no declared layout → ChannelLayout.inferFromChannelCount returns null
        // 5ch: no declared layout → same
        // 7ch: no declared layout → same
        // 8ch: no declared layout → same
        val unsupportedCounts = listOf(4, 5, 7, 8)

        for (channelCount in unsupportedCounts) {
            val upstream = FakeSource(channelCount = channelCount)
            var threw = false
            try {
                HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK)
            } catch (e: HereticalChannelLayoutUnsupported) {
                threw = true
            }
            assertTrue(
                "conformChannels($channelCount ch) must throw HereticalChannelLayoutUnsupported — " +
                    "got no exception. If this fails the engine will mis-frame multichannel content " +
                    "instead of refusing it cleanly (INV-1 violation).",
                threw,
            )
        }
    }

    /**
     * Zero channels must also throw [HereticalChannelLayoutUnsupported] rather than
     * producing a zero-channel source (which would crash the pacing loop immediately).
     */
    @Test
    fun zeroChannels_throwsHereticalChannelLayoutUnsupported() {
        val upstream = FakeSource(channelCount = 0)
        var threw = false
        try {
            HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK)
        } catch (e: HereticalChannelLayoutUnsupported) {
            threw = true
        }
        assertTrue(
            "conformChannels(0ch) must throw HereticalChannelLayoutUnsupported. " +
                "Zero channels must not produce a source object.",
            threw,
        )
    }

    /**
     * Confirm the output channel counts are always 2 for all conforming cases
     * (mono → stereo and 3ch / 6ch → stereo). Explicit invariant on the downstream
     * contract: every DSP processor, the pacing bytesPerFrame calculation, and the
     * AudioTrack channel mask all assume channelCount == 2.
     */
    @Test
    fun allConformingCases_outputChannelCountIsExactly2() {
        val conformingInputCounts = listOf(1, 2, 3, 6)
        for (ch in conformingInputCounts) {
            val upstream = FakeSource(channelCount = ch)
            val result = HereticalTransformationFactory.conformChannels(upstream, FRAMES_PER_CHUNK)
            assertEquals(
                "conformChannels(${ch}ch) output channelCount must be exactly 2 — " +
                    "got ${result.channelCount}. All downstream consumers assume stereo.",
                2,
                result.channelCount,
            )
        }
    }
}
