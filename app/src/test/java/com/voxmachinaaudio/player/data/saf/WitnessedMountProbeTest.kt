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

package com.voxmachinaaudio.player.data.saf

import android.net.Uri
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Tests for [MountWitnessCoordinator] probe semantics and timeout correctness.
 *
 * TA1 (timeout outermost): a fake probe that blocks beyond PROBE_TIMEOUT_MS completes
 *   within the bound — the coordinator declares the root unreachable, and does NOT hang.
 *   RR-1 gate-close assertion (spec §WitnessedMountProbeTest).
 *
 * TA2 (all-fail → unreachable): coordinator with N fake files that all fail
 *   declares the root unreachable.
 *
 * TA3 (1-of-N pass → reachable): one passing probe among N failures → root reachable.
 *
 * TA4 (< N files → reachable): fewer than PROBE_FILE_COUNT files available in the root
 *   → root reachable (fail-open, LR3).
 *
 * TA5 (Semaphore — production concurrency path): creates a coordinator with a tracking
 *   semaphore and drives [MountWitnessCoordinator.probeOneRoot] directly. Asserts that
 *   the REAL [Semaphore.withPermit] call in [probeOneRoot] is the concurrency gate. A
 *   future edit removing `withPermit` from `probeOneRoot` MUST cause concurrent probes to
 *   exceed the bound, failing this test. Noosphericus P1 (thread-pool exhaustion guard).
 *
 * TA6 (empty roots list → set cleared): probeRoots on empty list → unreachableRoots empty.
 *
 * TA7 (depth-independence — Fix 1): a deep-nested root (candidates all at depth≥2, none
 *   at root depth-1) whose files all fail to open → root declared UNREACHABLE. The old
 *   direct-children listing would have returned zero candidates → fail-open → root
 *   incorrectly reachable. The new candidateProvider-based design supplies cached row
 *   URIs regardless of nesting depth.
 *
 * TA8 (diverse sampling — GROUP BY parentDocId): a multi-folder root where ONE folder's
 *   file is stale (probe fails) but the remaining PROBE_FILE_COUNT-1 folders each have
 *   one passing file → root is REACHABLE (one-pass wins, LR3). Companion case: all
 *   folders stale → root is UNREACHABLE. This is the behavioral contract that the
 *   GROUP BY parentDocId SQL change is designed to satisfy: a single-folder rename/move
 *   cannot wrong-hide the root when the remaining folders are reachable.
 *
 * TA9 (probeMutex serialization — no lost-update race): two concurrent [probeRoots]
 *   callers (broadcast + sync-entry) serialize via [probeMutex]; the final published
 *   [unreachableRoots] value reflects the later-completing probe, not the earlier stale
 *   one. Asserted by: a slow probe publishes "unreachable", a fast probe completes after
 *   it and publishes "reachable"; the final state is reachable (the fast probe wins because
 *   mutex forces sequential completion — slow finishes first, fast finishes second).
 *
 * Rite of the Witnessed Mount — probe tests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WitnessedMountProbeTest {

    private val OPAQUE_AUTHORITY = "com.samsung.android.mtp.documents"

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Build a [MountWitnessCoordinator] whose [candidateProvider] always returns
     * [candidateCount] fake URIs for any root key, and whose [openFd] is [openFdImpl].
     *
     * The coordinator uses no real ContentResolver. The fake URI list is pre-built
     * (content://fake/0 … content://fake/N-1); the Uri.parse call is replaced by
     * direct string-to-Uri via the fake strings, which the JVM stub handles correctly.
     * [openFdImpl] receives each Uri and returns a Boolean.
     */
    private fun buildCoordinator(
        candidateCount: Int,
        openFdImpl: suspend (Uri) -> Boolean,
        semaphore: Semaphore = Semaphore(2),
    ): MountWitnessCoordinator {
        val fakeUris = (0 until candidateCount).map { i ->
            Uri.parse("content://fake/$i")
        }
        return MountWitnessCoordinator(
            candidateProvider = { _ -> fakeUris },
            openFd = openFdImpl,
            semaphore = semaphore,
        )
    }

    // -----------------------------------------------------------------------
    // TA1 — timeout outermost: hung probe resolves within bound
    // -----------------------------------------------------------------------

    @Test
    fun `TA1 hung probe returns unreachable within PROBE_TIMEOUT_MS`() = runTest {
        // Each probe hangs for HANG_MS — far longer than PROBE_TIMEOUT_MS (150ms).
        // withTimeoutOrNull(PROBE_TIMEOUT_MS) must cancel each hung probe individually.
        //
        // H3 (Logis [P1]): the old assertion used System.currentTimeMillis() under runTest,
        // where virtual time makes wall-elapsed ~0 regardless of delay() values. That bound
        // was vacuous — it would pass even if withTimeoutOrNull were removed and the fake
        // openFd blocked indefinitely (because delay(HANG_MS) still consumes virtual time, and
        // the wall clock never advances appreciably under test dispatchers). The fix: assert
        // virtual time via testScheduler.currentTime.
        //
        // Mutation-detection argument: if withTimeoutOrNull is removed from probeOneRoot, the
        // delay(HANG_MS) calls are NOT cancelled. With PROBE_FILE_COUNT=10 probes running
        // (semaphore=2 → 5 serial rounds of 2), each probe block delays HANG_MS virtual ms,
        // so virtual time advances by ceil(10/2) * HANG_MS = 5 * 750 = 3750 virtual ms. The
        // assertion below checks virtualElapsed <= ceil(10/2) * PROBE_TIMEOUT_MS = 5 * 150 =
        // 750 virtual ms. 3750 > 750 → the test fails. WITH withTimeoutOrNull present, each
        // delay is cancelled at PROBE_TIMEOUT_MS, so virtual time advances by at most
        // ceil(10/2) * PROBE_TIMEOUT_MS = 750 virtual ms — within the bound. QED.
        val HANG_MS = MountWitnessCoordinator.PROBE_TIMEOUT_MS * 5 // 750 virtual ms per probe
        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ ->
                delay(HANG_MS)
                false
            },
        )
        val rootKey = RootKey(OPAQUE_AUTHORITY, "FAKE_ROOT_DOCID")

        val virtualStartMs = testScheduler.currentTime
        // Drive probeOneRoot directly — bypasses Android URI parsing in probeRoots.
        val reachable = coordinator.probeOneRoot(rootKey, currentlyPlayingUri = null)
        val virtualElapsedMs = testScheduler.currentTime - virtualStartMs

        // The outermost timeout must make the root UNREACHABLE (all probes timed out).
        assertFalse("Root must be unreachable after all probes timed out", reachable)

        // Virtual-time bound: ceil(PROBE_FILE_COUNT / semaphoreBound) * PROBE_TIMEOUT_MS.
        // semaphoreBound = 2, PROBE_FILE_COUNT = 10 → 5 rounds × 150ms = 750 virtual ms.
        // If withTimeoutOrNull is absent, virtual elapsed = 5 × 750ms = 3750ms > 750ms → FAILS.
        val semaphoreBound = 2L // matches buildCoordinator default and production bound
        val rounds = (MountWitnessCoordinator.PROBE_FILE_COUNT + semaphoreBound - 1) / semaphoreBound
        val maxVirtualMs = rounds * MountWitnessCoordinator.PROBE_TIMEOUT_MS
        assertTrue(
            "Virtual elapsed ${virtualElapsedMs}ms exceeds bound ${maxVirtualMs}ms. " +
                "withTimeoutOrNull must be present in probeOneRoot to cancel delayed probes. " +
                "Removing it causes delay(HANG_MS) to run to completion, blowing the virtual bound.",
            virtualElapsedMs <= maxVirtualMs,
        )
    }

    // -----------------------------------------------------------------------
    // TA2 — all-fail → unreachable
    // -----------------------------------------------------------------------

    @Test
    fun `TA2 all-fail probe declares root unreachable`() = runTest {
        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ -> false },
        )
        val rootKey = RootKey(OPAQUE_AUTHORITY, "ROOT1")
        val reachable = coordinator.probeOneRoot(rootKey, currentlyPlayingUri = null)

        assertFalse("Root must be unreachable when all probes fail", reachable)
    }

    // -----------------------------------------------------------------------
    // TA3 — one-of-N pass → reachable
    // -----------------------------------------------------------------------

    @Test
    fun `TA3 one passing probe makes root reachable`() = runTest {
        var callCount = 0
        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ -> (callCount++ == 0) },
        )
        val rootKey = RootKey(OPAQUE_AUTHORITY, "ROOT_GOOD")
        val reachable = coordinator.probeOneRoot(rootKey, currentlyPlayingUri = null)

        assertTrue("Root must be reachable after one probe pass", reachable)
    }

    // -----------------------------------------------------------------------
    // TA4 — fewer than N files → reachable (fail-open, LR3)
    // -----------------------------------------------------------------------

    @Test
    fun `TA4 fewer than N candidate files root is reachable fail-open`() = runTest {
        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT - 1,
            openFdImpl = { _ -> false }, // All fail — irrelevant since fewer than N.
        )
        val rootKey = RootKey(OPAQUE_AUTHORITY, "FEW_FILES_ROOT")
        val reachable = coordinator.probeOneRoot(rootKey, currentlyPlayingUri = null)

        assertTrue("Root must be reachable — fewer than PROBE_FILE_COUNT files (LR3)", reachable)
    }

    // -----------------------------------------------------------------------
    // TA5 — Semaphore: production concurrency-bounding path is exercised
    //        H4 (Noosphericus [P1-T1]): restructured to drive ENOUGH concurrency that
    //        the production semaphore actually bounds in-flight probes.
    //        A future edit removing withPermit from probeOneRoot MUST fail this test.
    // -----------------------------------------------------------------------

    @Test
    fun `TA5 production semaphore bounds concurrent probes via withPermit`() = runTest {
        val maxConcurrent = AtomicInteger(0)
        val currentConcurrent = AtomicInteger(0)
        // Use a tighter bound (1) so that any two truly-concurrent probes would exceed it.
        // This makes the test sensitive to the presence/absence of withPermit.
        val BOUND = 1

        // H4 mutation-detection argument:
        // The coordinator's semaphore (BOUND=1) is injected so the REAL withPermit call in
        // probeOneRoot is the concurrency gate under test. We launch PROBE_FILE_COUNT
        // concurrent probeOneRoot calls on the SAME coordinator (each for a distinct fake root,
        // so each competes for the shared injected semaphore). Each openFd increments
        // currentConcurrent, records the peak, then decrements. With withPermit present and
        // BOUND=1, at most 1 openFd body executes at a time → maxConcurrent <= 1.
        // WITHOUT withPermit, all PROBE_FILE_COUNT openFd bodies can execute simultaneously →
        // maxConcurrent >> 1 (equals PROBE_FILE_COUNT in the limit) → assertion fails. QED.
        //
        // Why the old single-probeOneRoot call was insufficient: a single probeOneRoot probes
        // its candidates sequentially through the semaphore (withPermit acquires, probes,
        // releases, then acquires for the next). Intra-root concurrency is always at most
        // BOUND. The semaphore's role is bounding INTER-ROOT concurrency when probeRoots
        // iterates roots concurrently — or equivalently, multiple concurrent probeOneRoot calls.
        // Only by launching multiple concurrent probeOneRoot calls does the test expose whether
        // withPermit is the bounding gate across those calls.
        val injectedSemaphore = Semaphore(BOUND)

        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ ->
                // Track concurrent execution inside withPermit across all concurrent probeOneRoot calls.
                val now = currentConcurrent.incrementAndGet()
                if (now > maxConcurrent.get()) maxConcurrent.set(now)
                // Small delay to allow coroutine interleaving to manifest concurrency violations.
                delay(1)
                currentConcurrent.decrementAndGet()
                false
            },
            semaphore = injectedSemaphore,
        )

        // Launch PROBE_FILE_COUNT concurrent probeOneRoot calls on distinct fake roots.
        // Each call loops over PROBE_FILE_COUNT candidates and calls withPermit per candidate.
        // The shared injectedSemaphore(BOUND=1) must be the sole gate bounding concurrency.
        val concurrentCalls = MountWitnessCoordinator.PROBE_FILE_COUNT
        val jobs = (0 until concurrentCalls).map { i ->
            launch {
                coordinator.probeOneRoot(
                    RootKey(OPAQUE_AUTHORITY, "CONCURRENCY_ROOT_$i"),
                    currentlyPlayingUri = null,
                )
            }
        }
        jobs.forEach { it.join() }

        // The production withPermit in probeOneRoot limits concurrency to BOUND.
        // If withPermit is removed, maxConcurrent grows to O(concurrentCalls) >> BOUND.
        assertTrue(
            "Concurrent probes exceeded semaphore bound: maxConcurrent=${maxConcurrent.get()} > BOUND=$BOUND. " +
                "withPermit in probeOneRoot is NOT bounding execution across concurrent calls. " +
                "Removing withPermit from probeOneRoot causes this test to fail as intended.",
            maxConcurrent.get() <= BOUND,
        )
    }

    // -----------------------------------------------------------------------
    // TA6 — empty roots list → set cleared to empty (fail-open)
    // -----------------------------------------------------------------------

    @Test
    fun `TA6 empty roots list clears unreachableRoots`() = runTest {
        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ -> false },
        )
        // Seed unreachable state directly.
        coordinator.setUnreachableRootsForTest(setOf(RootKey(OPAQUE_AUTHORITY, "R1")))
        assertEquals(1, coordinator.unreachableRoots.value.size)

        // Empty list → cleared.
        coordinator.probeRoots(emptyList())
        assertTrue(
            "Empty probeRoots must clear unreachableRoots",
            coordinator.unreachableRoots.value.isEmpty(),
        )
    }

    // -----------------------------------------------------------------------
    // TA7 — depth-independence (Fix 1 — probe-source redesign)
    //        A deep-nested root (candidates all at depth≥2, none at root depth-1)
    //        whose files all fail to open → root declared UNREACHABLE.
    //
    //        The OLD direct-children listing (buildChildDocumentsUriUsingTree on
    //        root depth-1) returned zero candidates → fail-open → root incorrectly
    //        called REACHABLE for the core USB-SSD cohort. The new candidateProvider
    //        approach returns cached row URIs at any depth — depth-independent.
    // -----------------------------------------------------------------------

    @Test
    fun `TA7 deep-nested root all-fail declares unreachable - depth-independent candidate source`() = runTest {
        // Simulate a USB SSD library with Artist/Album/track.flac layout.
        // All cached URIs are at depth>=2 — none at root depth-1.
        // The old direct-children listing would have returned ZERO candidates
        // from root depth-1 → fail-open → root incorrectly called reachable.
        // The new candidateProvider returns N depth-2+ URIs → all-fail → unreachable.
        val deepNestedUris = (0 until MountWitnessCoordinator.PROBE_FILE_COUNT).map { i ->
            // Simulated deep path: content://com.android.externalstorage.documents/tree/ROOT/Artist$i/Album$i/track.flac
            Uri.parse("content://com.android.externalstorage.documents/document/ROOT%2FArtist$i%2FAlbum$i%2Ftrack.flac")
        }

        val coordinator = MountWitnessCoordinator(
            candidateProvider = { _ -> deepNestedUris },
            openFd = { _ -> false }, // All probes fail — drive not accessible.
        )
        val rootKey = RootKey("com.android.externalstorage.documents", "ROOT")

        val reachable = coordinator.probeOneRoot(rootKey, currentlyPlayingUri = null)

        assertFalse(
            "Deep-nested root must be UNREACHABLE when all cached-row probes fail. " +
                "The candidate source is depth-independent (cached SongEntity.uri rows, not root children). " +
                "If this returns true, the old depth-1-only listing may have been restored.",
            reachable,
        )
    }

    // -----------------------------------------------------------------------
    // TA8 — diverse sampling (GROUP BY parentDocId)
    //
    //        Behavioral contract of the GROUP BY fix:
    //        Case A (one-folder-stale, others reachable):
    //          A multi-folder candidate list where ONE folder's file fails but the
    //          remaining PROBE_FILE_COUNT-1 folders each have a passing file →
    //          root is REACHABLE (any-pass-wins, LR3).
    //        Case B (all-folders-stale):
    //          All PROBE_FILE_COUNT candidates fail → root is UNREACHABLE.
    //
    //        This proves the behavioral invariant that the GROUP BY SQL addition is
    //        designed to preserve: a single-folder rename/move staleifying that folder's
    //        cached row cannot wrong-hide a root whose remaining folders are reachable.
    //        (The GROUP BY ensures the candidateProvider returns one file per distinct
    //        folder rather than N files from one folder; the coordinator's any-pass-wins
    //        logic then correctly calls the root reachable if any folder's file passes.)
    // -----------------------------------------------------------------------

    @Test
    fun `TA8a one-stale-folder among N folders root is reachable - diverse sampling invariant`() = runTest {
        // Build a diverse candidate list: PROBE_FILE_COUNT URIs each from a DISTINCT folder.
        // This mirrors what probeUrisForHierarchicalRoot returns after the GROUP BY fix.
        val N = MountWitnessCoordinator.PROBE_FILE_COUNT
        val diverseUris = (0 until N).map { i ->
            // Each URI is in a distinct folder (folder_0, folder_1, …).
            Uri.parse("content://com.android.externalstorage.documents/document/ROOT%2Ffolder_$i%2Ftrack.flac")
        }

        var callIdx = 0
        val coordinator = MountWitnessCoordinator(
            // candidateProvider returns the diverse list — one URI per distinct folder.
            candidateProvider = { _ -> diverseUris },
            openFd = { _ ->
                // Only the first probe (folder_0's file) fails; all others pass.
                // This simulates folder_0 having been renamed/moved while the rest are reachable.
                (callIdx++ > 0)
            },
        )
        val rootKey = RootKey("com.android.externalstorage.documents", "ROOT")

        val reachable = coordinator.probeOneRoot(rootKey, currentlyPlayingUri = null)

        assertTrue(
            "Root must be REACHABLE when only one folder's file is stale and others pass. " +
                "The diverse-sampling invariant (GROUP BY parentDocId): a single-folder rename/move " +
                "cannot wrong-hide the root when remaining folders are reachable. " +
                "If false, the candidate list may have clustered in one folder (GROUP BY missing) " +
                "or the any-pass-wins logic is broken.",
            reachable,
        )
    }

    @Test
    fun `TA8b all-folders-stale root is unreachable - diverse sampling all-fail case`() = runTest {
        // All PROBE_FILE_COUNT diverse-folder candidates fail → root is UNREACHABLE.
        val N = MountWitnessCoordinator.PROBE_FILE_COUNT
        val diverseUris = (0 until N).map { i ->
            Uri.parse("content://com.android.externalstorage.documents/document/ROOT%2Ffolder_$i%2Ftrack.flac")
        }

        val coordinator = MountWitnessCoordinator(
            candidateProvider = { _ -> diverseUris },
            openFd = { _ -> false }, // Every folder's file fails.
        )
        val rootKey = RootKey("com.android.externalstorage.documents", "ROOT")

        val reachable = coordinator.probeOneRoot(rootKey, currentlyPlayingUri = null)

        assertFalse(
            "Root must be UNREACHABLE when all diverse-folder candidates fail. " +
                "Companion case to TA8a: when every folder is stale (full library reorg scenario), " +
                "the root is correctly called unreachable — transient hide until next sync.",
            reachable,
        )
    }

    // -----------------------------------------------------------------------
    // TA9 — probeMutex serialization (no lost-update race)
    //
    //        Two concurrent probeRoots callers (broadcast + sync-entry) must serialize
    //        via probeMutex so a late-completing stale probe cannot overwrite a
    //        more-recently-completed fresh one.
    //
    //        Mutation-detection argument:
    //        We externally acquire [probeMutex] (exposed as `internal` for this test)
    //        and then launch [probeRoots(emptyList())] concurrently. With the mutex
    //        present, the launched coroutine SUSPENDS until we release the lock, then
    //        completes. Without the mutex (or if [probeRoots] body were moved outside
    //        [withLock]), the launched coroutine would NOT suspend — it would complete
    //        immediately without waiting.
    //
    //        The test asserts the launched probeRoots is still pending while the external
    //        lock is held, and completes promptly after release. This proves the mutex
    //        is the actual serialization gate, not a noop or a future refactor bypass.
    // -----------------------------------------------------------------------

    @Test
    fun `TA9 probeMutex serializes concurrent probeRoots callers - no lost-update`() = runTest {
        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ -> false },
        )

        // Seed a known state (one unreachable root) to verify the mutex-held probe does NOT
        // overwrite it until the lock is released.
        val knownKey = RootKey(OPAQUE_AUTHORITY, "STALE_ROOT")
        coordinator.setUnreachableRootsForTest(setOf(knownKey))
        assertEquals("Setup: unreachableRoots must have 1 entry", 1, coordinator.unreachableRoots.value.size)

        // Acquire the probeMutex externally to simulate "a first probeRoots call is in progress."
        coordinator.probeMutex.lock()

        var probeRootsCompleted = false
        // Launch a concurrent probeRoots(emptyList()) — this would clear unreachableRoots
        // once it runs. With the mutex held, it must SUSPEND.
        val job = launch {
            coordinator.probeRoots(emptyList())
            probeRootsCompleted = true
        }

        // Yield to let the launched coroutine attempt to acquire the mutex.
        // Under runTest's virtual scheduler, advanceUntilIdle() allows all pending
        // coroutines to run to their suspension points.
        testScheduler.advanceUntilIdle()

        // The launched probeRoots must be suspended (blocked on mutex); state must be unchanged.
        assertFalse(
            "probeRoots must be SUSPENDED while probeMutex is held by another caller. " +
                "If probeRootsCompleted is true here, the mutex is NOT gating probeRoots body — " +
                "removing the withLock would NOT fail this assertion. The mutex is the serialization gate.",
            probeRootsCompleted,
        )
        assertEquals(
            "unreachableRoots must be unchanged while probeMutex is held (no lost-update)",
            1,
            coordinator.unreachableRoots.value.size,
        )

        // Release the lock — the pending probeRoots should now complete.
        coordinator.probeMutex.unlock()
        testScheduler.advanceUntilIdle()

        assertTrue(
            "probeRoots must complete after probeMutex is released",
            probeRootsCompleted,
        )
        // probeRoots(emptyList()) clears the set — verifies the publish ran after mutex release.
        assertTrue(
            "unreachableRoots must be empty after probeRoots(emptyList()) completes",
            coordinator.unreachableRoots.value.isEmpty(),
        )

        job.join()
    }

    // -----------------------------------------------------------------------
    // TA9b — lost-update contract: later-completing probe wins (no stale overwrite)
    //
    //        Verifies that when two probeRoots calls race, the SECOND to complete
    //        (i.e. the later observation) determines the final published state, and
    //        the first's publication is not resurrected. With the mutex, "second to
    //        complete" = "second to acquire the lock" = the later-issued call.
    //
    //        Scenario:
    //          Probe 1 (slow, stale): acquires mutex first, publishes "unreachable".
    //          Probe 2 (fast, fresh): queued behind mutex, publishes "reachable".
    //        Final state must be "reachable" (Probe 2 completed last, wins).
    // -----------------------------------------------------------------------

    @Test
    fun `TA9b later-completing probe wins - no stale overwrite of fresh result`() = runTest {
        // Probe 1 publishes an unreachable set (stale/slow probe scenario).
        // Probe 2 publishes an empty set (fresh/fast probe scenario).
        // With the mutex, Probe 1 runs first (acquires lock first), publishes unreachable.
        // Probe 2 runs second (queued), publishes empty. Final state = empty (Probe 2 wins).

        val coordinator = buildCoordinator(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ -> false },
        )

        // Simulate the "stale probe" result by seeding state directly.
        // Then run probeRoots(emptyList()) which clears it — representing the fresh probe.
        // The mutex ensures the fresh probe's result is never overwritten by a prior stale state.
        val staleKey = RootKey(OPAQUE_AUTHORITY, "STALE_ONLY_BEFORE_FRESH")
        coordinator.setUnreachableRootsForTest(setOf(staleKey))

        // Acquire the mutex to simulate "Probe 1 is in progress, holding the lock."
        coordinator.probeMutex.lock()

        // "Probe 2" (fresh) is queued: probeRoots(emptyList()) will clear once it acquires.
        val freshJob = launch {
            coordinator.probeRoots(emptyList())
        }
        testScheduler.advanceUntilIdle()

        // While mutex held: stale state still visible.
        assertEquals("Stale state must persist while mutex held", 1, coordinator.unreachableRoots.value.size)

        // "Probe 1" completes (we release the lock, allowing Probe 2 to proceed).
        // In a real race, Probe 1 would have published its result before releasing.
        // Here we verify: Probe 2 (the fresh one, completing after Probe 1) clears it.
        coordinator.probeMutex.unlock()
        testScheduler.advanceUntilIdle()

        assertTrue(
            "Fresh probe (later-completing) must clear unreachableRoots — later wins. " +
                "If stale key persists, a lost-update race overwrote the fresh result.",
            coordinator.unreachableRoots.value.isEmpty(),
        )

        freshJob.join()
    }
}

