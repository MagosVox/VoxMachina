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

package com.voxmachinaaudio.player.engine.dsp

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow

/**
 * Bauer BS2B binaural crossfeed processor.
 *
 * Mixes low-frequency information from the opposite channel into each direct
 * channel, simulating speaker-like stereo imaging on headphones. Uses two
 * single-pole IIR filters per channel — a lowpass for the crossfeed path and
 * a highboost for the direct path — following the libbs2b reference algorithm.
 *
 * Pure Kotlin, no native code. Single-pole IIR is trivial at this filter order
 * and does not benefit from NEON/SIMD. Processes in-place on the producer
 * thread. Immutable after construction — preset changes are handled via
 * hot-swap (destroy old, create new) at the engine level, matching the
 * Convolver pattern.
 *
 * @param sampleRateHz Session sample rate. Coefficients depend on this.
 * @param preset The BS2B crossfeed preset (LOW / MEDIUM / HIGH).
 * @param channelCount Channel count. Crossfeed requires stereo (2). Mono
 *   input is passed through unmodified.
 */
class CrossfeedProcessor(
    val sampleRateHz: Int,
    val preset: CrossfeedPreset,
    private val channelCount: Int = 2,
) {

    // Lowpass filter (applied to the OPPOSITE channel's signal):
    //   y[n] = a0_lo * x[n] + b1_lo * y[n-1]
    private val a0Lo: Double
    private val b1Lo: Double

    // Highboost filter (applied to the DIRECT channel's signal):
    //   y[n] = a0_hi * x[n] + a1_hi * x[n-1] + b1_hi * y[n-1]
    private val a0Hi: Double
    private val a1Hi: Double
    private val b1Hi: Double

    // Output normalization: the crossfeed mix can amplify hard-panned content
    // by up to G at DC. Pre-dividing by G bounds worst-case output to unity.
    private val outputGain: Double

    init {
        val fc = preset.frequencyHz.toDouble()
        val g = 10.0.pow(preset.feedLevelDb.toDouble() / 20.0)
        val x = exp(-2.0 * PI * fc / sampleRateHz.toDouble())

        // Lowpass: extracts low-frequency energy from the opposite channel
        a0Lo = g * (1.0 - x)
        b1Lo = x

        // Highboost: preserves high-frequency directional cues in the direct channel
        a0Hi = 1.0 - g * (1.0 - x)
        a1Hi = -x
        b1Hi = x

        // Worst-case output at DC for hard-panned content (L=1, R=0):
        // R_out = loL = G at steady state. Normalize so max output = 1.0.
        outputGain = 1.0 / g
    }


    // Lowpass delay elements (one per channel)
    private var loStateL = 0.0
    private var loStateR = 0.0

    // Highboost delay elements (output + input, one per channel)
    private var hiStateL = 0.0
    private var hiStateR = 0.0
    private var hiPrevInputL = 0.0
    private var hiPrevInputR = 0.0

    /**
     * Process interleaved stereo float samples in-place.
     *
     * @param buffer Interleaved stereo float buffer (L0, R0, L1, R1, ...).
     *   Modified in-place.
     * @param sampleCount Total number of samples (= frames * channelCount).
     *   Must be even for stereo.
     */
    fun process(buffer: FloatArray, sampleCount: Int) {
        // Mono or invalid → passthrough (crossfeed is meaningless for mono)
        if (channelCount != 2) return
        if (sampleCount < 2) return

        val frames = sampleCount / 2
        var idx = 0

        for (f in 0 until frames) {
            val inL = buffer[idx].toDouble()
            val inR = buffer[idx + 1].toDouble()

            // Lowpass the OPPOSITE channel (extracts low-frequency content)
            val loL = a0Lo * inL + b1Lo * loStateL
            val loR = a0Lo * inR + b1Lo * loStateR
            loStateL = loL
            loStateR = loR

            // Highboost the DIRECT channel (preserves high-frequency cues)
            val hiL = a0Hi * inL + a1Hi * hiPrevInputL + b1Hi * hiStateL
            val hiR = a0Hi * inR + a1Hi * hiPrevInputR + b1Hi * hiStateR
            hiStateL = hiL
            hiStateR = hiR
            hiPrevInputL = inL
            hiPrevInputR = inR

            // Mix: direct highboost + opposite lowpass, normalized by 1/G to bound
            // worst-case DC steady-state to unity. Transients can still briefly
            // exceed ±1.0 on certain frequency content — this is bounded
            // downstream by PcmPacker's implicit float→int clamp at the pack
            // boundary. No additional soft limiter is applied here to avoid
            // coloring the crossfeed character.
            buffer[idx] = (outputGain * (hiL + loR)).toFloat()
            buffer[idx + 1] = (outputGain * (hiR + loL)).toFloat()

            idx += 2
        }
    }

    /**
     * Zeros all filter state. Called on seek / track change to prevent
     * stale filter tails from bleeding into the new audio.
     */
    fun resetState() {
        loStateL = 0.0
        loStateR = 0.0
        hiStateL = 0.0
        hiStateR = 0.0
        hiPrevInputL = 0.0
        hiPrevInputR = 0.0
    }

    /**
     * No-op for the Kotlin-only processor (no native resources to free).
     * Kept for pattern consistency with [ConvolverProcessor.destroy].
     */
    fun destroy() { /* no native resources */ }
}
