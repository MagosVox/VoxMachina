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
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.ui.screens.annex.enabledDepths
import com.voxmachinaaudio.player.ui.screens.annex.enabledRates
import org.junit.Assert.*
import org.junit.Test

class WideOutputPickerModelTest {
    private fun profile(alt: Int, rate: Int, depth: Int) = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = alt, endpointAddress = 0x01, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = depth / 8,
        bitResolution = depth, maxPacketSize = 1024, sampleRates = setOf(rate),
    )

    /**
     * TA1: Builds two admitted alternatives (48k/16 and 96k/24) through the real picker derivation,
     *   then queries the Annex co-satisfiability helpers; mixed pairs must not be offered as enabled.
     * TA2: The listener cannot accidentally choose a rate/depth combination the DAC cannot carry together.
     * TA3: Wide Measure I3: pair admission precedes selection; Annex co-satisfiability is reused.
     */
    @Test fun choices_keep_rate_and_depth_on_one_admitted_alternate() {
        val pairs = widePickerAdmittedPairs(listOf(profile(1, 48_000, 16), profile(2, 96_000, 24)), DeviceQuirkRegistry.DEFAULT)
        assertEquals(listOf(48_000, 96_000), pairs.advertisedRates)
        assertEquals(setOf(96_000), enabledRates(pairs, 24))
        assertEquals(setOf(16), enabledDepths(pairs, 48_000))
        assertFalse(pairs.pairs.contains(48_000 to 24))
    }

    /**
     * TA1: Pairs DAC B's published identity with DAC A's loaded choice, then detaches, then matches A.
     * TA2: A detached or newly attached DAC does not show another model's saved choices as ready to edit.
     * TA3: Wide Measure I1/I2: preferences are keyed to the attached DAC and published coherently.
     */
    @Test fun identity_mismatch_and_detach_hold_the_picker_off() {
        val stored = WideOutputTargetState(10, 20, WideOutputTarget(96_000, 24))
        assertFalse(WideTargetInputs(stored, vendorId = 30, productId = 40).ready)
        assertFalse(WideTargetInputs(stored).ready)
        assertTrue(WideTargetInputs(stored, vendorId = 10, productId = 20).ready)
    }
}
