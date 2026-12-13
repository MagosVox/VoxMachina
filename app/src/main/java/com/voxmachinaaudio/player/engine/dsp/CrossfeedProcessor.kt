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
import kotlin.math.log10
import kotlin.math.pow

/**
 * Bauer BS2B binaural crossfeed processor.
 *
 * Mixes low-frequency information from the opposite channel into each direct
 * channel, simulating speaker-like stereo imaging on headphones. Uses two
 * single-pole IIR filters per channel — a lowpass for the crossfeed path and
 * a highboost for the direct path — following the libbs2b reference algorithm
 * (`bs2b.c`, function `init()`, libbs2b version 3.1.0). The coefficients are
 * derived from two numbers, the cut frequency and the feed level in dB; a
 * larger feed figure is a weaker crossfeed. The derivation is applied at the
 * session's own sample rate at every rate.
 *
 * Pure Kotlin, no native code. Single-pole IIR is trivial at this filter order
 * and does not benefit from NEON/SIMD. Processes in-place on the producer
 * thread. Immutable after construction — preset or voicing changes are handled via
 * hot-swap (destroy old, create new) at the engine level, matching the
 * Convolver pattern.
 *
 * @param sampleRateHz Session sample rate. Coefficients depend on this.
 * @param preset The crossfeed choice: a named preset, or [CrossfeedPreset.CUSTOM].
 * @param custom The listener's voicing, run only when [preset] is [CrossfeedPreset.CUSTOM].
 * @param channelCount Channel count. Crossfeed requires stereo (2). Mono
 *   input is passed through unmodified.
 */
class CrossfeedProcessor(
    val sampleRateHz: Int,
    val preset: CrossfeedPreset,
    custom: CrossfeedVoicing,
    private val channelCount: Int = 2,
) {

    /** The voicing this processor runs: the preset's own, or [custom] under [CrossfeedPreset.CUSTOM]. */
    val voicing: CrossfeedVoicing = preset.voicing ?: custom

    // Lowpass filter (applied to the OPPOSITE channel's signal):
    //   y[n] = a0_lo * x[n] + b1_lo * y[n-1]
    private val a0Lo: Double
    private val b1Lo: Double

    // Highboost filter (applied to the DIRECT channel's signal):
    //   y[n] = a0_hi * x[n] + a1_hi * x[n-1] + b1_hi * y[n-1]
    private val a0Hi: Double
    private val a1Hi: Double
    private val b1Hi: Double

    // Output normalization: 1 / (1 - G_hi + G_lo) is the reference's gain. It
    // sets the level of centre content (equal in both channels) at low frequency.
    private val outputGain: Double

    init {
        val cutHz = voicing.cutHz.toDouble()
        val feedDb = voicing.levelTenthsDb / 10.0
        val levelLoDb = -5.0 * feedDb / 6.0 - 3.0
        val levelHiDb = feedDb / 6.0 - 3.0
        val gainLo = 10.0.pow(levelLoDb / 20.0)
        val gainHi = 1.0 - 10.0.pow(levelHiDb / 20.0)
        val cutHiHz = cutHz * 2.0.pow((levelLoDb - 20.0 * log10(gainHi)) / 12.0)
        val rate = sampleRateHz.toDouble()

        // Lowpass: extracts low-frequency energy from the opposite channel
        val xLo = exp(-2.0 * PI * cutHz / rate)
        a0Lo = gainLo * (1.0 - xLo)
        b1Lo = xLo

        // Highboost: preserves high-frequency directional cues in the direct channel
        val xHi = exp(-2.0 * PI * cutHiHz / rate)
        a0Hi = 1.0 - gainHi * (1.0 - xHi)
        a1Hi = -xHi
        b1Hi = xHi

        outputGain = 1.0 / (1.0 - gainHi + gainLo)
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

            // Mix: direct highboost + opposite lowpass, scaled by the reference's
            // output gain. Full-scale input of the same frequency in both channels
            // stays at or below full scale; different frequencies per channel, or a
            // step, can exceed it by up to about 2.7 dB. The excess is clamped and
            // counted by PcmPacker at the pack boundary on the USB path. No soft
            // limiter is applied here, to avoid coloring the crossfeed character.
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
