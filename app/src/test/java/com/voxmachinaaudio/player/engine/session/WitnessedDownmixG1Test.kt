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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.StageClassification
import com.voxmachinaaudio.player.audio.diagnostics.StageTier
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate 1 regression suite for the Rite of the Witnessed Downmix.
 *
 * Covers:
 *  G1-T1 — [channelTransformStages] emits [DspStage.DOWNMIX_TO_STEREO] when
 *          [TransformationRequirement.DOWNMIX_TO_STEREO] is present.
 *  G1-T2 — [channelTransformStages] emits [DspStage.MONO_TO_STEREO] when
 *          [TransformationRequirement.DUPLICATE_MONO_TO_STEREO] is present.
 *  G1-T3 — [channelTransformStages] returns an empty list for an empty
 *          requirements list.
 *  G1-T4 — [channelTransformStages] returns an empty list when only
 *          [TransformationRequirement.RESAMPLE] is present (phase-1, not a
 *          channel-shape requirement — no channel-transform stage applies).
 *  G1-T5 — [channelTransformStages] never returns both stages for a real
 *          admission outcome, but the pure function itself does not enforce
 *          exclusivity; feeding both requirements returns both stages
 *          individually. See KDoc below for why production never exercises
 *          this shape.
 *  G1-T6 — [StageClassification.classify] of [DspStage.DOWNMIX_TO_STEREO] is
 *          [StageTier.DSP_ACTIVE] (INV-WD4).
 *
 * Tests [channelTransformStages] directly — the extracted top-level pure
 * function that [SessionFactory.createSession]'s FLOAT path calls to
 * compose its phase-0 channel-transform `dspChain` entries. This reaches
 * the actual production wiring (not a predicate reimplementation):
 * `SessionFactory.createSession` itself is never invoked in unit tests
 * (requires live USB descriptors — the same limitation
 * [TrueMirrorGate1Test] G1-T8 and `SealedHeresyAmendmentFloatIntegrityTest`
 * confess on record), but the extraction means this suite exercises the
 * real composition logic rather than a copy of it.
 *
 * No Android USB dependencies — all tests run in JVM.
 * Rite of the Witnessed Downmix campaign document §IV Scope 6.
 */
class WitnessedDownmixG1Test {

    // ---- G1-T1: DOWNMIX_TO_STEREO requirement → DOWNMIX_TO_STEREO stage ----

