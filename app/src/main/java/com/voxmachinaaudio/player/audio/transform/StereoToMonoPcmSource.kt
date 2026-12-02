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

/**
 * Wraps a stereo [PcmFloatSource] and emits mono by folding each left/right pair to one sample: the Wide
 * wire on a DAC with no stereo alternate.
 *
 * Transformation law:
 * - Input must be stereo (channelCount == 2). Fails explicitly otherwise.
 * - For each upstream frame: out = (L + R) * 0.5. The fixed gain never exceeds unity for in-range input,
 *   so the fold cannot clip; the counted clamp is kept only as a guard against out-of-range upstream.
 * - Sample rate remains unchanged.
 * - End-of-stream is propagated exactly. No synthetic trailing frames.
 * - Closing the transform closes the upstream source exactly once.
 */
class StereoToMonoPcmSource(
    internal val upstream: PcmFloatSource,
) : PcmFloatSource {

    init {
        require(upstream.channelCount == 2) {
            "StereoToMonoPcmSource requires stereo upstream, got channelCount=${upstream.channelCount}"
        }
    }

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = 1
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth
    override val isExhausted: Boolean get() = upstream.isExhausted

    // Reusable scratch buffer for stereo reads, grown as needed
    private var stereoScratch = FloatArray(0)

    private var framesReadFromUpstream = 0L
    private var framesEmitted = 0L
    private var clippedSamples = 0L

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (stereoScratch.size < requestedFrames * 2) {
            stereoScratch = FloatArray(requestedFrames * 2)
        }

        val actualFrames = upstream.readInterleaved(stereoScratch, requestedFrames)
        if (actualFrames == 0) return 0

        framesReadFromUpstream += actualFrames

        for (i in 0 until actualFrames) {
            target[i] = clamp((stereoScratch[i * 2] + stereoScratch[i * 2 + 1]) * 0.5f)
        }

        framesEmitted += actualFrames
        return actualFrames
    }

    /** Clamp to [-1.0, 1.0], counting clipped samples (a guard: the fixed 0.5 gain cannot clip in-range input). */
    private fun clamp(sample: Float): Float = when {
        sample > 1.0f -> { clippedSamples++; 1.0f }
        sample < -1.0f -> { clippedSamples++; -1.0f }
        else -> sample
    }

    override fun close() {
        upstream.close()
    }

    /** Current transformation diagnostics snapshot. */
    fun diagnostics(): TransformDiagnostics = TransformDiagnostics(
        transformationType = TransformationRequirement.FOLD_TO_MONO,
        upstreamSampleRateHz = upstream.sampleRateHz,
        upstreamChannelCount = 2,
        outputChannelCount = 1,
        framesRead = framesReadFromUpstream,
        framesEmitted = framesEmitted,
        clippedSamples = clippedSamples,
    )
}
