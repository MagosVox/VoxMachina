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

import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * DAO-level proof for the Rite of the Faithful Cleave — Gate G1
 * ([SongDao.migrateFsRowToMediaStore]).
 *
 * `memory/proposed/campaign_rite_of_the_faithful_cleave.md` §3/§4 G1.
 *
 * `migrateFsRowToMediaStore` now delegates its body to the shipped, tested
 * [SongDao.repossessCanonicalKeyAndUpsert] instead of a bare delete+upsert — this proves the
 * delegation is real (not merely "no crash"): a `song_split_override` present on the stale
 * SOURCE_FILESYSTEM row must be TRANSFERRED to the winning SOURCE_MEDIASTORE row's id, not
 * silently CASCADE-evaporated by the FS row's delete. Same in-memory Room + Robolectric pattern
 * as [SongDaoCanonicalKeyRepossessionTest].
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): `migrateFsRowToMediaStore(fsRowId, msEntity)` deletes the SOURCE_FILESYSTEM
 *   row at `fsRowId` and upserts `msEntity` at its own id, in one `@Transaction`, by delegating
 *   to `repossessCanonicalKeyAndUpsert(fsRowId, SOURCE_FILESYSTEM, msEntity)`.
 * TA2 (user-observable): a listener who split a track that is filesystem-sourced no longer has
 *   that split silently reversed when MediaStore indexing catches up and the row migrates from
 *   SOURCE_FILESYSTEM to SOURCE_MEDIASTORE — the split survives the migration and the track
 *   stays isolated from its dedup group in Manage Duplicates.
 * TA3 (invariant): the Rite of Collation split-override invariant (a user's manual split
 *   decision is durable user data, not derived state) is preserved across the FS→MS migrate
 *   re-key, exactly as [SongDao.repossessCanonicalKeyAndUpsert] already preserves it for the
 *   changed-path collision (Rite of the Steadfast Census — Gate G1). Control case: a migrate
 *   with no pre-existing split leaves the winner id split-free (no phantom split fabricated).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoFsToMsMigrateSplitTransferTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())

        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    private fun songEntity(
        id: Long,
        canonicalLocation: String,
        fileName: String,
        sourceType: Int = SongEntity.SOURCE_MEDIASTORE,
        title: String = "Title $id",
    ) = SongEntity(
        id = id,
        title = title,
        artist = "An Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://song/$id",
        fileName = fileName,
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        sourceType = sourceType,
    )

    @Test
    fun `migrateFsRowToMediaStore TRANSFERS the FS row's split override to the MS winner id`() = runBlocking {
        // Seed a SOURCE_FILESYSTEM row the listener has split (Rite of Collation).
        db.songDao().upsert(
            listOf(
                songEntity(
                    id = 7L, canonicalLocation = "music/loc", fileName = "track.flac",
                    sourceType = SongEntity.SOURCE_FILESYSTEM, title = "FS row (user-split)",
                ),
            ),
        )
        db.songDao().insertSplitOverrideIfAbsent(7L)
        assertEquals(true, db.songDao().hasSplitOverride(7L))

        val msEntity = songEntity(
            id = 42L, canonicalLocation = "music/loc", fileName = "track.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE, title = "MS row (indexed)",
        )

        db.songDao().migrateFsRowToMediaStore(7L, msEntity)

        // (a) FS row is gone.
        assertNull("stale FS row must be deleted", db.songDao().findSongById(7L))
        // (b) MS row exists under msEntity.id.
        assertEquals("MS row upserted at its own id", "MS row (indexed)", db.songDao().findSongById(42L)?.title)
        // (c) the split TRANSFERRED to the winner id — not merely deleted.
        assertEquals("loser's split override must not survive under the dead id", false, db.songDao().hasSplitOverride(7L))
        assertEquals("winner id must carry the transferred split override", true, db.songDao().hasSplitOverride(42L))
    }

    @Test
    fun `migrateFsRowToMediaStore with no FS split leaves the MS winner id without one (control case)`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(
                    id = 8L, canonicalLocation = "music/loc2", fileName = "other.flac",
                    sourceType = SongEntity.SOURCE_FILESYSTEM, title = "FS row (no split)",
                ),
            ),
        )
        assertEquals(false, db.songDao().hasSplitOverride(8L))

        val msEntity = songEntity(
            id = 43L, canonicalLocation = "music/loc2", fileName = "other.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE, title = "MS row (indexed)",
        )

        db.songDao().migrateFsRowToMediaStore(8L, msEntity)

        assertNull("stale FS row must be deleted", db.songDao().findSongById(8L))
        assertEquals("MS row upserted at its own id", "MS row (indexed)", db.songDao().findSongById(43L)?.title)
        assertEquals("no phantom split fabricated for a loser with no split", false, db.songDao().hasSplitOverride(43L))
    }
}
