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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [EnrichmentFingerprintWorker.schedulePeriodic]/[EnrichmentFingerprintWorker.cancelPeriodic]/
 * [EnrichmentFingerprintWorker.kickNow] — G2 FIXUP scheduling primitives
 * (Antecessor verdict conformance, `ScanWorkClass.ENRICHMENT_FINGERPRINT`).
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G2, §7
 * INV-14.
 *
 * Mirrors [EnrichmentFetchWorkerPeriodicTest]'s own shape exactly — same
 * "no `androidx.work:work-testing` dependency, prove NO-THROW-under-real-
 * WorkManager-enqueue" ceiling, same manual [WorkManager.initialize] escape
 * hatch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentFingerprintWorkerSchedulingTest {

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
            WorkManager.getInstance(context).cancelUniqueWork(EnrichmentFingerprintWorker.WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(EnrichmentFingerprintWorker.PERIODIC_WORK_NAME)
        } finally {
            WorkManagerTeardown.tearDown()
        }
    }

    @Test
    fun `schedulePeriodic enqueues under PERIODIC_WORK_NAME with no throw`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFingerprintWorker.schedulePeriodic(context)
    }

    @Test
    fun `schedulePeriodic is safe to call twice in a row (UPDATE policy, no throw) — the startup ensure-scheduled shape`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFingerprintWorker.schedulePeriodic(context)
        EnrichmentFingerprintWorker.schedulePeriodic(context)
    }

    @Test
    fun `cancelPeriodic is safe to call with no prior schedule (no throw)`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFingerprintWorker.cancelPeriodic(context)
    }

    @Test
    fun `schedulePeriodic then cancelPeriodic is safe (no throw) — the toggle flip round-trip`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFingerprintWorker.schedulePeriodic(context)
        EnrichmentFingerprintWorker.cancelPeriodic(context)
    }

    @Test
    fun `kickNow enqueues under WORK_NAME with no throw`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFingerprintWorker.kickNow(context)
    }

    @Test
    fun `kickNow is safe to call twice in a row (KEEP policy absorbs a second kick, no throw -- Enrichment Scheduling Redesign §4)`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFingerprintWorker.kickNow(context)
        EnrichmentFingerprintWorker.kickNow(context)
    }

    @Test
    fun `WORK_NAME is distinct from PERIODIC_WORK_NAME`() {
        assertNotEquals(
            "the periodic schedule must use a SEPARATE unique work name from the " +
                "one-time enable-kick — sharing a name would collide ExistingWorkPolicy " +
                "with ExistingPeriodicWorkPolicy lineage, mirroring EnrichmentFetchWorker's " +
                "WORK_NAME/PERIODIC_WORK_NAME split",
            EnrichmentFingerprintWorker.WORK_NAME,
            EnrichmentFingerprintWorker.PERIODIC_WORK_NAME,
        )
    }

    @Test
    fun `WORK_NAME and PERIODIC_WORK_NAME are also distinct from EnrichmentFetchWorker's own unique names`() {
        assertNotEquals(EnrichmentFingerprintWorker.WORK_NAME, EnrichmentFetchWorker.WORK_NAME)
        assertNotEquals(EnrichmentFingerprintWorker.WORK_NAME, EnrichmentFetchWorker.PERIODIC_WORK_NAME)
        assertNotEquals(EnrichmentFingerprintWorker.PERIODIC_WORK_NAME, EnrichmentFetchWorker.WORK_NAME)
        assertNotEquals(EnrichmentFingerprintWorker.PERIODIC_WORK_NAME, EnrichmentFetchWorker.PERIODIC_WORK_NAME)
    }

    @Test
    fun `constraints require no network and no device-idle — local decode work, unlike EnrichmentFetchWorker`() {
        val constraints = EnrichmentFingerprintWorker.constraints()
        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, constraints.requiredNetworkType)
        assertFalse(constraints.requiresDeviceIdle())
        assertFalse(constraints.requiresCharging())
    }
}
