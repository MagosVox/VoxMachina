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

package com.voxmachinaaudio.player.data.enrichment.writeback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [SwapMarkerRecoveryGate] — the ORDERING BARRIER seam (Rite of the Attested
 * Identity, INV-11; `memory/proposed/campaign_rite_of_the_attested_identity.md`
 * §6A, §7 INV-11). This is the load-bearing test the campaign brief demanded:
 * "a test that races/sequences [recovery and the first sync] and would fail
 * if the barrier were removed."
 *
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService]
 * is the real production call site — it `await`s
 * [SwapMarkerRecoveryGate.ensureRecovered] immediately before ever calling
 * `syncMgr.syncAndResolveArt()` (the first prune-capable sync). These tests
 * exercise [SwapMarkerRecoveryGate] directly rather than through
 * `PlaybackViewModel` (a 6,000+ line class with heavy service/DI wiring not
 * worth standing up here) — the CONTRACT under test is
 * [SwapMarkerRecoveryGate.ensureRecovered]'s own: a caller cannot proceed
 * past this call until whatever recovery work is configured has actually
 * completed. If that contract ever regressed to a fire-and-forget launch (the
 * exact regression the ordering barrier exists to prevent), the FIRST test
 * below would fail — `"sync-ran"` would appear before `"recovery-end"`.
 *
 * [SwapMarkerRecoveryGate.recoveryOverride] substitutes for the real
 * [SwapMarkerRecovery.recoverAll] pass because Robolectric cannot simulate a
 * third-party [android.provider.DocumentsProvider]'s children listing
 * ([SafDocumentWritePort] class KDoc) — the ordering CONTRACT is identical
 * either way; only the recovery WORK itself is faked, per that field's own
 * KDoc.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SwapMarkerRecoveryGateTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SwapMarkerRecoveryGate.resetForTest()
    }

    @After
    fun tearDown() {
        SwapMarkerRecoveryGate.resetForTest()
        Dispatchers.resetMain()
    }

    @Test
    fun `a caller awaiting ensureRecovered cannot proceed until the recovery pass actually completes`() = runBlocking {
        val events = mutableListOf<String>()
        val recoveryStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        SwapMarkerRecoveryGate.recoveryOverride = {
            events += "recovery-start"
            recoveryStarted.complete(Unit)
            releaseRecovery.await() // held open until the test explicitly releases it
            events += "recovery-end"
        }

        val syncJob = launch {
            SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())
            // Stands in for PlaybackViewModel.bindService's own
            // syncMgr.syncAndResolveArt() call immediately after its
            // ensureRecovered await — the FIRST prune-capable sync.
            events += "sync-ran"
        }

        recoveryStarted.await()
        assertTrue(
            "the sync must NOT have run yet -- it is still suspended awaiting the gate",
            events.none { it == "sync-ran" },
        )

        releaseRecovery.complete(Unit)
        syncJob.join()

        assertEquals(
            "recovery must fully complete BEFORE the dependent sync ever runs -- this is the ordering barrier itself",
            listOf("recovery-start", "recovery-end", "sync-ran"),
            events,
        )
    }

    @Test
    fun `recovery runs exactly once -- a second caller for an already-completed gate never re-runs it`() = runBlocking {
        var runCount = 0
        SwapMarkerRecoveryGate.recoveryOverride = { runCount++ }

        SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())
        SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())
        SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())

        assertEquals("memoized -- exactly one recovery pass across the whole process", 1, runCount)
    }

    @Test
    fun `a SECOND concurrent caller also waits for the SAME in-flight recovery, never runs ahead`() = runBlocking {
        val events = mutableListOf<String>()
        val releaseRecovery = CompletableDeferred<Unit>()
        SwapMarkerRecoveryGate.recoveryOverride = {
            events += "recovery-start"
            releaseRecovery.await()
            events += "recovery-end"
        }

        val firstCaller = launch {
            SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())
            events += "first-caller-proceeded"
        }
        val secondCaller = launch {
            SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())
            events += "second-caller-proceeded"
        }

        releaseRecovery.complete(Unit)
        firstCaller.join()
        secondCaller.join()

        // Exactly one recovery pass ran (never re-entered for the second
        // caller), and NEITHER caller's own dependent code ran before it
        // completed.
        assertEquals(1, events.count { it == "recovery-start" })
        assertEquals(1, events.count { it == "recovery-end" })
        assertTrue(events.indexOf("recovery-end") < events.indexOf("first-caller-proceeded"))
        assertTrue(events.indexOf("recovery-end") < events.indexOf("second-caller-proceeded"))
    }

    @Test
    fun `zero-marker real recovery pass (no override) completes cleanly -- the common-case no-op cost`() = runBlocking {
        // No recoveryOverride set -- this exercises the REAL production path
        // (PendingSwapStore + SafDocumentWritePort + WriteBackLock.shared)
        // for the overwhelming common case: an empty ledger. This never
        // touches a real SAF DocumentsProvider (PendingSwapStore.all() on an
        // empty ledger returns before SafDocumentWritePort is ever called),
        // so it is safe under Robolectric.
        SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())
        // Completing without throwing IS the assertion; a second call proves
        // the gate is left in a genuinely completed state, not stuck.
        SwapMarkerRecoveryGate.ensureRecovered(RuntimeEnvironment.getApplication())
    }
}
