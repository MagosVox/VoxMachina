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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U7b): the transform summary of a Wide mono-wire admission. Drives the real
 * [OneFilePlaybackOrchestrator.deriveTransformSummary]. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class TransformSummaryFoldTest {

    private fun requires(vararg requirements: TransformationRequirement) = SourceAdmissionResult.RequiresTransformation(
        requirements = requirements.toList(),
        reasons = listOf(AdmissionReason.CHANNEL_COUNT_MATCH),
    )

    /**
     * TA1 (what tested): `deriveTransformSummary` for [DOWNMIX_TO_STEREO, FOLD_TO_MONO] (a 3.0 or 5.1 source on a mono
     *   wire) asserts exactly "Downmix to stereo, then fold to mono"; for [FOLD_TO_MONO] alone (a stereo source) asserts a
     *   summary that names the fold and does not say "stereo downmix"; for [DOWNMIX_TO_STEREO] alone asserts it is the
     *   downmix label (unchanged), and [DUPLICATE_MONO_TO_STEREO] is unchanged.
     * TA2 (user-observable): The playback summary of a surround track on a mono-only DAC reads as what happened, in order
     *   (mixed down to stereo, then folded to mono), not as a bare "Fold to mono" that hides the downmix.
     * TA3 (semantics): Chosen Measure G-4 (disclosure order: DOWNMIX_TO_STEREO then FOLD_TO_MONO) and fidelity truth.
     */
    @Test
    fun `a surround source on the mono wire is summarised as a downmix then a fold`() {
        val both = OneFilePlaybackOrchestrator.deriveTransformSummary(
            requires(TransformationRequirement.DOWNMIX_TO_STEREO, TransformationRequirement.FOLD_TO_MONO),
        )
        assertEquals("Downmix to stereo, then fold to mono", both)

        val foldOnly = OneFilePlaybackOrchestrator.deriveTransformSummary(requires(TransformationRequirement.FOLD_TO_MONO))!!
        assertTrue(foldOnly, foldOnly.lowercase().contains("fold to mono"))
        assertFalse(foldOnly, foldOnly.lowercase().contains("downmix"))

        assertEquals(
            TransformationRequirement.DOWNMIX_TO_STEREO.label,
            OneFilePlaybackOrchestrator.deriveTransformSummary(requires(TransformationRequirement.DOWNMIX_TO_STEREO)),
        )
        assertEquals(
            "Duplicate mono to stereo",
            OneFilePlaybackOrchestrator.deriveTransformSummary(requires(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)),
        )
    }
}
