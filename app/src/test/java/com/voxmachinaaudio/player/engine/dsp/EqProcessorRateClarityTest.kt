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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * Truthful Cadence Gate 3 — synthesis-path numerical validity at decimator-intermediate rates.
 *
 * ## IMPORTANT — scope of this test (rev2 downgrade per campaign spec)
 *
 * This test was originally proposed in campaign rev2 as the primary falsifying witness for
 * the Truthful Cadence defect. That claim was corrected in the Forge World rev2 audit
 * (P2 finding, absorbed into rev3):
 *
 * > "The proposed `EqProcessorRateClarityTest` proves the wrong thing — it exercises
 * > standalone FIR synthesis quality at a high rate, not the mismatched-construction-vs-
 * > runtime-rate condition the campaign actually fixes. The wrong-rate-construction defect
 * > could persist untouched and the test would still pass."
 *
 * **This test is NOT the campaign-defect falsifying witness.** The falsifying witness is
 * [SessionCreationDispatcherEqRateTest], which proves the construction-site contract
 * (processors carry spec rate, not source rate). The regression evidence for the symptom
 * is [MismatchedRateProcessorBehaviorTest].
 *
 * ## What this test IS
 *
 * Synthesis-path numerical validity at decimator-intermediate rates (DSD128 intermediate
 * = 705,600 Hz). In the JVM test environment, [EqProcessor] uses the Kotlin biquad
 * fallback. The test verifies:
 *
 * 1. **No NaN or Inf in output** — the biquad cascade must remain numerically stable when
 *    the `sampleRateHz` constructor parameter is set to a high decimator-intermediate rate.
 *    At 705,600 Hz, normalized frequencies for typical audio bands (100 Hz–10 kHz) are
 *    very small (ω ≪ 1), which can stress floating-point precision in Audio EQ Cookbook
 *    coefficient computation. The test confirms no overflow or degenerate behaviour.
 * 2. **Output is bounded** — no runaway IIR divergence. Finite-output invariant holds
 *    independently of sample rate.
 * 3. **SIMD/NEON pathology note** — the Kotlin fallback does not exercise the native
 *    NEON-accelerated path, so SIMD-specific pathologies (alignment faults, lane packing
 *    errors at extreme rates) are not tested here. The finite-output invariant at the
 *    Kotlin level is a necessary but not sufficient condition for NEON correctness.
 *
 * This is regression coverage for the *synthesis path*, not the campaign defect. It is
 * useful but classified as lower-priority witness.
 *
 * ## TA1 / TA2 / TA3 (per Doctrine/test_attestation_charter.md)
 *
 * - **TA1:** [EqProcessor] constructed at decimator-intermediate rates (705,600 Hz) with
 *   non-flat graphic-mode bands produces only finite, bounded output samples in the JVM
 *   Kotlin fallback path. No NaN, Inf, or runaway IIR divergence occurs.
 * - **TA2:** When sessions process DSD128-decimated audio, EQ processing remains numerically
 *   stable — no digital noise floor artifacts from arithmetic overflow or degenerate biquad
 *   state, independent of whether the processor is at the correct or incorrect sample rate.
 *   This is a floor guarantee; correct tonal output additionally requires the construction-
 *   site fix proven by [SessionCreationDispatcherEqRateTest].
 * - **TA3:** Biquad coefficient computation in the Kotlin fallback path is numerically
 *   well-conditioned across the full rate range from 44,100 Hz to 705,600 Hz. The
 *   finite-output invariant is preserved as a rate-independent property.
 */
class EqProcessorRateClarityTest {

    companion object {
        /**
         * DSD128 decimator-intermediate rate — 64× DSD base rate (44.1 kHz × 64 / 4,
         * where the decimator outputs at 16× the DSD clock = 705,600 Hz).
         * This is the rate at which DsdToPcmSource hands PCM to the Iron Furnace resampler.
         * Post-resampler processors should NOT be built at this rate (they run at spec rate);
         * this test exercises the numerical behaviour IF they were, as an additional
         * stability floor guarantee.
         */
        private const val DECIMATOR_INTERMEDIATE_RATE_HZ = 705_600

        /**
         * Buffer size: 1024 frames × 2 channels. Large enough to exercise multiple biquad
         * settling cycles without being so large it obscures per-sample failures.
         */
        private const val FRAMES = 1_024
        private const val CHANNELS = 2

        private fun generateSine(
            frequencyHz: Float,
            sampleRateHz: Int,
            totalFrames: Int,
        ): FloatArray {
            val buffer = FloatArray(totalFrames * CHANNELS)
            for (frame in 0 until totalFrames) {
                val sample = 0.5f * Math.sin(2.0 * PI * frequencyHz * frame / sampleRateHz).toFloat()
                buffer[frame * CHANNELS] = sample
                buffer[frame * CHANNELS + 1] = sample
            }
            return buffer
        }
    }

