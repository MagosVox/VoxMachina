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

package com.voxmachinaaudio.player.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Refused Manifest — Gate 1 TA5.
 *
 * Asserts that pre-rite-admitted playlist rows heal on first post-rite sync via
 * the mandatory `deletePlaylistContamination` cleanup pass — NOT via ordinary
 * directory-stale deletion (the dir-key pass at `LibrarySyncManager.kt:~4985`
 * cannot reach Row B because its `parentDocId` matches a still-walked directory).
 *
 * Harness shape per rev2:
 *  - DB seed: Row A (FLAC control) + Row B (M3U contamination), both with
 *    matching `parentDocId` so both point at the same still-walked directory.
 *  - Sim: invoke only `deletePlaylistContamination`. The dir-key stale-delete
 *    pass is NOT exercised — its inability to reach Row B is structural (the
 *    dir is non-stale by construction).
 *  - Assertions: Row A persists; Row B is deleted exclusively by the cleanup
 *    DAO. Removing the `deletePlaylistContamination` invocation from
 *    `LibrarySyncManager.syncFilesystem` would leave Row B in place.
 */
@RunWith(AndroidJUnit4::class)
class LibrarySyncManagerPlaylistCleanupTest {

    private lateinit var db: AppDatabase

    private val authority = "com.example.documents"
    private val parentDocId = "primary:Music"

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
    fun ta5_preRitePlaylistRowsDeletedByCleanupPredicate_dirKeyPassCannotReach() = runBlocking {
        val dao = db.songDao()

        // Row A — FLAC control. Lives under the walked Music/ directory.
        val rowA = makeSongRow(
            id = -1001L,
            fileName = "track.flac",
            mimeType = "audio/flac",
            canonicalLocation = "/storage/emulated/0/Music",
        )
        // Row B — M3U contamination, pre-rite-admitted. Same parentDocId as Row A
        // (the dir-key stale-delete pass cannot reach it because the dir is walked).
        val rowB = makeSongRow(
            id = -1002L,
            fileName = "playlist.m3u",
            mimeType = "audio/x-mpegurl",
            canonicalLocation = "/storage/emulated/0/Music",
        )
        dao.upsert(listOf(rowA, rowB))

        // Sanity: both rows exist.
        val seedIds = dao.allIds().toSet()
        assertTrue("Row A must seed", -1001L in seedIds)
        assertTrue("Row B must seed", -1002L in seedIds)

        // Invoke the cleanup DAO — the only deletion site whose predicate matches Row B.
        val deleted = dao.deletePlaylistContamination(
            playlistMimes = FilesystemScanPolicy.PLAYLIST_MIME_TYPES,
            playlistExtensions = FilesystemScanPolicy.PLAYLIST_EXTENSIONS,
        )
        assertEquals("Exactly one row (Row B) should be deleted", 1, deleted)

        // Row A persists; Row B is gone.
        val finalIds = dao.allIds().toSet()
        assertTrue("Row A (FLAC control) must persist", -1001L in finalIds)
        assertFalse("Row B (M3U contamination) must be deleted", -1002L in finalIds)
    }

    /**
     * Post-build P2 closure (rev3→rev4): the original SQL predicate
     * `LOWER(SUBSTR(fileName, INSTR(fileName, '.') + 1))` extracted the
     * substring after the *first* dot — asymmetric with the walker's
     * `displayName.substringAfterLast('.', "")` and would leave multi-dot
     * filenames like `archive.tar.m3u` unhealed if their MIME was also
     * non-playlist. The rewritten DAO uses per-extension `LIKE '%.<ext>'`
     * patterns; this test asserts the symmetry on the canonical
     * multi-dot case.
     */
    @Test
    fun multiDotPlaylistFilename_caughtByExtensionPredicateNotJustMime() = runBlocking {
        val dao = db.songDao()
        // Row C — multi-dot M3U with a MIME that is NOT in PLAYLIST_MIME_TYPES.
        // Pre-fix, the MIME predicate could not catch it AND the SUBSTR predicate
        // extracted "tar.m3u" which is not in PLAYLIST_EXTENSIONS → row survived.
        // Post-fix, the LIKE '%.m3u' pattern catches it via the extension axis.
        val rowC = makeSongRow(
            id = -1003L,
            fileName = "archive.tar.m3u",
            mimeType = "audio/mpeg",  // legitimate audio MIME, NOT a playlist MIME
            canonicalLocation = "/storage/emulated/0/Music",
        )
        dao.upsert(listOf(rowC))
        assertTrue("Row C must seed", -1003L in dao.allIds().toSet())

        val deleted = dao.deletePlaylistContamination(
            playlistMimes = FilesystemScanPolicy.PLAYLIST_MIME_TYPES,
            playlistExtensions = FilesystemScanPolicy.PLAYLIST_EXTENSIONS,
        )
        assertEquals("Multi-dot M3U must be deleted by the LIKE-based predicate", 1, deleted)
        assertFalse("Row C (archive.tar.m3u) must be gone", -1003L in dao.allIds().toSet())
    }

