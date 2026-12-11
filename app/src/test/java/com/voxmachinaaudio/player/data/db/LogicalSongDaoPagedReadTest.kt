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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The list flows ([LogicalSongDao.allMembershipsFlow],
 * [LogicalSongDao.allUserDedupOverridesFlow], [LogicalSongDao.allSplitOverridesFlow]) through their public names.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LogicalSongDaoPagedReadTest : PagedReadTestBase() {

    private suspend fun seed() {
        db.songDao().upsert(mixedIds.map { song(it) })
        val dao = db.logicalSongDao()
        val groups = (0 until 150).map { dao.insertLogicalSong(LogicalSongEntity(fingerprint = "fp$it")) }
        mixedIds.forEachIndexed { n, id -> dao.insertMembership(SongLogicalMembershipEntity(id, groups[n / 3])) }
        // Overrides on distinct songs: dedup overrides on n % 3 == 0, split overrides on n % 3 == 1.
        mixedIds.forEachIndexed { n, id ->
            if (n % 3 == 0) dao.insertUserDedupOverride(UserDedupOverrideEntity("ofp$n", id))
            if (n % 3 == 1) dao.insertSplitOverride(SongSplitOverrideEntity(id))
        }
    }

    @Test
    fun `the first emission of allMembershipsFlow equals the table`() = runBlocking {
        seed()
        val dao = db.logicalSongDao()
        val all = dao.allMembershipsFlow().first()
        assertEquals(450, all.size)
        assertEquals(mixedIds.toSet(), all.map { it.songId }.toSet())
        assertEquals(
            longs("SELECT songId FROM song_logical_membership").sorted(),
            all.map { it.songId }.sorted(),
        )
        assertEquals(
            longs("SELECT logicalSongId FROM song_logical_membership ORDER BY songId"),
            all.sortedBy { it.songId }.map { it.logicalSongId },
        )

        // Deleting songs cascades their memberships out of the next read.
        exec("DELETE FROM songs WHERE id IN (${every(4).joinToString(",")})")
        val live = dao.allMembershipsFlow().first()
        assertEquals(longs("SELECT songId FROM song_logical_membership").sorted(), live.map { it.songId }.sorted())
        assertEquals(live.size, live.map { it.songId }.toSet().size)
        assertTrue(live.size < 450)
    }

    @Test
    fun `allMembershipsFlow equals the table and re-emits after an update-only write`() = runBlocking {
        seed()
        val dao = db.logicalSongDao()
        val first = dao.allMembershipsFlow().first()
        assertEquals(450, first.size)
        assertEquals(first.size, first.map { it.songId }.toSet().size)

        val (before, after) = latestAfterWrite(dao.allMembershipsFlow()) {
            exec("UPDATE song_logical_membership SET logicalSongId = (SELECT MIN(id) FROM logical_song) WHERE songId IN (${every(3).joinToString(",")})")
        }
        val minGroup = longs("SELECT MIN(id) FROM logical_song").single()
        assertEquals(
            longs("SELECT songId FROM song_logical_membership WHERE logicalSongId = $minGroup").sorted(),
            after.filter { it.logicalSongId == minGroup }.map { it.songId }.sorted(),
        )
        assertTrue(after.count { it.logicalSongId == minGroup } > before.count { it.logicalSongId == minGroup })
        assertEquals(
            longs("SELECT songId FROM song_logical_membership").sorted(),
            after.map { it.songId }.sorted(),
        )

        val (_, afterDelete) = latestAfterWrite(dao.allMembershipsFlow()) {
            exec("DELETE FROM song_logical_membership WHERE songId IN (${every(5).joinToString(",")})")
        }
        assertEquals(longs("SELECT songId FROM song_logical_membership").sorted(), afterDelete.map { it.songId }.sorted())
    }

    @Test
    fun `override flows equal their tables and re-emit after an update-only write`() = runBlocking {
        seed()
        val dao = db.logicalSongDao()
        val dedup = dao.allUserDedupOverridesFlow().first()
        assertEquals(150, dedup.size)
        assertEquals(strings("SELECT fingerprint FROM user_dedup_overrides").sorted(), dedup.map { it.fingerprint }.sorted())
        val split = dao.allSplitOverridesFlow().first()
        assertEquals(150, split.size)
        assertEquals(longs("SELECT songId FROM song_split_override").sorted(), split.map { it.songId }.sorted())

        val (_, dedupAfter) = latestAfterWrite(dao.allUserDedupOverridesFlow()) {
            exec("UPDATE user_dedup_overrides SET canonicalSongId = NULL WHERE fingerprint LIKE '%0'")
        }
        assertEquals(
            strings("SELECT fingerprint FROM user_dedup_overrides WHERE canonicalSongId IS NULL").sorted(),
            dedupAfter.filter { it.canonicalSongId == null }.map { it.fingerprint }.sorted(),
        )
        assertEquals(150, dedupAfter.size)

        val (_, splitAfter) = latestAfterWrite(dao.allSplitOverridesFlow()) {
            exec("DELETE FROM song_split_override WHERE songId IN (${every(2).joinToString(",")})")
        }
        assertEquals(longs("SELECT songId FROM song_split_override").sorted(), splitAfter.map { it.songId }.sorted())
        // A cascade from songs shrinks the override flow too.
        val (_, splitCascade) = latestAfterWrite(dao.allSplitOverridesFlow()) {
            exec("DELETE FROM songs WHERE id IN (${every(7).joinToString(",")})")
        }
        assertEquals(longs("SELECT songId FROM song_split_override").sorted(), splitCascade.map { it.songId }.sorted())

        // An UPDATE-only write moving one override to a song that has none.
        val free = longs("SELECT id FROM songs WHERE id NOT IN (SELECT songId FROM song_split_override) LIMIT 1").single()
        val moved = longs("SELECT songId FROM song_split_override LIMIT 1").single()
        val (_, splitMoved) = latestAfterWrite(dao.allSplitOverridesFlow()) {
            exec("UPDATE song_split_override SET songId = $free WHERE songId = $moved")
        }
        assertTrue(free in splitMoved.map { it.songId })
        assertTrue(moved !in splitMoved.map { it.songId })
        assertEquals(longs("SELECT songId FROM song_split_override").sorted(), splitMoved.map { it.songId }.sorted())
    }

    @Test
    fun `the count flows follow the tables`() = runBlocking {
        seed()
        val dao = db.logicalSongDao()
        assertEquals(450, dao.membershipCountFlow().first())
        val (_, memberCount) = latestAfterWrite(dao.membershipCountFlow()) {
            exec("DELETE FROM song_logical_membership WHERE songId IN (${every(2).joinToString(",")})")
        }
        assertEquals(longs("SELECT COUNT(*) FROM song_logical_membership").single().toInt(), memberCount)
        val (_, pending) = latestAfterWrite(dao.pendingSplitsCountFlow()) {
            exec("DELETE FROM song_logical_membership")
        }
        assertEquals(150, pending)
    }

    @Test
    fun `memberships over several pages, mixed-sign song ids, equal the table and follow writes`() = runBlocking {
        val dao = db.logicalSongDao()
        dao.insertLogicalSong(LogicalSongEntity(fingerprint = "one"))
        val group = longs("SELECT id FROM logical_song").single()
        // No song rows are needed for the read; the foreign keys are lifted for the bulk insert only.
        exec("PRAGMA foreign_keys = OFF")
        exec(
            "INSERT INTO song_logical_membership (songId, logicalSongId) " +
                "WITH RECURSIVE c(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < 12000) " +
                "SELECT (n - 6000) * 1000003, $group FROM c",
        )
        val all = pagedRead("song_logical_membership") { dao.allMembershipsFlow().first() }
        assertEquals(12000, all.size)
        assertEquals(longs("SELECT songId FROM song_logical_membership").sorted(), all.map { it.songId }.sorted())
        assertEquals(all.size, all.map { it.songId }.toSet().size)
        assertTrue(all.any { it.songId < 0 } && all.any { it.songId > 0 })

        val flow = dao.allMembershipsFlow()
        assertEquals(12000, pagedRead("song_logical_membership") { flow.first() }.size)
        val (_, afterUpdate) = latestAfterWrite(flow) {
            exec("DELETE FROM song_logical_membership WHERE songId % 4 = 0")
        }
        assertEquals(longs("SELECT songId FROM song_logical_membership").sorted(), afterUpdate.map { it.songId }.sorted())
        assertEquals(longs("SELECT songId FROM song_logical_membership").sorted(), dao.allMembershipsFlow().first().map { it.songId }.sorted())
        exec("PRAGMA foreign_keys = ON")
    }

    @Test
    fun `selectAllFingerprints equals the joined distinct fingerprints in order across pages`() = runBlocking {
        val dao = db.logicalSongDao()
        val ids = (1..5800).map { if (it % 2 == 1) -(it * 10_000_019L) else it * 7L }
        db.songDao().upsert(ids.map { song(it) })
        // Mixed text: case, accents, spaces, a shared prefix; 5800 groups, 5220 of them members: more than one narrow page (NARROW_PAGE_SIZE rows).
        val prints = ids.indices.map { i ->
            when (i % 4) {
                0 -> "fp$i"
                1 -> "FP$i"
                2 -> "\u00e9$i"
                else -> "a b$i"
            }
        }
        val groups = prints.map { dao.insertLogicalSong(LogicalSongEntity(fingerprint = it)) }
        ids.forEachIndexed { i, id -> if (i % 10 != 9) dao.insertMembership(SongLogicalMembershipEntity(id, groups[i])) }
        // A second member of a group: the fingerprint is listed once.
        dao.insertMembership(SongLogicalMembershipEntity(ids[9], groups[0]))
        val direct = "SELECT DISTINCT ls.fingerprint FROM logical_song ls " +
            "INNER JOIN song_logical_membership slm ON slm.logicalSongId = ls.id ORDER BY ls.fingerprint"

        val got = pagedRead("logical_song") { dao.selectAllFingerprints() }
        assertTrue(got.size > NARROW_PAGE_SIZE)
        assertEquals(strings(direct), got)
        assertEquals(got.size, got.toSet().size)
        assertTrue(prints[9] !in got)

        exec("DELETE FROM song_logical_membership WHERE songId IN (${every(4, ids).joinToString(",")})")
        exec("UPDATE logical_song SET fingerprint = fingerprint || 'x' WHERE id IN (${groups.filterIndexed { i, _ -> i % 6 == 0 }.joinToString(",")})")
        assertEquals(strings(direct), dao.selectAllFingerprints())
    }
}
