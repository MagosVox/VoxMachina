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

import com.voxmachinaaudio.player.data.db.ApicLocator
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.ChartaProvenance
import com.voxmachinaaudio.player.data.db.FallbackCandidateRow
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.db.VersoCarrier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Shared no-op [SongDao] stub for unit tests that construct a [LibrarySyncManager]
 * but do not exercise song-DAO behaviour (canonical-scope, volume-UUID-reconcile,
 * field-shape tests, etc.).
 *
 * Promoted from three verbatim-duplicated `private class NoopSongDao : SongDao` blocks
 * in [LibrarySyncManagerScopedCensusTest], [LibrarySyncManagerVolumeReconcileTest], and
 * [EphemeralCensusFieldShapeTest] (Errant cross-cutting review, post-rite). Marked
 * `open` so tests that need a partial override can subclass and override only the
 * methods they exercise, rather than re-implementing the full DAO surface.
 *
 * `internal` so it remains scoped to the test source set. New [SongDao] methods added
 * to the production interface must be reflected here once, not three times.
 */
internal open class NoopSongDao : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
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
    // Rite of the Trued Obverse — Gate 2.
    override fun updateArtBackSync(id: Long, path: String?) {}
    override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
    override suspend fun versoCarrier(id: Long): VersoCarrier? = null
    override fun nullifyAlbumArtSync(id: Long) {}
    override fun batchUpdateArt(updates: List<ArtUpdate>) {}
    override suspend fun deleteAll() {}
    override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()
    override suspend fun fallbackCandidates(): List<FallbackCandidateRow> = emptyList()
    override suspend fun zeroDateModifiedByIds(ids: List<Long>) {}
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
    override suspend fun countAll(): Long = 0L
    override suspend fun countLossless(): Long = 0L
    override suspend fun losslessCensusRows(): List<com.voxmachinaaudio.player.data.db.SongDao.CodecCensusRow> = emptyList()
    override suspend fun countDsd(): Long = 0L
    override suspend fun findSongById(id: Long): SongEntity? = null
    // Rite of the Witnessed Pressing — Gate 1.
    override suspend fun chartaProvenance(id: Long): ChartaProvenance? = null
    override suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String): SongEntity? = null
    override suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String): SongEntity? = null
    override suspend fun findFirstSongByAlbumId(albumId: Long): SongEntity? = null
    override suspend fun albumArtUriToAlbumId(): List<com.voxmachinaaudio.player.data.db.AlbumArtUriAlbumIdRow> = emptyList()
    override suspend fun tagEnrichmentCandidates(): List<SongDao.TagEnrichmentCandidate> = emptyList()
    // Rite of the Kept Witness — G1.
    override fun updateCodecEnrichmentSync(songId: Long, codec: String?, lastEnrichedDateModified: Long) = Unit
    override fun updateTagEnrichmentSync(songId: Long, albumArtist: String?, genre: String?, composer: String?, compilation: Boolean?, bpm: Int?, initialKey: String?, albumMbid: String?, albumMedia: String?, albumVersion: String?, albumCatalogNumber: String?, albumBarcode: String?, recordLabel: String?, isrc: String?, releaseDate: String?, style: String?, country: String?, producer: String?, engineer: String?, mixer: String?, codec: String?, lastEnrichedDateModified: Long) = Unit
    // Rite of the Sundered Pressing — Gate 2.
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
    // Rite of the Unbidden Level — Gate 6.
    override suspend fun loudnessAnchorScanRows(): List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow> = emptyList()
    // Rite of the Album Charta — Gate A.
    override suspend fun albumChartaProvenance(albumId: Long): List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow> = emptyList()
}
