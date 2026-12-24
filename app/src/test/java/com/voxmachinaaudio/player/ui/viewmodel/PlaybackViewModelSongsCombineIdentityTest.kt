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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.data.MusicRepository
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM unit tests for the identity property of the four-input `songs` combine in
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel].
 *
 * These tests validate the pure-function layer (repo.applyFilter + repo.search + repo.sorted)
 * in isolation, without constructing a ViewModel or coroutine infrastructure, by exercising
 * the same transformation pipeline directly on [MusicRepository].
 *
 * ## TA1 (what is tested)
 * [MusicRepository.applyFilter] identity property: `applyFilter(songs, FilterState())` returns
 * the input list unchanged (reference-equal). Chained with [MusicRepository.search] (blank query)
 * and [MusicRepository.sorted] (TITLE sort), the output list contains the same elements as the
 * input list (though sorted) — the empty filter does not alter the element set.
 *
 * ## TA2 (user-observable behavior protected)
 * Users not using filter (filterState = FilterState()) see no change in track list behavior
 * post-Gate-3 relative to the previous 3-input combine. No regression: users who have not
 * engaged the filter feature continue to see their full library, sorted and searched as before.
 *
 * ## TA3 (semantics preserved)
 * - `applyFilter(songs, FilterState()) === songs` — identity property of [FilterState.isEmpty].
 * - The 4-input combine with empty filter + blank search produces an output with the same
 *   elements as a 3-input combine with blank search, for any input list.
 *
 * Rite of the Discerning Sieve — Gate 3.
 */
class PlaybackViewModelSongsCombineIdentityTest {

    private fun song(id: Long, title: String = "Track $id") = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
    )

    /**
     * TA1: applyFilter with empty FilterState + blank search + TITLE sort produces the same
     *      element set as blank search + TITLE sort (prior 3-input combine behavior).
     * TA2: No regression — users without active filter see the same track list as before Gate 3.
     * TA3: Identity of FilterState() in the pipeline: filter step is a transparent pass-through.
     */
    @Test
    fun songsCombine_emptyFilter_identicalOutputToThreeInputCombine() {
        // Simulate the 4-input songs combine pipeline on a known input.
        // The function pipeline is: applyFilter → search → sorted.
        val input = listOf(
            song(3, "Zebra"),
            song(1, "Apple"),
            song(2, "Mango"),
        )

        // Shared stub — applyFilter + search + sorted are pure functions requiring only a
        // MusicRepository; no ViewModel wiring needed for this invariant test.
        val repo = makeRepo()

        // 3-input combine (prior behavior): search → sort, no filter step.
        val threeInputResult = repo.sorted(repo.search(input, ""), SortMode.TITLE)

        // 4-input combine (Gate 3): applyFilter (empty) → search → sort.
        val filtered = repo.applyFilter(input, FilterState())
        val fourInputResult = repo.sorted(repo.search(filtered, ""), SortMode.TITLE)

        assertEquals(
            "4-input combine with empty filter must produce the same result as 3-input combine",
            threeInputResult,
            fourInputResult,
        )
    }

    /**
     * TA1: applyFilter returns the same list reference when FilterState is empty.
     * TA2: The identity fast-path (early return) works correctly — no unnecessary list copy.
     * TA3: `FilterState().isEmpty() == true` → reference-equal return.
     */
    @Test
    fun applyFilter_emptyState_returnsInputReference() {
        val repo = makeRepo()
        val input = listOf(song(1), song(2), song(3))
        val result = repo.applyFilter(input, FilterState())
        assertTrue("applyFilter with empty FilterState must return the same list reference") {
            result === input
        }
    }

    /**
     * TA1: applyFilter with a non-empty FilterState actually narrows the list.
     * TA2: A user who applies a format filter sees a subset of their library.
     * TA3: Non-identity behavior confirms the filter step is load-bearing in the combine.
     */
    @Test
    fun applyFilter_nonEmptyState_narrowsInput() {
        val repo = makeRepo()
        val flac = song(1, "FLAC Track").copy(mimeType = "audio/flac")
        val mp3 = song(2, "MP3 Track").copy(mimeType = "audio/mpeg")
        val result = repo.applyFilter(listOf(flac, mp3), FilterState(formats = setOf("audio/flac")))
        assertEquals(listOf(flac), result)
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────

    private fun makeRepo(): MusicRepository {
        val f = createTempFile("combine_identity_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManagerStub.create(f)
        return MusicRepository(syncMgr)
    }

    private fun assertTrue(message: String, condition: () -> Boolean) {
        org.junit.Assert.assertTrue(message, condition())
    }
}

private object LibrarySyncManagerStub {
    fun create(f: java.io.File): com.voxmachinaaudio.player.data.LibrarySyncManager {
        val store = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            produceFile = { f }
        )
        val upgradeStore = com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore(store)
        return com.voxmachinaaudio.player.data.LibrarySyncManager(
            ctx = null,
            songDao = StubSongDaoForCombine(),
            upgradeStateStore = upgradeStore,
        )
    }

    private class StubSongDaoForCombine : com.voxmachinaaudio.player.data.db.SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
        override fun allSongs(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.db.SongListRow>> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = emptyList()
        override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun allSongsForRediscovery(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.db.SongEntity>> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun allIds(): List<Long> = emptyList()
        override suspend fun allMediaStoreIdsWithModified(): List<com.voxmachinaaudio.player.data.db.SongDao.IdModified> = emptyList()
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<com.voxmachinaaudio.player.data.db.SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<com.voxmachinaaudio.player.data.db.SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection> = emptyList()
        override suspend fun allFilesystemDirKeys(): List<com.voxmachinaaudio.player.data.db.SongDao.IdDirKey> = emptyList()
        override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
        override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allFilesystemIdsAndDateAdded(): List<com.voxmachinaaudio.player.data.db.SongDao.IdDateAdded> = emptyList()
        override suspend fun upsert(songs: List<com.voxmachinaaudio.player.data.db.SongEntity>) = Unit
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
        override fun batchUpdateArt(updates: List<com.voxmachinaaudio.player.data.db.ArtUpdate>) = Unit
        override suspend fun deleteAll() = Unit
        override suspend fun allScanDirCache(): List<com.voxmachinaaudio.player.data.db.ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<com.voxmachinaaudio.player.data.db.SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<com.voxmachinaaudio.player.data.db.ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<com.voxmachinaaudio.player.data.db.ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<com.voxmachinaaudio.player.data.db.FallbackCandidateRow> = emptyList()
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
        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: com.voxmachinaaudio.player.data.db.SongEntity) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<com.voxmachinaaudio.player.data.db.SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<com.voxmachinaaudio.player.data.db.SongEntity>) = upsert(rows)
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
        override suspend fun findSongById(id: Long): com.voxmachinaaudio.player.data.db.SongEntity? = null
        override suspend fun chartaProvenance(id: Long): com.voxmachinaaudio.player.data.db.ChartaProvenance? = null
        override suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String): com.voxmachinaaudio.player.data.db.SongEntity? = null
        override suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String): com.voxmachinaaudio.player.data.db.SongEntity? = null
        override suspend fun findFirstSongByAlbumId(albumId: Long): com.voxmachinaaudio.player.data.db.SongEntity? = null
        override suspend fun albumArtUriToAlbumId(): List<com.voxmachinaaudio.player.data.db.AlbumArtUriAlbumIdRow> = emptyList()
        override suspend fun tagEnrichmentCandidates(): List<com.voxmachinaaudio.player.data.db.SongDao.TagEnrichmentCandidate> = emptyList()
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
