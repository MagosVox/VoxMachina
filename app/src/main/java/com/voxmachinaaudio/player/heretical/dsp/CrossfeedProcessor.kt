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
import kotlin.math.log10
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
 * The coefficients follow libbs2b (`bs2b.c`, function `init()`, version 3.1.0), derived from
 * the cut frequency and the feed level in dB (a larger feed figure is a weaker crossfeed), at
 * the session's own sample rate.
 *
 * On this lane a sample above full scale after crossfeed is not clamped here: on the float output
 * arm it passes to the platform as is, and the integer arms clamp it at packing.
 *
 * @param sampleRateHz Session sample rate. Coefficients depend on this.
 * @param preset The crossfeed choice: a named preset, or [CrossfeedPreset.CUSTOM].
 * @param custom The listener's voicing, run only when [preset] is [CrossfeedPreset.CUSTOM].
 * @param channelCount Channel count. Crossfeed requires stereo (2). Mono input is passed through.
 */
class CrossfeedProcessor(
    val sampleRateHz: Int,
    val preset: CrossfeedPreset,
    custom: CrossfeedVoicing,
    private val channelCount: Int = 2,
) {

    /** The voicing this processor runs: the preset's own, or [custom] under [CrossfeedPreset.CUSTOM]. */
    val voicing: CrossfeedVoicing = preset.voicing ?: custom
    private val a0Lo: Double
    private val b1Lo: Double
    private val a0Hi: Double
    private val a1Hi: Double
    private val b1Hi: Double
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

        val xLo = exp(-2.0 * PI * cutHz / rate)
        a0Lo = gainLo * (1.0 - xLo)
        b1Lo = xLo

        val xHi = exp(-2.0 * PI * cutHiHz / rate)
        a0Hi = 1.0 - gainHi * (1.0 - xHi)
        a1Hi = -xHi
        b1Hi = xHi

        outputGain = 1.0 / (1.0 - gainHi + gainLo)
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
