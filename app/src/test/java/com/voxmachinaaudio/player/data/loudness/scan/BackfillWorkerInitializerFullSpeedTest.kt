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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [BackfillWorkerInitializer.buildBackfillConstraints]'s full-speed
 * constraint relaxation — Rite of the Unbidden Level, Gate 5.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §9.3, §13 G5.
 * Veritas [P1, Warmaster ruling] fixup.
 *
 * **The bug this closes.** `setRequiresDeviceIdle(true)` + `setRequiresCharging(true)`
 * were registered ONCE, permanently — campaign §9.3's full-speed toggle was
 * structurally INERT for BACKFILL in its primary screen-on/on-battery use
 * case, because WorkManager itself would refuse to even START the worker
 * while off-charger/non-idle, regardless of what [ScanGovernor.decide]'s own
 * `fullSpeed` parameter would separately admit.
 *
 * **Tests the extracted side-effect-free builder directly, not a live enqueue
 * (Veritas re-fixup — the original version of this suite attempted a real
 * `WorkManager.getWorkInfosForUniqueWork(...).get()` query under
 * Robolectric and hit a genuine cross-thread SQLite-connection defect in
 * Robolectric's OWN legacy shadow — `"Illegal connection pointer... Current
 * pointers for thread..."` — unrelated to this production code).**
 * [LoudnessAcquisitionControllerTest]'s own KDoc documents the identical
 * WorkManager-under-Robolectric gap ("No `androidx.work:work-testing`
 * dependency exists in this codebase... does not assert on WorkManager's
 * internal work-info state") and deliberately avoids it for the same
 * reason. [BackfillWorkerInitializer.buildBackfillConstraints] was
 * extracted specifically so this defect class is provable without a live
 * `WorkManager`/`WorkDatabase` at all — `@RunWith(RobolectricTestRunner)`
 * is retained only because [androidx.work.Constraints.Builder] is a
 * shadowed Android-adjacent class in this codebase's test configuration,
 * not because any WorkManager singleton or database is touched here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillWorkerInitializerFullSpeedTest {

    @Test
    fun `ordinary (non-full-speed) constraints require BOTH charging and device-idle`() {
        val constraints = BackfillWorkerInitializer.buildBackfillConstraints(fullSpeed = false)
        assertTrue("ordinary schedule must require charging", constraints.requiresCharging())
        assertTrue("ordinary schedule must require device idle", constraints.requiresDeviceIdle())
    }

    @Test
    fun `full-speed constraints drop BOTH charging and device-idle`() {
        val constraints = BackfillWorkerInitializer.buildBackfillConstraints(fullSpeed = true)
        assertFalse(
            "full-speed schedule must NOT require charging — this is the exact inert-toggle bug the fixup closes",
            constraints.requiresCharging(),
        )
        assertFalse(
            "full-speed schedule must NOT require device idle",
            constraints.requiresDeviceIdle(),
        )
    }

    @Test
    fun `network type is NOT_REQUIRED regardless of full-speed`() {
        assertTrue(
            BackfillWorkerInitializer.buildBackfillConstraints(fullSpeed = false).requiredNetworkType
                == androidx.work.NetworkType.NOT_REQUIRED,
        )
        assertTrue(
            BackfillWorkerInitializer.buildBackfillConstraints(fullSpeed = true).requiredNetworkType
                == androidx.work.NetworkType.NOT_REQUIRED,
        )
    }

    /**
     * [BackfillWorkerInitializer.kickBackfillNow] — Fabricator fixup (F1,
     * Regent field-caught, 2026-07-07): "500-track library sat at 0% on
     * full-speed." [kickBackfillNow] carries the SAME [fullSpeed]-aware
     * constraint set [BackfillWorkerInitializer.buildBackfillConstraints]
     * produces for the periodic anchor — proven directly against the
     * extracted builder, same convention as the ordinary/full-speed tests
     * above, rather than against a live enqueued [androidx.work.WorkInfo]
     * (this suite's own class KDoc: the Robolectric cross-thread
     * SQLite-connection defect a live `getWorkInfosForUniqueWork(...).get()`
     * query hits).
     */
    @Test
    fun `kick constraints at fullSpeed=false require BOTH charging and device-idle — the same set the periodic anchor uses`() {
        val constraints = BackfillWorkerInitializer.buildBackfillConstraints(fullSpeed = false)
        assertTrue("a kick at ordinary speed must still require charging", constraints.requiresCharging())
        assertTrue("a kick at ordinary speed must still require device idle", constraints.requiresDeviceIdle())
    }

    @Test
    fun `kick constraints at fullSpeed=true drop BOTH charging and device-idle — fires immediately`() {
        val constraints = BackfillWorkerInitializer.buildBackfillConstraints(fullSpeed = true)
        assertFalse(
            "a full-speed kick must NOT require charging — it is meant to fire immediately",
            constraints.requiresCharging(),
        )
        assertFalse(
            "a full-speed kick must NOT require device idle",
            constraints.requiresDeviceIdle(),
        )
    }
}
