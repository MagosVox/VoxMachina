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
 * [EnrichmentPreferenceStore.submissionConsentEnabled] — Rite of the Offered
 * Signature, Gate 2 (OS-INV-2). `memory/proposed/
 * campaign_rite_of_the_offered_signature.md` §6 G2, §7 OS-INV-2.
 *
 * Real DataStore round-trip under Robolectric — mirrors
 * [LoudnessAcquisitionPreferenceStoreTest]'s own per-test-isolation +
 * scope-cancellation idiom for the same DataStore-backed-store shape.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentPreferenceStoreSubmissionConsentTest {

    private val testScopeJobs = mutableListOf<Job>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        runBlocking { EnrichmentPreferenceStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    @After
    fun tearDown() {
        testScopeJobs.forEach { it.cancel() }
        testScopeJobs.clear()
        Dispatchers.resetMain()
    }

    private fun newStore(): EnrichmentPreferenceStore {
        val context = RuntimeEnvironment.getApplication()
        val job = SupervisorJob()
        testScopeJobs += job
        val scope = CoroutineScope(UnconfinedTestDispatcher() + job)
        return EnrichmentPreferenceStore(context, scope)
    }

    @Test
    fun `submissionConsentEnabled defaults to false (OS-INV-2 default-DENY)`() = runBlocking {
        assertFalse(newStore().submissionConsentEnabled.value)
    }

    @Test
    fun `setSubmissionConsentEnabled flips only itself, independently of the OTHER two flags`() = runBlocking {
        // Scrutator flaky-test fixup (2026-08-07): a same-instance bare
        // `store.submissionConsentEnabled.value` read immediately after
        // `set` races this StateFlow's own `stateIn(..., Eagerly, false)`
        // background collector — under UnconfinedTestDispatcher the
        // collector USUALLY wins that race in isolation, but not
        // deterministically once this test runs inside the full suite
        // alongside other classes contending for the same dispatcher. The
        // class's own [EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce]
        // one-shot suspend read is race-free by construction — it suspends
        // until the real DataStore emission lands, never trusting a
        // StateFlow snapshot that might still be showing its initial
        // default. [egressConsentEnabled]/[enrichmentEnabled] below are
        // NEVER written by this test, so their `.value` reads are safe: a
        // `stateIn(Eagerly)` flow's `.value` reflects its supplied initial
        // (`false`) synchronously, before any real collection is needed.
        val store = newStore()

        store.setSubmissionConsentEnabled(true)

        assertTrue(EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce(RuntimeEnvironment.getApplication()))
        // OS-INV-2 — a distinct axis from egress/enrichment; turning THIS on
        // must never flip the other two.
        assertFalse(store.egressConsentEnabled.value)
        assertFalse(store.enrichmentEnabled.value)
    }

    @Test
    fun `setSubmissionConsentEnabled persists across instances (one-shot suspend read, not a StateFlow value race)`() = runBlocking {
        val store = newStore()
        store.setSubmissionConsentEnabled(true)

        // A direct suspend read of the SAME underlying DataStore file
        // (mirrors readEgressConsentEnabledOnce's own one-shot idiom) is the
        // race-free way to prove cross-instance persistence — awaits the
        // real emission rather than reading a fresh StateFlow's possibly-
        // still-default `.value`.
        assertTrue(EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce(RuntimeEnvironment.getApplication()))
    }

    @Test
    fun `clearAllForTest resets submissionConsentEnabled back to default`() = runBlocking {
        val store = newStore()
        store.setSubmissionConsentEnabled(true)

        EnrichmentPreferenceStore.clearAllForTest(RuntimeEnvironment.getApplication())

        assertFalse(EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce(RuntimeEnvironment.getApplication()))
    }
}
