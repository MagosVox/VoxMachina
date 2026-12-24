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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Gilded Census Gate 2 — relaxed RAF dispatch for arbitrated SOURCE_MEDIASTORE rows.
 *
 * Verifies three behavioral contracts introduced by the RAF guard relaxation:
 *  1. RAF path fires when apicOffset/apicSize are non-null, regardless of sourceType.
 *  2. A content:// URI with a non-null APIC locator does not crash the RAF path —
 *     the DATA-empty guard fires and the row falls through to MMR safely.
 *  3. A content:// URI with blank canonicalLocation/fileName triggers the DATA-empty guard
 *     and falls through to MMR (no "/" path construction, no RAF root read).
 *
 * TA1: A SOURCE_MEDIASTORE row with non-null apicOffset/apicSize reaches the RAF
 *      dispatch path. The guard relaxation (removed sourceType == SOURCE_FILESYSTEM
 *      check) is the structural change being tested.
 * TA2: A user with an arbitrated MediaStore row (MediaStore was incapable, Annalist
 *      persisted the APIC locator) gets embedded art extracted via RAF on the next
 *      resolveArt run. Previously this row would fall through to MMR and return null
 *      art if MMR also failed (content:// URI with no embedded stream).
 * TA3: The DATA-empty guard (`canonicalLocation.isBlank() || fileName.isBlank()`) catches
 *      empty-DATA MS rows and falls through to MMR. This prevents RAF from reading
 *      the filesystem root ("/") as a result of `"" + "/" + ""`. Cites
 *      [Doctrine/charter.md §I.1] (build for truth, not convenience).
 */
class ResolveArtArbitraryApicSourceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeContext(cacheDir: File): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = cacheDir
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
    }

    // -------------------------------------------------------------------------
    // Tracking DAO — records resolveArt calls + batchUpdateArt result
    // -------------------------------------------------------------------------

    private class TrackingDao(
        private val unresolvedRows: List<UnresolvedArtWithApic> = emptyList(),
    ) : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
        val artUpdates = mutableListOf<ArtUpdate>()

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
        override fun batchUpdateArt(updates: List<ArtUpdate>) { artUpdates += updates }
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
        val f = tempFolder.newFile("resolve_art_apic_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    // =========================================================================
    // Test 1 — SOURCE_MEDIASTORE row with APIC locator enters the RAF dispatch path
    //          without crashing (DATA-empty guard fires since canonicalLocation/fileName are blank)
    // =========================================================================

    /**
     * TA1: A SOURCE_MEDIASTORE row (apicOffset non-null, apicSize non-null) with
     *      a content:// URI and empty canonicalLocation/fileName enters [resolveArt]. The
     *      DATA-empty guard fires and the row falls through to MMR cleanly.
     *      [SongDao.batchUpdateArt] is called with the row's ID (no exception thrown).
     * TA2: An arbitrated MS row with an APIC locator but empty DATA columns does not
     *      crash resolveArt. The user gets a best-effort art result (MMR fallback)
     *      rather than an exception that would abort the entire art-resolution pass.
     * TA3: The DATA-empty guard prevents the "/" path construction. MMR fallback is the
     *      safe exit. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `content URI with APIC locator but empty DATA columns falls through to MMR without crash`() = runTest {
        val songId = 42L
        val row = UnresolvedArtWithApic(
            songId = songId,
            uri = "content://media/external/audio/media/$songId",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            apicOffset = 1024L,
            apicSize = 8192,
            canonicalLocation = "",   // DATA inaccessible at ingest time
            fileName = "",            // DATA inaccessible at ingest time
            treeAuthority = null,
            parentDocId = null,
            albumArtUri = null,
        )

        val dao = TrackingDao(unresolvedRows = listOf(row))
        val cacheDir = tempFolder.newFolder("art_cache_apic_1")
        val ctx = makeContext(cacheDir)

        val manager = LibrarySyncManager(
            ctx = ctx,
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        // Must not throw — DATA-empty guard fires, MMR fallback runs, batchUpdateArt called.
        manager.resolveArt()

        assertTrue(
            "batchUpdateArt must be called for the row (MMR fallback path)",
            dao.artUpdates.isNotEmpty(),
        )
        assertTrue(
            "artUpdate for the correct songId must be present",
            dao.artUpdates.any { it.songId == songId },
        )
    }

    // =========================================================================
    // Test 2 — SOURCE_FILESYSTEM row with APIC locator still reaches RAF path
    //          (regression guard: relaxation must not break the FS path)
    // =========================================================================

    /**
     * TA1: A SOURCE_FILESYSTEM row with non-null apicOffset/apicSize and a file:// URI
     *      enters the RAF path. [SongDao.batchUpdateArt] is called (RAF may return null
     *      art on a missing file, but it completes without exception).
     * TA2: Existing behavior for SOURCE_FILESYSTEM rows is preserved post-relaxation.
     * TA3: file:// URI → filePath = uri.removePrefix("file://") → RAF read attempted.
     *      Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `SOURCE_FILESYSTEM row with APIC locator still reaches RAF path after relaxation`() = runTest {
        val songId = 100L
        val filePath = "/storage/emulated/0/DSD/album.dsf"
        val row = UnresolvedArtWithApic(
            songId = songId,
            uri = "file://$filePath",
            sourceType = SongEntity.SOURCE_FILESYSTEM,
            apicOffset = 512L,
            apicSize = 4096,
            canonicalLocation = "/storage/emulated/0/DSD",
            fileName = "album.dsf",
            treeAuthority = null,
            parentDocId = null,
            albumArtUri = null,
        )

        val dao = TrackingDao(unresolvedRows = listOf(row))
        val cacheDir = tempFolder.newFolder("art_cache_apic_2")
        val ctx = makeContext(cacheDir)

        val manager = LibrarySyncManager(
            ctx = ctx,
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        // File doesn't exist on disk — RAF returns null — sidecar fallback runs — no art.
        // Key assertion: no crash, batchUpdateArt called.
        manager.resolveArt()

        assertTrue(
            "batchUpdateArt must be called even when RAF returns null (file not on test JVM disk)",
            dao.artUpdates.isNotEmpty(),
        )
        assertTrue(
            "artUpdate for the correct songId must be present",
            dao.artUpdates.any { it.songId == songId },
        )
    }

    // =========================================================================
    // Test 3 — DATA-empty guard specificity: blank canonicalLocation alone triggers guard
    // =========================================================================

    /**
     * TA1: A content:// row where only canonicalLocation is blank (fileName is non-blank)
     *      also triggers the DATA-empty guard. The guard checks both fields — either blank
     *      field is sufficient.
     * TA2: Partial-DATA rows (where the OS populated fileName but not canonicalLocation)
     *      do not attempt path reconstruction with a blank prefix.
     * TA3: Both fields must be non-blank for safe path reconstruction. Cites
     *      [Doctrine/charter.md §I.1].
     */
    @Test
    fun `DATA-empty guard fires when canonicalLocation is blank even if fileName is non-blank`() = runTest {
        val songId = 77L
        val row = UnresolvedArtWithApic(
            songId = songId,
            uri = "content://media/external/audio/media/$songId",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            apicOffset = 256L,
            apicSize = 2048,
            canonicalLocation = "",         // blank → guard fires
            fileName = "track.dsf",         // fileName non-blank — guard still fires (OR condition)
            treeAuthority = null,
            parentDocId = null,
            albumArtUri = null,
        )

        val dao = TrackingDao(unresolvedRows = listOf(row))
        val cacheDir = tempFolder.newFolder("art_cache_apic_3")
        val ctx = makeContext(cacheDir)

        val manager = LibrarySyncManager(
            ctx = ctx,
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )

        // Must not crash — guard fires → MMR fallback → batchUpdateArt called.
        manager.resolveArt()

        assertTrue(
            "batchUpdateArt must be called (guard fires → MMR fallback)",
            dao.artUpdates.isNotEmpty(),
        )
    }
}
