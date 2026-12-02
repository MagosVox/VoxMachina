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

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Truthful Cadence Gate 3 — regression evidence for the campaign symptom.
 *
 * ## Purpose
 *
 * This test proves that wrong-rate construction produces measurably wrong spectral
 * output. It is pure JVM-level evidence that locks in the *consequence* of the bug —
 * ensuring that if the construction-site fix in [SessionCreationDispatcher] or
 * [DspChainManager] is ever silently weakened, the resulting spectral deviation will
 * be detectable at the unit-test level.
 *
 * This test does NOT call any production session-build seam. It operates entirely
 * on [EqProcessor] directly. The falsifying witness for the production wiring seam
 * is [SessionCreationDispatcherEqRateTest].
 *
 * ## Mechanism
 *
 * In the JVM test environment, [EqProcessor] falls back to a pure Kotlin biquad
 * cascade (native library unavailable). The Kotlin fallback calls
 * [BiquadCoefficients.compute] with the processor's `sampleRateHz`, which bakes the
 * normalized frequency `ω = 2π·f / sampleRateHz` into the biquad coefficients.
 *
 * If a processor is constructed with rate X but receives audio produced at rate Y
 * (the post-resampler reality), the biquad's peak frequency — computed for rate X —
 * is displaced relative to the audio's actual frequency axis. Specifically, a peak
 * centred at frequency `f_target` when computed against rate X will actually peak at:
 *
 *     f_actual = f_target × (Y / X)
 *
 * For the DSD128 / rate-limited DAC scenario (X = 705,600 Hz, Y = 352,800 Hz,
 * ratio = 2.0), a 1 kHz peak computed at X appears at 500 Hz when the audio runs at Y.
 * The result is the wrong tonal shape — exactly the "wrong tonal balance" described in
 * the campaign §"Why static, and why now" (parametric tolerance) and the broadband static
 * on graphic-mode FIR (no such tolerance for FIR).
 *
 * ## Test design
 *
 * Two [EqProcessor] instances are constructed:
 *   - `correctProcessor`: built at rate Y (the true audio rate, matching post-resampler
 *     reality). Its biquad notch/cut is centred at f_target in the audio frame.
 *   - `wrongProcessor`: built at rate X (the pre-resampler source rate, the pre-fix
 *     construction). Its biquad notch is centred at f_target × (Y/X) — displaced.
 *
 * Both process the same sine tone at `f_target`. **A cut band (negative gainDb) is used
 * rather than a boost band.** This is critical for isolation: the Kotlin biquad fallback
 * applies `autoAttenuationDb = -max(positiveGain, 0f)` as a global pre-gain scaling. With
 * a boost band (+6 dB), both processors apply identical -6 dB pre-gain, which dominates
 * the RMS comparison and masks the spectral shape difference. A cut band has zero
 * auto-attenuation (`peakGainDb() = 0f` for cut-only configurations), so only the actual
 * biquad shape determines the output level.
 *
 * With a -6 dB notch at f_target:
 *   - `correctProcessor` (built at AUDIO_RATE_HZ): notch lands exactly at f_target in the
 *     audio, strongly attenuating the test sine.
 *   - `wrongProcessor` (built at WRONG_RATE_HZ): notch lands at f_target × (AUDIO/WRONG) =
 *     250 Hz in the audio frame when WRONG = 4 × AUDIO, so the 1 kHz test sine passes
 *     through mostly unattenuated.
 *
 * The RMS divergence between the two outputs is measurable and robust.
 *
 * ## Smoothing and two-phase processing
 *
 * The Kotlin biquad fallback applies coefficient smoothing on the first `process()` call
 * after `configure()`. The smoothing interpolates from `UNITY` (initial state) to the
 * target coefficients over one block length, with interpolation factor `t = 0` at the
 * block start. This means the FIRST `process()` call processes the ENTIRE block at
 * near-UNITY coefficients — the notch is not fully applied until `fallbackCurrentCoeffs`
 * is updated at the end of the settle call.
 *
 * The tests therefore use TWO `process()` calls:
 *   1. **Settle call** — processes `FRAMES_SETTLE` frames; updates `fallbackCurrentCoeffs`
 *      to the target coefficients at the end of the block. Output is discarded.
 *   2. **Measure call** — processes `FRAMES_MEASURE` frames with settled (fully-active)
 *      coefficients; this is the buffer compared for RMS divergence.
 *
 * This pattern mirrors [EqProcessorTest.`resetState clears filter memory`].
 *
 * ## Rate constants
 *
 * - `AUDIO_RATE_HZ` = 48,000 Hz — a standard PCM rate, easily synthesisable in JVM tests.
 *   The JVM test cannot exercise 352,800 Hz synthesis directly (no FFT libraries pulled in),
 *   but the rate-mismatch mechanism is rate-agnostic: any X ≠ Y pair demonstrates the
 *   displacement. 48,000 Hz with a 4× wrong rate (192,000 Hz) is clean and representative.
 * - `WRONG_RATE_HZ` = 192,000 Hz — the "wrong" rate that would be passed by the pre-fix
 *   code at this audio rate. Ratio = 4.0, so the 1 kHz notch is displaced to 250 Hz.
 *
 * The DSD128 falsifying scenario (SOURCE_RATE = 705,600, SPEC_RATE = 352,800, ratio = 2.0)
 * is documented in [SessionCreationDispatcherEqRateTest]. The 4× ratio used here produces
 * a larger displacement, making the RMS divergence larger and the test threshold more
 * robust against measurement noise in the transient onset.
 *
 * ## TA1 / TA2 / TA3 (per Doctrine/test_attestation_charter.md)
 *
 * - **TA1:** An [EqProcessor] constructed at a rate that does not match the audio's actual
 *   sample rate produces measurably different spectral output than one constructed at the
 *   correct rate. The difference is quantified as RMS energy divergence beyond a threshold.
 * - **TA2:** Users hear clean, correctly-toned output — no broadband static, no displaced
 *   frequency peaks — because the construction-site fix in the Truthful Cadence campaign
 *   ensures processors receive the spec rate. If the fix is weakened, the symptom documented
 *   by this test (wrong spectral shape) returns.
 * - **TA3:** Post-resampler processor rate-domain identity is preserved: the rate baked
 *   into processor coefficients matches the rate the audio runs at. This test falsifies
 *   any construction that violates that identity.
 */
