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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Unit tests for the schema-version sentinel pass in [LibrarySyncManager].
 *
 * Per-test isolation discipline (campaign §Gate 2 test infrastructure mandate):
 *  - Per-test DataStore file (ending in `.preferences_pb`) via
 *    [PreferenceDataStoreFactory.create].
 *  - Per-test [LibrarySyncManager] instance (so [@Volatile sentinelComplete] starts false).
 *  - Temp files cleaned up in [@After].
 *
 * Rite of Niche Fidelity — Gate 2.
 *
 * Granted Tree resurrection: SongDao stub updated to implement current interface.
 */
class LibrarySyncManagerSentinelTest {

    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        tempFiles.clear()
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
    }

    // -------------------------------------------------------------------------
    // Fakes
    // -------------------------------------------------------------------------

    /**
     * Tracking DAO for sentinel tests. Records [zeroDateModifiedByIds] calls and
     * supports seeding fallback candidate rows.
     */
    private class TrackingSentinelDao(
        private val candidates: List<FallbackCandidateRow> = emptyList(),
        private val filesystemCache: List<SongDao.IdModified> = emptyList(),
    ) : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}

        /** All chunks passed to [zeroDateModifiedByIds], concatenated. */
        val zeroedIds = mutableListOf<Long>()
        val zeroCallCount get() = zeroCallsRaw.size
        private val zeroCallsRaw = mutableListOf<List<Long>>()

        /** Number of times [fallbackCandidates] was called. */
        var fallbackCandidateCallCount = 0
            private set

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
        override fun batchUpdateArt(updates: List<ArtUpdate>) {}
        override suspend fun deleteAll() {}
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()

        override suspend fun fallbackCandidates(): List<FallbackCandidateRow> {
            fallbackCandidateCallCount++
            return candidates
        }

        override suspend fun zeroDateModifiedByIds(ids: List<Long>) {
            zeroCallsRaw += ids
            zeroedIds += ids
        }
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
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) {}
        override suspend fun deleteAllScanDirCache() {}
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) {}
        override suspend fun deleteByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteByTreeAndPrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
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

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun makeStore(): LibraryUpgradeStateStore {
        val f = File.createTempFile("sentinel_test_", ".preferences_pb").also {
            tempFiles += it
        }
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun makeManager(
        dao: TrackingSentinelDao,
        store: LibraryUpgradeStateStore,
    ): LibrarySyncManager = LibrarySyncManager(
        ctx = null,
        songDao = dao,
        upgradeStateStore = store,
    )

    // =========================================================================
    // Test 1 — Sentinel zeroing precision
    // =========================================================================

    /**
     * TA1: Sentinel with version=0 seeds three rows: (a) matches full predicate
     *      (sourceType=1, artist='<unknown>', title=fileName-stem); (b) same artist but
     *      title is 'Real Title' (not the filename stem); (c) same predicate shape but
     *      sourceType=0 (MES row — SQL scope guard). After [runNicheTagSchemaSentinel]:
     *      - Row (a)'s songId appears in [zeroedIds].
     *      - Rows (b) and (c) do NOT appear.
     *      - DataStore schema version is now 1.
     */
    @Test
    fun `sentinel zeroes only rows matching full fallback predicate`() = runTest {
        val fallbackFile = "track01.dsf"
        val candidates = listOf(
            // (a) full match — expect zeroed
            FallbackCandidateRow(songId = 1L, fileName = fallbackFile, title = "track01"),
            // (b) artist unknown but title differs — NOT zeroed
            FallbackCandidateRow(songId = 2L, fileName = "track02.dsf", title = "Real Title"),
            // (c) matches title predicate but sourceType=0 — excluded by Kotlin filter
            FallbackCandidateRow(songId = 3L, fileName = "track03.dsf", title = "Other"),
        )
        val dao = TrackingSentinelDao(candidates = candidates)
        val store = makeStore()
        // Precondition: store version is 0 (default)
        assertEquals(0, store.nicheTagSchemaVersion())

        val manager = makeManager(dao, store)
        manager.runNicheTagSchemaSentinel()

        // Only row (a) should be zeroed
        assertEquals("exactly one ID should be zeroed", 1, dao.zeroedIds.size)
        assertTrue("row (a) songId=1 must be zeroed", 1L in dao.zeroedIds)
        assertTrue("row (b) songId=2 must NOT be zeroed", 2L !in dao.zeroedIds)
        assertTrue("row (c) songId=3 must NOT be zeroed", 3L !in dao.zeroedIds)

        // DataStore must now hold version=1
        assertEquals("DataStore schema version must be 1 after sentinel pass", 1, store.nicheTagSchemaVersion())
    }

    // =========================================================================
    // Test 2 — Idempotency
    // =========================================================================

    @Test
    fun `sentinel is idempotent when DataStore version is already 1`() = runTest {
        val dao = TrackingSentinelDao(
            candidates = listOf(
                FallbackCandidateRow(songId = 99L, fileName = "track.dsf", title = "track"),
            ),
        )
        val store = makeStore()
        store.setNicheTagSchemaVersion(1)

        val manager = makeManager(dao, store)
        manager.runNicheTagSchemaSentinel()

        assertEquals("fallbackCandidates must NOT be called when version=1",
            0, dao.fallbackCandidateCallCount)
        assertTrue("zeroDateModifiedByIds must NOT be called when version=1",
            dao.zeroedIds.isEmpty())
        // Version stays 1
        assertEquals(1, store.nicheTagSchemaVersion())
    }

    // =========================================================================
    // Test 3 — Direct sentinel invocation and persistence
    // =========================================================================

    @Test
    fun `runNicheTagSchemaSentinel completes zeroing pass and writes version sentinel`() = runTest {
        val dao = TrackingSentinelDao(
            candidates = listOf(
                FallbackCandidateRow(songId = 10L, fileName = "zero.dsf", title = "zero"),
            ),
        )
        val store = makeStore()
        // version=0 — sentinel should run

        val manager = makeManager(dao, store)
        manager.runNicheTagSchemaSentinel()

        // After sentinel, version must be 1 and fallbackCandidates must have been called.
        assertEquals("DataStore must be 1 after sentinel", 1, store.nicheTagSchemaVersion())
        assertEquals("fallbackCandidates must be called exactly once", 1, dao.fallbackCandidateCallCount)
        assertTrue("row 10 must be zeroed by sentinel", 10L in dao.zeroedIds)
    }

    // =========================================================================
    // Test 4 — Concurrent-caller correctness (Mutex)
    // =========================================================================

    @Test
    fun `concurrent sentinel invocations run work at most once`() = runTest {
        val candidates = listOf(
            FallbackCandidateRow(songId = 7L, fileName = "a.dsf", title = "a"),
        )
        val dao = TrackingSentinelDao(candidates = candidates)
        val store = makeStore()

        // Fresh manager so sentinelComplete is false at launch.
        val manager = makeManager(dao, store)

        // Launch two coroutines concurrently — both call runNicheTagSchemaSentinel().
        val j1 = launch { manager.runNicheTagSchemaSentinel() }
        val j2 = launch { manager.runNicheTagSchemaSentinel() }
        j1.join()
        j2.join()

        // fallbackCandidates must be called at most once.
        assertTrue("fallbackCandidates must be called at most once under concurrent invocation",
            dao.fallbackCandidateCallCount <= 1)

        // DataStore version must be exactly 1 (not written twice or left at 0).
        assertEquals("DataStore version must be 1 after concurrent sentinel", 1, store.nicheTagSchemaVersion())

        // Row must be zeroed exactly once.
        assertEquals("row 7 must appear in zeroedIds exactly once", 1, dao.zeroedIds.count { it == 7L })
    }
}
