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

import kotlin.math.sin

/**
 * Emits a deterministic sine tone as interleaved float32 PCM.
 *
 * The tone is identical on all channels (mono signal replicated across
 * the interleave). Phase is continuous across successive reads.
 * The source never exhausts.
 *
 * This is a calibration tool: it detects byte-order corruption,
 * channel-interleave errors, and pacing discontinuities.
 *
 * @param frequencyHz Tone frequency in Hz (e.g. 440.0).
 * @param amplitude Peak amplitude in [-1.0, 1.0]. Defaults to 0.5
 *   to stay well clear of clipping.
 */
class GeneratedToneSource(
    override val sampleRateHz: Int,
    override val channelCount: Int,
    private val frequencyHz: Double = 440.0,
    private val amplitude: Float = 0.5f,
) : PcmFloatSource {

    override val sourceBitDepth: Int = 32

    override val isExhausted: Boolean get() = false

    /** Phase accumulator in samples. Continuous across reads. */
    private var phase: Long = 0

    /** Radians per sample, precomputed. */
    private val radiansPerSample: Double = 2.0 * Math.PI * frequencyHz / sampleRateHz

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        var writeIndex = 0
        for (frame in 0 until requestedFrames) {
            val sample = (sin(radiansPerSample * (phase + frame)) * amplitude).toFloat()
            for (ch in 0 until channelCount) {
                target[writeIndex++] = sample
            }
        }
        phase += requestedFrames
        return requestedFrames
    }

    override fun close() {
        phase = 0
    }
}