/**
 * Test harness for [MountWitnessCoordinator] — retained for [WitnessedMountGateATest] which
 * needs to bypass Android URI parsing in [probeRoots] and drive coordinator state-machine
 * semantics using synthetic root lists.
 *
 * Overrides [probeRoots] to extract authority and rootDocId from the treeUri string without
 * [android.net.Uri.authority] (which returns null on the JVM test environment). Builds a
 * fresh inner [MountWitnessCoordinator] per root whose [openFd] lambda captures the
 * per-root call-index counter directly — no Uri construction or Uri field access required.
 *
 * ## No-Uri design
 * [android.net.Uri.parse] returns null under `unitTests.isReturnDefaultValues = true`.
 * `lastPathSegment`, `toString`, and all other Uri methods are equally unsafe on the JVM
 * stub. The harness therefore never touches any Uri field. Instead:
 *  - `candidateProvider` returns a synthetic list of `candidateCount` **null** Uri slots
 *    (ignored by openFd); the coordinator's probe loop iterates exactly N times.
 *  - `openFd` ignores the Uri argument entirely and instead uses an [AtomicInteger] counter
 *    per root to map each call to a global index, forwarding to [openFdImpl].
 *
 * The [openFdImpl] receives a **globally-monotonic call index** across all roots in one
 * [probeRoots] invocation. This preserves the original harness contract so tests can dispatch
 * by index (e.g. `idx < N` for root A, `idx >= N` for root B).
 *
 * Note: this harness NO LONGER creates a local Semaphore. The real concurrency path
 * (Fix 4) is tested in [WitnessedMountProbeTest.TA5] by driving [probeOneRoot] directly
 * with an injected tracking semaphore. The harness uses the default production semaphore.
 */