class MismatchedRateProcessorBehaviorTest {

    companion object {
        /** True audio rate — the post-resampler (spec) rate the audio actually runs at. */
        private const val AUDIO_RATE_HZ = 48_000

        /**
         * Wrong construction rate — simulates passing sourceSampleRateHz (pre-resampler
         * source domain) to the processor constructor instead of ctx.spec.sampleRateHz.
         * Ratio of WRONG_RATE_HZ / AUDIO_RATE_HZ = 4.0 → 1 kHz peak displaced to 250 Hz.
         */
        private const val WRONG_RATE_HZ = 192_000

        /** Target frequency for the EQ peak band. */
        private const val PEAK_FREQ_HZ = 1_000f

        /**
         * Notch (cut) gain applied at the target frequency. A negative gain is used to
         * avoid the auto-attenuation pre-gain (`-peakGainDb` for boost bands) which would
         * apply identical scaling to both processors and mask the spectral shape difference.
         * Cut-only bands have zero auto-attenuation — only the biquad shape matters.
         */
        private const val NOTCH_GAIN_DB = -6f

        /**
         * Frames for the settle call — absorbs the smoothing phase (coefficients
         * interpolated from UNITY to target over this block). Output is discarded.
         * Must be large enough that the smoothing completes in one block.
         */
        private const val FRAMES_SETTLE = 2_400 // 50 ms at 48 kHz
        /**
         * Frames for the measurement call — biquad is fully settled; these samples
         * reflect the actual spectral shape of the processor.
         */
        private const val FRAMES_MEASURE = 2_400 // 50 ms at 48 kHz
        private const val CHANNELS = 2

        /**
         * Minimum RMS divergence in dB required between wrong-rate and correct-rate
         * processor outputs. A 4× rate displacement moves the 1 kHz notch to 250 Hz;
         * the `correctProcessor` (notch at 1 kHz) strongly attenuates the 1 kHz sine
         * while `wrongProcessor` (notch at 250 Hz) lets 1 kHz pass mostly through.
         * A -6 dB notch at Q=1.41 produces roughly -6 dB at centre frequency; the
         * divergence between the two outputs at 1 kHz is therefore close to 6 dB.
         * We conservatively assert 3.0 dB to remain robust against biquad transient
         * onset and Kotlin floating-point rounding in the cascade.
         */
        private const val MIN_DIVERGENCE_DB = 3.0

        private fun rmsDb(buffer: FloatArray, startSample: Int, endSample: Int): Double {
            var sumSq = 0.0
            val count = endSample - startSample
            for (i in startSample until endSample) {
                val s = buffer[i].toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / count)
            return if (rms < 1e-30) -300.0 else 20.0 * log10(rms)
        }

        private fun generateSine(frequencyHz: Float, totalFrames: Int): FloatArray {
            val buffer = FloatArray(totalFrames * CHANNELS)
            for (frame in 0 until totalFrames) {
                val sample = 0.5f * sin(2.0 * PI * frequencyHz * frame / AUDIO_RATE_HZ).toFloat()
                buffer[frame * CHANNELS] = sample
                buffer[frame * CHANNELS + 1] = sample
            }
            return buffer
        }

        /**
         * A narrow notch (cut) band at [PEAK_FREQ_HZ]. Cut bands have zero auto-attenuation,
         * isolating the biquad shape from the pre-gain mechanism and making the RMS
         * comparison a pure spectral-shape measurement.
         */
        private fun buildNotchBands(): List<BiquadBand> = listOf(
            BiquadBand(
                frequency = PEAK_FREQ_HZ,
                gainDb = NOTCH_GAIN_DB,
                q = 1.41f,
                type = FilterType.PEAK,
            ),
        )
    }

