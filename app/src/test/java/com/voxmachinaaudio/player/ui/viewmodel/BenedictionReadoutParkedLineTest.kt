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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TA statement (JVM unit tier, pure function): the P2-5 per-track line. `deriveBenedictionReadout` names a heard track whose
 * low band could not be measured (parked) in its own line, keeps "awaits renewal" for the stale-only case and the plain
 * not-measured line for neither, and ignores the parked flag for every reason but NOT_MEASURED. Proves the derivation given
 * the two flags; the view model's derivation of the flags (a `findBySongId` read inside a `viewModelScope` collect in
 * `PlaybackViewModel`) is not pinned here: no existing harness reaches it without a database and the full view model.
 */
class BenedictionReadoutParkedLineTest {

    private fun line(reason: IdentityReason, stale: Boolean = false, parked: Boolean = false) =
        deriveBenedictionReadout(
            BenedictionReadoutInputs(
                enabled = true, display = TemperedDisplay(TemperedResolution.Identity(reason), 7), liveNotch = 7,
                sourceIsDsd = false, policyRefuses = false, heretical = false, demotesAtRememberedNotch = false,
                heardTrackHasStaleRow = stale, heardTrackLowBandParked = parked, gate = BenedictionGate.OPEN,
            ),
        ).heardLine

    /** TA1: parked -> the parked line; stale only -> awaits renewal; neither -> plain; the three distinct. */
    @Test
    fun `not-measured reads parked, stale or plain by its flags`() {
        val parked = line(IdentityReason.NOT_MEASURED, parked = true)
        val stale = line(IdentityReason.NOT_MEASURED, stale = true)
        val plain = line(IdentityReason.NOT_MEASURED)
        assertEquals("This track's low bass could not be measured; BassPrint leaves it unaltered.", parked)
        assertTrue(stale, stale.contains("awaits renewal"))
        assertEquals(3, setOf(parked, stale, plain).size)
    }

    /** TA1: were both flags ever set, the parked line wins (the view model makes them exclusive). */
    @Test
    fun `parked wins over stale should both ever be set`() {
        assertEquals(
            line(IdentityReason.NOT_MEASURED, parked = true),
            line(IdentityReason.NOT_MEASURED, stale = true, parked = true),
        )
    }

    /** TA1: for every other reason the parked flag changes nothing. */
    @Test
    fun `the parked flag is ignored for every other reason`() {
        IdentityReason.entries.filter { it != IdentityReason.NOT_MEASURED }.forEach { r ->
            assertEquals("$r", line(r), line(r, parked = true))
        }
    }
}
