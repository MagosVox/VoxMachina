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
 * Regression: [com.voxmachinaaudio.player.data.db.SongDao.deleteFilesystemByIds]
 * scopes deletion to SOURCE_FILESYSTEM only (sibling to
 * [DeleteMediaStoreSongsByIdsScopingTest], which attests the symmetric MediaStore-side
 * primitive).
 *
 * TA1: Calling `deleteFilesystemByIds(ids)` with a list containing both MediaStore
 *      (sourceType = 0) and filesystem (sourceType = 1) IDs deletes only the
 *      filesystem-sourced rows. The MediaStore-sourced row survives.
 * TA2: A misuse where a caller hands mixed-source IDs to the filesystem-scoped
 *      delete primitive cannot delete a SOURCE_MEDIASTORE row. The structural
 *      guarantee that production sweeper paths at `LibrarySyncManager.syncFilesystem`
 *      do not orphan SOURCE_MEDIASTORE art is enforced by this SQL clause.
 * TA3: Source-type isolation invariant: a delete primitive named for one
 *      sourceType MUST NOT touch rows of another sourceType, regardless of
 *      ID-namespace overlap. This test attests the filesystem primitive carries
 *      `AND sourceType = 1`; sibling [DeleteMediaStoreSongsByIdsScopingTest]
 *      attests the symmetric `AND sourceType = 0` on the MediaStore primitive.
 *
 * Restored as part of Rite of the Retired Predicate gate-close (Juris + Scrutator
 * convergent P1): the third method of the deleted `NichePrunePassConvergenceTest`
 * was the only prior androidTest exercising `deleteFilesystemByIds` against a
 * live Room instance. Its behavioral subject (the FS-scoping SQL clause) is
 * preserved here in the established `DeleteMediaStoreSongsByIdsScopingTest`
 * pattern rather than as a method-name-bound prune-pass convergence test.
 */
@RunWith(AndroidJUnit4::class)
class DeleteFilesystemByIdsScopingTest {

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
    fun deleteFilesystemByIds_does_not_touch_SOURCE_MEDIASTORE_rows() = runBlocking {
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

        // Hand BOTH IDs to the filesystem-scoped delete primitive — defence-in-depth
        // against a future caller passing mixed-source IDs.
        db.songDao().deleteFilesystemByIds(listOf(msId, fsId))

        // Filesystem row deleted; MediaStore row survives.
        val all = db.songDao().allSongs().first().map { it.id }.toSet()
        assertNull("Filesystem row must be deleted", all.firstOrNull { it == fsId })
        assertNotNull(
            "SOURCE_MEDIASTORE row must NOT be deleted by the filesystem-scoped primitive",
            all.firstOrNull { it == msId },
        )
        assertEquals("Exactly one row remaining (the MediaStore row)", 1, all.size)
    }
}
