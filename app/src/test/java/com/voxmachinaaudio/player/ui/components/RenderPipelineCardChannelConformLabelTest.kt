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

import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Witnessed Downmix — Gate G2 — render-boundary proof for
 * [deriveSacredChannelConform], the sacred Pipeline Card's CHANNEL CONFORM row derivation.
 *
 * Mirrors [RenderPipelineCardFormatResamplerFilterTest] / [RenderPipelineCardNormalizationStageTitleTest]
 * house convention: the composable calls [deriveSacredChannelConform] directly (`internal`,
 * same package), so this file exercises the REAL function under test — Compact III Law XIV
 * (path-level proof; primitive-helper tests prove nothing about the boundary). The thin
 * `if (conform != null) { PipelineStage("CHANNEL CONFORM") { ... } }`
 * emission wrapper around it in `RenderPipelineCard.kt` is verified-by-read (a visual scan
 * confirms it renders exactly what [deriveSacredChannelConform] decides, with no further
 * branching) — the same ceiling every other RenderPipelineCard pure-function test in this
 * module hits in the absence of host-side Compose render tests.
 *
 * Cross-reference: `memory/proposed/campaign_rite_of_the_witnessed_downmix_g2.md` §I.
 */
class RenderPipelineCardChannelConformLabelTest {

    // ---- 5.1 downmix ----