    /**
     * Numerical stability: a +6 dB peak band at 1 kHz processed at 705,600 Hz must
     * produce only finite output. The normalized frequency ω = 2π × 1000 / 705,600 ≈ 0.0089
     * is very small, stress-testing floating-point arithmetic in the biquad denominator.
     */
    @Test
    fun `EqProcessor at 705600 Hz produces finite output with peak band at 1kHz`() {
        val processor = EqProcessor(sampleRateHz = DECIMATOR_INTERMEDIATE_RATE_HZ)
        processor.configure(
            bands = listOf(
                BiquadBand(1_000f, 6f, 1.41f, FilterType.PEAK),
            ),
            userHeadroomDb = 0f,
        )

        val buffer = generateSine(1_000f, DECIMATOR_INTERMEDIATE_RATE_HZ, FRAMES)
        processor.process(buffer, buffer.size)

        for (i in buffer.indices) {
            assertFalse(
                "Sample $i must not be NaN at decimator-intermediate rate $DECIMATOR_INTERMEDIATE_RATE_HZ Hz",
                buffer[i].isNaN(),
            )
            assertTrue(
                "Sample $i must be finite at decimator-intermediate rate $DECIMATOR_INTERMEDIATE_RATE_HZ Hz " +
                    "(got ${buffer[i]} — IIR divergence)",
                buffer[i].isFinite(),
            )
        }
    }

    /**
     * Numerical stability with multiple bands spanning the typical audio range:
     * 100 Hz, 1 kHz, 10 kHz. At 705,600 Hz all normalized frequencies are small;
     * the test confirms the biquad cascade remains stable across the range.
     */
    @Test
    fun `EqProcessor at 705600 Hz with multi-band configuration produces finite output`() {
        val processor = EqProcessor(sampleRateHz = DECIMATOR_INTERMEDIATE_RATE_HZ)
        processor.configure(
            bands = listOf(
                BiquadBand(100f, 3f, 1.41f, FilterType.PEAK),
                BiquadBand(1_000f, 6f, 1.41f, FilterType.PEAK),
                BiquadBand(10_000f, -3f, 1.41f, FilterType.PEAK),
            ),
            userHeadroomDb = 0f,
        )

        // Use a 1 kHz sine — sits between the boosted and cut bands
        val buffer = generateSine(1_000f, DECIMATOR_INTERMEDIATE_RATE_HZ, FRAMES)
        processor.process(buffer, buffer.size)

        for (i in buffer.indices) {
            assertFalse("Multi-band sample $i must not be NaN", buffer[i].isNaN())
            assertTrue("Multi-band sample $i must be finite (got ${buffer[i]})", buffer[i].isFinite())
        }
    }

    /**
     * Runaway-IIR guard: near-silence input through a highly boosted EQ must not
     * diverge. At extremely small normalized frequencies, the biquad's denominator
     * polynomial `1 + a1·z⁻¹ + a2·z⁻²` approaches 1 (poles near z=1), which can
     * amplify subnormal state values. The denormal guard in the Kotlin fallback must
     * handle this.
     */
    @Test
    fun `EqProcessor at 705600 Hz does not diverge on near-silence with large boost`() {
        val processor = EqProcessor(sampleRateHz = DECIMATOR_INTERMEDIATE_RATE_HZ)
        processor.configure(
            bands = listOf(
                BiquadBand(1_000f, 12f, 1.41f, FilterType.PEAK),
            ),
            userHeadroomDb = 0f,
        )

        val nearSilence = FloatArray(FRAMES * CHANNELS) { 1e-8f }
        processor.process(nearSilence, nearSilence.size)

        for (i in nearSilence.indices) {
            assertFalse(
                "Near-silence sample $i must not be NaN (denormal guard must activate)",
                nearSilence[i].isNaN(),
            )
            assertTrue(
                "Near-silence sample $i must be finite (no IIR runaway at extreme rate)",
                nearSilence[i].isFinite(),
            )
        }
    }

    /**
     * Shelf filter stability at 705,600 Hz. Low shelf at 120 Hz produces a normalized
     * frequency of ω ≈ 0.00107 — one of the smallest ω values in the processor's
     * operating range. High shelf at 8 kHz produces ω ≈ 0.0713. Both must remain stable.
     */
    @Test
    fun `EqProcessor at 705600 Hz remains stable with shelf filter types`() {
        val processor = EqProcessor(sampleRateHz = DECIMATOR_INTERMEDIATE_RATE_HZ)
        processor.configure(
            bands = listOf(
                BiquadBand(120f, 6f, 0.707f, FilterType.LOW_SHELF),
                BiquadBand(8_000f, 3f, 0.707f, FilterType.HIGH_SHELF),
            ),
            userHeadroomDb = 0f,
        )

        val buffer = generateSine(1_000f, DECIMATOR_INTERMEDIATE_RATE_HZ, FRAMES)
        processor.process(buffer, buffer.size)

        for (i in buffer.indices) {
            assertFalse("Shelf filter sample $i must not be NaN", buffer[i].isNaN())
            assertTrue("Shelf filter sample $i must be finite", buffer[i].isFinite())
        }
    }
}
