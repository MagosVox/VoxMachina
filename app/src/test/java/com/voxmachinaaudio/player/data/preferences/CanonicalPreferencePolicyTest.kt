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

package com.voxmachinaaudio.player.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.MusicRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.ApicLocator
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.FallbackCandidateRow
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
import org.junit.Test

/**
 * **TA1** — `MusicRepository.applyCanonicalCopyPolicy(songs, memberships,
 * overrides, preference)` projects to the correct canonical per logical
 * group under each [CanonicalPreference] value, with the secondary
 * tiebreaker fixed sequence skipping the primary, and rule (a) override
 * always winning over the global preference.
 *
 * **TA2** — When a Listener toggles the global preference from
 * `HighestBitDepth` to `MostRecent` (or `LargestFile`) the canonical row
 * shown in Library / Albums / Artists / Folders / Search updates *without*
 * requiring Run Dedup. A Listener who has manually overridden the
 * canonical for one group does not see that override silently flipped
 * when they change the global preference. A Listener never has to re-tap
 * their preference at app launch — the default is `HighestBitDepth`.
 *
 * **TA3** — Policy-time projection invariant + rule-(a)-wins invariant +
 * cold-start default invariant. Combines all three Gate 3 preference
 * invariants (live re-projection, default value, override stickiness)
 * into a single test class because the underlying policy is one pure
 * function.
 *
 * Rite of Collation — Gate 3.
 */
class CanonicalPreferencePolicyTest {

    private fun makeRepo(): MusicRepository {
        val f = createTempFile("canon_pref_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
        )
        return MusicRepository(syncMgr, null)
    }

    private fun s(
        id: Long,
        bitDepth: Int? = 16,
        dateModified: Long = 1000L,
        fileSize: Long? = 1_000_000L,
    ) = Song(
        id = id, title = "T", artist = "A", album = "Alb", albumId = 0L,
        durationMs = 200_000L, uri = "content://s/$id", albumArtUri = null,
        folderPath = "/m", dateAdded = dateModified, bitDepth = bitDepth,
        sampleRate = null, embeddedArtPath = null, mimeType = "audio/flac",
        isDsd = false, trackNumber = 1, discNumber = 1, albumArtist = null,
        mbid = null, fileName = "$id.flac", dateModified = dateModified,
        fileSize = fileSize,
    )

    private fun mem(songId: Long, groupId: Long) =
        SongLogicalMembershipEntity(songId = songId, logicalSongId = groupId)

    /**
     * `HighestBitDepth` primary — secondary order is `dateModified → fileSize` (skips bitDepth).
     */
    @Test
    fun `HighestBitDepth picks highest bitDepth even when other fields favor a different copy`() {
        val songs = listOf(s(1, bitDepth = 24, dateModified = 100L, fileSize = 1L),
                           s(2, bitDepth = 16, dateModified = 999L, fileSize = 9_999L))
        // For shared-fingerprint membership we need same bitDepth — but here we want
        // HighestBitDepth to pick the 24-bit one despite the smaller fileSize.
        // Two different fingerprints would be in different groups, so this case is
        // synthetic: we still register them as one group via the SQL membership table,
        // testing that the policy honors membership over fingerprint mismatch.
        val out = makeRepo().applyCanonicalCopyPolicy(
            songs, listOf(mem(1, 100L), mem(2, 100L)), emptyList(),
            CanonicalPreference.HighestBitDepth,
        )
        assertEquals(listOf(1L), out.map { it.id })
    }

    @Test
    fun `MostRecent picks newest when bitDepth and fileSize disagree`() {
        val songs = listOf(s(1, bitDepth = 24, dateModified = 100L, fileSize = 9_999L),
                           s(2, bitDepth = 16, dateModified = 9_999L, fileSize = 1L))
        val out = makeRepo().applyCanonicalCopyPolicy(
            songs, listOf(mem(1, 100L), mem(2, 100L)), emptyList(),
            CanonicalPreference.MostRecent,
        )
        assertEquals(listOf(2L), out.map { it.id })
    }

    @Test
    fun `LargestFile picks largest when bitDepth and dateModified disagree`() {
        val songs = listOf(s(1, bitDepth = 24, dateModified = 9_999L, fileSize = 1L),
                           s(2, bitDepth = 16, dateModified = 100L, fileSize = 9_999_999L))
        val out = makeRepo().applyCanonicalCopyPolicy(
            songs, listOf(mem(1, 100L), mem(2, 100L)), emptyList(),
            CanonicalPreference.LargestFile,
        )
        assertEquals(listOf(2L), out.map { it.id })
    }

    /**
     * When the primary tiebreaker ties (same bitDepth across all members),
     * the secondary fixed sequence `bitDepth → dateModified → fileSize`
     * **skips bitDepth** and falls through to dateModified.
     */
    @Test
    fun `secondary tiebreaker skips primary — bitDepth ties fall through to dateModified`() {
        val songs = listOf(s(1, bitDepth = 24, dateModified = 100L, fileSize = 9_999_999L),
                           s(2, bitDepth = 24, dateModified = 1_000L, fileSize = 1L))
        val out = makeRepo().applyCanonicalCopyPolicy(
            songs, listOf(mem(1, 100L), mem(2, 100L)), emptyList(),
            CanonicalPreference.HighestBitDepth,
        )
        assertEquals(listOf(2L), out.map { it.id })
    }

    /**
     * User per-group override (rule (a)) ALWAYS wins over the global
     * preference (rules (b)+(c)+(d)). Fingerprint must match between the
     * override row and the group's members for membership-validation
     * to pass.
     */
    @Test
    fun `user override beats global preference when validated against group membership`() {
        // Both members at bitDepth=16 → identical fingerprint.
        val songs = listOf(s(1, bitDepth = 16, dateModified = 1L, fileSize = 1L),
                           s(2, bitDepth = 16, dateModified = 9_999L, fileSize = 9_999_999L))
        val fp = "t|a|199980"
        val override = UserDedupOverrideEntity(fingerprint = fp, canonicalSongId = 1L)
        val out = makeRepo().applyCanonicalCopyPolicy(
            songs, listOf(mem(1, 100L), mem(2, 100L)), listOf(override),
            CanonicalPreference.LargestFile,
        )
        // Without override: LargestFile would pick id=2; override pins id=1.
        assertEquals(listOf(1L), out.map { it.id })
    }

    /**
     * The 3-arg overload (Gate 2 back-compat) defaults to
     * `CanonicalPreference.HighestBitDepth` — declared in the
     * `CanonicalPreferenceStore` cold-start `flow.onStart`. A Listener at
     * first launch sees the audiophile-default canonical without having
     * to tap the preference row.
     */
    @Test
    fun `3-arg overload matches explicit HighestBitDepth — cold-start default invariant`() {
        val songs = listOf(s(1, bitDepth = 24, fileSize = 1L),
                           s(2, bitDepth = 16, fileSize = 9_999_999L))
        val outDefault = makeRepo().applyCanonicalCopyPolicy(
            songs, listOf(mem(1, 100L), mem(2, 100L)), emptyList(),
        )
        val outExplicit = makeRepo().applyCanonicalCopyPolicy(
            songs, listOf(mem(1, 100L), mem(2, 100L)), emptyList(),
            CanonicalPreference.HighestBitDepth,
        )
        assertEquals(outDefault.map { it.id }, outExplicit.map { it.id })
        assertEquals(listOf(1L), outDefault.map { it.id })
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
