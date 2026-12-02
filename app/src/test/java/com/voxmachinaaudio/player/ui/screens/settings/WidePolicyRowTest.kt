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

package com.voxmachinaaudio.player.ui.screens.settings

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U4, row half): the Wide policy row's disabled reason, from the real
 * [widePolicyRowDisabledReason] that the row reads. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WidePolicyRowTest {

    private val raw: DescriptorProfile = TestProfiles.alt2S24().copy(formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA)

    /**
     * TA1 (what tested): `widePolicyRowDisabledReason` for an all-RAW list (the exact reason sentence), an unread EMPTY
     *   list (null), a PCM list (null), a mono-only PCM DAC (null) and a RAW+PCM list (null).
     * TA2 (user-observable): The Wide row is greyed with "This DAC offers no PCM output, which Wide requires." only on a
     *   DAC witnessed to offer no PCM; it stays selectable before the DAC's profiles are read and on a mono-only DAC.
     * TA3 (semantics): Chosen Measure I-7 (unread profiles never disable the row) and F-I-6 (a); the Modulated row's
     *   disabledReason precedent.
     */
    @Test
    fun `the wide row is greyed only on a witnessed PCM less DAC`() {
        assertEquals("This DAC offers no PCM output, which Wide requires.", widePolicyRowDisabledReason(listOf(raw)))
        assertNull(widePolicyRowDisabledReason(emptyList()))
        assertNull(widePolicyRowDisabledReason(listOf(TestProfiles.alt2S24())))
        assertNull(widePolicyRowDisabledReason(listOf(TestProfiles.alt2S24().copy(channelCount = 1))))
        assertNull(widePolicyRowDisabledReason(listOf(raw, TestProfiles.alt1S16())))
    }
}
