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

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LogicalSongEntity
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `song_logical_membership.songId` PRIMARY KEY uniqueness invariant.
 *
 * TA1: Inserting two membership rows with the same `songId` raises a
 *      constraint violation; the first row remains, the second is rejected.
 * TA2: A song can never simultaneously belong to two logical groups. Even if
 *      a future bug in the grouping pass tried to assign a song to two
 *      groups, the schema rejects the second assignment, surfacing the bug
 *      loudly rather than letting the Listener see ambiguous canonical
 *      selection in the Library view.
 * TA3: Schema-level invariant (Forge World P1 2026-04-30 — composite
 *      `(songId, logicalSongId)` PK from earlier drafts permitted one song
 *      in multiple groups). Belt-and-suspenders against future regressions.
 */
@RunWith(AndroidJUnit4::class)
class OneSongOneGroupInvariantTest {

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
    fun double_membership_insertion_for_same_song_raises_constraint_violation() = runBlocking {
        // Seed a song row (FK from membership.songId requires it).
        db.songDao().upsert(listOf(makeSong(id = 1L)))
        val dao = db.logicalSongDao()
        val groupA = dao.insertLogicalSong(LogicalSongEntity(fingerprint = "fp-a"))
        val groupB = dao.insertLogicalSong(LogicalSongEntity(fingerprint = "fp-b"))

        dao.insertMembership(SongLogicalMembershipEntity(songId = 1L, logicalSongId = groupA))

        try {
            dao.insertMembership(SongLogicalMembershipEntity(songId = 1L, logicalSongId = groupB))
            fail("Expected SQLiteConstraintException on duplicate songId membership")
        } catch (expected: SQLiteConstraintException) {
            // Expected: PRIMARY KEY(songId) rejects the second row.
        }

        val ms = allMemberships()
        assertEquals(1, ms.size)
        assertEquals(groupA, ms.single().logicalSongId)
        assertTrue("First insert preserved", ms.single().songId == 1L)
    }
}