    /**
     * G1-T1: When `channelTransforms` contains
     * [TransformationRequirement.DOWNMIX_TO_STEREO], [DspStage.DOWNMIX_TO_STEREO]
     * is present in the returned stage list.
     */
    @Test
    fun g1t1_downmixRequirement_emitsDownmixStage() {
        val channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO)
        val stages = channelTransformStages(channelTransforms)
        assertTrue("DOWNMIX_TO_STEREO must be in stages", DspStage.DOWNMIX_TO_STEREO in stages)
        assertEquals("Only the downmix stage should be present", listOf(DspStage.DOWNMIX_TO_STEREO), stages)
    }

    // ---- G1-T2: DUPLICATE_MONO_TO_STEREO requirement → MONO_TO_STEREO stage --

    /**
     * G1-T2: When `channelTransforms` contains
     * [TransformationRequirement.DUPLICATE_MONO_TO_STEREO], [DspStage.MONO_TO_STEREO]
     * is present in the returned stage list. Mirrors the True Mirror G1-T8
     * predicate, now asserted against the real production function.
     */
    @Test
    fun g1t2_monoDupeRequirement_emitsMonoToStereoStage() {
        val channelTransforms = listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
        val stages = channelTransformStages(channelTransforms)
        assertTrue("MONO_TO_STEREO must be in stages", DspStage.MONO_TO_STEREO in stages)
        assertEquals("Only the mono-to-stereo stage should be present", listOf(DspStage.MONO_TO_STEREO), stages)
    }

    // ---- G1-T3: empty requirements list → empty stage list ------------------

    /**
     * G1-T3: An empty `channelTransforms` list (source admitted with no
     * channel-shape transform) yields an empty stage list.
     */
    @Test
    fun g1t3_emptyRequirements_emitsNoStages() {
        val stages = channelTransformStages(emptyList())
        assertTrue("No stages expected for empty requirements", stages.isEmpty())
    }

    // ---- G1-T4: RESAMPLE-only requirements list → empty stage list ----------

    /**
     * G1-T4: [TransformationRequirement.RESAMPLE] is a phase-1 rate-shape
     * requirement, not a phase-0 channel-shape requirement. A requirements
     * list containing only RESAMPLE yields an empty channel-transform stage
     * list — resampling's own stage ([DspStage.RESAMPLER_IRON_FURNACE]) is
     * composed elsewhere in `SessionFactory`'s `dspChain` `buildList`, not by
     * this function.
     */
    @Test
    fun g1t4_resampleOnlyRequirements_emitsNoChannelStages() {
        val channelTransforms = listOf(TransformationRequirement.RESAMPLE)
        val stages = channelTransformStages(channelTransforms)
        assertTrue("RESAMPLE alone must not emit a channel-transform stage", stages.isEmpty())
    }

    // ---- G1-T5: both requirements fed together — pure-function shape --------

    /**
     * G1-T5: [channelTransformStages] is a pure mapping; it does not itself
     * enforce that the two channel-shape requirements are mutually
     * exclusive. Feeding both [TransformationRequirement.DUPLICATE_MONO_TO_STEREO]
     * and [TransformationRequirement.DOWNMIX_TO_STEREO] returns both
     * [DspStage.MONO_TO_STEREO] and [DspStage.DOWNMIX_TO_STEREO].
     *
     * `SourceAdmissionPolicy` cannot actually emit both requirements for the
     * same source in production — a source is either 1ch (mono fan-out
     * eligible) or >2ch (downmix eligible), never both — so this shape is
     * never reached end-to-end. This test documents the function's honest
     * boundary rather than asserting a production invariant that belongs to
     * `SourceAdmissionPolicy`, not to this pure stage-composition helper.
     */
    @Test
    fun g1t5_bothRequirements_emitsBothStages_functionDoesNotEnforceExclusivity() {
        val channelTransforms = listOf(
            TransformationRequirement.DUPLICATE_MONO_TO_STEREO,
            TransformationRequirement.DOWNMIX_TO_STEREO,
        )
        val stages = channelTransformStages(channelTransforms)
        assertTrue("MONO_TO_STEREO must be present", DspStage.MONO_TO_STEREO in stages)
        assertTrue("DOWNMIX_TO_STEREO must be present", DspStage.DOWNMIX_TO_STEREO in stages)
        assertEquals(2, stages.size)
    }

    // ---- G1-T6: classify(DOWNMIX_TO_STEREO) == DSP_ACTIVE (INV-WD4) ---------

    /**
     * G1-T6: [StageClassification.classify] of [DspStage.DOWNMIX_TO_STEREO]
     * is [StageTier.DSP_ACTIVE].
     *
     * INV-WD4 (campaign doc §VI) additionally requires the Codex Entry XXI
     * row's tier label to equal this classification. The Codex table
     * (`CodexScreen.kt`'s "Source-side transforms" section,
     * `CodexTableRow("Multichannel → Stereo downmix (fixed matrix)", "DSP", ...)`)
     * is a Compose UI string literal, not programmatically assertable from a
     * JVM unit test without a Compose harness. This assertion covers the
     * code-side half of INV-WD4 (the canonical classification is DSP_ACTIVE);
     * the Codex row's `"DSP"` tier string is the doc-side half, verified by
     * inspection at gate close per `StageClassification.kt`'s own "Adding a
     * new stage" ceremony (step 4: "Update Codex Entry XXI to match").
     */
    @Test
    fun g1t6_classifyDownmixToStereo_isDspActive_inv_wd4() {
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.DOWNMIX_TO_STEREO))
    }
}
