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
import com.voxmachinaaudio.player.data.db.LogicalSongEntity
import com.voxmachinaaudio.player.data.db.LogicalSongDao
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongForGrouping
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TA1: [MusicRepository.clearAllUserDedupMarkersSerialized] deletes both the
 *      `user_dedup_overrides` table and the `song_split_override` table, then
 *      calls rebuildMemberships — all three operations occur.
 *      [MusicRepository.clearSplitOverrideSerialized] deletes only the row for
 *      the named songId, leaves other split rows intact, then calls
 *      rebuildMemberships.
 *
 * TA2: A user tapping "Reset Groupings" (clear-all path) returns the Manage
 *      Duplicates screen to a pristine state: no pinned canonicals, no split
 *      members, group memberships rebuilt from scratch. A user tapping "Rejoin"
 *      on one member brings only that member back into its group; peers remain
 *      split. Both operations are instant — the reactive flow picks up the
 *      membership change as soon as the call returns.
 *
 * TA3: The serialization contract (Mutex + DAO call sequence) is the behavioral
 *      anchor: without deleteAllUserDedupOverrides, a previously pinned canonical
 *      would silently survive the reset. Without deleteAllSplitOverrides, split
 *      members would stay isolated. Without rebuildMemberships (on either path),
 *      the membership table would drift from the override state. The tests track
 *      the DAO call log to verify each mandatory operation fires, and verify
 *      selective deletion on the clearSplitOverride path.
 *
 * Rite of Collation — Gate 3.
 */
class MusicRepositoryClearMarkersTest {

    private fun makeRepo(dao: TrackingLogicalSongDao): MusicRepository {
        val f = createTempFile("markers_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
        )
        return MusicRepository(syncMgr, dao)
    }

    // ---- clearAllUserDedupMarkersSerialized --------------------------------------

    @Test
    fun `clearAllUserDedupMarkersSerialized deletes all override tables and rebuilds`() = runTest {
        val dao = TrackingLogicalSongDao()
        val repo = makeRepo(dao)

        repo.clearAllUserDedupMarkersSerialized()

        val log = dao.callLog
        assertTrue("deleteAllUserDedupOverrides must fire", "deleteAllUserDedupOverrides" in log)
        assertTrue("deleteAllSplitOverrides must fire", "deleteAllSplitOverrides" in log)
        assertTrue("rebuildMemberships must fire", "rebuildMemberships" in log)
    }

    @Test
    fun `clearAllUserDedupMarkersSerialized fires rebuildMemberships AFTER both deletes`() = runTest {
        val dao = TrackingLogicalSongDao()
        makeRepo(dao).clearAllUserDedupMarkersSerialized()

        val log = dao.callLog
        val rebuildIdx = log.indexOf("rebuildMemberships")
        val deleteOverridesIdx = log.indexOf("deleteAllUserDedupOverrides")
        val deleteSplitsIdx = log.indexOf("deleteAllSplitOverrides")
        assertTrue(deleteOverridesIdx < rebuildIdx)
        assertTrue(deleteSplitsIdx < rebuildIdx)
    }

    @Test
    fun `clearAllUserDedupMarkersSerialized with null dao is a no-op and does not throw`() = runTest {
        val f1 = createTempFile("markers_null_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f1 })),
        )
        val repo = MusicRepository(syncMgr, null)
        repo.clearAllUserDedupMarkersSerialized()  // must not throw
    }

    // ---- clearSplitOverrideSerialized --------------------------------------------

    @Test
    fun `clearSplitOverrideSerialized deletes only the named songId row and rebuilds`() = runTest {
        val dao = TrackingLogicalSongDao()
        makeRepo(dao).clearSplitOverrideSerialized(42L)

        val log = dao.callLog
        assertFalse("deleteAllSplitOverrides must NOT fire on single-row Rejoin", "deleteAllSplitOverrides" in log)
        assertTrue("deleteSplitOverride(42) must fire", "deleteSplitOverride:42" in log)
        assertTrue("rebuildMemberships must fire", "rebuildMemberships" in log)
    }

