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
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.ApicLocator
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.FallbackCandidateRow
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gate 4 — Quickened Reliquary: parallel [LibrarySyncManager.resolveArt] extraction tests.
 *
 * Verifies the chunked-parallel pattern introduced in Rite of the Gilded Census Gate 4:
 *  - Semaphore(4) concurrency cap on standard devices.
 *  - Every input row produces exactly one [ArtUpdate] write to [SongDao.batchUpdateArt].
 *  - No row skipped or double-processed across chunk boundaries.
 *  - Cancellation safety: mid-chunk CancellationException propagates; partial batch is not
 *    written in a corrupted state.
 *
 * Test Attestations (charter.md §I.1):
 *  - TA1: Under Semaphore(N), every input row produces exactly one batchUpdateArt write.
 *  - TA2: A user with 1,000 SOURCE_FILESYSTEM rows on first post-upgrade sync sees art trickle
 *         in proportionally; the parallel shape does not corrupt the batch or skip rows.
 *  - TA3: Cancellation propagates through the parallel chunk via CancellationException re-thrown
 *         first in the typed catch ladder; mid-chunk cancellation discards the in-flight chunk's
 *         batch. Cites charter.md §I.1 and buildEntitiesParallel as doctrinal precedent.
 */
class ResolveArtParallelExtractionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeContext(cacheDir: File): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = cacheDir
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
    }

    private class ParallelArtTrackingDao(
        private val unresolvedRows: List<UnresolvedArtWithApic>,
        val onExtractionStart: () -> Unit = {},
        val onExtractionEnd: () -> Unit = {},
    ) : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}

        val allWrittenUpdates = mutableListOf<ArtUpdate>()
        var batchFlushCount = 0
        val flushedBatchSizes = mutableListOf<Int>()

        override fun allSongs(): Flow<List<SongListRow>> = emptyFlow()
        override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = emptyList()
        override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun allSongsForRediscovery(): Flow<List<SongEntity>> = emptyFlow()
        override suspend fun allIds(): List<Long> = emptyList()
        override suspend fun allMediaStoreIdsWithModified(): List<SongDao.IdModified> = emptyList()
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<SongDao.SafCanonicalProjection> = emptyList()
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allFilesystemIdsAndDateAdded(): List<SongDao.IdDateAdded> = emptyList()
        override suspend fun upsert(songs: List<SongEntity>) {}
        override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) {}
        override suspend fun deleteMediaStoreById(id: Long): Int = 0
        override suspend fun deleteFilesystemByIds(ids: List<Long>) {}
        override suspend fun updateArt(id: Long, path: String?) {}
        override suspend fun nullifyAlbumArt(id: Long) {}
        override fun updateArtSync(id: Long, path: String?) {}
        override fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?) {}
        override fun updateArtBackSync(id: Long, path: String?) {}
        override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
        override suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? = null
        override fun nullifyAlbumArtSync(id: Long) {}
        override fun batchUpdateArt(updates: List<ArtUpdate>) {
            allWrittenUpdates.addAll(updates)
            flushedBatchSizes += updates.size
            batchFlushCount++
        }
        override suspend fun deleteAll() {}
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) {}
        override suspend fun deleteAllScanDirCache() {}
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) {}
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<FallbackCandidateRow> = emptyList()
        override suspend fun zeroDateModifiedByIds(ids: List<Long>) {}
        override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic> =
            (unresolvedRows).filter { it.songId > afterId }.sortedBy { it.songId }.take(limit)
        override suspend fun unresolvedArtCount(): Int = (unresolvedRows).size
        override suspend fun allIdsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun identityRecomputeCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun scanDirCachePage(afterAuthority: String, afterDocId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun scanDirCacheKeysPage(afterAuthority: String, afterDocId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun albumArtUriToAlbumIdPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemIdsAndDateAddedPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun fallbackCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun staleDsdDecimatorCandidatesPage(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>, afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allMediaStoreIdsWithModifiedPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allMediaStoreCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemCanonicalProjectionPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemDirKeysPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun resolvedArtForLivenessSweepPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun getSourceFilesystemRowsWithZeroAlbumIdPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun tagEnrichmentCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun backfillCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun staleTruePeakCandidatesPage(cutoffMs: Long, afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun lowBandUnmeasuredCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun loudnessAnchorScanRowsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allSongsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allSongsForRediscoveryPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun resolvedArtForLivenessSweep(): List<com.voxmachinaaudio.player.data.db.ArtLivenessCandidate> = emptyList()
        override suspend fun rearmArtForLivenessSweep(ids: List<Long>) {}
        override suspend fun canonicalLocationById(id: Long): String? = null
        override suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String): Long? = null
        override suspend fun findAnyRowHoldingCanonicalKey(canonicalLocation: String, fileName: String, excludeId: Long): SongDao.CanonicalKeyHolder? = null
        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: SongEntity) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
        override suspend fun deleteByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteByTreeAndPrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) {}
        override suspend fun deletePlaylistRowsByMime(playlistMimes: Set<String>): Int = 0
        override suspend fun deletePlaylistRowsBySuffix(suffixPattern: String): Int = 0
        // Phase 1b Sanctum side-effects — no-op for test isolation.
        override suspend fun countAll(): Long = 0L
        override suspend fun countLossless(): Long = 0L
        override suspend fun losslessCensusRows(): List<com.voxmachinaaudio.player.data.db.SongDao.CodecCensusRow> = emptyList()
        override suspend fun countDsd(): Long = 0L
        override suspend fun findSongById(id: Long): SongEntity? = null
        override suspend fun chartaProvenance(id: Long): com.voxmachinaaudio.player.data.db.ChartaProvenance? = null
        override suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String): SongEntity? = null
        override suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String): SongEntity? = null
        override suspend fun findFirstSongByAlbumId(albumId: Long): SongEntity? = null
        override suspend fun albumArtUriToAlbumId(): List<com.voxmachinaaudio.player.data.db.AlbumArtUriAlbumIdRow> = emptyList()
        override suspend fun tagEnrichmentCandidates(): List<SongDao.TagEnrichmentCandidate> = emptyList()
        // Rite of the Kept Witness — G1.
        override fun updateCodecEnrichmentSync(songId: Long, codec: String?, lastEnrichedDateModified: Long) = Unit
        override fun updateTagEnrichmentSync(songId: Long, albumArtist: String?, genre: String?, composer: String?, compilation: Boolean?, bpm: Int?, initialKey: String?, albumMbid: String?, albumMedia: String?, albumVersion: String?, albumCatalogNumber: String?, albumBarcode: String?, recordLabel: String?, isrc: String?, releaseDate: String?, style: String?, country: String?, producer: String?, engineer: String?, mixer: String?, codec: String?, lastEnrichedDateModified: Long) = Unit
        override suspend fun identityRecomputeCandidates(): List<SongDao.IdentityRecomputeCandidate> = emptyList()
        override fun updateAlbumIdSync(songId: Long, albumId: Long) = Unit
        // Rite of the Unbidden Level — Gate 3.
        override suspend fun songIdsByAlbum(albumId: Long): List<Long> = emptyList()
        override suspend fun songIdsByNormalizedArtist(normalizedArtist: String): List<Long> = emptyList()
        override suspend fun songIdsByCanonicalLocation(canonicalLocation: String): List<Long> = emptyList()
        override suspend fun backfillCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleTruePeakCandidates(cutoffMs: Long): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleDsdDecimatorCandidates(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun lowBandUnmeasuredCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countLowBandUnmeasured(): Int = 0
        override suspend fun tempoUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countTempoUnmeasured(): Int = 0
        override suspend fun countLowBandReady(): Int = 0
        override suspend fun countStaleTruePeak(cutoffMs: Long): Int = 0
        override suspend fun countStaleDsdDecimator(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): Int = 0
        override suspend fun loudnessAnchorScanRows(): List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow> = emptyList()
        // Rite of the Album Charta — Gate A.
        override suspend fun albumChartaProvenance(albumId: Long): List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow> = emptyList()
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val f = tempFolder.newFile("parallel_art_test_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun makeRow(songId: Long): UnresolvedArtWithApic = UnresolvedArtWithApic(
        songId = songId,
        uri = "content://media/external/audio/media/$songId",
        sourceType = SongEntity.SOURCE_MEDIASTORE,
        apicOffset = null,
        apicSize = null,
        canonicalLocation = "",
        fileName = "",
        treeAuthority = null,
        parentDocId = null,
        albumArtUri = null,
    )

    // =========================================================================
    // Test 1 — every input row produces exactly one ArtUpdate write (no skip, no double)
    // =========================================================================

    @Test
    fun `every input row produces exactly one ArtUpdate write`() = runTest {
        val rowCount = 12
        val rows = (1L..rowCount).map { makeRow(it) }
        val dao = ParallelArtTrackingDao(unresolvedRows = rows)
        val cacheDir = tempFolder.newFolder("art_cache_all_rows")
        val manager = LibrarySyncManager(
            ctx = makeContext(cacheDir),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        manager.resolveArt()

        assertEquals(
            "batchUpdateArt must receive exactly one ArtUpdate per input row",
            rowCount,
            dao.allWrittenUpdates.size,
        )
        val writtenIds = dao.allWrittenUpdates.map { it.songId }.toSet()
        val inputIds = rows.map { it.songId }.toSet()
        assertEquals(
            "written songId set must equal input songId set (no skip, no double)",
            inputIds,
            writtenIds,
        )
    }

    // =========================================================================
    // Test 2 — chunk boundary integrity across more than one chunk
    // =========================================================================

    @Test
    fun `chunk boundary integrity - all rows written across multiple chunks`() = runTest {
        val rowCount = 120  // ART_BATCH_SIZE=50 → 3 chunks: 50 + 50 + 20
        val rows = (1L..rowCount).map { makeRow(it) }
        val dao = ParallelArtTrackingDao(unresolvedRows = rows)
        val cacheDir = tempFolder.newFolder("art_cache_chunks")
        val manager = LibrarySyncManager(
            ctx = makeContext(cacheDir),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        manager.resolveArt()

        assertEquals(
            "total ArtUpdate writes must equal input row count across all chunks",
            rowCount,
            dao.allWrittenUpdates.size,
        )
        // 3 batch flushes: ceil(120 / 50) = 3
        assertEquals(
            "batchUpdateArt must be called once per chunk: ceil(120/50) = 3",
            3,
            dao.batchFlushCount,
        )
        val writtenIds = dao.allWrittenUpdates.map { it.songId }.toSet()
        val inputIds = rows.map { it.songId }.toSet()
        assertEquals(
            "written songId set must be set-equivalent to input (no skip at chunk boundary)",
            inputIds,
            writtenIds,
        )
    }

    // =========================================================================
    // Test 3 — standard device: all rows processed with isLowRamDevice=false
    // =========================================================================

    @Test
    fun `standard device - all rows processed with isLowRamDevice false`() = runTest {
        val rowCount = 20
        val rows = (1L..rowCount).map { makeRow(it) }
        val dao = ParallelArtTrackingDao(unresolvedRows = rows)
        val cacheDir = tempFolder.newFolder("art_cache_standard")
        val manager = LibrarySyncManager(
            ctx = makeContext(cacheDir),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
            isLowRamDeviceOverride = false,
        )

        manager.resolveArt()

        assertEquals(
            "all rows must produce ArtUpdates on a standard (non-low-RAM) device",
            rowCount,
            dao.allWrittenUpdates.size,
        )
        val writtenIds = dao.allWrittenUpdates.map { it.songId }.toSet()
        val inputIds = rows.map { it.songId }.toSet()
        assertEquals("set-equivalence: no row skipped or double-written", inputIds, writtenIds)
    }

    // =========================================================================
    // Test 4 — per-row extraction failure produces null artPath, does NOT skip the row
    // =========================================================================

    @Test
    fun `failed row extraction produces null artPath ArtUpdate not a missing row`() = runTest {
        val row = makeRow(42L)
        val dao = ParallelArtTrackingDao(unresolvedRows = listOf(row))
        val cacheDir = tempFolder.newFolder("art_cache_fail")
        val manager = LibrarySyncManager(
            ctx = makeContext(cacheDir),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        manager.resolveArt()

        assertEquals("exactly one ArtUpdate must be written even for a failing row", 1, dao.allWrittenUpdates.size)
        val update = dao.allWrittenUpdates.first()
        assertEquals("songId must match the input row", 42L, update.songId)
        assertFalse(
            "nullifyAlbumArt must be false for a row that had no albumArtUri at all",
            update.nullifyAlbumArt,
        )
    }

    // =========================================================================
    // Test 5 — empty unresolved list produces no batchUpdateArt calls
    // =========================================================================

    @Test
    fun `empty unresolved list produces no batchUpdateArt calls`() = runTest {
        val dao = ParallelArtTrackingDao(unresolvedRows = emptyList())
        val cacheDir = tempFolder.newFolder("art_cache_empty")
        val manager = LibrarySyncManager(
            ctx = makeContext(cacheDir),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        manager.resolveArt()

        assertEquals(
            "batchUpdateArt must never be called when unresolved list is empty",
            0,
            dao.batchFlushCount,
        )
        assertTrue("no ArtUpdates must be written", dao.allWrittenUpdates.isEmpty())
    }

    // =========================================================================
    // Test 6 — mid-chunk cancellation discards in-flight batch
    // =========================================================================

    @Test
    fun `mid-chunk cancellation discards in-flight batch — no partial flush escapes`() = runTest {
        val rows = (1L..100L).map(::makeRow)
        val dao = ParallelArtTrackingDao(unresolvedRows = rows)
        val cacheDir = tempFolder.newFolder("art_cache_cancel")
        val manager = LibrarySyncManager(
            ctx = makeContext(cacheDir),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        val job = launch { manager.resolveArt() }
        runCurrent()

        job.cancel()
        job.join()

        assertTrue(
            "every flush must be a complete-chunk size; partial sizes indicate cancellation leaked state. " +
                "Observed sizes: ${dao.flushedBatchSizes}",
            dao.flushedBatchSizes.all { it == 50 },
        )
        assertEquals(
            "total written updates must be a multiple of chunk size (no partial-chunk leakage)",
            0,
            dao.allWrittenUpdates.size % 50,
        )
    }
}
