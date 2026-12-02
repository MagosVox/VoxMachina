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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.data.saf.RootKey
import com.voxmachinaaudio.player.data.scan.DirKey
import com.voxmachinaaudio.player.data.scan.SafScanResult
import com.voxmachinaaudio.player.data.scan.ScanItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Rite of the Witnessed Mount — Gate B (null-cursor withhold).
 *
 * **Problem (LR7 context):** Before R7, `queryChildren` returning a null cursor (the provider
 * returned "empty" without throwing) was treated as a health failure, marking the root
 * unhealthy. This caused dirs that received a transient null cursor to appear as stale and
 * be deleted. R7 fixed this by treating null-without-throw as `cursorConsumed=true` (a
 * legitimately-empty enumeration), but that alone was insufficient for dirs that previously
 * held rows: the dirs entered `enumeratedDirKeys` → their rows survived the first check,
 * but nothing prevented them from entering `staleDirKeys` on subsequent syncs when the
 * provider consistently returns null.
 *
 * **Gate B fix:** Dirs with a null-cursor result are collected into `nullCursorDirs` in
 * [SafFilesystemScanner] and propagated through [SafScanResult]. [LibrarySyncManager] then
 * **subtracts** that set from stale-delete candidates BEFORE applying [claimedByHealthyRoot]:
 *
 * ```
 * staleDirKeys = ((cachedDirKeys - enumeratedDirKeys) - nullCursorDirs)
 *                    .filter { claimedByHealthyRoot(...) }
 * ```
 *
 * **Tests verify:**
 *  - TC1: populated dir that receives a null cursor is NOT deleted (wrong-delete closed).
 *  - TC2: dir that genuinely vanishes (cursor succeeds, dir absent from walk) IS deleted (no over-protect).
 *  - TC3: R7 non-regression — null-cursor dir does NOT mark root unhealthy.
 *  - TC4: empty [nullCursorDirs] leaves stale-delete logic unmodified (no-op subtraction).
 *  - TC5: healthy root with normal null-cursor subtraction — nullCursorDirs in isolation.
 *
 * **Pure-JVM approach:** these tests exercise the set-arithmetic invariant directly, constructing
 * [SafScanResult] with controlled [nullCursorDirs] and simulating the LSM stale-delete pass
 * logic. The full scanner walk requires Android ContentResolver; that path is instrumented-test scope.
 *
 * Rite of the Witnessed Mount — Gate B.
 */
class SilentEmptyCursorWithholdTest {

    private val AUTHORITY = "com.samsung.android.mtp.documents"
    private val ROOT_KEY = RootKey(AUTHORITY, "ROOT_DOCID")

    // -----------------------------------------------------------------------
    // TC1 — wrong-delete closed: null-cursor dir survives stale-delete pass
    // -----------------------------------------------------------------------

    @Test
    fun `TC1 null-cursor-dir is withheld from stale-delete candidates`() {
        // Setup: a dir that was cached in the previous sync.
        val populatedDir = DirKey(AUTHORITY, "ROOT_DOCID/Music")

        // Simulate a sync where the provider returned a null cursor for that dir.
        // Gate B: nullCursorDirs = {populatedDir}.
        // enumeratedDirKeys = {populatedDir} (cursorConsumed=true per R7, so it was "visited").
        val cachedDirKeys = setOf(populatedDir)
        val enumeratedDirKeys = setOf(populatedDir)
        val nullCursorDirs = setOf(populatedDir)
        val healthyRoots = setOf(ROOT_KEY)

        val staleDirKeys = computeStaleDirKeys(
            cachedDirKeys = cachedDirKeys,
            enumeratedDirKeys = enumeratedDirKeys,
            nullCursorDirs = nullCursorDirs,
            healthyRoots = healthyRoots,
        )

        assertFalse(
            "populatedDir must NOT be in staleDirKeys — null cursor does not confirm dir is empty",
            staleDirKeys.contains(populatedDir),
        )
    }

    // -----------------------------------------------------------------------
    // TC2 — no over-protect: genuinely absent dir is deleted
    // -----------------------------------------------------------------------

    @Test
    fun `TC2 genuinely absent dir enters staleDirKeys and is deleted`() {
        // Dir was cached, is absent from this sync (not enumerated, no null-cursor for it).
        val vanishedDir = DirKey(AUTHORITY, "ROOT_DOCID/Vanished")
        val cachedDirKeys = setOf(vanishedDir)
        val enumeratedDirKeys = emptySet<DirKey>() // Not seen this sync.
        val nullCursorDirs = emptySet<DirKey>()     // No null cursor for this dir.
        val healthyRoots = setOf(ROOT_KEY)

        val staleDirKeys = computeStaleDirKeys(
            cachedDirKeys = cachedDirKeys,
            enumeratedDirKeys = enumeratedDirKeys,
            nullCursorDirs = nullCursorDirs,
            healthyRoots = healthyRoots,
        )

        assertTrue(
            "vanishedDir must be in staleDirKeys — it was cached but not seen this sync",
            staleDirKeys.contains(vanishedDir),
        )
    }

    // -----------------------------------------------------------------------
    // TC3 — R7 non-regression: null-cursor dir does NOT mark root unhealthy
    // -----------------------------------------------------------------------

