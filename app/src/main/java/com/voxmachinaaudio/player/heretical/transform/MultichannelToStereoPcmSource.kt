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

// MIRROR: copied from audio/transform/MultichannelToStereoPcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.source.PcmFloatSource and heretical.transform types.
package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.source.PcmFloatSource

/**
 * Wraps a multichannel [PcmFloatSource] and emits interleaved stereo
 * by applying a deterministic per-frame matrixing law.
 *
 * ## Transformation law
 *
 * - Input must be multichannel with an explicitly supported [ChannelLayout].
 * - Each upstream frame is reduced to exactly one L/R stereo pair using
 *   named coefficients from [DownmixCoefficients].
 * - No stateful DSP. No lookahead. No temporal processing. Pure per-frame matrixing.
 * - Sample rate remains unchanged.
 * - End-of-stream is propagated exactly. No synthetic trailing frames.
 * - Closing the transform closes the upstream source exactly once.
 *
 * ## Gain / clipping
 *
 * Post-mix output is clamped to [-1.0, 1.0]. Clipped samples are counted
 * and reported in [diagnostics].
 *
 * ## LFE handling
 *
 * LFE is **explicitly dropped** for all layouts that contain it.
 * See [DownmixCoefficients] for rationale.
 *
 * ## Supported layouts
 *
 * - [ChannelLayout.THREE_POINT_ZERO]: L, R, C → stereo
 * - [ChannelLayout.FIVE_POINT_ONE]: L, R, C, LFE, LS, RS → stereo
 */
class MultichannelToStereoPcmSource(
    private val upstream: PcmFloatSource,
    private val layout: ChannelLayout,
    // HERETICAL DELTA: pre-allocate the scratch at the known chunk size
    // so no FloatArray is allocated on the pacing thread's first read.
    initialFrameCapacity: Int = 0,
) : PcmFloatSource {

    init {
        require(upstream.channelCount == layout.channelCount) {
            "Upstream channelCount=${upstream.channelCount} does not match " +
                    "layout ${layout.label} (${layout.channelCount}ch)"
        }
        require(DownmixSupport.isDownmixSupported(layout)) {
            "Layout ${layout.label} is not supported for downmix: " +
                    DownmixSupport.unsupportedReason(layout)
        }
    }

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = 2
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth
    override val isExhausted: Boolean get() = upstream.isExhausted

    // Reusable scratch buffer for multichannel reads; pre-sized, grown only if needed.
    private var scratch = FloatArray(initialFrameCapacity * layout.channelCount)

    private var framesReadFromUpstream = 0L
    private var framesEmitted = 0L
    private var clippedSamples = 0L

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val upstreamSamples = requestedFrames * layout.channelCount

        if (scratch.size < upstreamSamples) {
            scratch = FloatArray(upstreamSamples)
        }

        val actualFrames = upstream.readInterleaved(scratch, requestedFrames)
        if (actualFrames == 0) return 0

        framesReadFromUpstream += actualFrames

        when (layout) {
            ChannelLayout.THREE_POINT_ZERO -> downmixThreeZero(actualFrames, target)
            ChannelLayout.FIVE_POINT_ONE -> downmixFiveOne(actualFrames, target)
            else -> error("Unsupported layout in read loop: ${layout.label}")
        }

        framesEmitted += actualFrames
        return actualFrames
    }

    /**
     * 3.0 downmix: L, R, C → stereo.
     *
     *   L_out = L + CENTER_ATTEN * C
     *   R_out = R + CENTER_ATTEN * C
     */
    private fun downmixThreeZero(frameCount: Int, target: FloatArray) {
        val ch = 3
        for (f in 0 until frameCount) {
            val base = f * ch
            val l = scratch[base + DownmixCoefficients.THREE_ZERO_L]
            val r = scratch[base + DownmixCoefficients.THREE_ZERO_R]
            val c = scratch[base + DownmixCoefficients.THREE_ZERO_C]

            val lOut = l + DownmixCoefficients.CENTER_ATTEN * c
            val rOut = r + DownmixCoefficients.CENTER_ATTEN * c

            val stereoBase = f * 2
            target[stereoBase] = clamp(lOut)
            target[stereoBase + 1] = clamp(rOut)
        }
    }

    /**
     * 5.1 downmix: L, R, C, LFE, LS, RS → stereo.
     *
     *   L_out = L + CENTER_ATTEN * C + SURROUND_ATTEN * LS
     *   R_out = R + CENTER_ATTEN * C + SURROUND_ATTEN * RS
     *   LFE is explicitly dropped.
     */
    private fun downmixFiveOne(frameCount: Int, target: FloatArray) {
        val ch = 6
        for (f in 0 until frameCount) {
            val base = f * ch
            val l = scratch[base + DownmixCoefficients.FIVE_ONE_L]
            val r = scratch[base + DownmixCoefficients.FIVE_ONE_R]
            val c = scratch[base + DownmixCoefficients.FIVE_ONE_C]
            // LFE at index 3 — explicitly dropped
            val ls = scratch[base + DownmixCoefficients.FIVE_ONE_LS]
            val rs = scratch[base + DownmixCoefficients.FIVE_ONE_RS]

            val lOut = l + DownmixCoefficients.CENTER_ATTEN * c +
                    DownmixCoefficients.SURROUND_ATTEN * ls
            val rOut = r + DownmixCoefficients.CENTER_ATTEN * c +
                    DownmixCoefficients.SURROUND_ATTEN * rs

            val stereoBase = f * 2
            target[stereoBase] = clamp(lOut)
            target[stereoBase + 1] = clamp(rOut)
        }
    }

    /** Clamp to [-1.0, 1.0], counting clipped samples. */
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
        transformationType = TransformationRequirement.DOWNMIX_TO_STEREO,
        upstreamSampleRateHz = upstream.sampleRateHz,
        upstreamChannelCount = layout.channelCount,
        outputChannelCount = 2,
        framesRead = framesReadFromUpstream,
        framesEmitted = framesEmitted,
        resolvedLayout = layout,
        clippedSamples = clippedSamples,
    )
}
