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

package com.voxmachinaaudio.player.data.db.dedup

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.dedup.GroupingPass
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * Clear-and-rebuild atomicity of [com.voxmachinaaudio.player.data.db.LogicalSongDao.rebuildMemberships].
 *
 * TA1: After two grouping-pass runs over the same library state, the
 *      `song_logical_membership` table contains exactly the rows produced by
 *      the second run — no stale rows from the first run leak through.
 *      A metadata change between runs that breaks the fingerprint match
 *      relocates the song into a new logical group; the old group either
 *      survives (if it still has members) or vanishes entirely.
 * TA2: A re-run after the user changes a tag, adds a split, or imports new
 *      songs leaves the user's library state fully refreshed in one
 *      transaction; the Listener never sees a song belonging to two groups
 *      at once during a re-pass, nor sees a "dead" group that should have
 *      been replaced by the new state.
 * TA3: `@Transaction`-annotated DELETE+INSERT in [LogicalSongDao.rebuildMemberships]
 *      (Rite of Collation Gate 1; Forge World P1 2026-04-30 — earlier
 *      "incremental rebuild" designs accumulated stale memberships across runs).
 */
@RunWith(AndroidJUnit4::class)
class GroupingPassRebuildAtomicityTest {

    private fun logicalSongIds(): List<Long> =
        db.openHelper.readableDatabase.query("SELECT id FROM logical_song ORDER BY id").use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }

    private fun allMemberships() = runBlocking { db.logicalSongDao().allMembershipsFlow().first() }

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun re_run_after_metadata_change_does_not_leave_stale_memberships() = runBlocking {
        val pass = GroupingPass(db.logicalSongDao())

        // Seed two songs that share a fingerprint -> 1 group of 2.
        db.songDao().upsert(listOf(
            makeSong(id = 1L, title = "Track"),
            makeSong(id = 2L, title = "Track"),
        ))
        pass.run()

        val firstGroups = logicalSongIds()
        val firstMemberships = allMemberships()
        assertEquals(1, firstGroups.size)
        assertEquals(2, firstMemberships.size)
        assertEquals(setOf(1L, 2L), firstMemberships.map { it.songId }.toSet())
        assertEquals(1, firstMemberships.map { it.logicalSongId }.toSet().size)

        // Diverge song 2's title so its fingerprint no longer matches song 1.
        db.songDao().upsert(listOf(makeSong(id = 2L, title = "Different Track")))
        pass.run()

        val secondGroups = logicalSongIds()
        val secondMemberships = allMemberships()
        // Now 2 distinct logical groups, each with 1 member.
        assertEquals(2, secondGroups.size)
        assertEquals(2, secondMemberships.size)
        assertEquals(setOf(1L, 2L), secondMemberships.map { it.songId }.toSet())
        assertEquals(
            "Each song in its own group after metadata divergence",
            2,
            secondMemberships.map { it.logicalSongId }.toSet().size,
        )

        // No memberships from the first pass survived (the songId set is
        // identical here, but the logicalSongId set must NOT overlap because
        // step 2 of rebuildMemberships truncated `logical_song`).
        val firstGroupIds = firstGroups.toSet()
        val secondGroupIds = secondGroups.toSet()
        // AUTOINCREMENT keeps allocating fresh ids, so first/second sets disjoint.
        assertEquals(emptySet<Long>(), firstGroupIds.intersect(secondGroupIds))
    }

    @Test
    fun re_run_with_unchanged_state_is_idempotent_at_the_membership_set_level() = runBlocking {
        val pass = GroupingPass(db.logicalSongDao())

        db.songDao().upsert(listOf(
            makeSong(id = 1L, title = "Track"),
            makeSong(id = 2L, title = "Track"),
            makeSong(id = 3L, title = "Other"),
        ))
        pass.run()
        val firstByGroup = membershipsByGroupSize()

        pass.run()
        val secondByGroup = membershipsByGroupSize()

        // Same shape: one group of 2, one group of 1.
        assertEquals(firstByGroup, secondByGroup)
    }

    private suspend fun membershipsByGroupSize(): List<Int> {
        val ms = allMemberships()
        return ms.groupBy { it.logicalSongId }.values.map { it.size }.sorted()
    }
}
