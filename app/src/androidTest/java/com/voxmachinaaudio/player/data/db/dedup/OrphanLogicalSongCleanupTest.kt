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
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.dedup.GroupingPass
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Orphan-logical-song cleanup invariant.
 *
 * TA1: After a grouping-pass run, every `logical_song` row has at least one
 *      `song_logical_membership` row pointing at it. After scan-deletion of
 *      all members of a group, the next pass leaves zero orphan logical_song
 *      rows.
 * TA2: When all members of a logical group are scan-deleted (e.g. the user
 *      moved a folder of duplicates off-device), the toggle-ON gating predicate
 *      (live `song_logical_membership` row count) does not stay forced ON by
 *      a stranded `logical_song` row. The Listener who has emptied their
 *      multi-source library does not see logical view stuck on with nothing
 *      to display.
 * TA3: Rebuild-pass invariant — the clear-and-rebuild transaction starts by
 *      truncating both tables, then only inserts groups that have at least
 *      one member (Forge World P2 2026-04-30 + scope item 2).
 */
@RunWith(AndroidJUnit4::class)
class OrphanLogicalSongCleanupTest {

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
    fun cascading_song_deletes_then_rebuild_leaves_no_orphan_logical_song_rows() = runBlocking {
        val pass = GroupingPass(db.logicalSongDao())

        // Two songs with the same fingerprint -> 1 group of 2.
        db.songDao().upsert(listOf(
            makeSong(id = 1L, title = "Track"),
            makeSong(id = 2L, title = "Track"),
        ))
        pass.run()
        assertEquals(1, logicalSongIds().size)
        assertEquals(2, allMemberships().size)

        // Scan-delete song 1; CASCADE drops its membership row.
        db.songDao().deleteMediaStoreSongsByIds(listOf(1L))
        assertEquals(1, allMemberships().size)
        // logical_song row still exists (CASCADE did not zero membership count).
        // Re-run the pass: the surviving member regroups; no orphan remains.
        pass.run()
        val groups = logicalSongIds()
        val ms = allMemberships()
        assertEquals("Single surviving member -> one group", 1, groups.size)
        assertEquals(1, ms.size)
        assertEquals(2L, ms.single().songId)
        assertEquals(emptyList<Any>(), db.logicalSongDao().orphanLogicalSongs())

        // Now delete the second song too. CASCADE drops the membership row;
        // the next pass sees an empty songs table and produces zero rows.
        db.songDao().deleteMediaStoreSongsByIds(listOf(2L))
        pass.run()
        assertEquals(0, logicalSongIds().size)
        assertEquals(0, allMemberships().size)
    }
}
