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
 * Rite of the Abiding Measure G3 (L15, L15a, L16; I-AM-22): the pure decision [MeasurementCpuHoldPolicy.mayHold] as a
 * hand-written table, after the Regent's ruling "It is not taken below 20% battery" (a function of the battery level alone;
 * charging is no exception). Pure JVM; no Robolectric. Every expectation is written from the ruling, not from the expression.
 */
class MeasurementCpuHoldPolicyTest {

    // TA1: calls mayHold over the battery levels 0, 1, 19, 20, 21, 50 and 100; asserts false below 20 and true at 20 and above.
    // TA2: the phone's processor is held awake by the scan only at a fifth of charge or more, whether or not it is on the charger.
    // TA3: I-AM-22 (neither taken nor renewed below 20); L16 (the governor's existing 20 percent level, "below" excludes 20).
    @Test
    fun `the decision table`() {
        val table = listOf(0 to false, 1 to false, 19 to false, 20 to true, 21 to true, 50 to true, 100 to true)
        for ((level, may) in table) {
            assertEquals("level $level", may, MeasurementCpuHoldPolicy.mayHold(level))
        }
    }

    // TA1: asserts the governor's low-battery level is 20, the hold's timeout is 600,000 ms (ten minutes) and its tag is the named one.
    // TA2: the lock's floor is the same fifth the scan's own governor already respects, and the backstop is the ten minutes
    //      Android itself guarantees a job, so a lock cannot outlive its need by much.
    // TA3: L15a (ten minutes, a backstop); L16 (the governor's existing level).
    @Test
    fun `the floor and the timeout are the ruled figures`() {
        assertEquals(20, ScanGovernor.LOW_BATTERY_FLOOR_PERCENT)
        assertEquals(600_000L, MeasurementCpuHoldPolicy.TIMEOUT_MS)
        assertEquals("VoxMachina::LibraryMeasurement", MeasurementCpuHoldPolicy.WAKE_LOCK_TAG)
    }
}
