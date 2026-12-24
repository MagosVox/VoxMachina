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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * End-to-end test for the Rite of the Open Obscura one-time backfill.
 *
 * Verifies that [LibrarySyncManager.syncFilesystem] detects pre-existing
 * `SOURCE_FILESYSTEM` rows with `albumId == 0L`, computes synthetic negative album IDs
 * via [FilesystemScanPolicy.syntheticAlbumId], and upserts the corrected rows — all
 * before the filesystem reachability gate fires.
 *
 * Acceptance criteria (G1.7 of the campaign):
 * - Stale rows (albumId == 0L) are fetched and rewritten with synthetic negative IDs.
 * - Rows with distinct (album, artist) pairs receive distinct synthetic IDs.
 * - No stale albumId == 0L values survive the backfill.
 *
 * Rite of the Open Obscura — Scrutator P1 hardening.
 *
 * NOTE(granted-tree-resurrection): [FakeFilesystemScanner] and [FakeMediaAnnalist] were
 * removed. The SAF-era [LibrarySyncManager] no longer accepts a `filesystemScanner` or
 * `mediaAnnalist` constructor param; the scan phase (SafFilesystemScanner) requires a
 * real Context + AppDatabase + LibraryRootDao and early-returns at
 * `val ctx = context ?: return@withContext`. The backfill pass fires BEFORE that guard,
 * so both tests are still reachable via null-context construction.
 */