    /**
     * Core regression witness: wrong-rate construction displaces the EQ notch frequency,
     * producing measurably different energy at the target frequency.
     *
     * The `correctProcessor` (built at AUDIO_RATE_HZ = 48,000 Hz) places a -6 dB notch
     * at 1 kHz in the audio frame, strongly attenuating the 1 kHz test sine.
     *
     * The `wrongProcessor` (built at WRONG_RATE_HZ = 192,000 Hz) computes biquad
     * coefficients for a 1 kHz notch as if 1 kHz were the target normalized frequency at
     * 192,000 Hz. When audio runs at 48,000 Hz, that normalized frequency corresponds to
     * 250 Hz — the notch is displaced by 4×. The 1 kHz sine passes through mostly
     * unattenuated while 250 Hz would be notched instead.
     *
     * Both processors use cut-only (negative gain) bands: no auto-attenuation pre-gain
     * applies (`peakGainDb() = 0f` for cut-only), so the RMS comparison is a pure
     * measurement of biquad shape without pre-gain masking.
     *
     * The RMS divergence between the two outputs proves the construction-site mismatch
     * produces quantifiably wrong spectral output — the pre-fix symptom in miniature.
     *
     * Two-phase processing: settle call first (coefficients are interpolated from UNITY),
     * then measure call (coefficients fully settled to target). See class kdoc §"Smoothing".
     */
    @Test
    fun `wrong-rate construction displaces EQ notch and produces measurably different output`() {
        val bands = buildNotchBands()

        // ---- Correct processor (post-Truthful-Cadence construction) ----
        // Built at the audio's actual rate: notch lands at PEAK_FREQ_HZ in the audio.
        val correctProcessor = EqProcessor(sampleRateHz = AUDIO_RATE_HZ)
        correctProcessor.configure(bands, userHeadroomDb = 0f)

        // Phase 1: settle — coefficients interpolate from UNITY to notch over this block.
        val correctSettle = generateSine(PEAK_FREQ_HZ, FRAMES_SETTLE)
        correctProcessor.process(correctSettle, correctSettle.size)

        // Phase 2: measure — settled notch coefficients fully applied.
        val correctMeasure = generateSine(PEAK_FREQ_HZ, FRAMES_MEASURE)
        correctProcessor.process(correctMeasure, correctMeasure.size)

        // ---- Wrong processor (pre-Truthful-Cadence construction) ----
        // Built at source-domain rate: notch is displaced to 250 Hz in the audio frame.
        val wrongProcessor = EqProcessor(sampleRateHz = WRONG_RATE_HZ)
        wrongProcessor.configure(bands, userHeadroomDb = 0f)

        val wrongSettle = generateSine(PEAK_FREQ_HZ, FRAMES_SETTLE)
        wrongProcessor.process(wrongSettle, wrongSettle.size)

        val wrongMeasure = generateSine(PEAK_FREQ_HZ, FRAMES_MEASURE)
        wrongProcessor.process(wrongMeasure, wrongMeasure.size)

        // ---- Measure RMS of the settled measurement buffers ----
        val correctRmsDb = rmsDb(correctMeasure, 0, correctMeasure.size)
        val wrongRmsDb = rmsDb(wrongMeasure, 0, wrongMeasure.size)

        // correctRmsDb < wrongRmsDb: correct processor attenuates 1 kHz; wrong one does not.
        val divergenceDb = abs(correctRmsDb - wrongRmsDb)

        assertTrue(
            "Wrong-rate construction MUST produce measurably different spectral output. " +
                "correctProcessor ($AUDIO_RATE_HZ Hz, notch AT 1 kHz) RMS = ${"%.2f".format(correctRmsDb)} dBFS, " +
                "wrongProcessor ($WRONG_RATE_HZ Hz, notch displaced to ${(PEAK_FREQ_HZ * AUDIO_RATE_HZ / WRONG_RATE_HZ).toInt()} Hz) " +
                "RMS = ${"%.2f".format(wrongRmsDb)} dBFS, " +
                "divergence = ${"%.2f".format(divergenceDb)} dB. " +
                "Expected >= $MIN_DIVERGENCE_DB dB. " +
                "If this fails, the construction-site fix may have been silently weakened.",
            divergenceDb >= MIN_DIVERGENCE_DB,
        )

        // Directional assertion: correct processor must produce LOWER energy at 1 kHz
        // (notch applied) while wrong processor passes 1 kHz through (notch displaced).
        assertTrue(
            "Directional assertion: correctProcessor (notch at 1 kHz) must attenuate " +
                "the 1 kHz sine (${"%.2f".format(correctRmsDb)} dBFS) more than wrongProcessor " +
                "(notch displaced to 250 Hz, letting 1 kHz through at ${"%.2f".format(wrongRmsDb)} dBFS).",
            correctRmsDb < wrongRmsDb,
        )
    }

