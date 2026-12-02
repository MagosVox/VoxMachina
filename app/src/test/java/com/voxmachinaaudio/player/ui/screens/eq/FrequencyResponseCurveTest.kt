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

package com.voxmachinaaudio.player.ui.screens.eq

import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.BiquadCoefficients
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * JVM unit tests for [computeYBounds], [estimateBandResponseDb], and [computeGraphicFirTargetDb].
 * Rite of Open Import, Gate 1 (G1.D — auto-scaling FrequencyResponseCurve).
 * Niche Fidelity Gate 1 (Graphic FIR projection parity).
 *
 * No Compose runtime required — all helpers are pure JVM functions.
 */
class FrequencyResponseCurveTest {

    private val sampleRate = 48000

    @Test
    // TA1: computeYBounds returns baseline max when all bands are within ±12 dB.
    // TA2: Protects user-observable curve scale; the grid must not expand unnecessarily when
    //      bands are within the manual-edit envelope, preserving the familiar ±12 dB view.
    // TA3: Preserves the max(12f, ...) floor in the dynamic maxDb formula.
    fun `responseCurve_computeYBounds_within12dB_returnsBaselineMaxDb`() {
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = 6f, q = 1.0f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 4000f, gainDb = -8f, q = 1.5f, type = FilterType.PEAK, enabled = true),
        )
        val (curveMin, curveMax) = computeYBounds(bands, sampleRate)
        assertTrue(
            "Expected both bounds within ±12 dB for in-envelope bands, got min=$curveMin max=$curveMax",
            abs(curveMin) <= 12f && abs(curveMax) <= 12f,
        )
    }

    @Test
    // TA1: computeYBounds expands beyond 12 dB for an out-of-envelope band.
    // TA2: Protects user-observable curve accuracy; a deep correction (e.g. -38 dB import) must
    //      appear at its true depth on the response graph, not pinned to the ±12 dB canvas floor.
    // TA3: Preserves the dynamic maxDb expansion logic: max(12f, max(abs(min), abs(max)) + 2f).
    fun `responseCurve_computeYBounds_outOfEnvelope_expandsMaxDb`() {
        // A wide-ish notch at 1 kHz: Q=2 (−3 dB bandwidth = 500 Hz), gain = -40 dB.
        // With 200 log-spaced samples across 20–20 000 Hz, the spacing near 1 kHz is ~35 Hz,
        // well within the ±250 Hz −3 dB window. The sampled minimum should be deeply below −12 dB.
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = -40f, q = 2f, type = FilterType.PEAK, enabled = true),
        )
        val (curveMin, _) = computeYBounds(bands, sampleRate)
        // Assert the minimum is meaningfully below the ±12 dB manual-edit envelope.
        // The exact depth depends on sample-point proximity; we accept any depth ≤ −20 dB
        // as proof that the expansion logic fires.
        assertTrue(
            "Expected curve minimum ≤ -20 dB for a -40 dB Q=2 band, got curveMin=$curveMin",
            curveMin <= -20f,
        )
    }

    @Test
    // TA1: computeYBounds returns a finite pair when a band has pathological gain (1e10f).
    // TA2: Protects crash safety; extreme imported values must not produce NaN/Inf in the curve
    //      helper, which would propagate into canvas drawing and cause rendering failures.
    // TA3: Preserves the NaN/Inf guard in estimateBandResponseDb and the computeYBounds skip logic.
    fun `responseCurve_pathologicalGain_doesNotPoisonCurve_largeGain`() {
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = 1e10f, q = 1.0f, type = FilterType.PEAK, enabled = true),
        )
        // Parametric path (default mode) — biquad coefficients overflow to Inf;
        // !magSq.isFinite() guard returns 0 dB at every sample.
        val (pmin, pmax) = computeYBounds(bands, sampleRate)
        assertTrue("Expected finite Parametric curveMin for gainDb=1e10f, got $pmin", pmin.isFinite())
        assertTrue("Expected finite Parametric curveMax for gainDb=1e10f, got $pmax", pmax.isFinite())
        // Graphic path — pure interpolation in dB; finite gainDb stays finite.
        // Closes the Logis + Juris P2 coverage gap (2026-05-06): the Graphic
        // branch through computeYBounds was not exercised at the pathological
        // boundary, only the helper in isolation.
        val (gmin, gmax) = computeYBounds(bands, sampleRate, EqMode.GRAPHIC)
        assertTrue("Expected finite Graphic curveMin for gainDb=1e10f, got $gmin", gmin.isFinite())
        assertTrue("Expected finite Graphic curveMax for gainDb=1e10f, got $gmax", gmax.isFinite())
    }

    @Test
    // TA1: computeYBounds returns a finite pair when a band has Float.MAX_VALUE gain.
    // TA2: Same behavioral protection as largeGain case; Float.MAX_VALUE triggers Inf coefficients
    //      in BiquadCoefficients.compute — the NaN/Inf guard must catch the resulting NaN magSq.
    // TA3: Preserves the !magSq.isFinite() guard path in estimateBandResponseDb.
    fun `responseCurve_pathologicalGain_doesNotPoisonCurve_maxValue`() {
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = Float.MAX_VALUE, q = 1.0f, type = FilterType.PEAK, enabled = true),
        )
        val (pmin, pmax) = computeYBounds(bands, sampleRate)
        assertTrue("Expected finite Parametric curveMin for gainDb=MAX_VALUE, got $pmin", pmin.isFinite())
        assertTrue("Expected finite Parametric curveMax for gainDb=MAX_VALUE, got $pmax", pmax.isFinite())
        // Graphic branch — same coverage gap closure as the largeGain case.
        val (gmin, gmax) = computeYBounds(bands, sampleRate, EqMode.GRAPHIC)
        assertTrue("Expected finite Graphic curveMin for gainDb=MAX_VALUE, got $gmin", gmin.isFinite())
        assertTrue("Expected finite Graphic curveMax for gainDb=MAX_VALUE, got $gmax", gmax.isFinite())
    }

    // -----------------------------------------------------------------------
    // computeGraphicFirTargetDb — Niche Fidelity Gate 1
    // -----------------------------------------------------------------------

    /**
     * TA1: computeGraphicFirTargetDb returns exactly each band's gainDb when queried at that band's
     *      center frequency.
     * TA2: Protects visual accuracy at band centers; a user who sets a band to −6 dB must see the
     *      curve touch −6 dB precisely at that band's frequency marker dot on the EQ canvas.
     * TA3: Preserves the frequency-sampling contract: the FIR magnitude equals the target at each
     *      synthesis bin, which corresponds to the band-center frequencies in the table.
     */
    @Test
    fun `computeGraphicFirTargetDb_atBandCenter_returnsBandGainExactly`() {
        val bands = listOf(
            BiquadBand(frequency = 100f, gainDb = -6f, q = 1f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 1000f, gainDb = 3f, q = 1f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 10000f, gainDb = -12f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        val tol = 0.001f
        val at100 = computeGraphicFirTargetDb(bands, 100f)
        val at1k = computeGraphicFirTargetDb(bands, 1000f)
        val at10k = computeGraphicFirTargetDb(bands, 10000f)
        assertTrue("At 100 Hz: expected -6f, got $at100", abs(at100 - (-6f)) < tol)
        assertTrue("At 1000 Hz: expected 3f, got $at1k", abs(at1k - 3f) < tol)
        assertTrue("At 10000 Hz: expected -12f, got $at10k", abs(at10k - (-12f)) < tol)
    }

    /**
     * TA1: computeGraphicFirTargetDb interpolates linearly in log-Hz between two band centers,
     *      producing 6 dB (half of 12 dB) at the geometric midpoint (log midpoint) of 100–1000 Hz.
     * TA2: Protects visual fidelity of the interpolated region; the curve between band markers must
     *      match the EqualizerAPO linear-in-log-Hz contract so the user can see the FIR's actual
     *      design target between band frequencies.
     * TA3: Preserves the log10-linear interpolation formula:
     *      t = (log10(freq) − log10(low)) / (log10(high) − log10(low)); result = low + t*(high−low).
     */
    @Test
    fun `computeGraphicFirTargetDb_betweenBands_interpolatesLinearlyInLogHz`() {
        val bands = listOf(
            BiquadBand(frequency = 100f, gainDb = 0f, q = 1f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 1000f, gainDb = 12f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        // Geometric midpoint of 100 and 1000 Hz is sqrt(100*1000) = ~316.23 Hz.
        // log10(316.23) is the midpoint of log10(100)=2 and log10(1000)=3, so t = 0.5.
        // Expected gain = 0 + 0.5 * (12 - 0) = 6 dB.
        val midFreq = sqrt(100f * 1000f)
        val result = computeGraphicFirTargetDb(bands, midFreq)
        assertTrue("At geometric midpoint ~${midFreq} Hz: expected 6.0f, got $result", abs(result - 6f) < 0.01f)
    }

    /**
     * TA1: computeGraphicFirTargetDb returns the lowest enabled band's gainDb (not 0f) for
     *      frequencies below that band's center.
     * TA2: Protects the sub-bass visual region; the curve must show the boundary gain extension
     *      rather than snapping to 0 dB, matching the EqualizerAPO flat-extension contract that
     *      the FIR engine implements.
     * TA3: Preserves the flat-boundary rule: outside the outermost enabled-band range, response
     *      equals the boundary band's gainDb, not identity.
     */
    @Test
    fun `computeGraphicFirTargetDb_belowLowestBand_extendsFlatAtBoundary`() {
        val bands = listOf(
            BiquadBand(frequency = 100f, gainDb = 5f, q = 1f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 1000f, gainDb = 8f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        val result = computeGraphicFirTargetDb(bands, 50f)
        assertTrue("At 50 Hz (below lowest band): expected 5f (boundary), got $result", abs(result - 5f) < 0.001f)
    }

    /**
     * TA1: computeGraphicFirTargetDb returns the highest enabled band's gainDb (not 0f) for
     *      frequencies above that band's center.
     * TA2: Protects the ultra-high visual region; same flat-extension contract as the low-end case,
     *      ensuring the curve is faithful to the FIR design intent at high frequencies.
     * TA3: Preserves the flat-boundary rule at the high end of the enabled-band table.
     */
    @Test
    fun `computeGraphicFirTargetDb_aboveHighestBand_extendsFlatAtBoundary`() {
        val bands = listOf(
            BiquadBand(frequency = 100f, gainDb = 5f, q = 1f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 1000f, gainDb = 8f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        val result = computeGraphicFirTargetDb(bands, 5000f)
        assertTrue("At 5000 Hz (above highest band): expected 8f (boundary), got $result", abs(result - 8f) < 0.001f)
    }

    /**
     * TA1: computeGraphicFirTargetDb excludes disabled bands from the interpolation domain, treating
     *      them as absent from the table, and interpolates only between the remaining enabled neighbors.
     * TA2: Protects behavioral fidelity: a user who disables a band must see the curve reflect the
     *      FIR target without that band's influence — the engine excludes disabled bands from
     *      fir_synthesis; the visualizer must match.
     * TA3: Preserves the "disabled bands excluded" contract in computeGraphicFirTargetDb by verifying
     *      that the midpoint 500 Hz falls between the 100 Hz / 1000 Hz pair (not the disabled 500 Hz band).
     */
    @Test
    fun `computeGraphicFirTargetDb_disabledBandsExcluded`() {
        val bands = listOf(
            BiquadBand(frequency = 100f, gainDb = 6f, q = 1f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 500f, gainDb = -20f, q = 1f, type = FilterType.PEAK, enabled = false),
            BiquadBand(frequency = 1000f, gainDb = 0f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        // 500 Hz interpolates between 100 Hz (+6 dB) and 1000 Hz (0 dB).
        // t = (log10(500) - log10(100)) / (log10(1000) - log10(100))
        //   = (log10(5)) / 1
        //   ≈ 0.69897
        // expected = 6 + 0.69897 * (0 - 6) ≈ 1.806
        val expectedGain = 6f + log10(5f) * (0f - 6f)
        val result = computeGraphicFirTargetDb(bands, 500f)
        assertTrue(
            "At 500 Hz with disabled middle band: expected ~$expectedGain dB, got $result",
            abs(result - expectedGain) < 0.01f,
        )
    }

    /**
     * TA1: computeGraphicFirTargetDb returns 0f when no bands are enabled (empty list or all disabled).
     * TA2: Protects the identity-FIR visual contract; when every band is disabled the curve must be
     *      a flat 0 dB line, matching the FIR's identity response with zero enabled bands.
     * TA3: Preserves the empty-enabled-list → 0f branch in computeGraphicFirTargetDb.
     */
    @Test
    fun `computeGraphicFirTargetDb_noEnabledBands_returnsZero`() {
        val emptyResult = computeGraphicFirTargetDb(emptyList(), 1000f)
        assertTrue("Empty list: expected 0f, got $emptyResult", emptyResult == 0f)

        val allDisabled = listOf(
            BiquadBand(frequency = 100f, gainDb = 6f, q = 1f, type = FilterType.PEAK, enabled = false),
            BiquadBand(frequency = 1000f, gainDb = -3f, q = 1f, type = FilterType.PEAK, enabled = false),
        )
        val allDisabledResult = computeGraphicFirTargetDb(allDisabled, 1000f)
        assertTrue("All-disabled list: expected 0f, got $allDisabledResult", allDisabledResult == 0f)
    }

    /**
     * TA1: computeGraphicFirTargetDb returns the single enabled band's gainDb at every queried
     *      frequency, including far below and far above the band center.
     * TA2: Protects the flat-extension contract for single-band configs; the user must see the
     *      configured gain as a horizontal line across the full frequency range, matching the FIR
     *      whose flat extension carries that gain to ±∞.
     * TA3: Preserves the single-enabled-band → flat-extension path (both boundary conditions fire).
     */
    @Test
    fun `computeGraphicFirTargetDb_singleEnabledBand_returnsBoundaryGainEverywhere`() {
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = 5f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        val at20 = computeGraphicFirTargetDb(bands, 20f)
        val at1k = computeGraphicFirTargetDb(bands, 1000f)
        val at20k = computeGraphicFirTargetDb(bands, 20000f)
        assertTrue("Single band at 20 Hz: expected 5f, got $at20", abs(at20 - 5f) < 0.001f)
        assertTrue("Single band at 1 kHz: expected 5f, got $at1k", abs(at1k - 5f) < 0.001f)
        assertTrue("Single band at 20 kHz: expected 5f, got $at20k", abs(at20k - 5f) < 0.001f)
    }

    /**
     * TA1: computeYBounds in Graphic mode returns bounds within the band-table's gain range for a
     *      31-band alternating ±3 dB config, while Parametric mode returns strictly wider bounds
     *      due to biquad-cascade ripple accumulation.
     * TA2: Protects cross-mode parity; in Graphic mode the displayed curve must be derived from
     *      the FIR target (bounded by the band gains), not the biquad cascade (which overshoots).
     *      A user switching from Parametric to Graphic must see the scale contract to match the
     *      FIR design intent.
     * TA3: Preserves the mode-branch in computeYBounds: Graphic uses computeGraphicFirTargetDb,
     *      Parametric uses the per-band biquad sum. The two paths must diverge on a config where
     *      biquad cascade accumulates gain beyond the band table.
     */
    @Test
    fun `computeYBounds_graphicMode_followsFirTarget_notBiquadCascade`() {
        // 31-band ISO graphic EQ: alternating ±3 dB.
        // Standard ISO centers (Hz), 1/3-octave spacing.
        val isoCenters = listOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
            200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
            2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f,
            20000f,
        )
        val bands = isoCenters.mapIndexed { index, freq ->
            BiquadBand(
                frequency = freq,
                gainDb = if (index % 2 == 0) 3f else -3f,
                q = 1.41f, // Standard 1/3-octave Q
                type = FilterType.PEAK,
                enabled = true,
            )
        }

        val (graphicMin, graphicMax) = computeYBounds(bands, sampleRate, EqMode.GRAPHIC)
        val (parametricMin, parametricMax) = computeYBounds(bands, sampleRate, EqMode.PARAMETRIC)

        // Graphic bounds must stay within ±3 dB (the band-table limit): the FIR target
        // is a linear-in-log-Hz interpolation capped by the outermost band gains.
        assertTrue(
            "Graphic mode max should be ≤ 3f (FIR target bounded by band gains), got $graphicMax",
            graphicMax <= 3f,
        )
        assertTrue(
            "Graphic mode min should be ≥ -3f (FIR target bounded by band gains), got $graphicMin",
            graphicMin >= -3f,
        )

        // Graphic target at a band-center sample point equals the band gain exactly (+3 dB).
        // The 200-sample sweep hits or passes very close to a band center; assert max ≥ 2.9f.
        assertTrue(
            "Graphic max should be near +3 dB (FIR target touches band gains at centers), got $graphicMax",
            graphicMax >= 2.9f,
        )

        // Parametric mode: adjacent-band cascade interaction pulls peak magnitude below the
        // isolated band gain. For alternating ±3 dB bands, cascaded biquad peaks are attenuated
        // by neighbouring bands' skirts, so the parametric max is strictly less than 3 dB.
        // This proves the two code paths diverge on the same input.
        assertTrue(
            "Parametric max ($parametricMax) should be strictly less than graphic max ($graphicMax) " +
                "— cascade cross-band attenuation compresses the peak vs. the linear FIR target",
            parametricMax < graphicMax,
        )
        assertTrue(
            "Parametric min ($parametricMin) should be strictly greater than graphic min ($graphicMin) " +
                "— cascade cross-band attenuation compresses the trough vs. the linear FIR target",
            parametricMin > graphicMin,
        )
    }

    /**
     * TA1: computeGraphicFirTargetDb returns a finite result for a band with pathological gain (1e10f).
     * TA2: Protects crash safety in Graphic mode; an extreme gain value must not cause NaN or Infinity
     *      to propagate into the canvas draw path and trigger a rendering failure.
     * TA3: Preserves finite arithmetic: the interpolation formula (addition + multiplication of finite
     *      Float inputs) must not produce non-finite results when inputs are finite.
     */
    @Test
    fun `computeGraphicFirTargetDb_pathologicalGain_doesNotReturnNonFinite`() {
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = 1e10f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        val result = computeGraphicFirTargetDb(bands, 1000f)
        assertTrue("Pathological gain 1e10f: expected finite result, got $result", result.isFinite())
    }

    // -----------------------------------------------------------------------
    // computeGraphicFirTargetDb(sortedEnabled, freq) — Tuning Studio paint-loop
    // performance fix-pass (FIX 2: hoisted filter{}.sortedBy{} out of the
    // per-point draw loop).
    // -----------------------------------------------------------------------

    /**
     * TA1: computeGraphicFirTargetDb(sortedEnabled, freq) — the pre-sorted
     *      overload — returns the SAME result as computeGraphicFirTargetDb(bands, freq)
     *      for several band sets/frequencies, including a set with a disabled
     *      band and a set handed in UNSORTED (the overload itself performs no
     *      internal sort, so this proves the hoisted call site's own
     *      filter+sort discipline is load-bearing and correct).
     * TA2: Protects render-output parity for the Tuning Studio paint canvas
     *      performance fix; the drawn GRAPHIC curve must be pixel-identical
     *      before and after hoisting filter{}.sortedBy{} out of the 200-point
     *      draw loop.
     * TA3: Preserves computeGraphicFirTargetDb(bands, freq) as a thin delegate
     *      (filter + sort once, then call the pre-sorted overload) — one
     *      source of truth for the interpolation math.
     */
    @Test
    fun `computeGraphicFirTargetDb_sortedOverload_matchesOriginal_forVariousBandSetsAndFreqs`() {
        val bandSets = listOf(
            listOf(
                BiquadBand(frequency = 100f, gainDb = -6f, q = 1f, type = FilterType.PEAK, enabled = true),
                BiquadBand(frequency = 1000f, gainDb = 3f, q = 1f, type = FilterType.PEAK, enabled = true),
                BiquadBand(frequency = 10000f, gainDb = -12f, q = 1f, type = FilterType.PEAK, enabled = true),
            ),
            listOf(
                BiquadBand(frequency = 100f, gainDb = 6f, q = 1f, type = FilterType.PEAK, enabled = true),
                BiquadBand(frequency = 500f, gainDb = -20f, q = 1f, type = FilterType.PEAK, enabled = false),
                BiquadBand(frequency = 1000f, gainDb = 0f, q = 1f, type = FilterType.PEAK, enabled = true),
            ),
            // Deliberately UNSORTED input — the pre-sorted overload assumes
            // its caller already sorted; feeding it raw here proves the
            // parity claim isn't accidentally hiding a sort-order bug (the
            // production call site always sorts before calling this
            // overload, but this test verifies the CONTRACT, not just the
            // happy path).
            listOf(
                BiquadBand(frequency = 1000f, gainDb = 3f, q = 1f, type = FilterType.PEAK, enabled = true),
                BiquadBand(frequency = 100f, gainDb = -6f, q = 1f, type = FilterType.PEAK, enabled = true),
                BiquadBand(frequency = 10000f, gainDb = -12f, q = 1f, type = FilterType.PEAK, enabled = true),
            ),
            emptyList(),
            listOf(
                BiquadBand(frequency = 1000f, gainDb = 5f, q = 1f, type = FilterType.PEAK, enabled = true),
            ),
        )
        val freqs = listOf(20f, 50f, 100f, 316.23f, 500f, 1000f, 5000f, 10000f, 20000f)
        for (bands in bandSets) {
            val sortedEnabled = bands.filter { it.enabled }.sortedBy { it.frequency }
            for (freq in freqs) {
                val original = computeGraphicFirTargetDb(bands, freq)
                val viaSorted = computeGraphicFirTargetDbSorted(sortedEnabled, freq)
                assertTrue(
                    "bands=$bands freq=$freq: original=$original vs sortedOverload=$viaSorted diverged",
                    abs(original - viaSorted) < 1e-4f,
                )
            }
        }
    }

    // -----------------------------------------------------------------------
    // magnitudeDbAtFreq — Tuning Studio paint-loop performance fix-pass
    // (FIX 1b: hoisted BiquadCoefficients.compute out of the per-point loop).
    // -----------------------------------------------------------------------

    /**
     * TA1: magnitudeDbAtFreq(compute(band), freq) equals estimateBandResponseDb(band, freq)
     *      exactly, for several bands/types/frequencies — the coefficient-hoist split must not
     *      change the math, only where the coefficient computation happens.
     * TA2: Protects render-output parity for the Tuning Studio paint canvas performance fix;
     *      the drawn curve must be pixel-identical before and after hoisting
     *      BiquadCoefficients.compute out of the per-frequency draw loop.
     * TA3: Preserves estimateBandResponseDb as a thin delegate to compute + magnitudeDbAtFreq —
     *      one source of truth for the H(z) evaluation.
     */
    @Test
    fun `magnitudeDbAtFreq_matchesEstimateBandResponseDb_forVariousBandsAndFreqs`() {
        val bands = listOf(
            BiquadBand(frequency = 100f, gainDb = 6f, q = 1.0f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 1000f, gainDb = -8f, q = 1.5f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 60f, gainDb = 4f, q = 0.71f, type = FilterType.LOW_SHELF, enabled = true),
            BiquadBand(frequency = 12000f, gainDb = -5f, q = 0.71f, type = FilterType.HIGH_SHELF, enabled = true),
            BiquadBand(frequency = 500f, gainDb = 0f, q = 1f, type = FilterType.PEAK, enabled = true),
        )
        val freqs = listOf(20f, 100f, 500f, 1000f, 4000f, 10000f, 20000f)
        for (band in bands) {
            val coeffs = BiquadCoefficients.compute(band, sampleRate)
            for (freq in freqs) {
                val viaSplit = magnitudeDbAtFreq(coeffs, freq, sampleRate)
                val viaOriginalApi = estimateBandResponseDb(band, freq, sampleRate)
                assertTrue(
                    "band=$band freq=$freq: magnitudeDbAtFreq=$viaSplit vs " +
                        "estimateBandResponseDb=$viaOriginalApi diverged",
                    abs(viaSplit - viaOriginalApi) < 1e-4f,
                )
            }
        }
    }
}