    @Test
    fun `5_1 source with DOWNMIX_TO_STEREO yields Downmix row with LFE-dropped value and order caveat`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            sourceChannelCount = 6,
        )
        assertEquals(
            SacredChannelConform(label = "Downmix", value = "5.1 → stereo · LFE dropped", showOrderCaveat = true),
            result,
        )
    }

    // ---- 3.0 downmix ----

    @Test
    fun `3_0 source with DOWNMIX_TO_STEREO yields Downmix row with order caveat`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            sourceChannelCount = 3,
        )
        assertEquals(
            SacredChannelConform(label = "Downmix", value = "3.0 → stereo", showOrderCaveat = true),
            result,
        )
    }

    // ---- Mono fan-out ----

    /**
     * Mono fan-out is a lossless per-channel duplication, not a downmix — no channel-order
     * ambiguity to caveat (a single channel duplicated to two has no order to assume).
     */
    @Test
    fun `Mono source with DUPLICATE_MONO_TO_STEREO yields Duplicate row with no order caveat`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO),
            sourceChannelCount = 1,
        )
        assertEquals(
            SacredChannelConform(label = "Duplicate", value = "Mono → stereo", showOrderCaveat = false),
            result,
        )
    }

    // ---- Empty requirements → null (hidden, INV-G2-1) ----

    @Test
    fun `empty channelTransforms yields null — stage hidden for BP-stereo-direct sessions`() {
        assertNull(deriveSacredChannelConform(channelTransforms = emptyList(), sourceChannelCount = 2))
    }

    /** RESAMPLE alone (a phase-1 rate-shape requirement) carries no channel-shape row either. */
    @Test
    fun `RESAMPLE-only channelTransforms yields null`() {
        assertNull(
            deriveSacredChannelConform(
                channelTransforms = listOf(TransformationRequirement.RESAMPLE),
                sourceChannelCount = 2,
            ),
        )
    }

    // ---- Both-flavors-impossible note ----

    /**
     * [TransformationRequirement.DUPLICATE_MONO_TO_STEREO] and
     * [TransformationRequirement.DOWNMIX_TO_STEREO] can never both appear in the same session's
     * `channelTransforms` in production: `SourceAdmissionPolicy.evaluateChannelCount`
     * (`:123-180`) is a single exhaustive `when` over `(sourceChannels, targetChannels)` whose
     * mono-dupe branch (`sourceChannels == 1 && targetChannels == 2`) and downmix branch
     * (`sourceChannels > targetChannels`) are structurally disjoint on `sourceChannels` — never
     * both true for one source. This test documents [deriveSacredChannelConform]'s own honest
     * boundary for the (structurally unreachable) both-present shape: it checks mono-dupe first
     * and returns early, so a hypothetical list containing both requirements reports only the
     * mono-dupe row rather than crashing or silently picking an undefined branch.
     */
    @Test
    fun `both requirements present — function checks mono-dupe first, unreachable in production per SourceAdmissionPolicy`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(
                TransformationRequirement.DUPLICATE_MONO_TO_STEREO,
                TransformationRequirement.DOWNMIX_TO_STEREO,
            ),
            sourceChannelCount = 1,
        )
        assertEquals(
            SacredChannelConform(label = "Duplicate", value = "Mono → stereo", showOrderCaveat = false),
            result,
        )
    }

    // ---- Unsupported/fallback channel count under DOWNMIX_TO_STEREO ----

    /**
     * A channel count that [com.voxmachinaaudio.player.audio.transform.ChannelLayout
     * .inferFromChannelCount] does not resolve to 3.0 or 5.1 falls back to a truthful generic
     * label rather than fabricating a layout. Structurally unreachable in production (
     * `DownmixSupport` already gates `DOWNMIX_TO_STEREO` emission on a supported layout), but the
     * pure function must not crash on it.
     */
    @Test
    fun `unsupported channel count under DOWNMIX_TO_STEREO falls back to generic label`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            sourceChannelCount = 4,
        )
        assertEquals(
            SacredChannelConform(label = "Downmix", value = "4ch → stereo", showOrderCaveat = true),
            result,
        )
    }

    // ---- §III.5 confession collapse (Gate 2, Rite of the Witnessed Channel Order) ----

    /**
     * A DSDIFF file whose declared channel order the resolver actually WITNESSED (resolved)
     * must report `orderWitnessed = true` — collapsing the caveat onto the unconditional
     * "Assumed" text for this cohort would be a fresh lie (charter §I.1). The row TEXT is
     * decided by the composable from this flag; this test proves the flag itself, per Compact
     * III Law XIV (real function, not a primitive helper).
     */
    @Test
    fun `witnessed DSDIFF declared order sets orderWitnessed true on the Downmix conform`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            sourceChannelCount = 6,
            dsdiffChannelOrderWitnessed = true,
        )
        assertEquals(
            SacredChannelConform(
                label = "Downmix",
                value = "5.1 → stereo · LFE dropped",
                showOrderCaveat = true,
                orderWitnessed = true,
            ),
            result,
        )
    }

    /**
     * The default/null cohort (DSF, WavPack, or a DFF with no witnessed order) must keep
     * `orderWitnessed = false` — the pre-Gate-2 "Assumed (channel count only)" wording stays
     * unchanged for every session that did not pass an explicit witness.
     */
    @Test
    fun `absent dsdiffChannelOrderWitnessed argument defaults orderWitnessed false`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            sourceChannelCount = 6,
        )
        assertEquals(false, result?.orderWitnessed)
    }

    /** Mono fan-out carries no order caveat at all — the witness flag is moot (never rendered). */
    @Test
    fun `witnessed flag is ignored for the mono fan-out — no order caveat to carry it`() {
        val result = deriveSacredChannelConform(
            channelTransforms = listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO),
            sourceChannelCount = 1,
            dsdiffChannelOrderWitnessed = true,
        )
        assertEquals(
            SacredChannelConform(label = "Duplicate", value = "Mono → stereo", showOrderCaveat = false),
            result,
        )
    }

    // ---- Exhaustiveness tripwire ----

    /**
     * Closes the accidental-equivalence gap: without this tripwire, a future phase-0
     * channel-shape [TransformationRequirement] could be added to the enum without a matching
     * [deriveSacredChannelConform] branch, leaving its conform silently unwitnessed on the card.
     */
    @Test
    fun `every phase-0 TransformationRequirement yields a non-null conform`() {
        val phaseZeroRequirements = TransformationRequirement.entries.filter { it.phase == 0 }
        assertTrue(
            "At least one phase-0 requirement must exist to exercise this tripwire",
            phaseZeroRequirements.isNotEmpty(),
        )
        for (requirement in phaseZeroRequirements) {
            val result = deriveSacredChannelConform(listOf(requirement), sourceChannelCount = 6)
            assertNotNull(
                "deriveSacredChannelConform must handle phase-0 requirement $requirement " +
                    "(silently unwitnessed conform on the sacred card otherwise)",
                result,
            )
        }
    }
}
