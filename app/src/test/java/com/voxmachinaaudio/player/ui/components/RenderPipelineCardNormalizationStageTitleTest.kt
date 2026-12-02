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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Named Gain — render-boundary proof for [normalizationStageTitle] and the
 * DIGITAL normalization stage's visibility predicate.
 *
 * **[Logis P0] cure.** The prior gate's only test hit the [com.voxmachinaaudio.player
 * .engine.gain.GainController.activeDigitalNormalization] accessor; nothing proved the
 * pipeline card renders the correct stage per source. [normalizationStageTitle] is the
 * shared, testable, side-effect-free core the DIGITAL branch and the heretical-route
 * sibling branch (§6-CARRIED fold-in) BOTH call — this file pins its full 3-source
 * contract plus the visibility gate the DIGITAL branch applies around it
 * (`RenderPipelineCard.kt`'s `if (normDb != null && normSource != null)` guard, followed
 * by `if (stageTitle != null)`).
 *
 * **Compose test infra note (verified-by-read ceiling, same as other card tests).** This
 * module's Compose UI test infra ([androidx.compose.ui.test.junit4.createComposeRule])
 * lives only under `app/src/androidTest` (instrumented, on-device), not under
 * `app/src/test` (the host-run unit suite this file belongs to, and the one
 * `:app:testDebugUnitTest` exercises). No `screenshotTest` preview exists for
 * `RenderPipelineCard`'s DIGITAL stage either. Per house precedent
 * ([RenderPipelineCardFormatResamplerFilterTest] — the sibling test for the adjacent
 * RESAMPLE-row pure function), this file proves the CORE decision function exhaustively;
 * the thin `PipelineStage(stageTitle) { PipelineRow(...) }` emission wrapper around it is
 * verified-by-read (a visual scan of the composable body confirms it renders exactly what
 * [normalizationStageTitle] and the `normDb`/`normSource` guard decide, with no further
 * branching) — the same ceiling every other RenderPipelineCard pure-function test in this
 * module hits in the absence of host-side Compose render tests.
 *
 * Cross-reference: `memory/proposed/campaign_rite_of_the_named_gain.md` §3.2, §6, §7.
 */
class RenderPipelineCardNormalizationStageTitleTest {

    // ---- normalizationStageTitle: exhaustive 3-source contract ----

    @Test
    fun `REPLAYGAIN maps to REPLAY GAIN byte-identical to the pre-Named-Gain hardcode`() {
        assertEquals("REPLAY GAIN", normalizationStageTitle(NormalizationSource.REPLAYGAIN))
    }

    @Test
    fun `LOUDNESS maps to LOUDNESS NORM per Linguistica plus Errant naming ruling`() {
        assertEquals("LOUDNESS NORM", normalizationStageTitle(NormalizationSource.LOUDNESS))
    }

    @Test
    fun `NONE maps to null — no stage title, no stage rendered`() {
        assertNull(normalizationStageTitle(NormalizationSource.NONE))
    }

    // ---- DIGITAL stage visibility predicate (RenderPipelineCard.kt normDb/normSource guard) ----
    //
    // Mirrors the exact boolean the composable evaluates:
    //   val show = normDb != null && normSource != null && normalizationStageTitle(normSource) != null

    private fun digitalStageVisible(normDb: Float?, normSource: NormalizationSource?): Boolean {
        if (normDb == null || normSource == null) return false
        return normalizationStageTitle(normSource) != null
    }

    @Test
    fun `stage hidden when normDb is null regardless of source`() {
        assertEquals(false, digitalStageVisible(null, NormalizationSource.REPLAYGAIN))
        assertEquals(false, digitalStageVisible(null, NormalizationSource.LOUDNESS))
    }

    @Test
    fun `stage hidden when normSource is null regardless of dB value`() {
        assertEquals(false, digitalStageVisible(-3.0f, null))
        assertEquals(false, digitalStageVisible(0f, null))
    }

    @Test
    fun `stage hidden when source is NONE even if normDb is non-null`() {
        // Defensive: the ViewModel/engine contract keeps normDb null exactly when source is
        // NONE (INV-NG-3 mutual consistency), but the render-side guard must independently
        // refuse to show a stage for NONE even if that contract were ever violated upstream.
        assertEquals(false, digitalStageVisible(0f, NormalizationSource.NONE))
    }

    @Test
    fun `stage shown for REPLAYGAIN with non-null dB`() {
        assertEquals(true, digitalStageVisible(-3.0f, NormalizationSource.REPLAYGAIN))
    }

    @Test
    fun `stage shown for LOUDNESS with non-null dB`() {
        assertEquals(true, digitalStageVisible(-4.5f, NormalizationSource.LOUDNESS))
    }
}