class LibrarySyncManagerOpenObscuraBackfillTest {

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun staleEntity(
        id: Long,
        title: String,
        artist: String,
        album: String,
    ) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 0L,
        durationMs = 180_000L,
        uri = "file:///music/$title.dsf",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        fileName = "$title.dsf",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        dateModified = 0L,
        mimeType = "audio/dsf",
        sourceType = SongEntity.SOURCE_FILESYSTEM,
    )

    // ── Fake DAO ─────────────────────────────────────────────────────────────

    private class FakeSongDao(
        private val staleRows: List<SongEntity> = emptyList(),
    ) : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
        val upsertCalls = mutableListOf<List<SongEntity>>()

        override fun allSongs(): Flow<List<SongListRow>> = emptyFlow()
        override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = emptyList()
        override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun allSongsForRediscovery(): Flow<List<SongEntity>> = emptyFlow()
        override suspend fun allIds(): List<Long> = emptyList()
        override suspend fun allMediaStoreIdsWithModified(): List<SongDao.IdModified> = emptyList()
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<SongDao.SafCanonicalProjection> = emptyList()
        override suspend fun allFilesystemIdsAndDateAdded(): List<SongDao.IdDateAdded> = emptyList()
        override suspend fun upsert(songs: List<SongEntity>) { upsertCalls += songs }
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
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
        override fun batchUpdateArt(updates: List<ArtUpdate>) {}
        override suspend fun deleteAll() {}
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<FallbackCandidateRow> = emptyList()
        override suspend fun zeroDateModifiedByIds(ids: List<Long>) = Unit
        override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic> = emptyList()
        override suspend fun unresolvedArtCount(): Int = 0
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
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = staleRows
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) {}
        override suspend fun deleteAllScanDirCache() {}
        override suspend fun deleteScanDirCacheByTreePrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) {}
        override suspend fun deleteByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteByTreeAndPrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) {}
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

    private fun skipSentinelStore(): LibraryUpgradeStateStore {
        val f = createTempFile("backfill_test_upgrade", ".preferences_pb")
        f.deleteOnExit()
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun buildManager(dao: FakeSongDao): LibrarySyncManager = LibrarySyncManager(
        ctx = null,
        songDao = dao,
        upgradeStateStore = skipSentinelStore(),
    )

    // ── Tests ────────────────────────────────────────────────────────────────

    /**
     * TA1: When [SongDao.getSourceFilesystemRowsWithZeroAlbumId] returns two pre-existing
     *   stale SOURCE_FILESYSTEM rows (albumId == 0L), [LibrarySyncManager.syncFilesystem]
     *   calls [SongDao.backfillFilesystemAlbumIds] with both rows rewritten to synthetic
     *   negative albumIds.
     * TA2: A user who upgrades with pre-existing niche-format library entries (written before
     *   the Rite of the Open Obscura) gains Cantor Obscura access on those entries without
     *   requiring a full library rescan — the backfill fires on the next sync.
     * TA3: I1 (Rite of the Open Obscura): after backfill, no SOURCE_FILESYSTEM row retains
     *   albumId == 0L. Backfill fires before the filesystem reachability gate (pure Room
     *   operation). Rows with distinct (album, artist) pairs receive distinct synthetic IDs.
     *   G1.7 acceptance criterion: end-to-end chain getSourceFilesystemRowsWithZeroAlbumId →
     *   syntheticAlbumId → backfillFilesystemAlbumIds verified in a JVM unit test.
     */
    @Test
    fun `syncFilesystem backfills stale SOURCE_FILESYSTEM rows with synthetic negative albumIds`() = runTest {
        val row1 = staleEntity(id = 1001L, title = "Rite Track", artist = "Archmagos", album = "Forge World Sessions")
        val row2 = staleEntity(id = 1002L, title = "Binary Psalm", artist = "Omnissiah", album = "Sacred Hymns")
        val dao = FakeSongDao(staleRows = listOf(row1, row2))
        val manager = buildManager(dao)

        manager.syncFilesystem()

        // Backfill must have fired — upsertCalls must contain the backfill batch.
        // (Other upsertCalls from the filesystem discovery pass are absent — syncFilesystem
        // early-returns at `val ctx = context ?: return@withContext` with null ctx,
        // so no new files are discovered.)
        assertTrue(
            "backfill upsert must have been called at least once",
            dao.upsertCalls.isNotEmpty(),
        )

        // Find the batch that contains row1 or row2 (the backfill batch).
        val backfillBatch = dao.upsertCalls.firstOrNull { batch ->
            batch.any { it.id == row1.id || it.id == row2.id }
        }
        assertFalse(
            "a upsert batch containing the stale rows must exist",
            backfillBatch == null,
        )
        assertEquals(
            "backfill batch must contain exactly the two stale rows",
            2,
            backfillBatch!!.size,
        )

        val updated1 = backfillBatch.first { it.id == row1.id }
        val updated2 = backfillBatch.first { it.id == row2.id }

        assertFalse("row1 albumId must not be 0L after backfill", updated1.albumId == 0L)
        assertFalse("row2 albumId must not be 0L after backfill", updated2.albumId == 0L)
        assertTrue("row1 albumId must be negative (synthetic FNV-1a)", updated1.albumId < 0L)
        assertTrue("row2 albumId must be negative (synthetic FNV-1a)", updated2.albumId < 0L)
        assertFalse(
            "row1 and row2 must receive distinct synthetic albumIds (distinct album+artist)",
            updated1.albumId == updated2.albumId,
        )
    }

    /**
     * TA1: When [SongDao.getSourceFilesystemRowsWithZeroAlbumId] returns an empty list,
     *   [LibrarySyncManager.syncFilesystem] does NOT call [SongDao.backfillFilesystemAlbumIds]
     *   (no unnecessary upsert for already-clean libraries).
     * TA2: A user whose library was indexed after the Rite of the Open Obscura (all rows
     *   already carry synthetic IDs) does not incur an extra DAO write on every sync.
     * TA3: The `if (staleAlbumRows.isNotEmpty())` guard prevents unnecessary upsert calls
     *   when no rows need backfilling.
     */
    @Test
    fun `syncFilesystem skips backfill when no stale rows exist`() = runTest {
        val dao = FakeSongDao(staleRows = emptyList())
        val manager = buildManager(dao)

        manager.syncFilesystem()

        // No upsertCalls should have originated from the backfill — the guard prevents the call.
        // (The filesystem discovery pass also produces no upserts because syncFilesystem
        // early-returns at `val ctx = context ?: return@withContext` with null ctx.)
        assertTrue(
            "no non-empty upsert batch from backfill when stale list is empty",
            dao.upsertCalls.none { batch -> batch.any { it.albumId == 0L } },
        )
    }
}
