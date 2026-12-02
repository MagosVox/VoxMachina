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

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Rite of the Released Measure G3b, part 4 (invariant I19, W9): the thermal resume dwell in [AndroidScanGovernorInputs]
 * is measured on the injected monotonic clock. The dwell values asserted are exactly the injected clock's differences,
 * from a clock whose zero has no relation to the wall epoch, so no wall-clock term can be in them. A real wall-clock
 * step cannot be applied to `System.currentTimeMillis` on the JVM; the forward and backward cases are therefore
 * the injected clock stepping (the monotonic source is the only time input), with a source pin on the class in
 * [QueueDomainScannerReleasedMeasureG3bTest] that the wall clock is no longer read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidScanGovernorInputsMonotonicDwellTest {

    private var now = 7_000_000L

    private fun setup(): Pair<AndroidScanGovernorInputs, org.robolectric.shadows.ShadowPowerManager> {
        val context = RuntimeEnvironment.getApplication()
        val shadow = Shadows.shadowOf(context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager)
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        return AndroidScanGovernorInputs(context, elapsedRealtime = { now }) to shadow
    }

    private fun AndroidScanGovernorInputs.read() = snapshot(sessionActive = false, assayInFlight = false)

    private fun haltThenRecover(inputs: AndroidScanGovernorInputs, shadow: org.robolectric.shadows.ShadowPowerManager) {
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        inputs.read()
        now += 5_000L
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)
        // the recovery is stamped at THIS poll's injected reading
        assertEquals(0L, inputs.read().msSinceThermalRecovery)
    }

    // TA1: halt at clock T, recover at T+5 s; dwell is read as exactly the injected differences (0, 30 s, 59.999 s,
    //      60 s); asserts isThermallyHalted flips false exactly at RESUME_COOLDOWN_MS of injected time.
    // TA3: I19 — the cooldown is counted on the monotonic clock, forward.
    @Test
    fun `the dwell is the injected clock difference and the cooldown ends at exactly the cooldown`() {
        val (inputs, shadow) = setup()
        haltThenRecover(inputs, shadow)

        now += 30_000L
        assertEquals(30_000L, inputs.read().msSinceThermalRecovery)
        now += ScanGovernor.RESUME_COOLDOWN_MS - 30_000L - 1
        val almost = inputs.read()
        assertEquals(ScanGovernor.RESUME_COOLDOWN_MS - 1, almost.msSinceThermalRecovery)
        assertTrue("one ms short of the cooldown still halts", ScanGovernor.isThermallyHalted(almost))
        now += 1
        val done = inputs.read()
        assertEquals(ScanGovernor.RESUME_COOLDOWN_MS, done.msSinceThermalRecovery)
        assertFalse("the full cooldown has elapsed", ScanGovernor.isThermallyHalted(done))
    }

    // TA1: the injected clock jumps a very long way forward between two polls: the dwell is that jump (cooldown over,
    //      admitted); then a recurring SEVERE reading resets the dwell to null whatever the clock did.
    // TA3: I19 — a large forward step ends the cooldown only by the clock the shell is given, and a re-halt is never
    //      "banked" by it.
    @Test
    fun `a large forward step ends the cooldown and a recurring halt still resets it`() {
        val (inputs, shadow) = setup()
        haltThenRecover(inputs, shadow)

        now += 3_600_000_000L
        val after = inputs.read()
        assertEquals(3_600_000_000L, after.msSinceThermalRecovery)
        assertFalse(ScanGovernor.isThermallyHalted(after))

        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        assertNull(inputs.read().msSinceThermalRecovery)
    }

    // TA1: the injected clock stepping BACKWARD after the recovery stamp: the dwell goes negative (it is the
    //      difference, with no wall term and no clamp-to-wall), and ScanGovernor still treats it as inside the cooldown
    //      (halted): a backward step can only lengthen, never shorten, the wait. Stepping forward again past the stamp
    //      plus the cooldown admits.
    // TA3: I19 — a backward step cannot end the cooldown early (the unsafe direction for a thermal guard).
    @Test
    fun `a backward step never shortens the cooldown`() {
        val (inputs, shadow) = setup()
        haltThenRecover(inputs, shadow)

        now -= 1_000_000L
        val back = inputs.read()
        assertEquals(-1_000_000L, back.msSinceThermalRecovery)
        assertTrue("a backward step must not read as a finished cooldown", ScanGovernor.isThermallyHalted(back))

        now += 1_000_000L + ScanGovernor.RESUME_COOLDOWN_MS
        val forward = inputs.read()
        assertEquals(ScanGovernor.RESUME_COOLDOWN_MS, forward.msSinceThermalRecovery)
        assertFalse(ScanGovernor.isThermallyHalted(forward))
    }
}
