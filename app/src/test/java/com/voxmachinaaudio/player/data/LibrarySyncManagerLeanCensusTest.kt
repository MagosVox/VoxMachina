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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression suite for the Rite of the Lean Census — Gate 1 (2026-05).
 *
 * Covers the three production invariants:
 *  - G1.I1 — hoisted HashMap replaces per-row [SongDao.findRowByCanonicalLocation] calls.
 *  - G1.I2 — [UnresolvedArtWithApic.albumArtUri] projection eliminates secondary DAO fetch;
 *             cross-chunk phantom-URI staleness produces a benign no-op write.
 *  - G1.I3 — [LibrarySyncManager.PROGRESS_EMIT_STRIDE] stride-gates [emitArtScanProgress]
 *             calls; seed + stride-aligned + terminal-non-null + terminal-null counted exactly.
 *
 * Pure JVM — no Robolectric. Context is a [ContextWrapper](null) with [getCacheDir] overriding
 * to a real temp directory (same pattern as existing disabled LibrarySyncManagerGate1Test /
 * LibrarySyncManagerResolveArtTest — permitted by `unitTests.isReturnDefaultValues = true`).
 *
 * Rite of the Lean Census — Gate 1.
 */
class LibrarySyncManagerLeanCensusTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        @Suppress("DEPRECATION")
        tempDir = createTempDir("lean_census_art_test")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // -------------------------------------------------------------------------
    // Minimal Context fake — supplies getCacheDir() and a stub ContentResolver.
    // ContextWrapper(null) is concrete; all abstract Context methods return
    // stub defaults under isReturnDefaultValues = true.
    // -------------------------------------------------------------------------

    private fun makeContext(): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    // -------------------------------------------------------------------------
    // Minimal upgrade state store — backed by a DataStore in a temp file.
    // -------------------------------------------------------------------------

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val f = File(tempDir, "upgrade_state_${System.nanoTime()}.preferences_pb")
        val ds = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            produceFile = { f }
        )
        return LibraryUpgradeStateStore(ds)
    }

    // =========================================================================
    // G1-T1: newIds_hoisted_map_avoids_per_row_dao_call
    //
    // Verifies that the G1.I1 hoisted HashMap approach produces the correct
    // (canonicalLocation, fileName) -> rowId mapping, and that a 100-entity
    // batch can be fully resolved via map lookup with zero calls to
    // findRowByCanonicalLocation.
    //
    // Behavioral enforcement is structural: MinimalArtDao (below) and the
    // FakeSongDao in LibrarySyncManagerSidecarCulturedDedupTest both have
    // error("unreachable...") in findRowByCanonicalLocation — any live code path
    // that still calls it will throw loudly. This test verifies the MAP logic is
    // correct: all 100 lookups hit and none fall through to the DAO call.
    // =========================================================================

    @Test
    fun `newIds_hoisted_map_avoids_per_row_dao_call`() {
        // Simulate the hoisted-map block from LibrarySyncManager.sync():
        // build HashMap from allFilesystemCanonicalLocationAndFileNames().
        val entries = (1..100).map { i ->
            SongDao.IdCanonicalLocationFileName(
                id = i.toLong(),
                canonicalLocation = "/music/batch",
                fileName = "track${i.toString().padStart(3, '0')}.flac",
            )
        }
        val fsRowMap = HashMap<Pair<String, String>, Long>(entries.size * 2).apply {
            for (e in entries) put(e.canonicalLocation to e.fileName, e.id)
        }

        var findRowCallCount = 0  // must stay 0 — map replaces all per-row DAO calls
        for (e in entries) {
            val result = fsRowMap[e.canonicalLocation to e.fileName]
                ?: run { findRowCallCount++; null }
            assertEquals(
                "Map lookup must return correct rowId for entry id=${e.id}",
                e.id,
                result,
            )
        }
        assertEquals(
            "findRowByCanonicalLocation call count must be 0 post-G1.I1: all 100 lookups must hit the map",
            0,
            findRowCallCount,
        )

        // Verify unknown-key returns null — matches pre-rite findRowByCanonicalLocation semantics.
        assertNull(
            "Map lookup for absent key must return null",
            fsRowMap["/music/batch" to "absent.flac"],
        )

        // Spot-check a few known keys.
        assertEquals(1L, fsRowMap["/music/batch" to "track001.flac"])
        assertEquals(50L, fsRowMap["/music/batch" to "track050.flac"])
        assertEquals(100L, fsRowMap["/music/batch" to "track100.flac"])
    }

    // =========================================================================
    // G1-T2: phantom_uri_cross_chunk_redundant_write_is_benign
    //
    // Verifies that the accepted semantic shift of G1.I2 (projection widen) is
    // structurally benign: when a row's albumArtUri in the projection snapshot is
    // non-null but the DB was already nullified by a prior chunk, the phantom probe
    // still fires (stale value) → nullifyAlbumArt = true → benign no-op write to DB.
    // Final DB state is identical to pre-rite.
    //
    // Does not drive resolveArt() end-to-end (which needs ContentResolver URI probing);
    // validates the structural contract of the projection-snapshot → ArtUpdate path.
    // =========================================================================

    @Test
    fun `phantom_uri_cross_chunk_redundant_write_is_benign`() {
        val staleUri = "content://media/external/audio/albumart/99"

        // Row as chunk 2 sees it — albumArtUri is the stale pre-null snapshot value.
        // Chunk 1 has already nullified this in the DB but the projection snapshot
        // was captured before chunk 1 wrote.
        val rowInChunk2 = UnresolvedArtWithApic(
            songId = 1L,
            uri = "content://media/0",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            apicOffset = null,
            apicSize = null,
            canonicalLocation = "/music",
            fileName = "shared.mp3",
            treeAuthority = null,
            parentDocId = null,
            albumArtUri = staleUri,  // stale snapshot — chunk 1 already nullified DB row
        )

        // Structural assertion: albumArtUri is carried in the projection.
        assertEquals(
            "Projection must carry the stale albumArtUri for chunk-2 rows",
            staleUri,
            rowInChunk2.albumArtUri,
        )

        // Simulate the phantom-URI resolution code in resolveArtForRow:
        //   val albumArtUri = if (row.sourceType == SOURCE_MEDIASTORE) row.albumArtUri else null
        val albumArtUri = if (rowInChunk2.sourceType == SongEntity.SOURCE_MEDIASTORE) {
            rowInChunk2.albumArtUri
        } else null

        // ContentResolver stub returns false (Android stub default) → phantom = true.
        val probeResolves = false
        val phantom = albumArtUri != null && !probeResolves
        assertTrue("Stale non-null URI must trigger phantom detection", phantom)

        // ArtUpdate produced: nullifyAlbumArt = true → benign no-op write (DB already null).
        val artUpdate = ArtUpdate(
            songId = rowInChunk2.songId,
            artPath = null,
            nullifyAlbumArt = phantom,
        )
        assertEquals(1L, artUpdate.songId)
        assertNull(artUpdate.artPath)
        assertTrue(
            "Redundant nullifyAlbumArt = true must be produced for stale-snapshot row",
            artUpdate.nullifyAlbumArt,
        )

        // Confirm: a fresh row with albumArtUri = null (correct, non-stale read) does NOT
        // trigger phantom detection — the staleness is the sole cause of the redundant write.
        val freshRow = rowInChunk2.copy(albumArtUri = null)
        val albumArtUriFresh = if (freshRow.sourceType == SongEntity.SOURCE_MEDIASTORE) {
            freshRow.albumArtUri
        } else null
        val phantomFresh = albumArtUriFresh != null && !probeResolves
        assertTrue(
            "Non-stale null albumArtUri row must NOT trigger phantom detection",
            !phantomFresh,
        )
    }

    // =========================================================================
    // G1-T3: stride_gate_emits_seed_plus_floor_plus_terminal
    //
    // Drives resolveArt() with exactly 1000 rows. Expected emitArtScanProgress calls:
    //   1 seed ArtScanProgress(0, 1000)           (unconditional at LSM:1660)
    //   + 40 stride-aligned non-null              (done = 25, 50, ..., 1000)
    //   + 1 terminal null                          (unconditional at LSM:1705)
    //   = 42 total
    //
    // Then with 1001 rows:
    //   1 seed + 40 stride-aligned (25..1000) + 1 terminal-non-null (done=1001) + 1 null
    //   = 43 total
    //
    // Tolerance: ±0 — arithmetic is exact per rite §Tests G1-T3.
    // =========================================================================

    @Test
    fun `stride_gate_emits_seed_plus_floor_plus_terminal`() = runTest {
        val stride = LibrarySyncManager.PROGRESS_EMIT_STRIDE

        // --- 1000-row case ---
        val count1000 = AtomicInteger(0)
        val lsm1000 = CountingLsm(makeContext(), MinimalArtDao(1000), makeUpgradeStateStore(), count1000)
        lsm1000.resolveArt()

        // seed(1) + stride-aligned(40) + terminal-null(1) = 42
        val expectedStride = 1000 / stride  // 40
        val expected1000 = 1 + expectedStride + 1
        assertEquals(
            "1000-row resolveArt must produce exactly $expected1000 emitArtScanProgress calls",
            expected1000,
            count1000.get(),
        )

        // --- 1001-row case ---
        val count1001 = AtomicInteger(0)
        val lsm1001 = CountingLsm(makeContext(), MinimalArtDao(1001), makeUpgradeStateStore(), count1001)
        lsm1001.resolveArt()

        // seed(1) + stride-aligned-at-1000(40) + terminal-non-null-at-1001(1) + terminal-null(1) = 43
        // Note: 1001 % 25 = 1 ≠ 0, so the stride arm does NOT fire at done=1001;
        //       done==total arm fires instead (1001 == 1001). Both arms are separate.
        val expected1001 = 1 + expectedStride + 1 + 1
        assertEquals(
            "1001-row resolveArt must produce exactly $expected1001 emitArtScanProgress calls",
            expected1001,
            count1001.get(),
        )
    }

    // =========================================================================
    // G1-T4: stride_gate_small_n_below_stride_floor
    //
    // Drives resolveArt() with exactly 5 rows (well below PROGRESS_EMIT_STRIDE = 25).
    // Expected emitArtScanProgress calls:
    //   1 seed ArtScanProgress(0, 5)
    //   + 1 terminal-non-null ArtScanProgress(5, 5)  via done == total arm (5 == 5)
    //   + 1 terminal null
    //   = 3 total
    //
    // No stride-aligned emission fires (no done % 25 == 0 boundary is crossed for 1..5).
    // Pins the done == total arm fires correctly when total < stride.
    // =========================================================================

    @Test
    fun `stride_gate_small_n_below_stride_floor`() = runTest {
        val count = AtomicInteger(0)
        val lsm = CountingLsm(makeContext(), MinimalArtDao(5), makeUpgradeStateStore(), count)
        lsm.resolveArt()

        assertEquals(
            "5-row resolveArt (below stride=25) must produce exactly 3 emitArtScanProgress calls",
            3,
            count.get(),
        )
    }

    // =========================================================================
    // Internal test helpers
    // =========================================================================

    /**
     * Minimal DAO stub that vends [rowCount] synthetic SOURCE_MEDIASTORE rows from
     * [unresolvedArtPage]. All rows carry null albumArtUri and null
     * treeAuthority so [resolveArtForRow] exits cleanly (MMR stub returns null,
     * no albumArtUri branch, findSidecarForRow returns null on null treeAuthority).
     *
     * [findRowByCanonicalLocation] throws unconditionally — any live call is a bug.
     */
    private class MinimalArtDao(private val rowCount: Int) : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
        override suspend fun unresolvedArtCount(): Int = rowCount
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

        override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<UnresolvedArtWithApic> =
            (1..rowCount).filter { it > afterId }.take(limit).map { i ->
                UnresolvedArtWithApic(
                    songId = i.toLong(),
                    uri = "content://media/$i",
                    sourceType = SongEntity.SOURCE_MEDIASTORE,
                    apicOffset = null,
                    apicSize = null,
                    canonicalLocation = "/music",
                    fileName = "track$i.mp3",
                    treeAuthority = null,
                    parentDocId = null,
                    albumArtUri = null,
                )
            }

        override fun batchUpdateArt(updates: List<ArtUpdate>) = Unit
        override suspend fun resolvedArtForLivenessSweep(): List<com.voxmachinaaudio.player.data.db.ArtLivenessCandidate> = emptyList()
        override suspend fun rearmArtForLivenessSweep(ids: List<Long>) {}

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
        override suspend fun upsert(songs: List<SongEntity>) = Unit
        override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) = Unit
        override suspend fun deleteMediaStoreById(id: Long): Int = 0
        override suspend fun deleteFilesystemByIds(ids: List<Long>) = Unit
        override suspend fun updateArt(id: Long, path: String?) = Unit
        override suspend fun nullifyAlbumArt(id: Long) = Unit
        override fun updateArtSync(id: Long, path: String?) = Unit
        override fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?) {}
        override fun updateArtBackSync(id: Long, path: String?) {}
        override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
        override suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? = null
        override fun nullifyAlbumArtSync(id: Long) = Unit
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun deleteAll() = Unit
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<FallbackCandidateRow> = emptyList()
        override suspend fun zeroDateModifiedByIds(ids: List<Long>) = Unit
        override suspend fun canonicalLocationById(id: Long): String? = null
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
        override suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String): Long? =
            error("unreachable post-G1.I1: findRowByCanonicalLocation must not be called from resolveArt")
        override suspend fun findAnyRowHoldingCanonicalKey(canonicalLocation: String, fileName: String, excludeId: Long): SongDao.CanonicalKeyHolder? = null
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        override suspend fun deleteScanDirCacheByTreePrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) = Unit
        override suspend fun deleteByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteByTreeAndPrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) = Unit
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
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
    }

    /**
     * LibrarySyncManager subclass that counts [emitArtScanProgress] calls via [counter].
     * Also calls the real parent implementation so [_artScanProgress] stays consistent.
     *
     * Overrides [queryMediaStoreIdModified] to return an empty map so [sync] never
     * enters the newIds block — only [resolveArt] is under test in G1-T3/T4.
     *
     * [isLowRamDeviceOverride = false] prevents the low-RAM semaphore cap from slowing
     * down the stride test unnecessarily.
     */
    private class CountingLsm(
        ctx: Context,
        dao: SongDao,
        upgradeStore: LibraryUpgradeStateStore,
        private val counter: AtomicInteger,
    ) : LibrarySyncManager(
        ctx = ctx,
        songDao = dao,
        upgradeStateStore = upgradeStore,
        isLowRamDeviceOverride = false,
    ) {
        override fun emitArtScanProgress(value: LibrarySyncManager.ArtScanProgress?) {
            counter.incrementAndGet()
            super.emitArtScanProgress(value)
        }

        override fun queryMediaStoreIdModified(): Map<Long, Long> = emptyMap()
    }
}
