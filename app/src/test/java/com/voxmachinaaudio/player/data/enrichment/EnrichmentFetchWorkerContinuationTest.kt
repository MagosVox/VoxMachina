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
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [EnrichmentFetchWorker.cancelAll] and its legacy rotating-slot names
 * ([EnrichmentFetchWorker.CONTINUATION_WORK_NAME_A]/[EnrichmentFetchWorker.CONTINUATION_WORK_NAME_B]) —
 * Axis-3 P0 (Magos Juris) retired the rotating-slot self-rechain mechanism
 * itself ([EnrichmentFetchWorker.scheduleContinuation] no longer exists; the
 * persistent
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]
 * poll loop is the live process-alive driver). The legacy names are RETAINED
 * solely so [EnrichmentFetchWorker.cancelAll] can reap a continuation left
 * pending by a pre-poll-loop install; this suite proves cancelAll and the
 * scheduling round-trip remain safe (no throw) with those names still in
 * play. Mirrors
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializerContinuationTest]'s
 * own "no `androidx.work:work-testing` dependency, prove
 * NO-THROW-under-real-WorkManager-enqueue" ceiling, same manual
 * [WorkManager.initialize] escape hatch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentFetchWorkerContinuationTest {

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
            EnrichmentFetchWorker.cancelAll(context)
        } finally {
            WorkManagerTeardown.tearDown()
        }
    }

    @Test
    fun `CONTINUATION_WORK_NAME_A and CONTINUATION_WORK_NAME_B are distinct from each other and from WORK_NAME PERIODIC_WORK_NAME`() {
        assertNotEquals(EnrichmentFetchWorker.CONTINUATION_WORK_NAME_A, EnrichmentFetchWorker.CONTINUATION_WORK_NAME_B)
        assertNotEquals(EnrichmentFetchWorker.WORK_NAME, EnrichmentFetchWorker.CONTINUATION_WORK_NAME_A)
        assertNotEquals(EnrichmentFetchWorker.WORK_NAME, EnrichmentFetchWorker.CONTINUATION_WORK_NAME_B)
        assertNotEquals(EnrichmentFetchWorker.PERIODIC_WORK_NAME, EnrichmentFetchWorker.CONTINUATION_WORK_NAME_A)
        assertNotEquals(EnrichmentFetchWorker.PERIODIC_WORK_NAME, EnrichmentFetchWorker.CONTINUATION_WORK_NAME_B)
    }

    @Test
    fun `CONTINUATION_WORK_NAME_A and CONTINUATION_WORK_NAME_B are distinct from EnrichmentFingerprintWorker's own legacy continuation names`() {
        assertNotEquals(EnrichmentFetchWorker.CONTINUATION_WORK_NAME_A, EnrichmentFingerprintWorker.CONTINUATION_WORK_NAME_A)
        assertNotEquals(EnrichmentFetchWorker.CONTINUATION_WORK_NAME_B, EnrichmentFingerprintWorker.CONTINUATION_WORK_NAME_B)
    }

    @Test
    fun `cancelAll is safe to call with no prior schedule (no throw)`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFetchWorker.cancelAll(context)
    }

    @Test
    fun `enqueue, schedulePeriodic, then cancelAll is safe (no throw) — the consent-off round-trip`() {
        val context = RuntimeEnvironment.getApplication()
        EnrichmentFetchWorker.enqueue(context)
        EnrichmentFetchWorker.schedulePeriodic(context)
        EnrichmentFetchWorker.cancelAll(context)
    }
}
