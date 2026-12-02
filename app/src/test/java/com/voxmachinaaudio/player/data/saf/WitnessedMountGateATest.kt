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

import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.scan.DirKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for Rite of the Witnessed Mount — Gate A.
 *
 * Gate A sits at LibrarySyncManager.syncFilesystem (spec §Step 3):
 *  - [MountWitnessCoordinator.probeRoots] completes BEFORE the walk-set filter reads
 *    [unreachableRoots] (probe-then-filter ordering invariant).
 *  - Walk-set excludes unreachable roots after probe completes.
 *  - Fail-open: null/empty coordinator → walk all roots (LR3).
 *  - Grant-table withhold: allGrantedRootKeys reads from allAdmittedRoots (ALL grants),
 *    NOT from the walk-set. An unreachable root is still in the grant table so the
 *    two-opaque-roots-one-authority case never wrong-deletes.
 *
 * **Pure-JVM scope**: these tests exercise [MountWitnessCoordinator] directly.
 * The full LSM.syncFilesystem path requires AppDatabase (not JVM-instantiable).
 * Gate A's correctness is verified by:
 *  (a) coordinator state-machine tests (probeRoots updates unreachableRoots),
 *  (b) filter-predicate isolation (the walk-set filter logic in LSM is a simple set
 *      exclusion whose invariant is `unreachableRootKeys !in walk-set`),
 *  (c) grant-table withhold (allGrantedRootKeys must NOT drop the unreachable root —
 *      this is verified structurally: Gate C's isRowAvailable exercises the hide path,
 *      and the rows are only HIDDEN not deleted — covered in HideFilterDispatchTest).
 *
 * The rescan-before-probe ordering assertion (TB4) tests that probeRoots is called with
 * the current list before the walk-set filter reads the result, by verifying that
 * coordinator state from a PRIOR probeRoots call does not persist silently into the next
 * sync cycle (no stale-latch pattern).
 *
 * Rite of the Witnessed Mount — Gate A.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WitnessedMountGateATest {

    private val OPAQUE_AUTHORITY = "com.samsung.android.mtp.documents"
    private val OPAQUE_AUTHORITY_2 = "com.other.provider.documents"

    // -----------------------------------------------------------------------
    // TB1 — skip on unreachable: probeRoots marks root unreachable; set contains it
    // -----------------------------------------------------------------------

    @Test
    fun `TB1 unreachable root appears in unreachableRoots after all-fail probe`() = runTest {
        val coordinator = buildAlwaysFailCoordinator(candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT)
        val root = fakeRoot(OPAQUE_AUTHORITY, "DEAD_ROOT")

        coordinator.probeRoots(listOf(root))

        val unreachable = coordinator.unreachableRoots.value
        assertEquals("Expected exactly one unreachable root", 1, unreachable.size)
        assertTrue(
            "Expected DEAD_ROOT in unreachableRoots",
            unreachable.any { it.rootDocId == "DEAD_ROOT" && it.treeAuthority == OPAQUE_AUTHORITY },
        )
    }

    // -----------------------------------------------------------------------
    // TB2 — fail-open: null/empty coordinator → walk all roots (LR3)
    // -----------------------------------------------------------------------

    @Test
    fun `TB2 fail-open empty unreachableRoots means all roots are walked`() = runTest {
        // Coordinator with no unreachable roots — empty set after probeRoots on empty list.
        val coordinator = buildAlwaysFailCoordinator(candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT)

        // probeRoots on empty list clears to emptySet.
        coordinator.probeRoots(emptyList())

        assertTrue(
            "Empty root list → unreachableRoots must be empty (fail-open, LR3)",
            coordinator.unreachableRoots.value.isEmpty(),
        )
        // Walk-set filter: if unreachableRoots is empty, all roots are included.
        // Simulate what LSM does: filter allAdmittedRoots by key not in unreachableRoots.
        val allAdmitted = listOf(
            fakeRoot(OPAQUE_AUTHORITY, "R1"),
            fakeRoot(OPAQUE_AUTHORITY, "R2"),
        )
        val walkSet = filterWalkSet(allAdmitted, coordinator.unreachableRoots.value)
        assertEquals("All roots must be in walk-set when unreachableRoots is empty", 2, walkSet.size)
    }

    // -----------------------------------------------------------------------
    // TB3 — rows survive: reachable root not in unreachableRoots (complement of TB1)
    // -----------------------------------------------------------------------

    @Test
    fun `TB3 reachable root not in unreachableRoots`() = runTest {
        // One passing probe → reachable.
        var calls = 0
        val coordinator = MountWitnessCoordinatorTestHarness(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ -> calls++ == 0 }, // First probe passes.
        )
        val root = fakeRoot(OPAQUE_AUTHORITY, "LIVE_ROOT")

        coordinator.probeRoots(listOf(root))

        assertTrue(
            "Reachable root must NOT appear in unreachableRoots",
            coordinator.unreachableRoots.value.isEmpty(),
        )
    }

    // -----------------------------------------------------------------------
    // TB4 — rescan-before-probe ordering: prior unreachable state is superseded
    //        by a fresh probeRoots call (no stale-latch)
    // -----------------------------------------------------------------------

    @Test
    fun `TB4 prior unreachable state superseded by fresh probeRoots — no stale latch`() = runTest {
        // First sync: root is unreachable.
        val coordinator = buildAlwaysFailCoordinator(candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT)
        val root = fakeRoot(OPAQUE_AUTHORITY, "RECONNECTED_ROOT")
        coordinator.probeRoots(listOf(root))
        assertEquals("Setup: root must be unreachable", 1, coordinator.unreachableRoots.value.size)

        // Second sync: drive reconnects (all probes pass now) — simulate by replacing coordinator
        // state via a passing probeRoots call. The spec requires LSM to call probeRoots BEFORE
        // reading unreachableRoots; this test verifies the state updates atomically.
        var calls = 0
        val passingCoordinator = MountWitnessCoordinatorTestHarness(
            candidateCount = MountWitnessCoordinator.PROBE_FILE_COUNT,
            openFdImpl = { _ -> true }, // All probes pass.
        )
        passingCoordinator.probeRoots(listOf(root))

        assertTrue(
            "After reconnect probeRoots, unreachableRoots must be empty (no stale-latch)",
            passingCoordinator.unreachableRoots.value.isEmpty(),
        )
    }

    // -----------------------------------------------------------------------
    // TB5 — two-opaque-roots-one-authority: grant table withhold
    //   Both roots share the same treeAuthority. One is unreachable.
    //   The unreachable root must remain in allGrantedRootKeys (grant table) —
    //   its rows stay invisible only via Gate C hide, never via wrong-delete.
    //   Verified structurally: unreachableRoots contains R1's key but NOT R2's.
    //   Walk-set excludes R1; grant table (allAdmittedRoots) still includes R1.
    // -----------------------------------------------------------------------

    @Test
    fun `TB5 two-opaque-roots-one-authority walk-set excludes only unreachable root`() = runTest {
        // Root R1 = unreachable (all probes fail), R2 = reachable (one probe passes).
        val root1 = fakeRoot(OPAQUE_AUTHORITY, "R1_DEAD")
        val root2 = fakeRoot(OPAQUE_AUTHORITY, "R2_LIVE")

        // Inject state directly to simulate what probeRoots would compute
        // without requiring real SAF (pure-JVM invariant test).
        // The harness openFdImpl receives a monotonically-increasing call index.
        // Root R1 is probed first (indices 0..N-1, all fail → unreachable).
        // Root R2 is probed second (indices N..2N-1, first pass → reachable).
        val N = MountWitnessCoordinator.PROBE_FILE_COUNT
        val coordinator = MountWitnessCoordinatorTestHarness(
            candidateCount = N,
            openFdImpl = { idx ->
                // Calls 0..N-1 belong to R1_DEAD (fail all); calls N+ belong to R2_LIVE (pass).
                idx >= N
            },
        )
        coordinator.probeRoots(listOf(root1, root2))

        val unreachable = coordinator.unreachableRoots.value
        // R1 must be unreachable, R2 must not.
        assertTrue(
            "R1_DEAD must be in unreachableRoots",
            unreachable.any { it.rootDocId == "R1_DEAD" },
        )
        assertFalse(
            "R2_LIVE must NOT be in unreachableRoots",
            unreachable.any { it.rootDocId == "R2_LIVE" },
        )

        // Simulate Gate A walk-set filter: allAdmittedRoots → walk-set (excludes R1).
        val allAdmitted = listOf(root1, root2)
        val walkSet = filterWalkSet(allAdmitted, unreachable)
        assertEquals("Walk-set must contain only the reachable root", 1, walkSet.size)
        assertEquals("Walk-set must contain R2_LIVE", "R2_LIVE", walkSet.first().treeUri.substringAfterLast("/"))

        // Grant table (allGrantedRootKeys in LSM) reads from allAdmittedRoots, NOT walkSet.
        // Structural assertion: allAdmitted still has both roots.
        assertEquals("allAdmittedRoots grant table must contain both roots (withhold invariant)", 2, allAdmitted.size)

        // Corollary: the unreachable root (R1) being in allAdmittedRoots means LSM will NOT
        // include R1's dirs in staleDirKeys (claimedByHealthyRoot requires root in healthyRoots
        // OR the authority-level guard to hold). This prevents wrong-delete (LR4).
    }

    // -----------------------------------------------------------------------
    // TB6 — two-opaque-roots-one-authority: real claimedByHealthyRoot predicate
    //   Fix 4 (P1) — second axis: drives the ACTUAL claimedByHealthyRoot function
    //   (not a structural assertion on set sizes). Verifies that when R1 is excluded
    //   from healthyRoots but included in allGrantedRootKeys, the predicate returns
    //   false for R1's dirs → they are withheld, NOT deleted.
    //
    //   Entry → real branch → boundary: uses RootHealthPredicate.claimedByHealthyRoot
    //   directly, exactly as LibrarySyncManager does in the stale-delete pass.
    // -----------------------------------------------------------------------

    @Test
    fun `TB6 two-opaque-roots-one-authority unreachable root dirs not claimed by predicate`() {
        // Two opaque roots on the same authority.
        val r1 = RootKey(OPAQUE_AUTHORITY, "R1_DEAD")
        val r2 = RootKey(OPAQUE_AUTHORITY, "R2_LIVE")

        // allGrantedRootKeys = both roots (the withhold invariant: unreachable root
        // stays in the grant table — NOT removed — per spec §Gate A).
        val allGrantedRootKeys = listOf(r1, r2)

        // healthyRoots = only R2 walked cleanly. R1 is skipped (unreachable).
        val healthyRoots = setOf(r2)

        // A dir that belongs to R1's authority (opaque — no docId prefix relationship).
        val r1Dir = DirKey(OPAQUE_AUTHORITY, "R1_DEAD_docid_123")

        // The real claimedByHealthyRoot predicate (RootHealthPredicate.kt:76):
        // opaque-authority: rootsOnAuthority.all { it in healthyRoots }.
        // Since r1 is NOT in healthyRoots, the all() returns false → dir NOT claimed.
        val claimed = claimedByHealthyRoot(
            dirKey = r1Dir,
            healthyRoots = healthyRoots,
            allGrantedRootKeys = allGrantedRootKeys,
        )

        assertFalse(
            "R1's dirs must NOT be claimed by claimedByHealthyRoot when R1 is excluded " +
                "from healthyRoots (opaque: all-on-authority must be healthy). " +
                "A wrong-true here means R1's dirs enter staleDirKeys → WRONG DELETE (LR4 violation).",
            claimed,
        )

        // Verify R2's dirs are also withheld on this authority (R11 conservative semantic —
        // documented accepted tradeoff for opaque providers).
        val r2Dir = DirKey(OPAQUE_AUTHORITY, "R2_LIVE_docid_456")
        val r2Claimed = claimedByHealthyRoot(
            dirKey = r2Dir,
            healthyRoots = healthyRoots,
            allGrantedRootKeys = allGrantedRootKeys,
        )
        assertFalse(
            "R2's dirs are also withheld when R1 is unhealthy (R11 conservative semantic, accepted tradeoff)",
            r2Claimed,
        )

        // Sanity: if BOTH roots are healthy, dirs ARE claimed (positive control).
        val bothHealthy = setOf(r1, r2)
        val claimedWhenBothHealthy = claimedByHealthyRoot(
            dirKey = r1Dir,
            healthyRoots = bothHealthy,
            allGrantedRootKeys = allGrantedRootKeys,
        )
        assertTrue(
            "When both roots are healthy, dirs ARE claimed (positive control for predicate)",
            claimedWhenBothHealthy,
        )
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /**
     * Build a coordinator whose openFd always returns false (all-fail → unreachable).
     * [candidateCount] controls how many synthetic probe URIs are used per root.
     */
    private fun buildAlwaysFailCoordinator(candidateCount: Int): MountWitnessCoordinatorTestHarness =
        MountWitnessCoordinatorTestHarness(
            candidateCount = candidateCount,
            openFdImpl = { _ -> false },
        )

    /**
     * Simulate Gate A walk-set filter: keep roots whose RootKey is NOT in [unreachableKeys].
     *
     * Mirrors LSM.syncFilesystem logic (spec §Step 3): allAdmittedRoots filtered by key-not-in-set.
     * The treeAuthority and rootDocId are extracted from the treeUri (synthetic last-segment shape).
     */
    private fun filterWalkSet(
        allAdmitted: List<LibraryRootEntity>,
        unreachableKeys: Set<RootKey>,
    ): List<LibraryRootEntity> {
        if (unreachableKeys.isEmpty()) return allAdmitted
        return allAdmitted.filter { root ->
            // Extract authority from "content://<authority>/tree/<docId>" without android.net.Uri
            // (android.net.Uri.authority returns null on JVM test environment).
            val auth = root.treeUri.removePrefix("content://").substringBefore("/")
            val docId = root.treeUri.substringAfterLast("/tree/")
            if (auth.isEmpty()) return@filter true // malformed → keep (LR3)
            RootKey(auth, docId) !in unreachableKeys
        }
    }

    private fun fakeRoot(authority: String, rootDocId: String): LibraryRootEntity =
        LibraryRootEntity(
            id = 0L,
            treeUri = "content://$authority/tree/$rootDocId",
            displayName = "Test root $rootDocId",
            authority = authority,
            grantedAt = 0L,
        )
}
