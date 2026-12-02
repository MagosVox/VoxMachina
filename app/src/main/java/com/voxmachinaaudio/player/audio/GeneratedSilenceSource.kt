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

package com.voxmachinaaudio.player.audio

/**
 * TEST-ONLY post-Banished-Silence. Retained as a control-path fixture per
 * charter.VII. No production callers — do NOT re-introduce production use.
 *
 * The T14 Phase A silence mechanism is now the native g_silence_pattern
 * reservoir-empty starvation fill (queue.T13 amended).
 *
 * Emits interleaved float32 silence indefinitely. Every read fills the target
 * with exact zeroes. The source never exhausts.
 */
class GeneratedSilenceSource(
    override val sampleRateHz: Int,
    override val channelCount: Int,
    override val sourceBitDepth: Int = 32,
) : PcmFloatSource {

    override val isExhausted: Boolean get() = false

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val sampleCount = requestedFrames * channelCount
        for (i in 0 until sampleCount) {
            target[i] = 0.0f
        }
        return requestedFrames
    }

    override fun close() {}
}
