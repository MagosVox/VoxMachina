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
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * [LoudnessAcquisitionStatus] — Rite of the Unbidden Level, Gate 5 (Warmaster
 * ruling: "cure the lie by building the truth"). `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §13 G5.
 */
class LoudnessAcquisitionStatusTest {

    @Test
    fun `Admitted translates to MEASURING`() {
        assertEquals(
            LoudnessAcquisitionStatus.MEASURING,
            LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Admitted(workerCeiling = 2)),
        )
    }

    @Test
    fun `THERMAL_CEILING translates to PAUSED_FOR_HEAT`() {
        assertEquals(
            LoudnessAcquisitionStatus.PAUSED_FOR_HEAT,
            LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING)),
        )
    }

    @Test
    fun `NOT_CHARGING translates to WAITING_FOR_CHARGER`() {
        assertEquals(
            LoudnessAcquisitionStatus.WAITING_FOR_CHARGER,
            LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.NOT_CHARGING)),
        )
    }

    @Test
    fun `ASSAY_IN_FLIGHT translates to PAUSED_DURING_PLAYBACK`() {
        assertEquals(
            LoudnessAcquisitionStatus.PAUSED_DURING_PLAYBACK,
            LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT)),
        )
    }

    @Test
    fun `BATTERY_SAVER translates to PAUSED_TO_SAVE_BATTERY`() {
        assertEquals(
            LoudnessAcquisitionStatus.PAUSED_TO_SAVE_BATTERY,
            LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.BATTERY_SAVER)),
        )
    }

    @Test
    fun `LOW_BATTERY translates to PAUSED_TO_SAVE_BATTERY — same listener-facing state as BATTERY_SAVER`() {
        assertEquals(
            LoudnessAcquisitionStatus.PAUSED_TO_SAVE_BATTERY,
            LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.LOW_BATTERY)),
        )
    }

    @Test
    fun `every HaltReason maps to a status — no reason falls through unhandled`() {
        for (reason in ScanGovernor.HaltReason.entries) {
            // Must not throw — an unhandled `when` branch would be a compile
            // error given the sealed/enum exhaustiveness, but this also pins
            // the runtime behavior explicitly for every value.
            LoudnessAcquisitionStatus.fromVerdict(ScanGovernor.Verdict.Halt(reason))
        }
    }

    @Test
    fun `no listener label contains a forbidden internal-vocabulary term`() {
        val forbidden = listOf("governor", "thermal ceiling", "assay", "worker", "Governor", "Worker", "Assay")
        for (status in LoudnessAcquisitionStatus.entries) {
            for (term in forbidden) {
                assertFalse(
                    "listenerLabel for $status must not contain the forbidden term \"$term\": \"${status.listenerLabel}\"",
                    status.listenerLabel.contains(term, ignoreCase = false),
                )
            }
        }
    }
}
