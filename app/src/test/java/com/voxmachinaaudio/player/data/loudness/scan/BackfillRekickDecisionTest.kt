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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Abiding Measure G1 (section 4a): the pure decision of the foreground re-kick,
 * [BackfillWorkerInitializer.shouldRekick]. No Context, no WorkManager: the call sites that consult it are source-pinned
 * (AbidingMeasureWiringPinsTest) and the WorkManager calls are device-read.
 */
class BackfillRekickDecisionTest {

    /**
     * The expected answer per state. An exhaustive `when` expression: a new BackfillRunState fails to COMPILE here until it
     * is classified, so it cannot slip through untested.
     */
    private fun expected(state: BackfillRunState): Boolean = when (state) {
        BackfillRunState.NOT_RUNNING -> true
        BackfillRunState.RUNNING -> false
        BackfillRunState.UNKNOWN -> false
    }

    // TA1: shouldRekick over every BackfillRunState value (enumerated from values()); asserts it kicks for NOT_RUNNING and
    //      for no other state.
    // TA2: opening the app restarts a measurement that stopped, and never cancels one that is running or one the app
    //      cannot read: a listener returning mid-measurement sees it continue, uninterrupted.
    // TA3: L2a ("never cancels a pass it can see running; when it cannot read, does nothing"); I-AM-6.
    @Test
    fun `only a pass seen not running is re-kicked`() {
        for (state in BackfillRunState.values()) {
            assertEquals("state $state", expected(state), BackfillWorkerInitializer.shouldRekick(state))
        }
    }
}
