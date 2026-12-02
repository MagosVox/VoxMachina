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

package com.voxmachinaaudio.player.persistence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [QuietSurfacePreferenceStore] — Rite of the Quiet Surface, Gate 1.
 * `memory/proposed/campaign_rite_of_the_quiet_surface.md` §4 G1.
 *
 * Real DataStore round-trip under Robolectric, mirroring
 * [LoudnessAcquisitionPreferenceStoreTest]'s own harness shape exactly
 * (per-test isolation via [QuietSurfacePreferenceStore.clearAllForTest] +
 * per-test [CoroutineScope] cancellation in [tearDown] — same `Eagerly`
 * orphaned-collector flake this precedent suite already found and fixed).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QuietSurfacePreferenceStoreTest {

    private val testScopeJobs = mutableListOf<Job>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        runBlocking { QuietSurfacePreferenceStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    @After
    fun tearDown() {
        testScopeJobs.forEach { it.cancel() }
        testScopeJobs.clear()
        Dispatchers.resetMain()
    }

    private fun newStore(): QuietSurfacePreferenceStore {
        val context = RuntimeEnvironment.getApplication()
        val job = SupervisorJob()
        testScopeJobs += job
        val scope = CoroutineScope(UnconfinedTestDispatcher() + job)
        return QuietSurfacePreferenceStore(context, scope)
    }

    @Test
    fun `defaults to false for a fresh install`() = runBlocking {
        val store = newStore()
        assertFalse("seen must default false for a never-shown install", store.seen.value)
    }

    @Test
    fun `markSeen persists true`() = runBlocking {
        val store = newStore()
        store.markSeen()
        assertTrue("seen must be true after markSeen", store.seen.value)
    }

    @Test
    fun `markSeen survives a re-read via readSeenOnce — the simulated-restart shape`() = runBlocking {
        // Per LoudnessAcquisitionPreferenceStoreTest's own precedent comment:
        // a second stateIn-backed store races its Eagerly collector's first
        // real collection against an immediate `.value` assertion, even
        // under UnconfinedTestDispatcher. readSeenOnce is a single cold read
        // straight off the DataStore file — no such race — exactly what a
        // freshly-started process would do.
        val firstProcessStore = newStore()
        firstProcessStore.markSeen()

        assertTrue(
            "the one-shot reader must observe a write made through the instance-level store, simulating a restart",
            QuietSurfacePreferenceStore.readSeenOnce(RuntimeEnvironment.getApplication()),
        )
    }

    @Test
    fun `markSeen is idempotent — calling it again when already true changes nothing`() = runBlocking {
        val store = newStore()
        store.markSeen()
        assertTrue(store.seen.value)

        store.markSeen()
        assertTrue("a second markSeen call must leave the flag true, not toggle or error", store.seen.value)
    }
}
