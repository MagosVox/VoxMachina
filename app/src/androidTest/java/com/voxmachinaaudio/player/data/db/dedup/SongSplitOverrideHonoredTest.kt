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
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity
import com.voxmachinaaudio.player.data.dedup.GroupingPass
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `song_split_override` honored by the grouping pass.
 *
 * TA1: Two songs with identical fingerprints land in one logical group. After
 *      a `song_split_override` row is added for one of them, the next pass
 *      yields two distinct logical groups, each with one member.
 * TA2: A user who has chosen to split a song into its own group (e.g. they
 *      maintain two FLAC copies of the same recording at different bit depths
 *      and want both surfaced separately) does not see that song silently
 *      regrouped on the next dedup run. The user's dedup decision persists
 *      across re-runs.
 * TA3: Override-precedence rule (scope item 2): split overrides force a
 *      singleton group regardless of fingerprint match (Forge World P1
 *      2026-04-30 — the v3 `splitFromGroupId` field couldn't represent this
 *      because the override was fingerprint-keyed).
 */
@RunWith(AndroidJUnit4::class)
class SongSplitOverrideHonoredTest {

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
    fun split_override_extracts_member_into_its_own_singleton_group() = runBlocking {
        val pass = GroupingPass(db.logicalSongDao())
        db.songDao().upsert(listOf(
            makeSong(id = 1L, title = "Track"),
            makeSong(id = 2L, title = "Track"),
        ))
        pass.run()
        val before = allMemberships()
        assertEquals(2, before.size)
        assertEquals(1, before.map { it.logicalSongId }.toSet().size)

        // User splits song 2 into its own group.
        db.logicalSongDao().insertSplitOverride(SongSplitOverrideEntity(songId = 2L))
        pass.run()

        val groups = logicalSongIds()
        val ms = allMemberships()
        assertEquals("Two distinct logical groups after split", 2, groups.size)
        assertEquals(2, ms.size)
        // Each member in its own singleton.
        assertEquals(2, ms.map { it.logicalSongId }.toSet().size)
    }
}
