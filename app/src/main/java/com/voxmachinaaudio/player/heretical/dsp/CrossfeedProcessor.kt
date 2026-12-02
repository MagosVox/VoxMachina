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

// MIRROR: copied from engine/dsp/CrossfeedProcessor.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow

/**
 * Heretical copy of engine/dsp/CrossfeedProcessor.kt — DSP logic byte-faithful. See the origin
 * for architecture rationale. Heretical deltas: no bit-perfect path; no engine hot-swap /
 * transport-cycle integration.
 *
 * Bauer BS2B binaural crossfeed processor.
 *
 * Mixes low-frequency information from the opposite channel into each direct
 * channel, simulating speaker-like stereo imaging on headphones. Pure Kotlin, no native code.
 *
 * @param sampleRateHz Session sample rate. Coefficients depend on this.
 * @param preset The BS2B crossfeed preset (LOW / MEDIUM / HIGH).
 * @param channelCount Channel count. Crossfeed requires stereo (2). Mono input is passed through.
 */
class CrossfeedProcessor(
    val sampleRateHz: Int,
    val preset: CrossfeedPreset,
    private val channelCount: Int = 2,
) {
    private val a0Lo: Double
    private val b1Lo: Double
    private val a0Hi: Double
    private val a1Hi: Double
    private val b1Hi: Double
    private val outputGain: Double

    init {
        val fc = preset.frequencyHz.toDouble()
        val g = 10.0.pow(preset.feedLevelDb.toDouble() / 20.0)
        val x = exp(-2.0 * PI * fc / sampleRateHz.toDouble())

        a0Lo = g * (1.0 - x)
        b1Lo = x

        a0Hi = 1.0 - g * (1.0 - x)
        a1Hi = -x
        b1Hi = x

        outputGain = 1.0 / g
    }

    private var loStateL = 0.0
    private var loStateR = 0.0
    private var hiStateL = 0.0
    private var hiStateR = 0.0
    private var hiPrevInputL = 0.0
    private var hiPrevInputR = 0.0

    /**
     * Process interleaved stereo float samples in-place.
     */
    fun process(buffer: FloatArray, sampleCount: Int) {
        if (channelCount != 2) return
        if (sampleCount < 2) return

        val frames = sampleCount / 2
        var idx = 0

        for (f in 0 until frames) {
            val inL = buffer[idx].toDouble()
            val inR = buffer[idx + 1].toDouble()

            val loL = a0Lo * inL + b1Lo * loStateL
            val loR = a0Lo * inR + b1Lo * loStateR
            loStateL = loL
            loStateR = loR

            val hiL = a0Hi * inL + a1Hi * hiPrevInputL + b1Hi * hiStateL
            val hiR = a0Hi * inR + a1Hi * hiPrevInputR + b1Hi * hiStateR
            hiStateL = hiL
            hiStateR = hiR
            hiPrevInputL = inL
            hiPrevInputR = inR

            buffer[idx] = (outputGain * (hiL + loR)).toFloat()
            buffer[idx + 1] = (outputGain * (hiR + loL)).toFloat()

            idx += 2
        }
    }

    /**
     * Zeros all filter state. Called on seek / track change.
     */
    fun resetState() {
        loStateL = 0.0
        loStateR = 0.0
        hiStateL = 0.0
        hiStateR = 0.0
        hiPrevInputL = 0.0
        hiPrevInputR = 0.0
    }

    fun destroy() { /* no native resources */ }
}