    /**
     * Sanity control: two processors built at the SAME (correct) rate produce
     * identical output for the same input signal. If this fails, the test harness
     * itself is unreliable.
     *
     * Uses the same two-phase settle+measure pattern to ensure both processors
     * are in a fully-settled state before comparison.
     */
    @Test
    fun `same-rate processors produce identical output - sanity control`() {
        val bands = buildNotchBands()

        val processorA = EqProcessor(sampleRateHz = AUDIO_RATE_HZ)
        processorA.configure(bands, userHeadroomDb = 0f)

        val processorB = EqProcessor(sampleRateHz = AUDIO_RATE_HZ)
        processorB.configure(bands, userHeadroomDb = 0f)

        // Phase 1: settle both processors with the same input
        val settleA = generateSine(PEAK_FREQ_HZ, FRAMES_SETTLE)
        val settleB = settleA.copyOf()
        processorA.process(settleA, settleA.size)
        processorB.process(settleB, settleB.size)

        // Phase 2: measure with identical input
        val measureA = generateSine(PEAK_FREQ_HZ, FRAMES_MEASURE)
        val measureB = measureA.copyOf()
        processorA.process(measureA, measureA.size)
        processorB.process(measureB, measureB.size)

        val rmsA = rmsDb(measureA, 0, measureA.size)
        val rmsB = rmsDb(measureB, 0, measureB.size)

        val divergenceDb = abs(rmsA - rmsB)

        assertTrue(
            "Sanity control failed: two processors at identical rate ($AUDIO_RATE_HZ Hz) " +
                "must produce identical output. Divergence = ${"%.4f".format(divergenceDb)} dB. " +
                "Non-zero divergence indicates a test-harness bug.",
            divergenceDb < 0.001,
        )
    }

