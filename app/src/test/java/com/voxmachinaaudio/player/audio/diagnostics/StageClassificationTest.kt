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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Canonical-table tests for [StageClassification].
 *
 * Every value of [DspStage] gets one explicit assertion. The exhaustive
 * `when` over `DspStage` in the test guarantees that adding a new stage to
 * the enum without adding a corresponding test row produces a compile
 * error in this file — the canonical table cannot grow silently.
 *
 * Created in Phase 0.5 of the Constitutional Amendment alongside the
 * `StageClassification` artifact itself. Pinned per Captain-General
 * third-pass ruling: the canonical classification table is named, pinned,
 * and tested before Phase I begins.
 */
class StageClassificationTest {

    @Test
    fun `every DspStage has the canonical tier per Codex Entry XXI`() {
        // Per-stage assertions, listed in DspStage declaration order.
        // Adding a stage to DspStage WITHOUT adding a row here is caught by
        // the exhaustive when in `verifyAllStagesCovered` below at compile time.
        assertEquals(StageTier.BIT_PERFECT, StageClassification.classify(DspStage.SOURCE_DECODE))
        assertEquals(StageTier.BIT_PERFECT, StageClassification.classify(DspStage.MONO_TO_STEREO))
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.DOWNMIX_TO_STEREO))
        // Chosen Measure G1 fold 3: the mono fold sums two channels, non-bijective.
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.STEREO_TO_MONO_FOLD))
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.DSD_TO_PCM_DECIMATION))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.HEADROOM_APPLIER))
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.EQUALIZER))
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.CONVOLVER))
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.CROSSFEED))
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.AUDITORY_COMPENSATION))
        // Basshead's Benediction G2b: the tempered stage shapes content.
        assertEquals(StageTier.DSP_ACTIVE, StageClassification.classify(DspStage.TEMPERED))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.RESAMPLER_IRON_FURNACE))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.PCM_PACKER_DITHERED))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.PCM_PACKER_S32_LE))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.APPLY_GAIN_DITHERED))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.APPLY_GAIN_S32))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.CHANNEL_BALANCE))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.DVC_GAIN))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.DUCKING))
        assertEquals(StageTier.BIT_PERFECT, StageClassification.classify(DspStage.INTEGER_BYPASS))
        assertEquals(StageTier.BIT_PERFECT, StageClassification.classify(DspStage.DSD_NATIVE))
        assertEquals(StageTier.LOSSLESS_PROCESSING, StageClassification.classify(DspStage.DOP_TRANSPORT))
        // Rite of the Shaped Bit, Gate 2-A: the modulation stage has its own tier (F-C).
        assertEquals(StageTier.DSD_MODULATED, StageClassification.classify(DspStage.PCM_TO_DSD_MODULATION))
    }

    @Test
    fun `every DspStage value is reachable by the test (compile-time enforcement)`() {
        // Exhaustive when forces a compile error if a new DspStage value is
        // added without a corresponding test row above. This is the
        // mechanical guarantee that the canonical table cannot grow
        // silently — the test file IS part of the canonical surface.
        for (stage in DspStage.entries) {
            val expected: StageTier = when (stage) {
                DspStage.SOURCE_DECODE -> StageTier.BIT_PERFECT
                DspStage.MONO_TO_STEREO -> StageTier.BIT_PERFECT
                DspStage.DOWNMIX_TO_STEREO -> StageTier.DSP_ACTIVE
                DspStage.STEREO_TO_MONO_FOLD -> StageTier.DSP_ACTIVE
                DspStage.DSD_TO_PCM_DECIMATION -> StageTier.DSP_ACTIVE
                DspStage.HEADROOM_APPLIER -> StageTier.LOSSLESS_PROCESSING
                DspStage.EQUALIZER -> StageTier.DSP_ACTIVE
                DspStage.CONVOLVER -> StageTier.DSP_ACTIVE
                DspStage.CROSSFEED -> StageTier.DSP_ACTIVE
                DspStage.AUDITORY_COMPENSATION -> StageTier.DSP_ACTIVE
                DspStage.TEMPERED -> StageTier.DSP_ACTIVE
                DspStage.RESAMPLER_IRON_FURNACE -> StageTier.LOSSLESS_PROCESSING
                DspStage.PCM_PACKER_DITHERED -> StageTier.LOSSLESS_PROCESSING
                DspStage.PCM_PACKER_S32_LE -> StageTier.LOSSLESS_PROCESSING
                DspStage.APPLY_GAIN_DITHERED -> StageTier.LOSSLESS_PROCESSING
                DspStage.APPLY_GAIN_S32 -> StageTier.LOSSLESS_PROCESSING
                DspStage.CHANNEL_BALANCE -> StageTier.LOSSLESS_PROCESSING
                DspStage.DVC_GAIN -> StageTier.LOSSLESS_PROCESSING
                DspStage.DUCKING -> StageTier.LOSSLESS_PROCESSING
                DspStage.INTEGER_BYPASS -> StageTier.BIT_PERFECT
                DspStage.DSD_NATIVE -> StageTier.BIT_PERFECT
                DspStage.DOP_TRANSPORT -> StageTier.LOSSLESS_PROCESSING
                DspStage.PCM_TO_DSD_MODULATION -> StageTier.DSD_MODULATED
            }
            assertEquals(
                "StageClassification.classify($stage) must equal $expected",
                expected,
                StageClassification.classify(stage),
            )
        }
    }

    @Test
    fun `BIT_PERFECT stages are exactly the bijective set`() {
        val bpStages = DspStage.entries.filter { StageClassification.classify(it) == StageTier.BIT_PERFECT }
        assertEquals(
            setOf(
                DspStage.SOURCE_DECODE,
                DspStage.MONO_TO_STEREO,
                DspStage.INTEGER_BYPASS,
                DspStage.DSD_NATIVE,
            ),
            bpStages.toSet(),
        )
    }

    /**
     * TA1 (what tested): Filters every [DspStage] by its classified tier and asserts the DSD_MODULATED
     *   tier holds exactly [DspStage.PCM_TO_DSD_MODULATION]; asserts that stage is in none of the
     *   BIT_PERFECT / DSP_ACTIVE / LOSSLESS_PROCESSING sets.
     * TA2 (user-observable): The modulated-DSD session is never labelled bit-perfect nor merely
     *   "DSP active": it carries its own tier on every surface that reads the classification.
     * TA3 (semantics): The F-C ruling (Regent 2026-10-22: modulation is its own tier) as encoded in
     *   [StageClassification]; `Doctrine/test_attestation_charter.md`.
     */
    @Test
    fun `DSD_MODULATED stages are exactly the modulation stage and in no other tier`() {
        val modulated = DspStage.entries.filter { StageClassification.classify(it) == StageTier.DSD_MODULATED }
        assertEquals(setOf(DspStage.PCM_TO_DSD_MODULATION), modulated.toSet())
        for (tier in listOf(StageTier.BIT_PERFECT, StageTier.DSP_ACTIVE, StageTier.LOSSLESS_PROCESSING)) {
            val members = DspStage.entries.filter { StageClassification.classify(it) == tier }
            assertEquals("$tier must not contain the modulation stage", false, DspStage.PCM_TO_DSD_MODULATION in members)
        }
    }

    @Test
    fun `DSP_ACTIVE stages are exactly the interpretive set`() {
        val dspStages = DspStage.entries.filter { StageClassification.classify(it) == StageTier.DSP_ACTIVE }
        assertEquals(
            setOf(
                DspStage.DOWNMIX_TO_STEREO,
                DspStage.STEREO_TO_MONO_FOLD,
                DspStage.DSD_TO_PCM_DECIMATION,
                DspStage.EQUALIZER,
                DspStage.CONVOLVER,
                DspStage.CROSSFEED,
                DspStage.AUDITORY_COMPENSATION,
                DspStage.TEMPERED,
            ),
            dspStages.toSet(),
        )
    }
}
