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

package com.voxmachinaaudio.player.audio.source

import com.voxmachinaaudio.player.audio.PcmFloatSource

/**
 * [PcmFloatSource] wrapper with runtime-adjustable gain for audio focus ducking.
 *
 * The pacing thread reads [gain] once per [readInterleaved] call — one volatile
 * read, then a tight multiply loop. No lock. No allocation. No contention.
 *
 * Duck: [setGain] to 0.25f. Resume: [setGain] to 1.0f. ≤1 chunk latency
 * (~5ms) between duck request and audible effect — imperceptible.
 *
 * NOT inserted for BIT_PERFECT pipelines — ducking is a DSP operation,
 * inadmissible under BIT_PERFECT fidelity policy.
 */
class GainSource(
    private val upstream: PcmFloatSource,
    @Volatile private var gain: Float = 1.0f,
) : PcmFloatSource {

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = upstream.channelCount
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth
    override val isExhausted: Boolean get() = upstream.isExhausted

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val frames = upstream.readInterleaved(target, requestedFrames)
        if (gain != 1.0f) {
            val samples = frames * channelCount
            val g = gain // volatile read once per call
            for (i in 0 until samples) {
                target[i] *= g
            }
        }
        return frames
    }

    override fun close() {
        upstream.close()
    }

    /** Set the gain factor. Thread-safe — volatile write. */
    fun setGain(value: Float) {
        gain = value
    }
}
