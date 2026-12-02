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
 * **TA1** — `LogicalSongDao.pendingSplitsCountFlow()` emits a count
 * greater than zero exactly when one or more `song_split_override`
 * rows refer to a songId that is NOT the sole member of its logical
 * group; the count drops to zero after a [GroupingPass] run that
 * applies the splits (singletonizes the affected songIds).
 *
 * **TA2** — A Listener never wonders why their split looks the same
 * as before — the Manage Duplicates pending-splits hint surfaces the
 * deferred-semantic ("N split(s) pending — Run Dedup to apply.") when
 * a split-override row hasn't been reflected in the membership table
 * yet, AND disappears after Run Dedup applies the split.
 *
 * **TA3** — UI-state-derived-from-DB-state invariant. Pure SQL
 * exercise — bypasses Compose layer entirely.
 *
 * Rite of Collation — Gate 3 (v8 doc test list #11).
 */
@RunWith(AndroidJUnit4::class)
class PendingSplitsHintTest {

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
    fun pending_count_is_one_after_split_override_inserted_against_existing_group_then_zero_after_rebuild() = runBlocking {
        // Phase 1: two songs share a fingerprint, grouping pass groups them together.
        db.songDao().upsert(listOf(makeSong(id = 1L), makeSong(id = 2L)))
        GroupingPass(db.logicalSongDao()).run()
        // Both members in one group at this point — neither is a singleton.
        assertEquals(0, db.logicalSongDao().pendingSplitsCountFlow().first())

        // Phase 2: insert a split-override row for songId 2 — pending count goes to 1.
        db.logicalSongDao().insertSplitOverride(SongSplitOverrideEntity(songId = 2L))
        assertEquals(1, db.logicalSongDao().pendingSplitsCountFlow().first())

        // Phase 3: re-run grouping pass — split is applied, songId 2 becomes a singleton.
        GroupingPass(db.logicalSongDao()).run()
        assertEquals(0, db.logicalSongDao().pendingSplitsCountFlow().first())
    }
}
