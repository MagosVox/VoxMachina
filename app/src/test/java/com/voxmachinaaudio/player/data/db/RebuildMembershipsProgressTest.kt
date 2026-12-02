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

package com.voxmachinaaudio.player.data.db

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TA1: [LogicalSongDao.rebuildMemberships] `onProgress` callback semantics:
 *      (a) first emission is (0, total); final emission is (total, total);
 *      (b) intermediate emissions have monotonically non-decreasing `current`;
 *      (c) at least one mid-emission exists for inputs larger than the stride
 *          threshold (50 songs); (d) empty input emits (0,0) then (0,0) with no
 *          intermediate emissions.
 *
 * TA2: The Manage Duplicates "Run Dedup" progress bar advances smoothly and
 *      always completes — it never stalls at 0% or at a partial percentage,
 *      and does not emit a "100%" before the rebuild is actually done. The bar
 *      starts at 0 and ends at 100 for every library size.
 *
 * TA3: Progress-callback contract specified in the rebuildMemberships KDoc.
 *      Without the final (total, total) emission the bar stays below 100%.
 *      Without monotonicity the progress bar can jump backwards. Without at
 *      least one mid-emission on large inputs the bar appears frozen until
 *      completion. These tests exercise the logic via a full in-memory
 *      DAO stub — no Room or Android runtime required.
 *
 * Rite of Collation — Gate 3.
 */
class RebuildMembershipsProgressTest {

    /**
     * Full in-memory implementation of [LogicalSongDao] backed by mutable lists.
     * Room `@Transaction` and `@Insert`/`@Query` annotations are inert in the JVM
     * test context; the concrete Kotlin body of [rebuildMemberships] executes
     * directly against these in-memory data structures.
     */
    private class InMemoryLogicalSongDao(
        private val seedSongs: List<SongForGrouping> = emptyList(),
        private val seedSplits: List<SongSplitOverrideEntity> = emptyList(),
    ) : LogicalSongDao {

        private val logicalSongs = mutableListOf<LogicalSongEntity>()
        private val memberships = mutableListOf<SongLogicalMembershipEntity>()
        private val splitOverrides = seedSplits.toMutableList()
        private val dedupOverrides = mutableListOf<UserDedupOverrideEntity>()
        private var nextLogicalId = 1L

        // Rite of the Quiet Forge — Gate 3: new selectAllFingerprints surface.
        override suspend fun selectAllFingerprints(): List<String> =
            logicalSongs.map { it.fingerprint }

        override suspend fun allLogicalSongs(): List<LogicalSongEntity> = logicalSongs.toList()
        override suspend fun allMemberships(): List<SongLogicalMembershipEntity> = memberships.toList()
        override fun allMembershipsFlow(): Flow<List<SongLogicalMembershipEntity>> = emptyFlow()
        override fun membershipCountFlow(): Flow<Int> = flowOf(memberships.size)
        override fun allUserDedupOverridesFlow(): Flow<List<UserDedupOverrideEntity>> = emptyFlow()
        override fun allSplitOverridesFlow(): Flow<List<SongSplitOverrideEntity>> = emptyFlow()
        override fun pendingSplitsCountFlow(): Flow<Int> = flowOf(0)
        override suspend fun membershipForSong(songId: Long): SongLogicalMembershipEntity? =
            memberships.firstOrNull { it.songId == songId }
        override suspend fun membersOfGroup(logicalSongId: Long): List<SongLogicalMembershipEntity> =
            memberships.filter { it.logicalSongId == logicalSongId }
        override suspend fun orphanLogicalSongs(): List<LogicalSongEntity> =
            logicalSongs.filter { ls -> memberships.none { it.logicalSongId == ls.id } }
        override suspend fun allSplitOverrides(): List<SongSplitOverrideEntity> = splitOverrides.toList()
        override suspend fun allUserDedupOverrides(): List<UserDedupOverrideEntity> = dedupOverrides.toList()
        override suspend fun userDedupOverride(fingerprint: String): UserDedupOverrideEntity? =
            dedupOverrides.firstOrNull { it.fingerprint == fingerprint }
        override suspend fun insertSplitOverride(entity: SongSplitOverrideEntity) {
            splitOverrides.removeIf { it.songId == entity.songId }
            splitOverrides.add(entity)
        }
        override suspend fun insertUserDedupOverride(entity: UserDedupOverrideEntity) {
            dedupOverrides.removeIf { it.fingerprint == entity.fingerprint }
            dedupOverrides.add(entity)
        }
        override suspend fun insertLogicalSong(entity: LogicalSongEntity): Long {
            val assigned = nextLogicalId++
            logicalSongs.add(entity.copy(id = assigned))
            return assigned
        }
        override suspend fun insertMembership(entity: SongLogicalMembershipEntity) {
            memberships.add(entity)
        }
        override suspend fun deleteAllMemberships() { memberships.clear() }
        override suspend fun deleteAllLogicalSongs() { logicalSongs.clear() }
        override suspend fun deleteAllUserDedupOverrides() { dedupOverrides.clear() }
        override suspend fun deleteSplitOverride(songId: Long) {
            splitOverrides.removeIf { it.songId == songId }
        }
        override suspend fun deleteAllSplitOverrides() { splitOverrides.clear() }
        override suspend fun allSongsForGrouping(): List<SongForGrouping> = seedSongs.toList()
        override suspend fun fingerprintForLogicalSongId(logicalSongId: Long): String? =
            logicalSongs.firstOrNull { it.id == logicalSongId }?.fingerprint
    }

