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
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U7a): the CHANNEL CONFORM row names the fixed gain of the Wide downmix/fold, driven
 * through the real [deriveSacredChannelConform] (the function the Pipeline Card composable calls). The dB figures are
 * hand-figured from the fixed coefficients: 0.5857864 = -4.6 dB (3.0 -> stereo), 0.41421356 = -7.7 dB (5.1 -> stereo),
 * 0.5 = -6.0 dB (stereo -> mono); combined 3.0 -> mono -10.7 dB, 5.1 -> mono -13.7 dB. The minus is U+2212.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class SacredChannelConformGainTest {

    private val minus = "−"
    private val downmix = listOf(TransformationRequirement.DOWNMIX_TO_STEREO)
    private val fold = listOf(TransformationRequirement.FOLD_TO_MONO)
    private val both = listOf(TransformationRequirement.DOWNMIX_TO_STEREO, TransformationRequirement.FOLD_TO_MONO)

    private fun value(transforms: List<TransformationRequirement>, channels: Int, wide: Boolean = true): String {
        val row = deriveSacredChannelConform(transforms, channels, wideFixedGain = wide)
        assertNotNull("$transforms/$channels", row)
        return row!!.value
    }

    /**
     * TA1 (what tested): `deriveSacredChannelConform` with `wideFixedGain = true` for [DOWNMIX_TO_STEREO] at 3 and 6
     *   channels, [FOLD_TO_MONO] at 2 channels, [DOWNMIX_TO_STEREO, FOLD_TO_MONO] at 3 and 6 channels, and
     *   [DUPLICATE_MONO_TO_STEREO]; asserts the exact value strings "3.0 -> stereo - -4.6 dB", "5.1 -> stereo - LFE
     *   dropped - -7.7 dB", "Stereo -> mono - -6.0 dB", "3.0 -> mono - -10.7 dB", "5.1 -> mono - LFE dropped - -13.7 dB"
     *   and the unchanged "Mono -> stereo" (arrows, middots and U+2212 minus as the card prints them).
     * TA2 (user-observable): A Wide listener reading the Pipeline Card sees not only that a surround or stereo track was
     *   mixed down or folded but by how much level the fixed matrix lowered it; mono-to-stereo (a lossless fan-out)
     *   carries no gain figure.
     * TA3 (semantics): Chosen Measure I-6 (the card names the fixed gain; fidelity truth - no transformation crossing a
     *   seam uninspected). The dB figures are facts of the coefficients, not editorial copy, so they are pinned.
     */
    @Test
    fun `the downmix and fold rows name the fixed gain`() {
        assertEquals("3.0 → stereo · ${minus}4.6 dB", value(downmix, 3))
        assertEquals("5.1 → stereo · LFE dropped · ${minus}7.7 dB", value(downmix, 6))
        assertEquals("Stereo → mono · ${minus}6.0 dB", value(fold, 2))
        assertEquals("3.0 → mono · ${minus}10.7 dB", value(both, 3))
        assertEquals("5.1 → mono · LFE dropped · ${minus}13.7 dB", value(both, 6))
        assertEquals("Mono → stereo", value(listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO), 1))
    }

    /**
     * TA1 (what tested): `deriveSacredChannelConform` for [DOWNMIX_TO_STEREO] at 3 and 6 channels with `wideFixedGain`
     *   false (the default: a Source Matching session) asserts the plain "3.0 -> stereo" and "5.1 -> stereo - LFE
     *   dropped" with no dB figure, while the fold row (Wide-only) keeps its gain with the flag false.
     * TA2 (user-observable): A Source Matching listener is never shown a fixed-gain figure for a normalised downmix the
     *   fixed matrix did not apply; naming a gain that was not applied would be a false statement on the card.
     * TA3 (semantics): fidelity truth (the card names only what was done); the fixed gain is Wide's alone.
     */
    @Test
    fun `a downmix not known to be Wide names no gain but a fold always does`() {
        assertEquals("3.0 → stereo", value(downmix, 3, wide = false))
        assertEquals("5.1 → stereo · LFE dropped", value(downmix, 6, wide = false))
        assertEquals("Stereo → mono · ${minus}6.0 dB", value(fold, 2, wide = false))
    }
}
