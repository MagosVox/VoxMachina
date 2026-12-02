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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Chosen Measure Campaign I, G1 fold 3 (Regent G-4, "Mix to mono instead"): [StereoToMonoPcmSource], the one new class of
 * Wide's mono wire, the mirror of [MonoToStereoPcmSource]. Plain JVM; the fake upstream is a deterministic frame list (no
 * mocking framework). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class StereoToMonoPcmSourceTest {

    private class FrameSource(
        override val channelCount: Int,
        private val frames: List<FloatArray>,
        override val sampleRateHz: Int = 48_000,
    ) : PcmFloatSource {
        override val sourceBitDepth: Int = 24
        @Volatile var closed = 0
        private var position = 0
        override val isExhausted: Boolean get() = position >= frames.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, frames.size - position)
            var o = 0
            for (f in position until position + n) for (s in frames[f]) target[o++] = s
            position += n
            return n
        }
        override fun close() { closed++ }
    }

    private fun readAll(source: PcmFloatSource, frames: Int): FloatArray {
        val out = FloatArray(frames)
        assertEquals(frames, source.readInterleaved(out, frames))
        return out
    }

    /**
     * TA1 (what tested): wraps a deterministic stereo upstream of five frames with distinct L/R values (including L=+1,
     *   R=-1) and reads them through [StereoToMonoPcmSource]; asserts channelCount 1, the upstream's rate and bit depth
     *   carried through, every output sample EXACTLY (l + r) * 0.5f (zero delta), the L=+1/R=-1 frame equal to 0, and the
     *   end-of-stream propagated (no synthetic trailing frame); the wrapper refuses a non-stereo upstream and closes the
     *   upstream exactly once.
     * TA2 (user-observable): on a mono-only DAC under Wide a stereo track is heard as the centred sum of its two
     *   channels at its own pitch and length; out-of-phase content cancels rather than being replaced by one side, and no
     *   click or extra tail appears at the end of the track.
     * TA3 (semantics): Chosen Measure G-4 (Wide on a DAC with no stereo alternate is one MONO format, every source folded
     *   to it) and fold 3 contract item 3 (out = (l + r) * 0.5f); the transform-law shape of [MonoToStereoPcmSource]
     *   (rate unchanged, end-of-stream exact, close once).
     */
    @Test
    fun `stereo folds to the half sum with the rate carried and the stream ended exactly`() {
        val frames = listOf(
            floatArrayOf(0.25f, 0.5f), floatArrayOf(1.0f, -1.0f), floatArrayOf(-0.375f, 0.125f),
            floatArrayOf(0.1f, 0.3f), floatArrayOf(-0.9f, -0.7f),
        )
        val upstream = FrameSource(2, frames, sampleRateHz = 96_000)
        val mono = StereoToMonoPcmSource(upstream)
        assertEquals(1, mono.channelCount)
        assertEquals(96_000, mono.sampleRateHz)
        assertEquals(24, mono.sourceBitDepth)
        val out = readAll(mono, 5)
        for (i in frames.indices) {
            assertEquals("frame $i", (frames[i][0] + frames[i][1]) * 0.5f, out[i], 0f)
        }
        assertEquals("L=+1 R=-1 cancels", 0f, out[1], 0f)
        assertTrue(mono.isExhausted)
        assertEquals("end of stream is exact", 0, mono.readInterleaved(FloatArray(4), 4))
        mono.close()
        assertEquals("the upstream is closed exactly once", 1, upstream.closed)
        try {
            StereoToMonoPcmSource(FrameSource(1, emptyList()))
            fail("a mono upstream must be refused")
        } catch (expected: IllegalArgumentException) {
            // refused
        }
    }

    /**
     * TA1 (what tested): upstream frames with L = R = +1.0, L = R = -1.0 (full scale, same sign) and L = R = +-0.999; reads
     *   them through [StereoToMonoPcmSource]; asserts the outputs are exactly +1.0, -1.0 and +-0.999 (never above 1.0 in
     *   magnitude) and that `diagnostics().clippedSamples` is 0. A guard row: L = R = 1.5 (a source already beyond full
     *   scale) is clamped to 1.0 and COUNTED once per clamped sample, and the diagnostics name FOLD_TO_MONO from 2 channels to 1.
     * TA2 (user-observable): a loud stereo master folded to mono for a mono-only DAC never clips: full-scale content stays
     *   at full scale, not above it, so there is no audible overload distortion from the fold itself.
     * TA3 (semantics): Chosen Measure G-4 and G-1 (never clipping: fixed gain 0.5 on the sum, the counted clamp kept only as
     *   a guard and a detector, as `MultichannelToStereoPcmSource`'s is).
     */
    @Test
    fun `full scale same sign folds to full scale with no clip and the guard counts an overshoot`() {
        val full = StereoToMonoPcmSource(
            FrameSource(2, listOf(floatArrayOf(1f, 1f), floatArrayOf(-1f, -1f), floatArrayOf(0.999f, 0.999f), floatArrayOf(-0.999f, -0.999f))),
        )
        val out = readAll(full, 4)
        assertEquals(1.0f, out[0], 0f)
        assertEquals(-1.0f, out[1], 0f)
        assertEquals(0.999f, out[2], 0f)
        assertEquals(-0.999f, out[3], 0f)
        for (v in out) assertTrue("|$v| <= 1.0", Math.abs(v) <= 1.0f)
        assertEquals("no clamp fired on in-range input", 0L, full.diagnostics().clippedSamples)

        val over = StereoToMonoPcmSource(FrameSource(2, listOf(floatArrayOf(1.5f, 1.5f), floatArrayOf(-1.5f, -1.5f))))
        val clamped = readAll(over, 2)
        assertEquals(1.0f, clamped[0], 0f)
        assertEquals(-1.0f, clamped[1], 0f)
        val d = over.diagnostics()
        assertEquals("the guard counts each clamped sample", 2L, d.clippedSamples)
        assertEquals(TransformationRequirement.FOLD_TO_MONO, d.transformationType)
        assertEquals(2, d.upstreamChannelCount)
        assertEquals(1, d.outputChannelCount)
        assertEquals(2L, d.framesRead)
        assertEquals(2L, d.framesEmitted)
    }
}