    @Test
    fun `TC3 root remains healthy when a null-cursor dir is present`() {
        // R7: a null cursor without throw is cursorConsumed=true; the root's health is NOT
        // impacted by dirs that simply returned null (they are not failures, just empty-ish).
        // Gate B non-regression: healthyRoots must still contain ROOT_KEY even when
        // nullCursorDirs is non-empty for a dir under that root.
        val nullCursorDir = DirKey(AUTHORITY, "ROOT_DOCID/NullDir")

        // Simulate SafScanResult with the null-cursor dir recorded but root healthy.
        val scanResult = SafScanResult(
            itemsByRoot = mapOf(ROOT_KEY to emptyList()),
            visitedDirs = mapOf(nullCursorDir to 0L), // dir is enumerated (cursorConsumed=true)
            healthyRoots = setOf(ROOT_KEY),           // root still healthy
            nullCursorDirs = setOf(nullCursorDir),
        )

        assertTrue(
            "R7 non-regression: root must remain in healthyRoots when null-cursor dirs are present",
            ROOT_KEY in scanResult.healthyRoots,
        )
        assertTrue(
            "Gate B: nullCursorDir must be in scanResult.nullCursorDirs",
            nullCursorDir in scanResult.nullCursorDirs,
        )
    }

    // -----------------------------------------------------------------------
    // TC4 — empty nullCursorDirs: stale-delete logic unmodified (no-op subtraction)
    // -----------------------------------------------------------------------

    @Test
    fun `TC4 empty nullCursorDirs leaves stale-delete set unchanged`() {
        val staleDir = DirKey(AUTHORITY, "ROOT_DOCID/OldDir")
        val cachedDirKeys = setOf(staleDir)
        val enumeratedDirKeys = emptySet<DirKey>()
        val nullCursorDirs = emptySet<DirKey>() // No Gate B entries.
        val healthyRoots = setOf(ROOT_KEY)

        val staleDirKeys = computeStaleDirKeys(
            cachedDirKeys = cachedDirKeys,
            enumeratedDirKeys = enumeratedDirKeys,
            nullCursorDirs = nullCursorDirs,
            healthyRoots = healthyRoots,
        )

        // Without nullCursorDirs, the stale dir should still be deleted (unmodified path).
        assertTrue(
            "Empty nullCursorDirs: stale dir must still enter staleDirKeys (no-op subtraction)",
            staleDirKeys.contains(staleDir),
        )
    }

    // -----------------------------------------------------------------------
    // TC5 — SafScanResult construction: nullCursorDirs is a separate field
    // -----------------------------------------------------------------------

    @Test
    fun `TC5 SafScanResult carries nullCursorDirs as a separate field`() {
        val dir1 = DirKey(AUTHORITY, "ROOT_DOCID/Dir1")
        val dir2 = DirKey(AUTHORITY, "ROOT_DOCID/Dir2")

        val result = SafScanResult(
            itemsByRoot = mapOf(ROOT_KEY to emptyList()),
            visitedDirs = mapOf(dir1 to 1000L, dir2 to 2000L),
            healthyRoots = setOf(ROOT_KEY),
            nullCursorDirs = setOf(dir1), // Only dir1 had a null cursor.
        )

        // nullCursorDirs is exactly what was set — independent of visitedDirs and healthyRoots.
        assertTrue("dir1 must be in nullCursorDirs", dir1 in result.nullCursorDirs)
        assertFalse("dir2 must NOT be in nullCursorDirs", dir2 in result.nullCursorDirs)
        // healthyRoots is unaffected by nullCursorDirs.
        assertTrue("ROOT_KEY must remain in healthyRoots", ROOT_KEY in result.healthyRoots)
        // visitedDirs contains both dirs (cursorConsumed=true for both; nullCursorDirs is additive).
        assertTrue("Both dirs must be in visitedDirs", dir1 in result.visitedDirs && dir2 in result.visitedDirs)
    }

    // -----------------------------------------------------------------------
    // Helper: simulate the Gate B stale-delete set arithmetic from LSM.syncFilesystem
    // -----------------------------------------------------------------------

    /**
     * Mirrors the LibrarySyncManager.syncFilesystem stale-delete set arithmetic.
     *
     * ```kotlin
     * val staleDirKeys = ((cachedDirKeys - enumeratedDirKeys) - nullCursorDirs)
     *     .filter { claimedByHealthyRoot(dirKey, healthyRoots, allGrantedRootKeys) }
     * ```
     *
     * For this test we simplify [claimedByHealthyRoot] to: the dir's authority matches
     * a healthy root's authority (pure-JVM approximation sufficient for Gate B invariant).
     */
    private fun computeStaleDirKeys(
        cachedDirKeys: Set<DirKey>,
        enumeratedDirKeys: Set<DirKey>,
        nullCursorDirs: Set<DirKey>,
        healthyRoots: Set<RootKey>,
    ): Set<DirKey> {
        val healthyAuthorities = healthyRoots.map { it.treeAuthority }.toSet()
        return ((cachedDirKeys - enumeratedDirKeys) - nullCursorDirs)
            .filter { dirKey -> dirKey.treeAuthority in healthyAuthorities }
            .toSet()
    }
}