    private fun makeSongEntity(id: Long): SongForGrouping = SongForGrouping(
        id = id,
        title = "T",
        artist = "A",
        durationMs = 200_000L,
    )

    // ---- (a) first emission is (0, total); final emission is (total, total) ------

    @Test
    fun `first emission is (0, total) and final emission is (total, total)`() = runTest {
        // TA1: with 2 songs the first callback is (0, 2) and the last is (2, 2).
        // TA2: Progress bar initialises at 0% and always completes at 100%.
        // TA3: Boundary emissions specified by rebuildMemberships KDoc.
        val songs = (1L..2L).map { makeSongEntity(it) }
        val dao = InMemoryLogicalSongDao(seedSongs = songs)
        val emissions = mutableListOf<Pair<Int, Int>>()

        dao.rebuildMemberships { cur, tot -> emissions.add(cur to tot) }

        assertTrue("at least two emissions (0,N) and (N,N)", emissions.size >= 2)
        assertEquals(0 to songs.size, emissions.first())
        assertEquals(songs.size to songs.size, emissions.last())
    }

    // ---- (b) monotonically non-decreasing current --------------------------------

    @Test
    fun `current values in onProgress emissions are monotonically non-decreasing`() = runTest {
        // TA1: across all progress emissions, current[i] <= current[i+1].
        // TA2: Progress bar never jumps backwards.
        // TA3: Monotonicity invariant; a backwards jump would confuse the user
        //      into thinking the operation failed and restarted.
        val songs = (1L..120L).map { makeSongEntity(it) }
        val dao = InMemoryLogicalSongDao(seedSongs = songs)
        val currents = mutableListOf<Int>()

        dao.rebuildMemberships { cur, _ -> currents.add(cur) }

        for (i in 0 until currents.size - 1) {
            assertTrue(
                "current must not decrease: ${currents[i]} > ${currents[i + 1]}",
                currents[i] <= currents[i + 1],
            )
        }
    }

    // ---- (c) at least one mid-emission for inputs > 50 --------------------------

    @Test
    fun `at least one mid-emission exists for inputs larger than the stride threshold`() = runTest {
        // TA1: 101 songs (> stride=50) produce at least one emission where 0 < current < total.
        // TA2: Progress bar shows intermediate updates for realistic library sizes —
        //      it does not appear frozen until completion.
        // TA3: stride = max(total/100, 50); at 101 songs stride=50, so the loop emits
        //      at processed=50 before the final (101,101). One mid-emission is sufficient.
        val songs = (1L..101L).map { makeSongEntity(it) }
        val dao = InMemoryLogicalSongDao(seedSongs = songs)
        val emissions = mutableListOf<Pair<Int, Int>>()

        dao.rebuildMemberships { cur, tot -> emissions.add(cur to tot) }

        val midEmissions = emissions.filter { (cur, tot) -> cur > 0 && cur < tot }
        assertTrue(
            "expected at least one mid-emission for ${songs.size} songs; got $emissions",
            midEmissions.isNotEmpty(),
        )
    }

    // ---- (d) empty input ---------------------------------------------------------

    @Test
    fun `empty input emits (0,0) then (0,0) with no intermediate emissions`() = runTest {
        // TA1: zero songs → emissions are exactly [(0,0), (0,0)] (initial + final).
        // TA2: An empty library shows a progress bar that starts and immediately ends
        //      at 0%; no intermediate state shown.
        // TA3: Empty-input boundary; the final onProgress.invoke(total, total) fires
        //      with total=0, matching the documented contract.
        val dao = InMemoryLogicalSongDao(seedSongs = emptyList())
        val emissions = mutableListOf<Pair<Int, Int>>()

        dao.rebuildMemberships { cur, tot -> emissions.add(cur to tot) }

        assertEquals(
            "empty input must emit exactly (0,0) twice (initial + final)",
            listOf(0 to 0, 0 to 0),
            emissions,
        )
    }
}
