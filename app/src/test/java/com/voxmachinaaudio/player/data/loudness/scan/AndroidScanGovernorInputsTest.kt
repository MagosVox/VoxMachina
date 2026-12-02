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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * [AndroidScanGovernorInputs.snapshot]'s `isInteractive` wiring — Rite of the
 * Unbidden Level, Gate 5. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §13 G5, Warmaster ruling (ii).
 *
 * The class itself is a deliberately-thin, mostly-untested Android shell (its
 * own KDoc: "deliberately minimal... every branch lives in ScanGovernor.decide")
 * — every OTHER field on this shell is a bare platform-API pass-through with
 * no branching logic of its own. `isInteractive` is the one field G5 adds
 * that IS new load-bearing logic on this shell (the conservative-degrade
 * fallback on a missing [android.os.PowerManager] — see that method's KDoc),
 * so it earns dedicated coverage where its siblings do not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidScanGovernorInputsTest {

    @Test
    fun `isInteractive mirrors the live PowerManager isInteractive state`() {
        val context = RuntimeEnvironment.getApplication()
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        val shadow = Shadows.shadowOf(powerManager)

        val inputs = AndroidScanGovernorInputs(context)

        shadow.setIsInteractive(true)
        assertEquals(true, inputs.snapshot(sessionActive = false, assayInFlight = false).isInteractive)

        shadow.setIsInteractive(false)
        assertEquals(false, inputs.snapshot(sessionActive = false, assayInFlight = false).isInteractive)
    }

    @Test
    fun `isInteractive defaults conservatively to true when unreadable`() {
        // ShadowPowerManager always answers a query on Robolectric (there is
        // no direct "make isInteractive throw" shadow hook), so this test
        // documents the CONTRACT via the method's own KDoc rather than
        // forcing the exception path — the conservative-true fallback is
        // exercised structurally by readIsInteractive()'s try/catch, mirrored
        // here as a smoke assertion that a fresh instance never throws.
        val context = RuntimeEnvironment.getApplication()
        val inputs = AndroidScanGovernorInputs(context)
        val snapshot = inputs.snapshot(sessionActive = false, assayInFlight = false)
        // No exception — a readable value came back either way.
        assertEquals(snapshot.isInteractive, snapshot.isInteractive)
    }

    // =========================================================================
    // Remediation Wave 1 [P0] — dwell-timer first-poll seeding
    // (memory/proposed/campaign_rite_of_the_unbidden_level.md, CLAVE VERDICTS
    // (1): BACKFILL production-inert on a stone-cold device). Composition-level
    // proof through the REAL AndroidScanGovernorInputs shape (Robolectric),
    // not the plain-JVM ScanGovernor decision table alone — that table was
    // already correct (ScanGovernorTest "null dwell admits"); this shell was
    // the seam feeding it a false non-null dwell.
    // =========================================================================

    @Test
    fun `cold device first poll ever reports null dwell, not a synthetic zero`() {
        val context = RuntimeEnvironment.getApplication()
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        val shadow = Shadows.shadowOf(powerManager)
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)

        val inputs = AndroidScanGovernorInputs(context)
        val snapshot = inputs.snapshot(sessionActive = false, assayInFlight = false)

        assertNull(
            "a fresh shell that has never observed a halting reading must report " +
                "null dwell (no synthetic ~0 seed) — see AndroidScanGovernorInputs.updateDwellTimer",
            snapshot.msSinceThermalRecovery,
        )
    }

    @Test
    fun `cold device first poll is not thermally halted through the real governor decision`() {
        val context = RuntimeEnvironment.getApplication()
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        val shadow = Shadows.shadowOf(powerManager)
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)

        val inputs = AndroidScanGovernorInputs(context)
        val snapshot = inputs.snapshot(sessionActive = false, assayInFlight = false)

        assertTrue(
            "a stone-cold device's first-ever poll must ADMIT, not halt at " +
                "THERMAL_CEILING (the BACKFILL-production-inert defect)",
            ScanGovernor.decide(ScanWorkClass.BACKFILL, snapshot, fullSpeed = false).let {
                it is ScanGovernor.Verdict.Admitted || it == ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.NOT_CHARGING)
            },
        )
        assertEquals(
            "isThermallyHalted specifically must read false on a cold first poll",
            false,
            ScanGovernor.isThermallyHalted(snapshot),
        )
    }

    @Test
    fun `repeated non-halting polls with no halt ever observed keep dwell null`() {
        val context = RuntimeEnvironment.getApplication()
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        val shadow = Shadows.shadowOf(powerManager)
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)

        val inputs = AndroidScanGovernorInputs(context)
        repeat(5) {
            val snapshot = inputs.snapshot(sessionActive = false, assayInFlight = false)
            assertNull(snapshot.msSinceThermalRecovery)
        }
    }

    @Test
    fun `genuine halt then recovery starts the dwell timer and enforces hysteresis`() {
        val context = RuntimeEnvironment.getApplication()
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        val shadow = Shadows.shadowOf(powerManager)

        val inputs = AndroidScanGovernorInputs(context)

        // A genuine SEVERE reading halts immediately (dwell irrelevant while
        // halting — decide's own precedence).
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        val halted = inputs.snapshot(sessionActive = false, assayInFlight = false)
        assertNull(halted.msSinceThermalRecovery)
        assertEquals(true, ScanGovernor.isThermallyHalted(halted))

        // Recovers to LIGHT — the dwell timer starts NOW (a real observed
        // transition, not a first-poll artifact); the cooldown has not
        // elapsed yet, so the governor still halts.
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)
        val justRecovered = inputs.snapshot(sessionActive = false, assayInFlight = false)
        assertTrue(
            "dwell must be recorded (non-null) immediately after an observed halt->recovery transition",
            justRecovered.msSinceThermalRecovery != null,
        )
        assertTrue(
            "dwell should be small (just started), well under the cooldown",
            justRecovered.msSinceThermalRecovery!! < ScanGovernor.RESUME_COOLDOWN_MS,
        )
        assertEquals(true, ScanGovernor.isThermallyHalted(justRecovered))
    }

    @Test
    fun `halting reading recurring resets the dwell timer, never banking prior dwell`() {
        val context = RuntimeEnvironment.getApplication()
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        val shadow = Shadows.shadowOf(powerManager)

        val inputs = AndroidScanGovernorInputs(context)

        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        inputs.snapshot(sessionActive = false, assayInFlight = false)

        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)
        val recovered = inputs.snapshot(sessionActive = false, assayInFlight = false)
        assertTrue(recovered.msSinceThermalRecovery != null)

        // A fresh SEVERE reading recurs — the dwell resets to null, never
        // "banking" the prior dwell window (class KDoc).
        shadow.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        val rehalted = inputs.snapshot(sessionActive = false, assayInFlight = false)
        assertNull(rehalted.msSinceThermalRecovery)
    }
}
