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
 * Wraps a mono [PcmFloatSource] and emits interleaved stereo by
 * duplicating each mono frame into identical left/right pairs.
 *
 * Transformation law:
 * - Input must be mono (channelCount == 1). Fails explicitly otherwise.
 * - For each upstream frame x: L = x, R = x.
 * - No gain change. No normalization change. Pure duplication.
 * - Sample rate remains unchanged.
 * - End-of-stream is propagated exactly. No synthetic trailing frames.
 * - Closing the transform closes the upstream source exactly once.
 */
class MonoToStereoPcmSource(
    /** `internal` so [com.voxmachinaaudio.player.engine.session.FloatPayloadAssembler.clearExhaustion]
     *  can unwrap via `as? MonoToStereoPcmSource` without a separate interface. */
    internal val upstream: PcmFloatSource,
) : PcmFloatSource {

    init {
        require(upstream.channelCount == 1) {
            "MonoToStereoPcmSource requires mono upstream, got channelCount=${upstream.channelCount}"
        }
    }

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = 2
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth
    override val isExhausted: Boolean get() = upstream.isExhausted

    // Reusable scratch buffer for mono reads, grown as needed
    private var monoScratch = FloatArray(0)

    private var framesReadFromUpstream = 0L
    private var framesEmitted = 0L

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        // Ensure scratch buffer is large enough
        if (monoScratch.size < requestedFrames) {
            monoScratch = FloatArray(requestedFrames)
        }

        val actualFrames = upstream.readInterleaved(monoScratch, requestedFrames)
        if (actualFrames == 0) return 0

        framesReadFromUpstream += actualFrames

        // Duplicate each mono sample into L/R
        for (i in actualFrames - 1 downTo 0) {
            val sample = monoScratch[i]
            target[i * 2] = sample
            target[i * 2 + 1] = sample
        }

        framesEmitted += actualFrames
        return actualFrames
    }

    override fun close() {
        upstream.close()
    }

    /** Current transformation diagnostics snapshot. */
    fun diagnostics(): TransformDiagnostics = TransformDiagnostics(
        transformationType = TransformationRequirement.DUPLICATE_MONO_TO_STEREO,
        upstreamSampleRateHz = upstream.sampleRateHz,
        upstreamChannelCount = 1,
        outputChannelCount = 2,
        framesRead = framesReadFromUpstream,
        framesEmitted = framesEmitted,
    )
}