    @Test
    fun `clearSplitOverrideSerialized with null dao is a no-op and does not throw`() = runTest {
        val f2 = createTempFile("markers_split_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f2 })),
        )
        MusicRepository(syncMgr, null).clearSplitOverrideSerialized(1L)
    }

    @Test
    fun `clearSplitOverrideSerialized fires rebuildMemberships AFTER the targeted delete`() = runTest {
        val dao = TrackingLogicalSongDao()
        makeRepo(dao).clearSplitOverrideSerialized(7L)

        val log = dao.callLog
        val deleteIdx = log.indexOf("deleteSplitOverride:7")
        val rebuildIdx = log.indexOf("rebuildMemberships")
        assertTrue(deleteIdx >= 0)
        assertTrue(rebuildIdx >= 0)
        assertTrue(deleteIdx < rebuildIdx)
    }

    // ---- stub / helpers ----------------------------------------------------------

    internal class TrackingLogicalSongDao : LogicalSongDao {
        val callLog = mutableListOf<String>()

        // Rite of the Quiet Forge — Gate 3: new selectAllFingerprints surface.
        override suspend fun fingerprintsPage(afterFingerprint: String, limit: Int): List<String> = emptyList()
        override suspend fun membershipsPage(afterId: Long, limit: Int): List<SongLogicalMembershipEntity> = emptyList()
        override suspend fun selectAllFingerprints(): List<String> = emptyList()
        override fun allMembershipsFlow(): Flow<List<SongLogicalMembershipEntity>> = emptyFlow()
        override fun membershipCountFlow(): Flow<Int> = flowOf(0)
        override fun allUserDedupOverridesFlow(): Flow<List<UserDedupOverrideEntity>> = emptyFlow()
        override fun allSplitOverridesFlow(): Flow<List<SongSplitOverrideEntity>> = emptyFlow()
        override fun pendingSplitsCountFlow(): Flow<Int> = flowOf(0)
        override suspend fun membershipForSong(songId: Long): SongLogicalMembershipEntity? = null
        override suspend fun orphanLogicalSongs(): List<LogicalSongEntity> = emptyList()
        override suspend fun allSplitOverrides(): List<SongSplitOverrideEntity> = emptyList()
        override suspend fun allUserDedupOverrides(): List<UserDedupOverrideEntity> = emptyList()
        override suspend fun userDedupOverride(fingerprint: String): UserDedupOverrideEntity? = null
        override suspend fun insertSplitOverride(entity: SongSplitOverrideEntity) {
            callLog += "insertSplitOverride:${entity.songId}"
        }
        override suspend fun insertUserDedupOverride(entity: UserDedupOverrideEntity) {
            callLog += "insertUserDedupOverride:${entity.fingerprint}"
        }
        override suspend fun insertLogicalSong(entity: LogicalSongEntity): Long = 0L
        override suspend fun insertMembership(entity: SongLogicalMembershipEntity) {}
        override suspend fun deleteAllMemberships() { callLog += "deleteAllMemberships" }
        override suspend fun deleteAllLogicalSongs() { callLog += "deleteAllLogicalSongs" }
        override suspend fun deleteAllUserDedupOverrides() { callLog += "deleteAllUserDedupOverrides" }
        override suspend fun deleteSplitOverride(songId: Long) { callLog += "deleteSplitOverride:$songId" }
        override suspend fun deleteAllSplitOverrides() { callLog += "deleteAllSplitOverrides" }
        override suspend fun allSongsForGrouping(): List<SongForGrouping> = emptyList()
        override suspend fun fingerprintForLogicalSongId(logicalSongId: Long): String? = null
        override suspend fun rebuildMemberships(onProgress: ((Int, Int) -> Unit)?) {
            callLog += "rebuildMemberships"
        }
    }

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
