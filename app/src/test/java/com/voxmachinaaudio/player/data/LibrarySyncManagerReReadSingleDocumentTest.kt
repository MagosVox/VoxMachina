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

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Unit tests for [LibrarySyncManager.reReadSingleDocument] — Rite of the Attested
 * Identity, Gate 5 Phase C carry (INV-13), resolved.
 *
 * Coverage: a single-document re-read updates/observes the row and returns the
 * OBSERVED songId (plain-upsert case), a docid-rotation collision repossesses
 * the stale-id row instead of throwing (SAF-provider-reissued-docId case), a
 * vanished document (scanner miss) returns null, and — the design ruling's
 * own load-bearing assertion — NO grouping/dedup sweep DAO call
 * ([SongDao.getSourceFilesystemRowsWithZeroAlbumId], the same probe
 * [LibrarySyncManager.syncFilesystem] invokes at its own entry) ever fires
 * from this path, proving the single-doc ingest is fully independent of the
 * whole-library recompute machinery.
 *
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6A, §7 INV-13,
 * §11 G5 Phase C.
 *
 * `@RunWith(RobolectricTestRunner)` — `android.net.Uri.parse` returns null
 * under the plain `unitTests.isReturnDefaultValues = true` JVM-stub jar (no
 * Robolectric shadow); this file constructs [Uri]s via [Uri.parse] the same
 * way `TagWriteBackOrchestratorTest` does, so it needs the same runner.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerReReadSingleDocumentTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = createTempDir("rrsd_test")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun makeContext(): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val storeFile = File(tempDir, "upgrade_state_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibraryUpgradeStateStore(ds)
    }

    // -------------------------------------------------------------------------
    // Test doubles
    // -------------------------------------------------------------------------

    /**
     * Spy [SongDao] built on the shared [NoopSongDao] base — records
     * upsert/repossess calls and flags whether the whole-library recompute
     * sweep's own DAO probe was ever touched (it must NEVER be, per the
     * design ruling in [LibrarySyncManager.reReadSingleDocument]'s KDoc).
     */
    private class SpySongDao(
        private val staleHolder: SongDao.CanonicalKeyHolder? = null,
    ) : NoopSongDao() {
        val upsertCalls = mutableListOf<List<SongEntity>>()
        val repossessCalls = mutableListOf<Triple<Long, Int, SongEntity>>()
        val deleteFilesystemCalls = mutableListOf<List<Long>>()
        val deleteMediaStoreCalls = mutableListOf<Long>()
        var recomputeSweepProbed = false

        override suspend fun upsert(songs: List<SongEntity>) {
            upsertCalls += songs
        }

        override suspend fun deleteFilesystemByIds(ids: List<Long>) {
            deleteFilesystemCalls += ids
        }

        override suspend fun deleteMediaStoreById(id: Long): Int {
            deleteMediaStoreCalls += id
            return 1
        }

        override suspend fun findAnyRowHoldingCanonicalKey(
            canonicalLocation: String,
            fileName: String,
            excludeId: Long,
        ): SongDao.CanonicalKeyHolder? = staleHolder

        /** Only [LibrarySyncManager.syncFilesystem]'s own recompute sweep ever
         *  calls this — a nonzero touch here proves the whole-library
         *  grouping/dedup path leaked into what must be a scoped single-doc
         *  re-read. */
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> {
            recomputeSweepProbed = true
            return emptyList()
        }

        /**
         * [SongDao.repossessCanonicalKeyAndUpsert] is a default-bodied interface
         * member (Rite of the Steadfast Census — Gate G1). Overridden here ONLY to
         * record the call for assertion, then delegates to the SAME default body
         * ([hasSplitOverride] + delete-by-sourceType + [upsert] + conditional
         * split-transfer) via `super` — the test exercises the REAL composition
         * (delete-then-upsert), not a hand-rolled substitute.
         */
        override suspend fun repossessCanonicalKeyAndUpsert(staleId: Long, staleSourceType: Int, replacement: SongEntity) {
            repossessCalls += Triple(staleId, staleSourceType, replacement)
            super.repossessCanonicalKeyAndUpsert(staleId, staleSourceType, replacement)
        }
    }

    private fun songEntityStub(
        id: Long,
        canonicalLocation: String = "saf:com.android.externalstorage.documents:primary:Music",
        fileName: String = "Track.flac",
    ): SongEntity = SongEntity(
        id = id,
        title = "Track",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 180_000L,
        uri = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2F$fileName",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        treeAuthority = "com.android.externalstorage.documents",
        parentDocId = "primary:Music",
        dateAdded = 1L,
        bitDepth = null,
        sampleRate = null,
        fileName = fileName,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
    )

    private class StubScanner(
        private val result: ScanItem?,
        context: Context,
    ) : SafFilesystemScanner(context) {
        var invocationCount = 0
        override suspend fun discoverSingleDocument(documentUri: Uri): ScanItem? {
            invocationCount++
            return result
        }
    }

    private class StubAnnalist(
        private val entity: SongEntity?,
        context: Context?,
    ) : MediaAnnalist(context = context) {
        var invocationCount = 0
        override suspend fun buildEntity(scanItem: ScanItem, existingDateAdded: Long?): SongEntity? {
            invocationCount++
            return entity
        }
    }

    private fun scanItemStub(uri: Uri): ScanItem = ScanItem(
        documentUri = uri,
        displayName = "Track.flac",
        size = 1234L,
        mimeType = "audio/flac",
        lastModified = 100L,
        parentDocId = "primary:Music",
        treeAuthority = "com.android.externalstorage.documents",
    )

    private fun buildManager(
        dao: SongDao,
        entity: SongEntity?,
        scanResult: ScanItem?,
    ): Triple<LibrarySyncManager, StubAnnalist, StubScanner> {
        val ctx = makeContext()
        val annalist = StubAnnalist(entity, ctx)
        val scanner = StubScanner(scanResult, ctx)
        val manager = LibrarySyncManager(
            ctx = ctx,
            songDao = dao,
            mediaAnnalist = annalist,
            upgradeStateStore = makeUpgradeStateStore(),
            singleDocumentScannerOverride = scanner,
        )
        return Triple(manager, annalist, scanner)
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `plain re-read updates the row and returns the observed songId`() = runTest {
        val documentUri = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FTrack.flac",
        )
        val entity = songEntityStub(id = 42L)
        val dao = SpySongDao(staleHolder = null)
        val (manager, _, scanner) = buildManager(dao, entity, scanItemStub(documentUri))

        val result = manager.reReadSingleDocument(documentUri)

        assertSame(entity, result)
        assertEquals(42L, result?.id)
        assertEquals(1, dao.upsertCalls.size)
        assertEquals(listOf(entity), dao.upsertCalls.single())
        assertTrue("repossession must NOT fire for the no-collision case", dao.repossessCalls.isEmpty())
        assertEquals(1, scanner.invocationCount)
    }

    @Test
    fun `docid-rotation collision repossesses the stale-id row instead of a plain upsert`() = runTest {
        val documentUri = Uri.parse(
            "content://vendor.opaque.authority/tree/root%3A/document/newOpaqueDocId789",
        )
        val newEntity = songEntityStub(id = 999L, canonicalLocation = "saf:vendor.opaque.authority:root:Music", fileName = "Track.flac")
        val staleHolder = SongDao.CanonicalKeyHolder(id = 111L, sourceType = SongEntity.SOURCE_FILESYSTEM)
        val dao = SpySongDao(staleHolder = staleHolder)
        val (manager, _, _) = buildManager(dao, newEntity, scanItemStub(documentUri))

        val result = manager.reReadSingleDocument(documentUri)

        assertSame(newEntity, result)
        assertEquals(1, dao.repossessCalls.size)
        val (staleId, staleSourceType, replacement) = dao.repossessCalls.single()
        assertEquals(111L, staleId)
        assertEquals(SongEntity.SOURCE_FILESYSTEM, staleSourceType)
        assertSame(newEntity, replacement)
        // The default-bodied repossessCanonicalKeyAndUpsert composes delete + upsert —
        // both must have actually run, not just been "decided."
        assertEquals(listOf(listOf(111L)), dao.deleteFilesystemCalls)
        assertEquals(listOf(newEntity), dao.upsertCalls.single())
    }

    @Test
    fun `a vanished document returns null without touching the DAO`() = runTest {
        val documentUri = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FGone.flac",
        )
        val dao = SpySongDao()
        val (manager, annalist, scanner) = buildManager(dao, entity = null, scanResult = null)

        val result = manager.reReadSingleDocument(documentUri)

        assertNull(result)
        assertEquals(1, scanner.invocationCount)
        assertEquals(0, annalist.invocationCount) // buildEntity never reached — scanner miss short-circuits
        assertTrue(dao.upsertCalls.isEmpty())
        assertTrue(dao.repossessCalls.isEmpty())
    }

    @Test
    fun `a null context returns null immediately`() = runTest {
        val dao = SpySongDao()
        val manager = LibrarySyncManager(
            ctx = null,
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        val result = manager.reReadSingleDocument(Uri.parse("content://x/tree/y/document/z"))
        assertNull(result)
        assertTrue(dao.upsertCalls.isEmpty())
    }

    @Test
    fun `no grouping-dedup sweep DAO call ever fires from a single-doc re-read`() = runTest {
        val documentUri = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FTrack.flac",
        )
        val entity = songEntityStub(id = 7L)
        val dao = SpySongDao(staleHolder = null)
        val (manager, _, _) = buildManager(dao, entity, scanItemStub(documentUri))

        manager.reReadSingleDocument(documentUri)

        assertFalse(
            "reReadSingleDocument must never touch the whole-library recompute " +
                "sweep's own DAO probe (getSourceFilesystemRowsWithZeroAlbumId) — " +
                "a single tag write must not trigger library-wide regrouping",
            dao.recomputeSweepProbed,
        )
    }

    @Test
    fun `a re-read that re-keys the song moves its pending suggestion and candidate to the new id`() = runTest {
        // TA1: fails before the carry existed: the queue row and its candidate stayed at the deleted id
        //   and nothing existed at the new id, so the song was queued again.
        // TA2: a song whose provider reissued its document id keeps its pending suggestion.
        // TA3: no governing-document law applies; the property is that the re-read path and the
        //   re-key carry are joined, on a real database.
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        try {
            val documentUri = Uri.parse(
                "content://vendor.opaque.authority/tree/root%3A/document/newOpaqueDocId789",
            )
            val location = "saf:vendor.opaque.authority:root:Music"
            db.songDao().upsert(listOf(songEntityStub(id = 111L, canonicalLocation = location, fileName = "Track.flac")))
            db.pendingEnrichmentDao().upsert(
                PendingEnrichmentEntity(songId = 111L, stage = EnrichmentStage.DONE, recordingMbid = "rec", createdAtMs = 1L, updatedAtMs = 2L),
            )
            db.enrichmentCandidateDao().insertAll(
                listOf(EnrichmentCandidateEntity(songId = 111L, releaseMbid = "rel", fetchedAlbum = "A", fetchedAlbumArtist = null, fetchedYear = null, rank = 0)),
            )
            val newEntity = songEntityStub(id = 999L, canonicalLocation = location, fileName = "Track.flac")
            val (manager, _, _) = buildManager(db.songDao(), newEntity, scanItemStub(documentUri))

            val result = manager.reReadSingleDocument(documentUri)

            assertEquals(999L, result?.id)
            assertNull(db.songDao().findSongById(111L))
            assertEquals("rec", db.pendingEnrichmentDao().findBySongId(999L)?.recordingMbid)
            assertEquals(listOf("rel"), db.enrichmentCandidateDao().findBySongId(999L).map { it.releaseMbid })
            assertNull(db.pendingEnrichmentDao().findBySongId(111L))
            assertTrue(db.enrichmentCandidateDao().findBySongId(111L).isEmpty())
        } finally {
            db.close()
        }
    }
}
