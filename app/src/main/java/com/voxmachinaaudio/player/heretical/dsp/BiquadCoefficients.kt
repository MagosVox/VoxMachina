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

// MIRROR: copied from engine/dsp/BiquadCoefficients.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Heretical copy of engine/dsp/BiquadCoefficients.kt — DSP logic byte-faithful. See the origin
 * for architecture rationale.
 *
 * Biquad filter coefficients. Normalized form (a0 = 1).
 *
 * Direct Form II Transposed difference equation:
 *   y[n] = b0*x[n] + w1
 *   w1   = b1*x[n] - a1*y[n] + w2
 *   w2   = b2*x[n] - a2*y[n]
 *
 * Coefficients computed from the Audio EQ Cookbook (Robert Bristow-Johnson).
 * Pure math, no state, no Android dependencies. JVM-testable.
 */
data class BiquadCoefficients(
    val b0: Float,
    val b1: Float,
    val b2: Float,
    val a1: Float,
    val a2: Float,
) {
    companion object {
        /** Unity (pass-through) coefficients. No filtering applied. */
        val UNITY = BiquadCoefficients(b0 = 1f, b1 = 0f, b2 = 0f, a1 = 0f, a2 = 0f)

        /**
         * Compute biquad coefficients for a given band configuration and sample rate.
         *
         * @param band The band parameters (frequency, gain, Q, type).
         * @param sampleRateHz The processing sample rate.
         * @return Normalized coefficients (a0 divided out).
         */
        fun compute(band: BiquadBand, sampleRateHz: Int): BiquadCoefficients {
            if (!band.enabled || (band.gainDb == 0f && band.type == FilterType.PEAK)) {
                return UNITY
            }

            val fs = sampleRateHz.toDouble()
            val f0 = band.frequency.toDouble().coerceIn(1.0, fs / 2.0 - 1.0)
            val gainDb = band.gainDb.toDouble()
            val q = band.q.toDouble().coerceAtLeast(0.01)

            val w0 = 2.0 * PI * f0 / fs
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / (2.0 * q)

            val a = 10.0.pow(gainDb / 40.0)

            val b0: Double
            val b1: Double
            val b2: Double
            val a0: Double
            val a1: Double
            val a2: Double

            when (band.type) {
                FilterType.PEAK -> {
                    b0 = 1.0 + alpha * a
                    b1 = -2.0 * cosW0
                    b2 = 1.0 - alpha * a
                    a0 = 1.0 + alpha / a
                    a1 = -2.0 * cosW0
                    a2 = 1.0 - alpha / a
                }

                FilterType.LOW_SHELF -> {
                    val sqrtA = sqrt(a)
                    val twoSqrtAAlpha = 2.0 * sqrtA * alpha
                    b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
                    b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
                    b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
                    a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
                    a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
                    a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha
                }

                FilterType.HIGH_SHELF -> {
                    val sqrtA = sqrt(a)
                    val twoSqrtAAlpha = 2.0 * sqrtA * alpha
                    b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)
                    b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
                    b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)
                    a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
                    a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
                    a2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha
                }

                FilterType.HIGH_PASS -> {
                    b0 = (1.0 + cosW0) / 2.0
                    b1 = -(1.0 + cosW0)
                    b2 = (1.0 + cosW0) / 2.0
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW0
                    a2 = 1.0 - alpha
                }

                FilterType.LOW_PASS -> {
                    b0 = (1.0 - cosW0) / 2.0
                    b1 = 1.0 - cosW0
                    b2 = (1.0 - cosW0) / 2.0
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW0
                    a2 = 1.0 - alpha
                }
            }

            val invA0 = 1.0 / a0
            return BiquadCoefficients(
                b0 = (b0 * invA0).toFloat(),
                b1 = (b1 * invA0).toFloat(),
                b2 = (b2 * invA0).toFloat(),
                a1 = (a1 * invA0).toFloat(),
                a2 = (a2 * invA0).toFloat(),
            )
        }
    }
}
