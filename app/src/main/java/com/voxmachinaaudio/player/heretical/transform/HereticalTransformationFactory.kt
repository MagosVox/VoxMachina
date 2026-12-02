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

// Wires the channel-conform sources
// (MonoToStereoPcmSource / MultichannelToStereoPcmSource) into the heretical chain: without them
// mono plays at 2× speed, truncated, and multichannel is mis-framed.
// This factory is the heretical equivalent of audio/transform/TransformationFactory.
// Zero engine.* or audio.* imports (charter.H1 segregation).
package com.voxmachinaaudio.player.heretical.transform

import android.util.Log
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource

/**
 * Thrown when a source's channel count has no lawful stereo-conform path. Caught by
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory] which turns it
 * into a clean `SessionRejected` — never a crash (PLAY-or-refuse).
 */
internal class HereticalChannelLayoutUnsupported(message: String) : Exception(message)

/**
 * Phase-0 channel-conform for the heretical chain.
 *
 * Inserted in [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.buildAudioSource]
 * immediately after the decoded `baseSource` is resolved and BEFORE the DSP chain + resampler —
 * mirroring the engine's `audio.transform.TransformationFactory` ordering (channel-conform is
 * phase-0, resample is phase-1, both upstream of DSP/gain). Guarantees `channelCount == 2` at
 * its output, satisfying every downstream stereo assumption (`HereticalStreamingSession`
 * `bytesPerFrame = 2*2`, `HereticalAudioTrackSink` `CHANNEL_OUT_STEREO`, the channelCount=2 DSP
 * processors).
 *
 * - mono (1ch)   → [MonoToStereoPcmSource] (L = R duplicate)
 * - stereo (2ch) → pass-through (no transform)
 * - 3.0 / 5.1    → [MultichannelToStereoPcmSource] (coefficient downmix; LFE dropped)
 * - anything else (4 / 5 / 7 / 8ch, 0ch) → [HereticalChannelLayoutUnsupported] → clean refusal
 *
 * Scratch buffers are pre-allocated at [framesPerChunk] so no allocation lands on the
 * pacing thread's first chunk.
 */
internal object HereticalTransformationFactory {

    private const val TAG = "HereticalTransformFactory"

    fun conformChannels(source: PcmFloatSource, framesPerChunk: Int): PcmFloatSource {
        return when (val ch = source.channelCount) {
            2 -> source // already stereo — no transform
            1 -> {
                Log.d(TAG, "conformChannels: mono → stereo duplicate")
                MonoToStereoPcmSource(source, initialFrameCapacity = framesPerChunk)
            }
            else -> {
                val layout = ChannelLayout.inferFromChannelCount(ch)
                    ?: throw HereticalChannelLayoutUnsupported(
                        DownmixSupport.unsupportedReasonForCount(ch),
                    )
                if (!DownmixSupport.isDownmixSupported(layout)) {
                    throw HereticalChannelLayoutUnsupported(
                        DownmixSupport.unsupportedReason(layout),
                    )
                }
                Log.d(TAG, "conformChannels: ${layout.label} → stereo downmix")
                MultichannelToStereoPcmSource(
                    source,
                    layout,
                    initialFrameCapacity = framesPerChunk,
                )
            }
        }
    }
}
