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

// MIRROR: copied from engine/dsp/AuditoryCompProcessor.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Heretical copy of engine/dsp/AuditoryCompProcessor.kt — DSP logic byte-faithful. See the
 * origin for architecture rationale. Heretical deltas: no bit-perfect path; no engine hot-swap /
 * transport-cycle integration.
 *
 * Auditory compensation processor — level-aware loudness compensation via
 * two shelving biquad filters (low shelf + high shelf).
 *
 * Pure Kotlin, no native code. Processes in-place on the producer thread.
 * Immutable after construction — reference level changes are handled via hot-swap.
 *
 * @param sampleRateHz Session sample rate. Coefficients depend on this.
 * @param referenceLevelDb The user's reference listening level in dB SPL.
 * @param channelCount Channel count. Shelving filters are valid for any channel count.
 */
class AuditoryCompProcessor(
    val sampleRateHz: Int,
    val referenceLevelDb: Float,
    private val channelCount: Int = 2,
) {
    private val lowShelfGainDb = (FLAT_REFERENCE_DB - referenceLevelDb).coerceAtLeast(0f) * LOW_SHELF_GAIN_SCALE
    private val highShelfGainDb = (FLAT_REFERENCE_DB - referenceLevelDb).coerceAtLeast(0f) * HIGH_SHELF_GAIN_SCALE

    private val isFlat = referenceLevelDb >= FLAT_REFERENCE_DB

    private val lsB0: Double
    private val lsB1: Double
    private val lsB2: Double
    private val lsA1: Double
    private val lsA2: Double

    private val hsB0: Double
    private val hsB1: Double
    private val hsB2: Double
    private val hsA1: Double
    private val hsA2: Double

    init {
        val lsW0 = 2.0 * PI * LOW_SHELF_FREQ_HZ / sampleRateHz.toDouble()
        val lsA = 10.0.pow(lowShelfGainDb.toDouble() / 40.0)
        val lsAlpha = sin(lsW0) / (2.0 * SHELF_Q)
        val lsCosW0 = cos(lsW0)
        val lsSqrtA = sqrt(lsA)

        val lsA0 = (lsA + 1.0) + (lsA - 1.0) * lsCosW0 + 2.0 * lsSqrtA * lsAlpha
        lsB0 = (lsA * ((lsA + 1.0) - (lsA - 1.0) * lsCosW0 + 2.0 * lsSqrtA * lsAlpha)) / lsA0
        lsB1 = (2.0 * lsA * ((lsA - 1.0) - (lsA + 1.0) * lsCosW0)) / lsA0
        lsB2 = (lsA * ((lsA + 1.0) - (lsA - 1.0) * lsCosW0 - 2.0 * lsSqrtA * lsAlpha)) / lsA0
        lsA1 = (-2.0 * ((lsA - 1.0) + (lsA + 1.0) * lsCosW0)) / lsA0
        lsA2 = ((lsA + 1.0) + (lsA - 1.0) * lsCosW0 - 2.0 * lsSqrtA * lsAlpha) / lsA0

        val hsW0 = 2.0 * PI * HIGH_SHELF_FREQ_HZ / sampleRateHz.toDouble()
        val hsA = 10.0.pow(highShelfGainDb.toDouble() / 40.0)
        val hsAlpha = sin(hsW0) / (2.0 * SHELF_Q)
        val hsCosW0 = cos(hsW0)
        val hsSqrtA = sqrt(hsA)

        val hsA0 = (hsA + 1.0) - (hsA - 1.0) * hsCosW0 + 2.0 * hsSqrtA * hsAlpha
        hsB0 = (hsA * ((hsA + 1.0) + (hsA - 1.0) * hsCosW0 + 2.0 * hsSqrtA * hsAlpha)) / hsA0
        hsB1 = (-2.0 * hsA * ((hsA - 1.0) + (hsA + 1.0) * hsCosW0)) / hsA0
        hsB2 = (hsA * ((hsA + 1.0) + (hsA - 1.0) * hsCosW0 - 2.0 * hsSqrtA * hsAlpha)) / hsA0
        hsA1 = (2.0 * ((hsA - 1.0) - (hsA + 1.0) * hsCosW0)) / hsA0
        hsA2 = ((hsA + 1.0) - (hsA - 1.0) * hsCosW0 - 2.0 * hsSqrtA * hsAlpha) / hsA0
    }

    private val lsZ1 = DoubleArray(channelCount)
    private val lsZ2 = DoubleArray(channelCount)
    private val hsZ1 = DoubleArray(channelCount)
    private val hsZ2 = DoubleArray(channelCount)

    /**
     * Process interleaved float samples in-place.
     */
    fun process(buffer: FloatArray, sampleCount: Int) {
        if (isFlat) return
        if (sampleCount < channelCount) return

        val frames = sampleCount / channelCount
        var idx = 0

        for (f in 0 until frames) {
            for (ch in 0 until channelCount) {
                var x = buffer[idx].toDouble()

                var y = lsB0 * x + lsZ1[ch]
                lsZ1[ch] = lsB1 * x - lsA1 * y + lsZ2[ch]
                lsZ2[ch] = lsB2 * x - lsA2 * y

                x = y

                y = hsB0 * x + hsZ1[ch]
                hsZ1[ch] = hsB1 * x - hsA1 * y + hsZ2[ch]
                hsZ2[ch] = hsB2 * x - hsA2 * y

                buffer[idx] = y.toFloat()
                idx++
            }
        }
    }

    /**
     * Zeros all filter state. Called on seek / track change.
     */
    fun resetState() {
        lsZ1.fill(0.0)
        lsZ2.fill(0.0)
        hsZ1.fill(0.0)
        hsZ2.fill(0.0)
    }

    fun destroy() { /* no native resources */ }

    companion object {
        const val FLAT_REFERENCE_DB = 80f
        const val LOW_SHELF_FREQ_HZ = 120.0
        const val HIGH_SHELF_FREQ_HZ = 8000.0
        const val SHELF_Q = 0.707
        const val LOW_SHELF_GAIN_SCALE = 0.22f
        const val HIGH_SHELF_GAIN_SCALE = 0.12f
    }
}
