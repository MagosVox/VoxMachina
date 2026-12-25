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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.dsp.AuditoryCompProcessor as HereticalAuditoryComp
import com.voxmachinaaudio.player.heretical.dsp.BiquadBand as HereticalBiquadBand
import com.voxmachinaaudio.player.heretical.dsp.BiquadCoefficients as HereticalBiquadCoefficients
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset as HereticalCrossfeedPreset
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedVoicing as HereticalCrossfeedVoicing
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedProcessor as HereticalCrossfeedProcessor
import com.voxmachinaaudio.player.heretical.dsp.FilterType as HereticalFilterType
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import com.voxmachinaaudio.player.heretical.dsd.DsdRate as HereticalDsdRate
import com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor as EngineAuditoryComp
import com.voxmachinaaudio.player.engine.dsp.BiquadBand as EngineBiquadBand
import com.voxmachinaaudio.player.engine.dsp.BiquadCoefficients as EngineBiquadCoefficients
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset as EngineCrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing as EngineCrossfeedVoicing
import com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor as EngineCrossfeedProcessor
import com.voxmachinaaudio.player.engine.dsp.FilterType as EngineFilterType
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.audio.dsd.DsdRate as AudioDsdRate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs

/**
 * Crusade of the Wayward Rite V.5-D5(b) — golden-vector DSP parity.
 *
 * ## What this test guards
 *
 * The heretical pipeline's DSP processors are copies of the engine's per Reading B
 * (campaign §III.D). The `// MIRROR:` KDoc discipline is imperative documentation;
 * it is not enforced at compile time. The DSP-rate bug class (where a divergence
 * between the engine's `selectDsdIntermediateRateHz` and the heretical copy produced
 * wrong intermediate rates for DSD64/128/256/512) is a concrete example of the drift
 * this test guards against.
 *
 * This test converts the `// MIRROR:` discipline into an enforced CI invariant by
 * running identical inputs through the engine DSP helpers and the heretical copies
 * and asserting sample-level or coefficient-level equality.
 *
 * ## Test coverage by processor
 *
 * ### Fully testable pure-JVM:
 *
 * - **DSD intermediate-rate selector** (`HereticalSessionFactory.selectDsdIntermediateRateHz`
 *   vs `RegimeClassifier.selectDsdIntermediateRateHz`): pure Kotlin, directly guards the
 *   exact bug class. Tested for DSD64 / DSD128 / DSD256 / DSD512 / DSD1024 / DSD2048.
 *
 * - **BiquadCoefficients** (`heretical.dsp.BiquadCoefficients.compute` vs
 *   `engine.dsp.BiquadCoefficients.compute`): pure Kotlin. Tested for all 5 filter types
 *   (PEAK, LOW_SHELF, HIGH_SHELF, HIGH_PASS, LOW_PASS) at representative parameters.
 *   Coefficient equality is asserted bit-exact (same Float arithmetic, same algorithm).
 *
 * - **CrossfeedProcessor** (both pure Kotlin): sample-vector parity asserted by running
 *   identical stereo sine frames through engine and heretical instances at all 3 presets
 *   (LOW / MEDIUM / HIGH) and asserting per-sample equality within float epsilon.
 *
 * - **AuditoryCompProcessor** (both pure Kotlin): sample-vector parity asserted by
 *   running identical stereo sine frames through engine and heretical instances at
 *   representative reference levels and asserting per-sample equality within float epsilon.
 *
 * ### Native-backed — honest-skip on CI:
 *
 * - **EqProcessor**: delegates to `NativeEqBridge` for sample processing. The Kotlin
 *   biquad fallback path in the heretical copy is exercised when the native lib is absent,
 *   but the engine's `EqProcessor` class itself does not have a public fallback — coefficient
 *   parity is covered by the [BiquadCoefficients] test above. A native-gated parity test
 *   would require the `.so` and is honest-skipped via [Assume.assumeNoException].
 *   **BiquadCoefficients covers the load-bearing coefficient math.**
 *
 * - **ConvolverProcessor**: fully native-backed with no Kotlin fallback. No pure-JVM
 *   sample-vector test is possible. Honest-skipped. The MIRROR KDoc at both file heads
 *   is the only guard until a device-test is added.
 *
 * ## Honest-skip contract
 *
 * Tests that require the native library use `org.junit.Assume.assumeTrue` (effectively
 * `assumeNoException`): if the native lib is absent on the JVM host (CI), the test is
 * skipped — it neither passes nor fails. It WILL run on device. This matches the pattern
 * described in campaign §V.5-D5(b): "honest-skip where native-gated".
 *
 * ## Float comparison tolerance
 *
 * Sample-vector parity uses a tolerance of [FLOAT_EPSILON] = 1e-6f. Since both the engine
 * and heretical processors use identical arithmetic on identical inputs (same Kotlin code,
 * bit-exact copy), true parity should be bit-exact. The tolerance accommodates any JVM
 * floating-point edge cases without hiding real divergence.
 *
 * Origin: Campaign V.5-D5(b). Companion test: [ForkCompletenessTest] (V.5-D5a).
 */
