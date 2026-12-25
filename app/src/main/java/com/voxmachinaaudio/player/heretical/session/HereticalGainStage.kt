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

// Float-domain gain stage for the heretical pipeline.
// Inserted between HotSwappableResamplerSource and HereticalPcmSource in buildAudioSource.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import java.util.concurrent.atomic.AtomicReference

/**
 * Immutable gain state snapshot read atomically once per chunk.
 *
 * Slimmed to ReplayGain ONLY. Digital-volume and channel-balance
 * are redundant with OS-level controls on the Android mixer path (hardware volume;
 * Accessibility audio-balance — would double-apply). Removed from the heretical gain stage.
 *
 * ## Gain math
 *
 * ```
 * finalScalar = rgLinear    (symmetric — same scalar both channels)
 * ```
 *
 * [rgLinear] is the per-track ReplayGain linear scalar. May exceed 1.0 for normalisation
 * boost; the downstream [HereticalPcmSource] saturating clamp is the final clip guard.
 *
 * @param rgLinear ReplayGain linear scalar for the current track (1.0 = no RG / RG disabled).
 */
internal data class GainState(
    val rgLinear: Float,
)

/**
 * Float-domain gain stage — applies ONE scalar in-place on the interleaved stereo
 * [FloatArray] produced upstream: ReplayGain, or, under the loudness source,
 * the measured level (a LOUDNESS want plus the
 * credit the stage took is NOT ReplayGain; the stage is source-blind, it applies the scalar the
 * service boundary computed).
 *
 * Digital-volume and channel-balance removed. Both are redundant
 * with OS-level controls on the Android mixer path (hardware volume; Accessibility
 * audio-balance — would double-apply on the heretical path). The gain stage now applies
 * only the RG scalar symmetrically to both channels.
 *
 * [readInterleaved] reads [gainStateRef] once per chunk; the live RG path is [updateGainState].
 *
 * ## Pipeline position
 *
 * ```
 * … → HotSwappableResamplerSource → [AudioTrack path: DSP chain] → [HereticalGainStage] → HereticalPcmSource → AudioTrack
 * ```
 *
 * Inserted as the LAST float stage before quantization so gain acts on the final
 * output-rate signal.
 *
 * ## Atomic reference
 *
 * [gainStateRef] holds the current [GainState] (RG scalar only). Updated by [updateGainState]
 * when the service's RG-changed callback fires; read once per chunk in [readInterleaved].
 *
 * ## In-place application
 *
 * Applied directly on the interleaved [FloatArray] from [upstream.readInterleaved]:
 * all sample indices are scaled by the same RG scalar (symmetric). No de-interleave
 * allocation.
 *
 * ## Intra-chunk linear ramp
 *
 * To suppress zipper noise on large RG changes at track boundaries, the stage linearly
 * ramps from the previous applied scalar to the new target over the chunk. Previous
 * scalar is retained in [prevScalar].
 *
 * ## Thread safety
 *
 * [updateGainState] may be called from any thread (service/main);
 * [readInterleaved] is called exclusively from the heretical pacing IO thread. The
 * [AtomicReference] ensures state snapshots are safely published across thread boundaries.
 *
 * Zero engine.* or audio.* imports.
 */
internal class HereticalGainStage(
    private val upstream: PcmFloatSource,
    initialGainState: GainState,
) : PcmFloatSource {

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = upstream.channelCount
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth
    override val isExhausted: Boolean get() = upstream.isExhausted


    /**
     * Current RG gain state. Seeded at construction from the factory's gain lambdas.
     * Updated live by [updateGainState] when the service's RG-changed callback fires.
     * Read once per chunk in [readInterleaved].
     *
     * [gainStateRef] is the sole authority for the per-chunk scalar.
     */
    private val gainStateRef = AtomicReference(initialGainState)

    /**
     * Update the RG gain state.
     *
     * Called when the session is first seeded or when RG changes at runtime.
     * The new scalar is applied at the next chunk boundary in the pacing IO thread.
     *
     * @param state New [GainState] (RG scalar) to apply from the next chunk boundary.
     */
    fun updateGainState(state: GainState) {
        gainStateRef.set(state)
    }


    /** The scalar the next chunk ramps to. */
    val level: Float get() = gainStateRef.get().rgLinear

    /** A new song begins with the next chunk: its level applies from the first frame, with no ramp. Pacing thread only. */
    fun stepGainState(state: GainState) {
        gainStateRef.set(state)
        prevScalar = state.rgLinear
    }

    /** RG scalar applied to the previous chunk (both channels). Seeded with the constructed level: the first frame has no ramp. */
    private var prevScalar = initialGainState.rgLinear


    /**
     * Read up to [requestedFrames] interleaved frames, apply in-place RG gain, and return
     * the frame count written.
     *
     * Applies only the ReplayGain scalar symmetrically to all samples.
     * Digital-volume and channel-balance are not applied on the heretical path.
     *
     * Reads [gainStateRef] ONCE per chunk;
     * [updateGainState] is the sole update path.
     *
     * ## In-place ramp application
     *
     * Linear ramp from [prevScalar] to the new target over the chunk.
     * All sample indices multiplied by the ramped scalar.
     * Previous scalar stored for the next chunk's ramp start.
     */
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val framesRead = upstream.readInterleaved(target, requestedFrames)
        if (framesRead <= 0) return framesRead

        // Read the RG scalar once per chunk. Single ref.
        // Symmetric scalar — same for both channels (RG only, no DVC/balance).
        val finalScalar: Float = gainStateRef.get().rgLinear

        // Intra-chunk linear ramp from previous scalar to new target.
        // Avoids zipper/click noise on large RG changes at track boundaries.
        val invFrames = if (framesRead > 1) 1f / framesRead.toFloat() else 1f
        val sampleCount = framesRead * channelCount

        for (i in 0 until sampleCount) {
            val frame = i / channelCount
            val t = frame.toFloat() * invFrames          // 0.0 … ~1.0 over the chunk
            val ramped = prevScalar + (finalScalar - prevScalar) * t
            target[i] *= ramped                           // in-place
        }

        // Retain final scalar for next chunk's ramp start.
        prevScalar = finalScalar

        return framesRead
    }

    override fun close() {
        upstream.close()
    }
}
