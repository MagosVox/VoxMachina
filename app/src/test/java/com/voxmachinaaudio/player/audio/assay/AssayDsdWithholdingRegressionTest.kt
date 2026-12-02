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

package com.voxmachinaaudio.player.audio.assay

import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Charta Unbound — Gate 3 (Veritas P1, Logis).
 *
 * **Closes the gap:** no prior test constructed a DSD [AssayResult] carrying
 * NON-degenerate (real-looking) measurement values and asserted the withheld
 * copy actually renders. Every existing DSD-withholding test (see
 * [AssayRowFormatTest]) builds its DSD fixture with fields left at their
 * type-defaults (0.0 / emptyList / null), so a regression that keyed the
 * self-guarding functions off "is this value a class-default" instead of off
 * [AssayResult.isDsd] would still pass every prior test — the field values
 * and the isDsd flag were never pulled apart.
 *
 * **The fidelity-truth invariant pinned here:** for DSD sources, all
 * measurement rows are withheld *because the source form is DSD*, never
 * because the underlying numbers happen to look like silence/defaults.
 * Production DSD is header-only (Gate 1's DSD branch returns before any
 * accumulator runs — see [AssayResult.isDsd] KDoc), so in practice these
 * fields stay at class-defaults for DSD. This test deliberately breaks that
 * correlation — it populates a DSD [AssayResult] with vivid, structurally
 * impossible-in-production measurement values (a hot peak, high RMS, real
 * crest factor, DC offset, clipped samples, silence padding, phase/mono/
 * correlation findings) precisely so a pass can only be explained by an
 * `isDsd` check, not by the values being zero/empty.
 *
 * **What this would catch:** a future edit to any of the two
 * [com.voxmachinaaudio.player.ui.components.AssayReveal]
 * "Resolution & Bandwidth" / "Dynamics & Levels" render-section branches that
 * drops its `if (!result.isDsd)` guard around a self-guarding row would be
 * masked from this test only if the function itself also stopped checking
 * `isDsd` — which is exactly the regression this file pins directly against
 * ([AssayRowFormat]'s "Self-guarding" class per its own KDoc). The
 * "Self-guarding" functions are the ones for which a pure-function test can
 * fully substitute for a render-level assertion: they are the sole authority
 * on their own withholding, so proving them null here is equivalent to
 * proving the rendered row is withheld, independent of what
 * [com.voxmachinaaudio.player.ui.components.AssayReveal] does with the
 * result.
 *
 * **Scope note on the "caller-guarded" function class** (peak/RMS/crest/DC/
 * mono/phase/correlation/clipping/silence): per [AssayRowFormat]'s KDoc these
 * do NOT check `isDsd` themselves — withholding for them is enforced
 * entirely by the `if (!result.isDsd)` branch inside
 * [com.voxmachinaaudio.player.ui.components.AssayReveal]'s "Dynamics &
 * Levels" / "Channels" / "Integrity" sections. A regression dropping that
 * specific branch is a render-level defect with no pure-function surface to
 * pin it against — closing that residual gap requires a Compose
 * semantics-tree assertion (`createComposeRule`), which is wired in this repo
 * only for instrumented `androidTest` (device/emulator), not for the plain
 * JVM `test` source set exercised here. Introducing that dependency into
 * `test/` is out of scope for this fix (task directive: match the existing
 * toolchain, do not add a new one for a single test). This file pins the
 * strongest regression coverage achievable without that addition; the
 * caller-guarded render-level gap is flagged for the Regent as a residual
 * follow-up, not silently left uncovered.
 */
class AssayDsdWithholdingRegressionTest {

    /** A DSD [AssayResult] that pathologically carries non-degenerate
     *  measurement values — the shape production never emits (Gate 1's DSD
     *  branch returns before any accumulator runs), constructed here solely
     *  to prove withholding keys on [AssayResult.isDsd], not on the values
     *  happening to be class-defaults. */
    private fun dsdResultWithVividMeasurements() = AssayResult(
        sealed = true,
        isDsd = true,
        dsdFormatLabel = "DSD64 / 2.8224 MHz / 1-bit",
        // Tier 1 — time-domain: all vivid, non-default.
        effectiveBitDepthStrict = 24,
        effectiveBitDepthFloor = 20,
        monoInStereo = false,
        outOfPhase = true,
        clippedSampleCount = 4_200L,
        longestClippedRunSamples = 12L,
        dcOffsetPerChannel = listOf(0.0055, -0.0031),
        peakLinear = 0.99, // ~-0.1 dBFS — a hot peak, not silence
        rmsLinear = 0.25, // ~-12.0 dBFS — a real level, not silence
        crestFactor = 3.96, // real crest factor, not the guarded 0.0
        leadingSilenceFrames = 500L,
        trailingSilenceFrames = 900L,
        interChannelCorrelation = 0.42,
        framesDecoded = 1_000_000L,
        // Tier 2 — spectral & loudness: all vivid, non-default.
        spectralEdgeHz = 20_000.0,
        spectralEdgeFloorDbfs = -130.0,
        noiseFloorDbfs = -95.0,
        integratedLoudnessLufs = -14.2,
        loudnessRangeLu = 6.8,
        truePeakDbtp = -0.3,
    )

    @Test
    fun `resolution and bandwidth self-guarding rows withhold for DSD despite vivid values`() {
        val result = dsdResultWithVividMeasurements()
        assertNull(AssayRowFormat.effectiveBitDepthRowValue(result))
        assertNull(AssayRowFormat.effectiveBandwidthRowValue(result))
        assertNull(AssayRowFormat.spectralEdgeRowValue(result))
        assertNull(AssayRowFormat.noiseFloorRowValue(result))
    }

    @Test
    fun `dynamics and levels self-guarding rows withhold for DSD despite vivid values`() {
        val result = dsdResultWithVividMeasurements()
        assertNull(AssayRowFormat.integratedLoudnessRowValue(result))
        assertNull(AssayRowFormat.loudnessRangeRowValue(result))
        assertNull(AssayRowFormat.truePeakRowValue(result))
    }
}
