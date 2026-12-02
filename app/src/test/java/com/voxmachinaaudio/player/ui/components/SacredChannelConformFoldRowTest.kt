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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure G1 fold 3: the interim CHANNEL CONFORM row for Wide's mono wire, driven through the real
 * [deriveSacredChannelConform] (the function the Pipeline Card composable calls). The final copy is G2's.
 */
class SacredChannelConformFoldRowTest {

    /**
     * TA1 (what tested): `deriveSacredChannelConform` with channelTransforms [FOLD_TO_MONO] for a stereo source and with
     *   [DOWNMIX_TO_STEREO, FOLD_TO_MONO] for 3-channel and 6-channel sources; asserts a non-null row labelled "Fold" whose
     *   value names a mono result ("mono"), never the stereo-downmix label, and the 5.1 row says the LFE is dropped; the
     *   order caveat is raised for the surround rows and not for stereo.
     * TA2 (user-observable): a Wide listener on a mono-only DAC sees the card say the track was folded to mono, not nothing
     *   and not a "downmix to stereo".
     * TA3 (semantics): fidelity truth (the card names what was done; charter) and INV-G2-1 (the row appears only when a
     *   channel-shape transform was applied) carried to fold 3's FOLD_TO_MONO; interim copy, final wording is G2's.
     */
    @Test
    fun `a fold to mono is shown as a fold and never as nothing or a stereo downmix`() {
        val stereo = deriveSacredChannelConform(listOf(TransformationRequirement.FOLD_TO_MONO), 2)
        assertNotNull(stereo)
        assertEquals("Fold", stereo!!.label)
        assertTrue(stereo.value, stereo.value.contains("mono"))
        assertEquals(false, stereo.showOrderCaveat)

        val both = listOf(TransformationRequirement.DOWNMIX_TO_STEREO, TransformationRequirement.FOLD_TO_MONO)
        val three = deriveSacredChannelConform(both, 3)!!
        assertEquals("Fold", three.label)
        assertTrue(three.value, three.value.contains("mono"))
        assertTrue(three.showOrderCaveat)

        val six = deriveSacredChannelConform(both, 6)!!
        assertEquals("Fold", six.label)
        assertTrue(six.value, six.value.contains("mono") && six.value.contains("LFE"))
        assertTrue(six.showOrderCaveat)
    }
}
