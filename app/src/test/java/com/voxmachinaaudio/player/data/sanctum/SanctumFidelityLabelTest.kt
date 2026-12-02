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

package com.voxmachinaaudio.player.data.sanctum

import com.voxmachinaaudio.player.ui.viewmodel.fidelityDisplayLabel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Production-label drift guard for [fidelityDisplayLabel].
 *
 * The reconciliation test ([SanctumFidelityReconciliationTest]) uses a LOCAL `label()`
 * mirror that cannot detect drift in the production mapping. This companion test asserts
 * the PRODUCTION function directly so any future rename of `"heretical_listening"`,
 * `"penitent_listening"`, or a covenant key fails CI immediately.
 *
 * `fidelityDisplayLabel` is `internal` (not `private`) precisely to permit this guard
 * without coroutine/Room infrastructure (see KDoc on that function).
 *
 * Rite of the Reconciled Audible — Gate A audit fix [P2].
 */
class SanctumFidelityLabelTest {

    @Test
    fun `production fidelityDisplayLabel maps heretical_listening to Heretical`() {
        assertEquals(
            "heretical_listening must map to \"Heretical\" — rename-safe label guard",
            "Heretical",
            fidelityDisplayLabel("heretical_listening"),
        )
    }

    @Test
    fun `production fidelityDisplayLabel maps penitent_listening to Penitent`() {
        assertEquals(
            "penitent_listening must map to \"Penitent\" — rename-safe label guard",
            "Penitent",
            fidelityDisplayLabel("penitent_listening"),
        )
    }

    @Test
    fun `production fidelityDisplayLabel maps BIT_PERFECT to Bit Perfect`() {
        assertEquals(
            "BIT_PERFECT must map to \"Bit Perfect\" — covenant key rename guard",
            "Bit Perfect",
            fidelityDisplayLabel("BIT_PERFECT"),
        )
    }
}
