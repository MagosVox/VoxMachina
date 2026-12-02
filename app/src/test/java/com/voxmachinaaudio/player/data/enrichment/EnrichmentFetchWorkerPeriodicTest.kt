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

package com.voxmachinaaudio.player.data.enrichment

import androidx.work.Configuration
import androidx.work.WorkManager
import com.voxmachinaaudio.player.data.WorkManagerTeardown
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [EnrichmentFetchWorker.schedulePeriodic]/[EnrichmentFetchWorker.cancelPeriodic] —
 * Scrutator-Primus [P1] fixup, campaign §6 G8 ("wires the enqueue/
 * periodic-schedule... mirror
 * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionController]/
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer]").
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G8, §7 INV-10.
 *
 * **The defect this closes.** [EnrichmentFetchWorker.enqueue] is a ONE-TIME
 * request — its production caller (the G8 consent flip; the G9 manual tap
 * this KDoc once also cited was excised by Regent order) fires a single
 * pass. Once that pass drains whatever
 * `pending_enrichment` rows existed at fire time, songs fingerprinted by a
 * LATER background scan were never fetched — no periodic tick existed to
 * pick them back up.
 *
 * **No `androidx.work:work-testing` dependency exists in this codebase**
 * (confirmed by
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializerContinuationTest]'s
 * own KDoc), so this suite proves the NO-THROW-under-real-WorkManager-enqueue
 * property — same ceiling that suite accepts for
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.scheduleBackfill]/
 * `cancelBackfill` — plus direct assertions on [EnrichmentFetchWorker.constraints]
 * (the side-effect-free builder both [EnrichmentFetchWorker.enqueue] and
 * [EnrichmentFetchWorker.schedulePeriodic] share).
 *
 * **Manual [WorkManager.initialize] in [setUp]** — same documented escape
 * hatch
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializerContinuationTest]
 * uses (Robolectric does not auto-run the manifest's `WorkManagerInitializer`
 * `ContentProvider` in this project's test configuration).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentFetchWorkerPeriodicTest {

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        if (!isWorkManagerInitialized(context)) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
    }

    private fun isWorkManagerInitialized(context: android.content.Context): Boolean = try {
        WorkManager.getInstance(context)
        true
    } catch (_: IllegalStateException) {
        false
    }

    @After
    fun tearDown() {
        try {
            val context = RuntimeEnvironment.getApplication()
            WorkManager.getInstance(context).cancelUniqueWork(EnrichmentFetchWorker.WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(EnrichmentFetchWorker.PERIODIC_WORK_NAME)
        } finally {
            WorkManagerTeardown.tearDown()
        }
    }

    @Test
    fun `schedulePeriodic enqueues under PERIODIC_WORK_NAME with no throw`() {
        val context = RuntimeEnvironment.getApplication()
        // Must not throw — the real production call MainActivity's
        // onEgressConsentChanged(true) and the startup ensure-scheduled check
        // both make.
        EnrichmentFetchWorker.schedulePeriodic(context)
    }

    @Test
    fun `schedulePeriodic is safe to call twice in a row (UPDATE policy, no throw) — the startup ensure-scheduled shape`() {
        val context = RuntimeEnvironment.getApplication()
        // The startup ensure-scheduled check calls this on every cold start
        // when consent is already ON — UPDATE must not throw on an
        // already-registered schedule.
        EnrichmentFetchWorker.schedulePeriodic(context)
        EnrichmentFetchWorker.schedulePeriodic(context)
    }

    @Test
    fun `cancelPeriodic is safe to call with no prior schedule (no throw)`() {
        val context = RuntimeEnvironment.getApplication()
        // The consent-off branch calls this unconditionally; a listener who
        // never had consent ON must not crash the toggle.
        EnrichmentFetchWorker.cancelPeriodic(context)
    }

    @Test
    fun `schedulePeriodic then cancelPeriodic is safe (no throw) — the consent flip round-trip`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFetchWorker.schedulePeriodic(context)
        EnrichmentFetchWorker.cancelPeriodic(context)
    }

    @Test
    fun `PERIODIC_WORK_NAME is distinct from the one-time WORK_NAME`() {
        assertNotEquals(
            "the periodic schedule must use a SEPARATE unique work name from the " +
                "one-time consent-flip-kick/tap request — sharing a name would collide " +
                "ExistingWorkPolicy with ExistingPeriodicWorkPolicy lineage, mirroring " +
                "BackfillWorkerInitializer's WORK_NAME/CONTINUATION_WORK_NAME split",
            EnrichmentFetchWorker.WORK_NAME,
            EnrichmentFetchWorker.PERIODIC_WORK_NAME,
        )
    }

    @Test
    fun `constraints require CONNECTED network — shared by both the one-time and periodic requests`() {
        assertEquals(
            androidx.work.NetworkType.CONNECTED,
            EnrichmentFetchWorker.constraints().requiredNetworkType,
        )
    }

    @Test
    fun `constraints do NOT require device-idle — safe to combine with enqueue's own backoff criteria`() {
        // BackfillWorkerInitializer's own class KDoc documents
        // WorkRequest.Builder.build() throwing when setRequiresDeviceIdle(true)
        // is combined with setBackoffCriteria. EnrichmentFetchWorker.enqueue
        // sets backoff criteria on top of these SAME constraints, so this
        // guards against a future edit accidentally reintroducing that
        // incompatibility here.
        org.junit.Assert.assertFalse(EnrichmentFetchWorker.constraints().requiresDeviceIdle())
    }
}
