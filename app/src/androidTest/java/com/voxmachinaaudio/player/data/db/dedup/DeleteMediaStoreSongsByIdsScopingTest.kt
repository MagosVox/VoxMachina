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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Regression: [com.voxmachinaaudio.player.data.db.SongDao.deleteMediaStoreSongsByIds]
 * scopes deletion to SOURCE_MEDIASTORE only.
 *
 * TA1: Calling `deleteMediaStoreSongsByIds(ids)` with a list containing both
 *      MediaStore (sourceType = 0) and filesystem (sourceType = 1) IDs deletes
 *      only the MediaStore-sourced rows. The filesystem-sourced row survives.
 * TA2: A misuse where a caller hands mixed-source IDs to the MediaStore-scoped
 *      delete primitive cannot delete a SOURCE_FILESYSTEM row. (The structural
 *      guarantee that the sweeper at LibrarySyncManager.sync() does not orphan
 *      SOURCE_FILESYSTEM art is enforced upstream by [allMediaStoreIdsWithModified]
 *      returning only sourceType=0 — that invariant is verified by
 *      [AllMediaStoreIdsWithModifiedScopingTest].)
 * TA3: Source-type isolation invariant: a delete primitive named for one
 *      sourceType MUST NOT touch rows of another sourceType, regardless of
 *      ID-namespace overlap. Sibling primitive `deleteFilesystemByIds` is
 *      already scoped via `AND sourceType = 1`; this test attests the
 *      MediaStore primitive carries the symmetric `AND sourceType = 0`.
 */
@RunWith(AndroidJUnit4::class)
class DeleteMediaStoreSongsByIdsScopingTest {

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
    fun deleteMediaStoreSongsByIds_does_not_touch_SOURCE_FILESYSTEM_rows() = runBlocking {
        // Seed one MediaStore-sourced row and one filesystem-sourced row.
        // IDs deliberately distinct to model real namespaces (MS = positive,
        // synthetic = negative); the SQL filter is the load-bearing guarantee
        // regardless of ID values.
        val msId = 100L
        val fsId = -7000000000000000001L  // synthetic, negative per FilesystemScanPolicy.syntheticId
        db.songDao().upsert(listOf(
            makeSong(id = msId, title = "MediaStore song").copy(sourceType = SongEntity.SOURCE_MEDIASTORE),
            makeSong(id = fsId, title = "Filesystem song", folderPath = "/storage/test/fs", fileName = "fs.wv")
                .copy(sourceType = SongEntity.SOURCE_FILESYSTEM, mimeType = "audio/x-wavpack"),
        ))

        // Hand BOTH IDs to the MediaStore-scoped delete primitive — defence-in-depth
        // against a future caller passing mixed-source IDs (the upstream
        // allMediaStoreIdsWithModified scoping is the primary guarantee).
        db.songDao().deleteMediaStoreSongsByIds(listOf(msId, fsId))

        // MediaStore row deleted; filesystem row survives.
        val all = db.songDao().allSongs().first().map { it.id }.toSet()
        assertNull("MediaStore row must be deleted", all.firstOrNull { it == msId })
        assertNotNull(
            "SOURCE_FILESYSTEM row must NOT be deleted by the MediaStore-scoped primitive",
            all.firstOrNull { it == fsId },
        )
        assertEquals("Exactly one row remaining (the filesystem row)", 1, all.size)
    }
}