    /**
     * Post-build P2 closure (rev3→rev4): TA5 calls the DAO directly, which
     * proves the predicate but does NOT prove that
     * `LibrarySyncManager.syncFilesystem` actually invokes it. A Fabricator
     * regression that removes the call site would leave TA5 green; the
     * doctrinal comment at `LibrarySyncManager.kt:~4505` is a procedural
     * control, not a mechanical one. This test mechanically enforces the
     * `syncFilesystem → deletePlaylistContamination` invocation seam.
     *
     * Harness: pass `ctx = null` to LibrarySyncManager so `syncFilesystem`
     * runs the album-ID backfill (no-op on our seeded rows) + the cleanup,
     * then early-returns at the context-null check before any SAF leg work.
     * The cleanup uses the injected in-memory `songDao` — the deletion is
     * observable on our seeded DB.
     *
     * If `syncFilesystem` no longer invokes `deletePlaylistContamination`,
     * Row B persists in the DB and this test fails.
     */
    @Test
    fun syncFilesystem_invokesDeletePlaylistContamination_seamCovered() = runBlocking {
        val dao = db.songDao()
        val realCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val store = LibraryUpgradeStateStore(realCtx)

        // Seed: Row A (FLAC) + Row B (M3U). Identical to TA5's seed.
        val rowA = makeSongRow(
            id = -2001L,
            fileName = "track.flac",
            mimeType = "audio/flac",
            canonicalLocation = "/storage/emulated/0/Music",
        )
        val rowB = makeSongRow(
            id = -2002L,
            fileName = "playlist.m3u",
            mimeType = "audio/x-mpegurl",
            canonicalLocation = "/storage/emulated/0/Music",
        )
        dao.upsert(listOf(rowA, rowB))

        // ctx=null → syncFilesystem runs the backfill + cleanup, then early-returns
        // at the context-null check at LibrarySyncManager.kt:4525 before any SAF
        // work. The cleanup invocation site is the load-bearing surface this test
        // covers.
        val lsm = LibrarySyncManager(
            ctx = null,
            songDao = dao,
            upgradeStateStore = store,
        )

        lsm.syncFilesystem()

        val finalIds = dao.allIds().toSet()
        assertTrue("Row A (FLAC) must persist after syncFilesystem", -2001L in finalIds)
        assertFalse(
            "Row B (M3U) must be deleted by syncFilesystem's cleanup invocation — if " +
                "this fails, the cleanup call site at LibrarySyncManager.kt:~1850 has " +
                "been removed or moved past the ctx-null early-return.",
            -2002L in finalIds,
        )
    }

    private fun makeSongRow(
        id: Long,
        fileName: String,
        mimeType: String,
        canonicalLocation: String,
    ): SongEntity = SongEntity(
        id = id,
        title = fileName.substringBeforeLast('.'),
        artist = "<unknown>",
        album = "<unknown>",
        albumId = 0L,
        durationMs = 0L,
        uri = "content://$authority/document/${parentDocId}%2F$fileName",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        treeAuthority = authority,
        parentDocId = parentDocId,
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        dateModified = 0L,
        mimeType = mimeType,
        fileName = fileName,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
    )
}
