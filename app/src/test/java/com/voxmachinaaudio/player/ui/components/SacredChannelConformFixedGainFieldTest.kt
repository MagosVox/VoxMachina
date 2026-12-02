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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 fold 2 (W3): the card's gain naming is keyed on the render truth's own
 * `channelConformFixedGain`, not on a regime selection. Derives the row exactly as `RenderPipelineCard` does
 * (`deriveSacredChannelConform(..., wideFixedGain = pcmRender.channelConformFixedGain)`); the composable's single call line is
 * verified by read (no JVM Compose harness). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class SacredChannelConformFixedGainFieldTest {

    private fun render(fixed: Boolean) = RenderTruth.PcmRender(
        outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = null, resampleRatio = null,
        channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO), headroomDb = null,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING, channelConformFixedGain = fixed,
    )

    private fun row(render: RenderTruth.PcmRender) = deriveSacredChannelConform(
        render.channelTransforms, 6, render.dsdiffChannelOrderWitnessed, wideFixedGain = render.channelConformFixedGain,
    )!!.value

    /**
     * TA1 (what tested): Builds a PcmRender for a 5.1 source with [DOWNMIX_TO_STEREO] and no regime selection anywhere (the
     *   scan-time-spec fallback scenario: nothing but the render truth is in hand), once with `channelConformFixedGain =
     *   true` and once false (the default), and derives the row as the card does; requires the gain "-7.7 dB" named on the
     *   first and absent on the second; the field defaults to false.
     * TA2 (user-observable): A Wide listener whose track started on the fallback path still sees the fixed gain the Engine
     *   applied on the Pipeline Card; a Source Matching downmix never shows one. The fidelity readout is never incomplete.
     * TA3 (semantics): Chosen Measure I-6 and charter fidelity truth (the card names what the conform wrote, carried on the
     *   same render truth as the stages, not on a second carrier that can be null).
     */
    @Test
    fun `the card names the gain from the render truth alone`() {
        assertEquals("5.1 \u2192 stereo \u00b7 LFE dropped \u00b7 \u22127.7 dB", row(render(true)))
        assertEquals("5.1 \u2192 stereo \u00b7 LFE dropped", row(render(false)))
        assertFalse(render(false).channelConformFixedGain)
        assertTrue(render(true).channelConformFixedGain)
    }
}