    /**
     * Boundary assertion: the correct-rate processor actually attenuates at the target
     * frequency after settling (confirms the notch band is non-trivial and the test
     * exercises real EQ processing rather than a degenerate flat pass-through).
     *
     * A -6 dB notch at 1 kHz must produce lower RMS than a flat (0 dB) configuration
     * when processing a 1 kHz sine tone in the settled (post-smoothing) state.
     */
    @Test
    fun `correct-rate processor applies notch attenuation at target frequency`() {
        // Reference: flat configuration (zero gain, userHeadroomDb=0 → no pre-gain)
        val flatProcessor = EqProcessor(sampleRateHz = AUDIO_RATE_HZ)
        flatProcessor.configure(
            listOf(BiquadBand(PEAK_FREQ_HZ, 0f, 1.41f, FilterType.PEAK)),
            userHeadroomDb = 0f,
        )
        // Phase 1: settle (flat → still flat, so settling is trivial but consistent)
        val flatSettle = generateSine(PEAK_FREQ_HZ, FRAMES_SETTLE)
        flatProcessor.process(flatSettle, flatSettle.size)
        // Phase 2: measure
        val flatMeasure = generateSine(PEAK_FREQ_HZ, FRAMES_MEASURE)
        flatProcessor.process(flatMeasure, flatMeasure.size)

        // Active: -6 dB notch at PEAK_FREQ_HZ
        val notchProcessor = EqProcessor(sampleRateHz = AUDIO_RATE_HZ)
        notchProcessor.configure(buildNotchBands(), userHeadroomDb = 0f)
        // Phase 1: settle — interpolates from UNITY to notch coefficients
        val notchSettle = generateSine(PEAK_FREQ_HZ, FRAMES_SETTLE)
        notchProcessor.process(notchSettle, notchSettle.size)
        // Phase 2: measure with fully settled notch coefficients
        val notchMeasure = generateSine(PEAK_FREQ_HZ, FRAMES_MEASURE)
        notchProcessor.process(notchMeasure, notchMeasure.size)

        val flatRmsDb = rmsDb(flatMeasure, 0, flatMeasure.size)
        val notchRmsDb = rmsDb(notchMeasure, 0, notchMeasure.size)

        assertTrue(
            "Notch EQ with ${NOTCH_GAIN_DB} dB cut at ${PEAK_FREQ_HZ.toInt()} Hz must " +
                "attenuate the ${PEAK_FREQ_HZ.toInt()} Hz sine (produce lower RMS than flat). " +
                "flat=${"%.2f".format(flatRmsDb)} dBFS, notch=${"%.2f".format(notchRmsDb)} dBFS. " +
                "If notch RMS >= flat RMS, the cut band is not attenuating after settling — " +
                "test harness problem.",
            notchRmsDb < flatRmsDb,
        )
    }
}