class DspParityTest {

    companion object {
        /** Tolerance for float sample equality assertions. Parity should be bit-exact; this is a guard. */
        private const val FLOAT_EPSILON = 1e-6f

        private const val SAMPLE_RATE = 48_000
        private const val CHANNEL_COUNT = 2

        /** Generate a simple stereo sine-wave buffer for DSP smoke input. */
        private fun makeSineBuffer(frames: Int, freqHz: Float = 440f, amplitudeLinear: Float = 0.5f): FloatArray {
            val buf = FloatArray(frames * CHANNEL_COUNT)
            for (i in 0 until frames) {
                val sample = (amplitudeLinear * kotlin.math.sin(2.0 * Math.PI * freqHz * i / SAMPLE_RATE)).toFloat()
                buf[i * 2]     = sample          // L
                buf[i * 2 + 1] = sample * 0.9f  // R (slight asymmetry to exercise stereo paths)
            }
            return buf
        }

        /** Assert per-sample equality within [FLOAT_EPSILON]. Reports the first mismatch with context. */
        private fun assertSampleArrayEqual(engineOut: FloatArray, hereticalOut: FloatArray, context: String) {
            assertEquals(
                "$context: engine and heretical outputs have different buffer lengths",
                engineOut.size,
                hereticalOut.size,
            )
            for (i in engineOut.indices) {
                val diff = abs(engineOut[i] - hereticalOut[i])
                if (diff > FLOAT_EPSILON) {
                    throw AssertionError(
                        "$context: sample[$i] mismatch — " +
                            "engine=${engineOut[i]} heretical=${hereticalOut[i]} diff=$diff " +
                            "(tolerance=$FLOAT_EPSILON). " +
                            "The heretical copy has drifted from the engine original. " +
                            "Sync the copy and update the MIRROR KDoc.",
                    )
                }
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // TEST BLOCK 1 — DSD intermediate-rate selector (guards the exact drift-bug class)
    // ══════════════════════════════════════════════════════════════════════════════════════

    /**
     * DSD64 rate selection must agree between engine and heretical.
     *
     * DSD64 bitRateHz = 2_822_400. Expected intermediate: 352_800 Hz (ratio = 8).
     * This is the entry-level DSD rate; any divergence here breaks every DSD64 file
     * under the heretical pipeline.
     */
    @Test
    fun dsdIntermediateRateParity_DSD64() {
        val engineRate = RegimeClassifier.selectDsdIntermediateRateHz(AudioDsdRate.DSD64)
        val hereticalRate = HereticalSessionFactory.selectDsdIntermediateRateHz(HereticalDsdRate.DSD64)
        assertEquals(
            "DSD64 intermediate rate: engine=$engineRate heretical=$hereticalRate — " +
                "HereticalSessionFactory.selectDsdIntermediateRateHz has drifted from RegimeClassifier. " +
                "Sync the MIRROR copy.",
            engineRate,
            hereticalRate,
        )
    }

    /**
     * DSD128 rate selection must agree between engine and heretical.
     *
     * DSD128 bitRateHz = 5_644_800. Expected intermediate: 705_600 Hz (ratio = 8).
     */
    @Test
    fun dsdIntermediateRateParity_DSD128() {
        val engineRate = RegimeClassifier.selectDsdIntermediateRateHz(AudioDsdRate.DSD128)
        val hereticalRate = HereticalSessionFactory.selectDsdIntermediateRateHz(HereticalDsdRate.DSD128)
        assertEquals(
            "DSD128 intermediate rate mismatch — engine=$engineRate heretical=$hereticalRate",
            engineRate,
            hereticalRate,
        )
    }

    /**
     * DSD256 rate selection must agree between engine and heretical.
     *
     * DSD256 bitRateHz = 11_289_600. Expected intermediate: 705_600 Hz (ratio = 16).
     */
    @Test
    fun dsdIntermediateRateParity_DSD256() {
        val engineRate = RegimeClassifier.selectDsdIntermediateRateHz(AudioDsdRate.DSD256)
        val hereticalRate = HereticalSessionFactory.selectDsdIntermediateRateHz(HereticalDsdRate.DSD256)
        assertEquals(
            "DSD256 intermediate rate mismatch — engine=$engineRate heretical=$hereticalRate",
            engineRate,
            hereticalRate,
        )
    }

    /**
     * DSD512 rate selection must agree between engine and heretical.
     *
     * DSD512 bitRateHz = 22_579_200. Expected intermediate: 705_600 Hz (ratio = 32).
     * This is the highest commercially common DSD rate; a divergence here breaks DSD512
     * files under the heretical pipeline.
     */
    @Test
    fun dsdIntermediateRateParity_DSD512() {
        val engineRate = RegimeClassifier.selectDsdIntermediateRateHz(AudioDsdRate.DSD512)
        val hereticalRate = HereticalSessionFactory.selectDsdIntermediateRateHz(HereticalDsdRate.DSD512)
        assertEquals(
            "DSD512 intermediate rate mismatch — engine=$engineRate heretical=$hereticalRate",
            engineRate,
            hereticalRate,
        )
    }

    /**
     * DSD1024 and DSD2048 are rare but defined in both [DsdRate] enums.
     * Expected: both select 705_600 Hz (ratio = 64 / 128 respectively).
     */
    @Test
    fun dsdIntermediateRateParity_DSD1024_and_DSD2048() {
        for ((audioDsdRate, hereticalDsdRate) in listOf(
            AudioDsdRate.DSD1024 to HereticalDsdRate.DSD1024,
            AudioDsdRate.DSD2048 to HereticalDsdRate.DSD2048,
        )) {
            val engineRate = RegimeClassifier.selectDsdIntermediateRateHz(audioDsdRate)
            val hereticalRate = HereticalSessionFactory.selectDsdIntermediateRateHz(hereticalDsdRate)
            assertEquals(
                "${hereticalDsdRate.displayName} intermediate rate mismatch — " +
                    "engine=$engineRate heretical=$hereticalRate",
                engineRate,
                hereticalRate,
            )
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // TEST BLOCK 2 — BiquadCoefficients (pure-Kotlin; guards EQ coefficient math parity)
    // ══════════════════════════════════════════════════════════════════════════════════════

    /**
     * `BiquadCoefficients.compute` must produce identical coefficients from both packages
     * for all 5 filter types. This is a bit-exact check (same Float arithmetic).
     *
     * This guards the EQ coefficient computation — the load-bearing math inside `EqProcessor`
     * even when the EQ's native sample-processing path is unavailable on CI.
     */
    @Test
    fun biquadCoefficientsParity_allFilterTypes() {
        data class BandSpec(val freq: Float, val gain: Float, val q: Float, val label: String)

        val bandSpecs = listOf(
            BandSpec(1000f, 6f, 1.41f, "PEAK +6dB"),
            BandSpec(80f, -3f, 0.7f, "PEAK -3dB low"),
            BandSpec(10000f, 9f, 2.0f, "PEAK +9dB high"),
        )

        val filterPairs = listOf(
            HereticalFilterType.PEAK to EngineFilterType.PEAK,
            HereticalFilterType.LOW_SHELF to EngineFilterType.LOW_SHELF,
            HereticalFilterType.HIGH_SHELF to EngineFilterType.HIGH_SHELF,
            HereticalFilterType.HIGH_PASS to EngineFilterType.HIGH_PASS,
            HereticalFilterType.LOW_PASS to EngineFilterType.LOW_PASS,
        )

        for ((hereticalFilterType, engineFilterType) in filterPairs) {
            for (spec in bandSpecs) {
                // PEAK with zero gain returns UNITY in both — test non-zero gain only.
                val gainDb = if (hereticalFilterType == HereticalFilterType.PEAK && spec.gain == 0f) 6f else spec.gain
                // HP/LP ignore gain — use a non-zero value to exercise the full path.
                val effectiveGain = gainDb

                val hereticalBand = HereticalBiquadBand(spec.freq, effectiveGain, spec.q, hereticalFilterType)
                val engineBand = EngineBiquadBand(spec.freq, effectiveGain, spec.q, engineFilterType)

                val hereticalCoeffs = HereticalBiquadCoefficients.compute(hereticalBand, SAMPLE_RATE)
                val engineCoeffs = EngineBiquadCoefficients.compute(engineBand, SAMPLE_RATE)

                val context = "${hereticalFilterType.name}/${spec.label}@${SAMPLE_RATE}Hz"

                assertEquals("$context b0 mismatch", engineCoeffs.b0, hereticalCoeffs.b0)
                assertEquals("$context b1 mismatch", engineCoeffs.b1, hereticalCoeffs.b1)
                assertEquals("$context b2 mismatch", engineCoeffs.b2, hereticalCoeffs.b2)
                assertEquals("$context a1 mismatch", engineCoeffs.a1, hereticalCoeffs.a1)
                assertEquals("$context a2 mismatch", engineCoeffs.a2, hereticalCoeffs.a2)
            }
        }
    }

    /**
     * Unity (disabled PEAK band with zero gain) must return UNITY in both packages.
     */
    @Test
    fun biquadCoefficientsParity_unity() {
        val hereticalBand = HereticalBiquadBand(1000f, 0f, 1.41f, HereticalFilterType.PEAK)
        val engineBand = EngineBiquadBand(1000f, 0f, 1.41f, EngineFilterType.PEAK)

        val hereticalCoeffs = HereticalBiquadCoefficients.compute(hereticalBand, SAMPLE_RATE)
        val engineCoeffs = EngineBiquadCoefficients.compute(engineBand, SAMPLE_RATE)

        assertEquals("UNITY b0 mismatch", engineCoeffs.b0, hereticalCoeffs.b0)
        assertEquals("UNITY b1 mismatch", engineCoeffs.b1, hereticalCoeffs.b1)
        assertEquals("UNITY b2 mismatch", engineCoeffs.b2, hereticalCoeffs.b2)
        assertEquals("UNITY a1 mismatch", engineCoeffs.a1, hereticalCoeffs.a1)
        assertEquals("UNITY a2 mismatch", engineCoeffs.a2, hereticalCoeffs.a2)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // TEST BLOCK 3 — CrossfeedProcessor (pure Kotlin — full sample-vector parity)
    // ══════════════════════════════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Runs one 512-frame stereo sine buffer through the engine and the heretical
     *   crossfeed processor, built at each of the four presets (Custom with a voicing that is the
     *   range's low-cut/low-level corner), and asserts the two outputs are equal sample for sample.
     *
     * TA2 (user-observable): A listener hears the same crossfeed whichever playback lane carries the
     *   session, at every named preset and under Custom.
     *
     * TA3 (semantics): Preserves the mirror discipline (the heretical DSP is a byte-faithful copy of the
     *   engine's) for the preset path and the custom-voicing path.
     */
    @Test
    fun crossfeedProcessorParity_allPresets() {
        val presetPairs = listOf(
            HereticalCrossfeedPreset.LOW to EngineCrossfeedPreset.LOW,
            HereticalCrossfeedPreset.MEDIUM to EngineCrossfeedPreset.MEDIUM,
            HereticalCrossfeedPreset.HIGH to EngineCrossfeedPreset.HIGH,
            HereticalCrossfeedPreset.CUSTOM to EngineCrossfeedPreset.CUSTOM,
        )

        val frames = 512
        val inputBuf = makeSineBuffer(frames)

        for ((hereticalPreset, enginePreset) in presetPairs) {
            val hereticalProc = HereticalCrossfeedProcessor(
                SAMPLE_RATE, hereticalPreset, HereticalCrossfeedVoicing.of(300, 10), CHANNEL_COUNT,
            )
            val engineProc = EngineCrossfeedProcessor(
                SAMPLE_RATE, enginePreset, EngineCrossfeedVoicing.of(300, 10), CHANNEL_COUNT,
            )

            val hereticalBuf = inputBuf.copyOf()
            val engineBuf = inputBuf.copyOf()

            hereticalProc.process(hereticalBuf, hereticalBuf.size)
            engineProc.process(engineBuf, engineBuf.size)

            assertSampleArrayEqual(
                engineOut = engineBuf,
                hereticalOut = hereticalBuf,
                context = "CrossfeedProcessor/${hereticalPreset.name}",
            )
        }
    }

    /**
     * TA1 (what tested): Builds the engine and heretical crossfeed processors under Custom at one corner of
     *   the range (2000 Hz / 15.0 dB) at 96 kHz, runs a 1 kHz stereo sine through each and asserts the two
     *   outputs are equal sample for sample. The four corners at three rates are held to the reference by
     *   Bs2bReferenceTest for both lanes; this test only proves the two lanes take the carried voicing alike.
     *
     * TA2 (user-observable): A listener who sets their own cut and separation hears the same crossfeed on
     *   either playback lane.
     *
     * TA3 (semantics): Preserves the mirror discipline for the custom-voicing path.
     */
    @Test
    fun crossfeedProcessorParity_customVoicing() {
        val rate = 96_000
        val input = makeSineBuffer(512, freqHz = 1000f)
        val hereticalProc = HereticalCrossfeedProcessor(
            rate, HereticalCrossfeedPreset.CUSTOM, HereticalCrossfeedVoicing.of(2000, 150), CHANNEL_COUNT,
        )
        val engineProc = EngineCrossfeedProcessor(
            rate, EngineCrossfeedPreset.CUSTOM, EngineCrossfeedVoicing.of(2000, 150), CHANNEL_COUNT,
        )
        val hereticalBuf = input.copyOf()
        val engineBuf = input.copyOf()
        hereticalProc.process(hereticalBuf, hereticalBuf.size)
        engineProc.process(engineBuf, engineBuf.size)
        assertSampleArrayEqual(
            engineOut = engineBuf,
            hereticalOut = hereticalBuf,
            context = "CrossfeedProcessor/CUSTOM 2000 Hz 15.0 dB @$rate 1000 Hz",
        )
    }

    /**
     * TA1 (what tested): Builds each lane's processor under a named preset while passing a Custom voicing
     *   that differs from every preset (1700 Hz, 12.5 dB), and asserts the processor's resolved voicing is
     *   the preset's own numbers, not the custom ones; under CUSTOM asserts it is the custom ones.
     *
     * TA2 (user-observable): Choosing Subtle, Natural or Strong gives that preset's sound whatever the
     *   listener last dialled into Custom; the Custom numbers are kept for later and do not leak.
     *
     * TA3 (semantics): Preserves the resolution rule (a preset runs its own voicing; only CUSTOM runs the
     *   carried one) identically in both lanes, so the card's label and the running filter agree.
     */
    @Test
    fun crossfeedProcessorParity_resolvedVoicingFollowsPresetNotCarriedCustom() {
        val expected = mapOf("LOW" to (650 to 95), "MEDIUM" to (700 to 60), "HIGH" to (700 to 45), "CUSTOM" to (1700 to 125))
        for ((name, numbers) in expected) {
            val eng = EngineCrossfeedProcessor(SAMPLE_RATE, EngineCrossfeedPreset.valueOf(name), EngineCrossfeedVoicing.of(1700, 125), CHANNEL_COUNT)
            val her = HereticalCrossfeedProcessor(SAMPLE_RATE, HereticalCrossfeedPreset.valueOf(name), HereticalCrossfeedVoicing.of(1700, 125), CHANNEL_COUNT)
            assertEquals("engine $name cut", numbers.first, eng.voicing.cutHz)
            assertEquals("engine $name level", numbers.second, eng.voicing.levelTenthsDb)
            assertEquals("heretical $name cut", numbers.first, her.voicing.cutHz)
            assertEquals("heretical $name level", numbers.second, her.voicing.levelTenthsDb)
        }
    }

    /**
     * TA1 (what tested): Primes both lanes' Natural crossfeed processors (built with an unrelated carried
     *   custom voicing) with a 200 Hz buffer, calls resetState() on both, then runs one 1 kHz buffer through
     *   each and asserts equal output sample for sample.
     *
     * TA2 (user-observable): After a seek or track change that resets the filter, both lanes start from the
     *   same clean crossfeed, so no lane carries a tail the other does not.
     *
     * TA3 (semantics): Preserves the mirror discipline for resetState().
     */
    @Test
    fun crossfeedProcessorParity_afterReset() {
        val frames = 256
        val inputBuf = makeSineBuffer(frames, freqHz = 1000f)

        val hereticalProc = HereticalCrossfeedProcessor(SAMPLE_RATE, HereticalCrossfeedPreset.MEDIUM, HereticalCrossfeedVoicing.of(1700, 125), CHANNEL_COUNT)
        val engineProc = EngineCrossfeedProcessor(SAMPLE_RATE, EngineCrossfeedPreset.MEDIUM, EngineCrossfeedVoicing.of(1700, 125), CHANNEL_COUNT)

        // Prime with some data to build up filter state.
        val primeFrames = 128
        val primeBuf = makeSineBuffer(primeFrames, freqHz = 200f)
        hereticalProc.process(primeBuf.copyOf(), primeBuf.size)
        engineProc.process(primeBuf.copyOf(), primeBuf.size)

        // Reset both.
        hereticalProc.resetState()
        engineProc.resetState()

        // Post-reset: both should produce identical output.
        val hereticalBuf = inputBuf.copyOf()
        val engineBuf = inputBuf.copyOf()

        hereticalProc.process(hereticalBuf, hereticalBuf.size)
        engineProc.process(engineBuf, engineBuf.size)

        assertSampleArrayEqual(
            engineOut = engineBuf,
            hereticalOut = hereticalBuf,
            context = "CrossfeedProcessor/afterReset",
        )
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // TEST BLOCK 4 — AuditoryCompProcessor (pure Kotlin — full sample-vector parity)
    // ══════════════════════════════════════════════════════════════════════════════════════

    /**
     * AuditoryCompProcessor sample output must be bit-exact between engine and heretical
     * at representative reference levels.
     *
     * Both implementations are pure Kotlin. Three cases:
     * - 60 dB SPL: well below FLAT_REFERENCE_DB (80 dB) → shelving filters active.
     * - 80 dB SPL: at FLAT_REFERENCE_DB → isFlat = true → pass-through (samples unchanged).
     * - 90 dB SPL: above FLAT_REFERENCE_DB → isFlat = true → pass-through.
     */
    @Test
    fun auditoryCompProcessorParity_representativeLevels() {
        val referenceLevels = listOf(60f, 70f, 80f, 90f)
        val frames = 512
        val inputBuf = makeSineBuffer(frames, freqHz = 440f)

        for (refDb in referenceLevels) {
            val hereticalProc = HereticalAuditoryComp(SAMPLE_RATE, refDb, CHANNEL_COUNT)
            val engineProc = EngineAuditoryComp(SAMPLE_RATE, refDb, CHANNEL_COUNT)

            val hereticalBuf = inputBuf.copyOf()
            val engineBuf = inputBuf.copyOf()

            hereticalProc.process(hereticalBuf, hereticalBuf.size)
            engineProc.process(engineBuf, engineBuf.size)

            assertSampleArrayEqual(
                engineOut = engineBuf,
                hereticalOut = hereticalBuf,
                context = "AuditoryCompProcessor/refLevel=${refDb}dB",
            )
        }
    }

    /**
     * AuditoryCompProcessor state reset must produce identical output after reset in both copies.
     */
    @Test
    fun auditoryCompProcessorParity_afterReset() {
        val frames = 256
        val inputBuf = makeSineBuffer(frames, freqHz = 880f)
        val refDb = 60f  // active shelving range

        val hereticalProc = HereticalAuditoryComp(SAMPLE_RATE, refDb, CHANNEL_COUNT)
        val engineProc = EngineAuditoryComp(SAMPLE_RATE, refDb, CHANNEL_COUNT)

        // Prime with data.
        val primeBuf = makeSineBuffer(128, freqHz = 100f)
        hereticalProc.process(primeBuf.copyOf(), primeBuf.size)
        engineProc.process(primeBuf.copyOf(), primeBuf.size)

        hereticalProc.resetState()
        engineProc.resetState()

        val hereticalBuf = inputBuf.copyOf()
        val engineBuf = inputBuf.copyOf()

        hereticalProc.process(hereticalBuf, hereticalBuf.size)
        engineProc.process(engineBuf, engineBuf.size)

        assertSampleArrayEqual(
            engineOut = engineBuf,
            hereticalOut = hereticalBuf,
            context = "AuditoryCompProcessor/afterReset",
        )
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // TEST BLOCK 5 — EqProcessor + ConvolverProcessor (honest-skip, native-gated)
    // ══════════════════════════════════════════════════════════════════════════════════════

    /**
     * EqProcessor sample-vector parity — honest-skip when native lib is absent.
     *
     * On CI (JVM, no `.so`), `EqProcessor.nativeAvailable` is false. The heretical
     * copy falls back to the pure-Kotlin biquad path; the engine's `EqProcessor` has
     * the same guard. A true sample-vector parity test requires both processors to
     * exercise the SAME path — which means BOTH native paths must be available.
     *
     * BiquadCoefficients parity (Block 2 above) covers the load-bearing coefficient math
     * and is always-run. This test adds a sample-level layer for device runs.
     *
     * Honest-skip: if the native lib is absent, [org.junit.Assume.assumeTrue] skips with
     * a clear message — it does NOT produce a false PASS.
     */
    @Test
    fun eqProcessorParity_honestSkipIfNativeAbsent() {
        val nativeAvailable: Boolean = try {
            // The library is probed directly: a failed first use of the bridge object would leave it unusable for every later test in this JVM.
            System.loadLibrary("voxmachina_secundus_transport")
            true
        } catch (_: Throwable) {
            false
        }

        org.junit.Assume.assumeTrue(
            "EqProcessor sample-vector parity: native library not available on this JVM host. " +
                "Skipping — this test runs on device. BiquadCoefficients parity (Block 2) covers " +
                "the coefficient math on CI.",
            nativeAvailable,
        )

        // If native is available: run a minimal smoke check that both processors produce
        // non-zero output on a non-silent input (full golden-vector test is a device-test concern).
        val frames = 256
        val inputBuf = makeSineBuffer(frames)

        val hereticalBand = HereticalBiquadBand(1000f, 6f, 1.41f, HereticalFilterType.PEAK)
        val engineBand = EngineBiquadBand(1000f, 6f, 1.41f, EngineFilterType.PEAK)

        val hereticalProc = com.voxmachinaaudio.player.heretical.dsp.EqProcessor(SAMPLE_RATE)
        hereticalProc.configure(listOf(hereticalBand))

        val engineProc = com.voxmachinaaudio.player.engine.dsp.EqProcessor(SAMPLE_RATE)
        engineProc.configure(listOf(engineBand))

        val hereticalBuf = inputBuf.copyOf()
        val engineBuf = inputBuf.copyOf()

        hereticalProc.process(hereticalBuf, hereticalBuf.size)
        engineProc.process(engineBuf, engineBuf.size)

        assertSampleArrayEqual(engineBuf, hereticalBuf, "EqProcessor/PEAK+6dB/native")
    }

    /**
     * ConvolverProcessor sample-vector parity — always honest-skip.
     *
     * ConvolverProcessor is fully native-backed with NO pure-Kotlin fallback. There is
     * no path to exercise it pure-JVM. This test documents that fact explicitly so it
     * appears in CI output as a skip rather than being silently absent.
     *
     * The MIRROR KDoc at both `engine/dsp/ConvolverProcessor.kt` and
     * `heretical/dsp/ConvolverProcessor.kt` file heads remains the structural guard.
     * A device-test for convolver parity is a future carry-forward.
     */
    @Test
    fun convolverProcessorParity_honestSkipNativeOnly() {
        org.junit.Assume.assumeTrue(
            "ConvolverProcessor sample-vector parity: ConvolverProcessor is fully native-backed " +
                "(NativeConvolverBridge, no Kotlin fallback). Pure-JVM parity test is not possible. " +
                "Skipping on CI — this test requires device execution. " +
                "The MIRROR KDoc at both engine/dsp/ConvolverProcessor.kt and " +
                "heretical/dsp/ConvolverProcessor.kt is the structural guard until a device-test is added.",
            false,  // always skip
        )
    }
}
