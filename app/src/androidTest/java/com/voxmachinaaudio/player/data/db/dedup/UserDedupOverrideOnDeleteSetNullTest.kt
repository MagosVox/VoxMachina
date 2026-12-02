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
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `user_dedup_overrides.canonicalSongId` ON DELETE SET NULL behavior.
 *
 * TA1: After scan-deletion of the song referenced by an override row's
 *      `canonicalSongId`, the override row remains with `canonicalSongId =
 *      NULL` (rather than being CASCADE-deleted).
 * TA2: A user's chosen canonical-copy preference for a fingerprint survives
 *      deletion of that specific copy. If the user replaces the deleted file
 *      later (or another copy at the same fingerprint exists), the next pass
 *      can re-apply the canonical-copy policy ladder against survivors and
 *      pick a fresh canonical, instead of forgetting the user's intent
 *      entirely.
 * TA3: Override-survival invariant (scope item 1): ON DELETE SET NULL on the
 *      `canonicalSongId` foreign key, NOT CASCADE.
 */
@RunWith(AndroidJUnit4::class)
class UserDedupOverrideOnDeleteSetNullTest {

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
    fun deleting_referenced_canonical_song_sets_canonicalSongId_to_null_not_cascade() = runBlocking {
        // Seed song row + override row referencing it.
        db.songDao().upsert(listOf(makeSong(id = 99L, title = "Picked")))
        val fp = "user-fp-token"
        db.logicalSongDao().insertUserDedupOverride(
            UserDedupOverrideEntity(fingerprint = fp, canonicalSongId = 99L),
        )

        val before = db.logicalSongDao().userDedupOverride(fp)
        assertNotNull(before)
        assertEquals(99L, before!!.canonicalSongId)

        // Scan-delete the canonical song.
        db.songDao().deleteMediaStoreSongsByIds(listOf(99L))

        val after = db.logicalSongDao().userDedupOverride(fp)
        assertNotNull("Override row must NOT be CASCADE-deleted", after)
        assertNull("canonicalSongId must be set to NULL", after!!.canonicalSongId)
    }
}
