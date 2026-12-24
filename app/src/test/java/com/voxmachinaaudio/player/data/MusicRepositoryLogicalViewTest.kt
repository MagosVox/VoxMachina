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
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **TA1** — Toggle-off identity invariant on [MusicRepository.applyCanonicalCopyPolicy]:
 * with the toggle OFF the projection is identity over the physical song list,
 * regardless of how many memberships or overrides exist; with the toggle ON the
 * canonical-copy policy filters non-canonical members.
 *
 * **TA2** — A Listener who has not engaged dedup, or who toggles back to physical
 * view after engaging it, sees exactly the physical library: no accidental
 * filtering, no missing rows, no logical-side artifacts. A Listener who turns
 * the toggle ON sees the same dedup behavior whether they browse Library main,
 * by Album, by Artist, by Folder, or via search — single-source logical feed.
 *
 * **TA3** — Identity-pass-through invariant of the toggle-aware feed when the
 * toggle is OFF (Logis P2 v6 preflight 2026-04-30); single-source logical feed
 * for Library-derived consistency (Forge World ruling).
 *
 * Rite of Collation — Gate 2 (commit E).
 */
class MusicRepositoryLogicalViewTest {

    private fun song(
        id: Long,
        title: String = "T",
        artist: String = "A",
        album: String = "Alb",
        durationMs: Long = 200_000L,
        mimeType: String? = "audio/flac",
        bitDepth: Int? = 16,
        dateAdded: Long = 100L,
    ): Song = Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 0L,
        durationMs = durationMs,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = dateAdded,
        bitDepth = bitDepth,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = mimeType,
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
    )

    private fun makeRepo(): MusicRepository {
        val f = createTempFile("logical_view_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
        )
        return MusicRepository(syncManager = syncMgr, logicalSongDao = null)
    }

    @Test
    fun `toggle off identity — empty memberships returns physical verbatim`() {
        val repo = makeRepo()
        val songs = listOf(song(1), song(2), song(3))
        assertEquals(songs, repo.applyCanonicalCopyPolicy(songs, emptyList(), emptyList()))
    }

    @Test
    fun `logical view collapses two members to canonical with higher bitDepth`() {
        val repo = makeRepo()
        val low = song(id = 1, bitDepth = 16, dateAdded = 100L)
        val hi = song(id = 2, bitDepth = 24, dateAdded = 50L)
        val songs = listOf(low, hi)
        val memberships = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val result = repo.applyCanonicalCopyPolicy(songs, memberships, emptyList())
        assertEquals(listOf(hi), result)
    }

    @Test
    fun `canonical-copy policy tiebreak — lowest songId when secondary ladder all-tie`() {
        val repo = makeRepo()
        // All three tie on bitDepth (16), dateModified (default 0L → SortToBottom
        // via recencyWitness), and fileSize (default null). The Rite of the
        // Witnessed Calendar (MusicRepository.kt canonical comparator) intentionally
        // DROPPED the legacy `.thenByDescending { dateAdded }` tail; canonical
        // election must not tie-break on wall-clock-stamped dateAdded for SAF rows.
        // Rule (d) — lowest songId — is the deterministic resolver.
        val a = song(id = 1, bitDepth = 16, dateAdded = 100L)
        val b = song(id = 2, bitDepth = 16, dateAdded = 200L)
        val c = song(id = 3, bitDepth = 16, dateAdded = 200L)
        val memberships = (1L..3L).map {
            SongLogicalMembershipEntity(songId = it, logicalSongId = 10L)
        }
        val result = repo.applyCanonicalCopyPolicy(listOf(a, b, c), memberships, emptyList())
        // All ladder rungs tie → rule (d) lowest songId → a.
        assertEquals(listOf(a), result)
    }

    @Test
    fun `override pick wins over heuristic when canonical is a group member`() {
        val repo = makeRepo()
        val a = song(id = 1, bitDepth = 16, dateAdded = 100L)
        val b = song(id = 2, bitDepth = 16, dateAdded = 200L)
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val sharedFp = "t|a|199980"
        val override = UserDedupOverrideEntity(fingerprint = sharedFp, canonicalSongId = 1L)
        val result = repo.applyCanonicalCopyPolicy(listOf(a, b), ms, listOf(override))
        assertEquals(listOf(a), result)
    }

    @Test
    fun `override is ignored when canonicalSongId is not a group member`() {
        val repo = makeRepo()
        val a = song(id = 1, bitDepth = 16, dateAdded = 100L)
        val b = song(id = 2, bitDepth = 24, dateAdded = 50L)
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val fp = "t|a|199980"
        val override = UserDedupOverrideEntity(fingerprint = fp, canonicalSongId = 999L)
        val result = repo.applyCanonicalCopyPolicy(listOf(a, b), ms, listOf(override))
        // Override invalid → bitDepth wins → b (24 > 16).
        assertEquals(listOf(b), result)
    }

    @Test
    fun `songs without membership pass through under toggle-on`() {
        val repo = makeRepo()
        val a = song(id = 1)
        val b = song(id = 2)
        val ms = listOf(SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L))
        val result = repo.applyCanonicalCopyPolicy(listOf(a, b), ms, emptyList())
        assertTrue("solo song-2 should survive", result.contains(b))
        assertTrue("group canonical (size 1) should survive", result.contains(a))
    }

    // ---- Minimal test stubs ----

    private class StubSongDao : SongDao {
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
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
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
        override fun batchUpdateArt(updates: List<ArtUpdate>) = Unit
        override suspend fun deleteAll() = Unit
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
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
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
        override suspend fun deleteByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteByTreeAndPrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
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
}
