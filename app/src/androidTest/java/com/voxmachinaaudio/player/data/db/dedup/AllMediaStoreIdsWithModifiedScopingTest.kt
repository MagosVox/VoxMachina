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
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Regression: [com.voxmachinaaudio.player.data.db.SongDao.allMediaStoreIdsWithModified]
 * returns only SOURCE_MEDIASTORE rows.
 *
 * TA1: With one SOURCE_MEDIASTORE row and one SOURCE_FILESYSTEM row in the
 *      songs table, `allMediaStoreIdsWithModified()` returns exactly the
 *      MediaStore row's id. The synthetic filesystem id is absent.
 * TA2: The sweeper at LibrarySyncManager.sync() computes
 *      `deletedIds = cachedIds - mediaStoreIds` and propagates the set to
 *      both `deleteMediaStoreSongsByIds(deletedIds)` AND `deleteArtFiles(deletedIds)`.
 *      With this query scoped to MediaStore, `cachedIds` cannot contain
 *      synthetic filesystem ids. Therefore `deletedIds` cannot contain them.
 *      Therefore `deleteArtFiles` cannot orphan a SOURCE_FILESYSTEM row's
 *      cached cover art on disk on any sync cycle. The user's niche-format
 *      album art (DSD/WavPack/APE/AIFF/Opus) remains stable across
 *      observer-driven and periodic syncs.
 * TA3: Source-isolation invariant on the upstream query. The DAO method that
 *      seeds the sweeper's diff MUST be source-scoped to match the downstream
 *      operations' semantics. Sibling [allFilesystemIdsWithModified] is
 *      symmetrically scoped (sourceType = 1).
 */
@RunWith(AndroidJUnit4::class)
class AllMediaStoreIdsWithModifiedScopingTest {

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
    fun returns_only_SOURCE_MEDIASTORE_rows() = runBlocking {
        val msId = 200L
        val fsId = -7000000000000000002L
        db.songDao().upsert(listOf(
            makeSong(id = msId, title = "MediaStore song")
                .copy(sourceType = SongEntity.SOURCE_MEDIASTORE),
            makeSong(id = fsId, title = "Filesystem song",
                folderPath = "/storage/test/fs", fileName = "fs.dsf")
                .copy(sourceType = SongEntity.SOURCE_FILESYSTEM, mimeType = "audio/dsf"),
        ))

        val ids = db.songDao().allMediaStoreIdsWithModified().map { it.id }.toSet()

        assertTrue("MediaStore row's id present", msId in ids)
        assertFalse(
            "SOURCE_FILESYSTEM synthetic id MUST NOT appear — would orphan its " +
                "cached art via deleteArtFiles(deletedIds) on every sync.",
            fsId in ids,
        )
        assertEquals("Exactly one id, the MediaStore one", 1, ids.size)
    }
}
