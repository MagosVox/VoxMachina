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
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Auditory compensation processor — level-aware loudness compensation via
 * two shelving biquad filters (low shelf + high shelf).
 *
 * At lower listening levels, human hearing is less sensitive to bass and
 * treble (ISO 226 equal-loudness contours). The processor boosts bass and
 * treble proportionally to how far below 80 dB SPL the user's reference
 * listening level is. At 80 dB SPL and above, perception is approximately
 * flat and no compensation is applied (early return in [process]).
 *
 * Pure Kotlin, no native code. Shelving biquads are trivial at this filter
 * order and do not benefit from NEON/SIMD. Processes in-place on the producer
 * thread. Immutable after construction — reference level changes are handled
 * via hot-swap (destroy old, create new) at the engine level, matching the
 * Crossfeed and Convolver pattern.
 *
 * @param sampleRateHz Session sample rate. Coefficients depend on this.
 * @param referenceLevelDb The user's reference listening level in dB SPL.
 *   At 80+, the processor is a no-op. Below 80, shelving gains increase.
 * @param channelCount Channel count. Shelving filters are valid for any
 *   channel count; mono and stereo both process correctly.
 */
class AuditoryCompProcessor(
    val sampleRateHz: Int,
    val referenceLevelDb: Float,
    private val channelCount: Int = 2,
) {

    // At 80 dB SPL, perception is approximately flat — no compensation needed.
    // Below 80, bass and treble sensitivity drops — compensate by boosting.
    private val lowShelfGainDb = (FLAT_REFERENCE_DB - referenceLevelDb).coerceAtLeast(0f) * LOW_SHELF_GAIN_SCALE
    private val highShelfGainDb = (FLAT_REFERENCE_DB - referenceLevelDb).coerceAtLeast(0f) * HIGH_SHELF_GAIN_SCALE

    /** True when reference level >= [FLAT_REFERENCE_DB] — processor is flat, early return. */
    private val isFlat = referenceLevelDb >= FLAT_REFERENCE_DB

    // Biquad coefficients (Audio EQ Cookbook shelving filters).

    // Low shelf: f0 = 120 Hz, Q = 0.707
    private val lsB0: Double
    private val lsB1: Double
    private val lsB2: Double
    private val lsA1: Double
    private val lsA2: Double

    // High shelf: f0 = 8000 Hz, Q = 0.707
    private val hsB0: Double
    private val hsB1: Double
    private val hsB2: Double
    private val hsA1: Double
    private val hsA2: Double

    init {
        // Low shelf coefficients
        val lsW0 = 2.0 * PI * LOW_SHELF_FREQ_HZ / sampleRateHz.toDouble()
        val lsA = 10.0.pow(lowShelfGainDb.toDouble() / 40.0) // /40 for shelving
        val lsAlpha = sin(lsW0) / (2.0 * SHELF_Q)
        val lsCosW0 = cos(lsW0)
        val lsSqrtA = sqrt(lsA)

        val lsA0 = (lsA + 1.0) + (lsA - 1.0) * lsCosW0 + 2.0 * lsSqrtA * lsAlpha
        lsB0 = (lsA * ((lsA + 1.0) - (lsA - 1.0) * lsCosW0 + 2.0 * lsSqrtA * lsAlpha)) / lsA0
        lsB1 = (2.0 * lsA * ((lsA - 1.0) - (lsA + 1.0) * lsCosW0)) / lsA0
        lsB2 = (lsA * ((lsA + 1.0) - (lsA - 1.0) * lsCosW0 - 2.0 * lsSqrtA * lsAlpha)) / lsA0
        lsA1 = (-2.0 * ((lsA - 1.0) + (lsA + 1.0) * lsCosW0)) / lsA0
        lsA2 = ((lsA + 1.0) + (lsA - 1.0) * lsCosW0 - 2.0 * lsSqrtA * lsAlpha) / lsA0

        // High shelf coefficients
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

    // Filter state (mutable, reset between tracks).
    // Two biquad filters × channelCount delay elements each.
    // Direct Form II Transposed: 2 delay elements (z1, z2) per filter per channel.

    // Low shelf state: z1[ch], z2[ch]
    private val lsZ1 = DoubleArray(channelCount)
    private val lsZ2 = DoubleArray(channelCount)

    // High shelf state: z1[ch], z2[ch]
    private val hsZ1 = DoubleArray(channelCount)
    private val hsZ2 = DoubleArray(channelCount)

    /**
     * Process interleaved float samples in-place.
     *
     * @param buffer Interleaved float buffer (L0, R0, L1, R1, ... for stereo).
     *   Modified in-place.
     * @param sampleCount Total number of samples (= frames * channelCount).
     */
    fun process(buffer: FloatArray, sampleCount: Int) {
        // At 80+ dB SPL, gains are 0 — processor is flat, no work needed.
        if (isFlat) return
        if (sampleCount < channelCount) return

        val frames = sampleCount / channelCount
        var idx = 0

        for (f in 0 until frames) {
            for (ch in 0 until channelCount) {
                var x = buffer[idx].toDouble()

                // Low shelf (Direct Form II Transposed)
                var y = lsB0 * x + lsZ1[ch]
                lsZ1[ch] = lsB1 * x - lsA1 * y + lsZ2[ch]
                lsZ2[ch] = lsB2 * x - lsA2 * y

                // Feed low shelf output into high shelf
                x = y

                // High shelf (Direct Form II Transposed)
                y = hsB0 * x + hsZ1[ch]
                hsZ1[ch] = hsB1 * x - hsA1 * y + hsZ2[ch]
                hsZ2[ch] = hsB2 * x - hsA2 * y

                buffer[idx] = y.toFloat()
                idx++
            }
        }
    }

    /**
     * Zeros all filter state. Called on seek / track change to prevent
     * stale filter tails from bleeding into the new audio.
     */
    fun resetState() {
        lsZ1.fill(0.0)
        lsZ2.fill(0.0)
        hsZ1.fill(0.0)
        hsZ2.fill(0.0)
    }

    /**
     * No-op for the Kotlin-only processor (no native resources to free).
     * Kept for pattern consistency with [ConvolverProcessor.destroy].
     */
    fun destroy() { /* no native resources */ }

    companion object {
        /** Reference phon level at which perception is approximately flat. */
        const val FLAT_REFERENCE_DB = 80f

        /** Low shelf corner frequency (Hz) — bass sensitivity compensation. */
        const val LOW_SHELF_FREQ_HZ = 120.0

        /** High shelf corner frequency (Hz) — treble sensitivity compensation. */
        const val HIGH_SHELF_FREQ_HZ = 8000.0

        /** Shelving filter Q (Butterworth, gentle slope). */
        const val SHELF_Q = 0.707

        /**
         * dB boost per dB below [FLAT_REFERENCE_DB] for the low shelf.
         * Empirical approximation of ISO 226:2003 bass sensitivity curve.
         */
        const val LOW_SHELF_GAIN_SCALE = 0.22f

        /**
         * dB boost per dB below [FLAT_REFERENCE_DB] for the high shelf.
         * Empirical approximation of ISO 226:2003 treble sensitivity curve.
         */
        const val HIGH_SHELF_GAIN_SCALE = 0.12f
    }
}
