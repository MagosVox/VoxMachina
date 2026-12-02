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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.enrichment.writeback.SwapMarkerRecoveryGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
 * [PlaybackViewModel.launchRecoveredSync] — Rite of the Attested Identity,
 * INV-11 ordering-barrier COMPLETENESS fix (Veritas fold, 2026-08-03, FIX 1).
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6A, §7 INV-11.
 *
 * A prior Veritas close found the ordering barrier
 * ([SwapMarkerRecoveryGate.ensureRecovered] before the first prune-capable
 * library sync) wired at only 2 of 6 production launch sites — the other 4
 * ([PlaybackViewModel.rescanLibrary], [PlaybackViewModel.refreshLibrary], the
 * 3-arg [PlaybackViewModel.onLibraryRootGranted] novel-grant escalation,
 * [PlaybackViewModel.triggerRescanWithPermissionGate], and
 * [PlaybackViewModel.onPermissionGateResolved]'s own two launch sites)
 * dispatched a prune-capable sync directly on `Dispatchers.IO`, ungated. All
 * are now routed through ONE private helper,
 * [PlaybackViewModel.launchRecoveredSync] — this suite drives that helper's
 * own CONTRACT directly via [PlaybackViewModel.launchRecoveredSyncForTest],
 * the same "test the seam directly" idiom [PlaybackViewModelLibraryRootGrantTest]
 * already uses for [PlaybackViewModel.bindLibraryRootDepsForTest] — standing
 * up the full [com.voxmachinaaudio.player.data.LibrarySyncManager]/SAF
 * wiring every real call site sits behind is out of proportion to what this
 * helper itself needs proven, and every one of the 9 production call sites
 * routes through this SAME private helper (verified by grep at fold time —
 * see the fold's own gate report).
 *
 * Robolectric is required (not a plain-JVM test) for [RuntimeEnvironment.getApplication]
 * as a real `Context` — same reason [SwapMarkerRecoveryGateTest] uses it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackViewModelLaunchRecoveredSyncTest {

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
    fun `a representative ungated path now awaits recovery before its own sync work runs`() = runBlocking {
        val events = mutableListOf<String>()
        val recoveryStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        val syncRan = CompletableDeferred<Unit>()
        SwapMarkerRecoveryGate.recoveryOverride = {
            events += "recovery-start"
            recoveryStarted.complete(Unit)
            releaseRecovery.await() // held open until the test explicitly releases it
            events += "recovery-end"
        }

        val vm = PlaybackViewModel()
        vm.launchRecoveredSyncForTest(RuntimeEnvironment.getApplication()) {
            events += "sync-ran"
            syncRan.complete(Unit)
        }

        recoveryStarted.await()
        assertTrue(
            "the sync work must NOT have run yet -- it is still suspended awaiting the gate",
            events.none { it == "sync-ran" },
        )

        releaseRecovery.complete(Unit)
        syncRan.await()

        assertEquals(
            "recovery must fully complete BEFORE the dependent sync work ever runs -- " +
                "this is the ordering barrier this fix completes for every launch site",
            listOf("recovery-start", "recovery-end", "sync-ran"),
            events,
        )
    }

    @Test
    fun `a null Context still runs the block -- callers own try-finally bookkeeping must never be stranded`() = runBlocking {
        var runCount = 0
        SwapMarkerRecoveryGate.recoveryOverride = { runCount++ }

        val vm = PlaybackViewModel()
        val blockRan = CompletableDeferred<Unit>()
        vm.launchRecoveredSyncForTest(null) {
            blockRan.complete(Unit)
        }
        blockRan.await()

        assertEquals(
            "a null context must never itself run SwapMarkerRecovery -- there is no Context to gate with, " +
                "but the block (and any try/finally it carries, e.g. _rescanInFlight reset) must still run",
            0,
            runCount,
        )
    }

    @Test
    fun `recovery runs exactly once across repeated calls through this seam, mirroring the gate's own memoization`() = runBlocking {
        var runCount = 0
        SwapMarkerRecoveryGate.recoveryOverride = { runCount++ }

        val vm = PlaybackViewModel()
        val ctx = RuntimeEnvironment.getApplication()
        val done1 = CompletableDeferred<Unit>()
        val done2 = CompletableDeferred<Unit>()
        vm.launchRecoveredSyncForTest(ctx) { done1.complete(Unit) }
        done1.await()
        vm.launchRecoveredSyncForTest(ctx) { done2.complete(Unit) }
        done2.await()

        assertEquals("memoized -- exactly one recovery pass across repeated gated calls", 1, runCount)
    }
}
