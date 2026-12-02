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

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ScanWorkClass.ENRICHMENT_FETCH]'s admission-shape stub — Rite of the
 * Attested Identity, Gate 2 ("Fingerprint tap, native"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G2: "the ScanWorkClass.
 * ENRICHMENT_FETCH case is added admission-shape-only at G2... so the
 * governor's decision table is exhaustive from the start, exactly as
 * BACKFILL was stubbed."
 *
 * Deliberately thin — [ScanGovernorTest]'s own cartesian-sweep tests already
 * iterate `ScanWorkClass.values()` and cover every halting axis generically
 * for every work class including this new one. This file exists only to
 * name the admission-shape claim explicitly: the enum value participates in
 * [ScanGovernor.decide]'s exhaustive `when` (it would fail to COMPILE
 * otherwise) and resolves to a real [ScanGovernor.Verdict.Admitted] under
 * ordinary (non-halting) conditions — proving the stub is genuinely wired
 * into the decision core, not merely declared and ignored.
 */
class ScanGovernorEnrichmentFetchStubTest {

    private fun ordinaryInputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = true,
        batteryLevelPercent = 100,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    @Test
    fun `ENRICHMENT_FETCH resolves to Admitted under ordinary conditions`() {
        val verdict = ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, ordinaryInputs())
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
        assertTrue((verdict as ScanGovernor.Verdict.Admitted).workerCeiling >= 1)
    }

    @Test
    fun `ENRICHMENT_FETCH has no charging requirement — unlike BACKFILL`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FETCH,
            ordinaryInputs().copy(isCharging = false),
        )
        assertTrue(
            "ENRICHMENT_FETCH is network-fetch work, not device-health-gated on charging " +
                "(mirrors QUEUE_SCAN's posture, not BACKFILL's)",
            verdict is ScanGovernor.Verdict.Admitted,
        )
    }
}