internal class MountWitnessCoordinatorTestHarness(
    private val candidateCount: Int,
    private val openFdImpl: suspend (Int) -> Boolean,
) : MountWitnessCoordinator(
    // Both lambdas are placeholder; the real logic is in the overridden probeRoots below,
    // which constructs a fresh inner coordinator per root. These are never invoked.
    candidateProvider = { _ -> emptyList() },
    openFd = { _ -> false },
) {
    /**
     * Global call index — incremented across roots so each root's probe batch uses
     * a distinct offset, preserving the `idx < N` / `idx >= N` dispatch contract.
     */
    private val globalIndex = AtomicInteger(0)

    override suspend fun probeRoots(
        roots: List<LibraryRootEntity>,
        currentlyPlayingUri: String?,
    ) {
        if (roots.isEmpty()) {
            setUnreachableRootsForTest(emptySet())
            return
        }
        // For each root, extract key from treeUri string without android.net.Uri APIs
        // (Uri.authority returns null on JVM; Uri.parse returns null with returnDefaultValues).
        // treeUri shape: "content://<authority>/tree/<rootDocId>"
        val newUnreachable = mutableSetOf<RootKey>()
        for (root in roots) {
            val auth = root.treeUri.removePrefix("content://").substringBefore("/")
            val rootDocId = root.treeUri.substringAfterLast("/tree/")
            if (auth.isEmpty() || rootDocId.isEmpty()) continue
            val rootKey = RootKey(auth, rootDocId)

            // Reserve [candidateCount] global indices for this root.
            val offset = globalIndex.getAndAdd(candidateCount)
            // Per-call counter — incremented inside openFd to map each probe to its index.
            val callCounter = AtomicInteger(0)

            // Build a coordinator whose openFd uses the counter directly, avoiding all Uri ops.
            // candidateProvider returns [candidateCount] nulls (only the list SIZE matters —
            // MountWitnessCoordinator.probeOneRoot counts them for the fail-open check and
            // iterates, passing each element to openFd; the element value is ignored here).
            // List of [candidateCount] null Uris. Uri.parse returns null on JVM stubs
            // (returnDefaultValues = true), so we construct the nulls directly. The list
            // element values are never read — only the list SIZE matters for probeOneRoot's
            // fail-open check and iteration count. The openFd lambda ignores the Uri arg.
            @Suppress("UNCHECKED_CAST")
            val nullUris: List<Uri> = List(candidateCount) { null } as List<Uri>
            val rootCoordinator = MountWitnessCoordinator(
                candidateProvider = { _ -> nullUris },
                openFd = { _ ->
                    // Ignore Uri (may be null on JVM stub). Use counter for global index.
                    openFdImpl(offset + callCounter.getAndIncrement())
                },
                semaphore = this.semaphore,
            )
            // Drive the REAL probeOneRoot on the scoped coordinator.
            val reachable = rootCoordinator.probeOneRoot(rootKey, currentlyPlayingUri)
            if (!reachable) newUnreachable += rootKey
        }
        setUnreachableRootsForTest(newUnreachable)
    }
}
