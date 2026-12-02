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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.NoopSongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Unit tests for [LibraryReReadPort.Real] — Rite of the Attested Identity, Gate 5
 * Phase C carry (INV-13), resolved: [Real] now delegates to
 * [LibrarySyncManager.reReadSingleDocument] instead of the prior always-[LibraryReReadPort.ReReadResult.NotFound]
 * stub.
 *
 * Coverage is a thin mapping test only — [LibrarySyncManager.reReadSingleDocument]'s
 * own behavior (upsert vs. repossess branching, the no-grouping-pass design
 * ruling) is covered by `LibrarySyncManagerReReadSingleDocumentTest`; this file
 * verifies only that [Real] maps a resolved [SongEntity] to
 * [LibraryReReadPort.ReReadResult.Found] and a null resolution to
 * [LibraryReReadPort.ReReadResult.NotFound].
 *
 * `@RunWith(RobolectricTestRunner)` — `Uri.parse` needs a Robolectric shadow
 * under this project's plain JVM unit-test jar (see `TagWriteBackOrchestratorTest`
 * for the same precedent).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibraryReReadPortRealTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = createTempDir("real_rrp_test")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val storeFile = File(tempDir, "upgrade_state_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibraryUpgradeStateStore(ds)
    }

    private fun songEntityStub(id: Long): SongEntity = SongEntity(
        id = id,
        title = "Track",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 180_000L,
        uri = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FTrack.flac",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "saf:com.android.externalstorage.documents:primary:Music",
        dateAdded = 1L,
        bitDepth = null,
        sampleRate = null,
        fileName = "Track.flac",
        sourceType = SongEntity.SOURCE_FILESYSTEM,
    )

    /** Subclasses the REAL [LibrarySyncManager] (null Context — never reaches
     *  real SAF I/O) and overrides only [LibrarySyncManager.reReadSingleDocument]
     *  to return a canned result, isolating [LibraryReReadPort.Real]'s OWN
     *  mapping logic from [LibrarySyncManager]'s internals. */
    private inner class StubLibrarySyncManager(
        private val result: SongEntity?,
    ) : LibrarySyncManager(
        ctx = null,
        songDao = NoopSongDao(),
        upgradeStateStore = makeUpgradeStateStore(),
    ) {
        var invokedWith: Uri? = null
        override suspend fun reReadSingleDocument(documentUri: Uri): SongEntity? {
            invokedWith = documentUri
            return result
        }
    }

    @Test
    fun `Found maps a resolved SongEntity to newSongId`() = runTest {
        val entity = songEntityStub(id = 55L)
        val lsm = StubLibrarySyncManager(entity)
        val port: LibraryReReadPort = LibraryReReadPort.Real(lsm)
        val uri = Uri.parse("content://authority/tree/root/document/docId")

        val result = port.reReadAfterSwap(uri)

        assertEquals(LibraryReReadPort.ReReadResult.Found(55L), result)
        assertEquals(uri, lsm.invokedWith)
    }

    @Test
    fun `NotFound maps a null resolution`() = runTest {
        val lsm = StubLibrarySyncManager(null)
        val port: LibraryReReadPort = LibraryReReadPort.Real(lsm)
        val uri = Uri.parse("content://authority/tree/root/document/gone")

        val result = port.reReadAfterSwap(uri)

        assertEquals(LibraryReReadPort.ReReadResult.NotFound, result)
    }
}
