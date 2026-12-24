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
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM unit tests for the Rite of the Wired Witness (2026-05-26).
 *
 * Verifies [MusicRepository.sorted] under [SortMode.ALBUM_ARTIST]:
 *  - primary key: [Song.effectiveAlbumArtist] (null/blank falls back to `artist`)
 *  - unknown sentinel pushed to bottom via `isUnknown`
 *  - title tertiary tiebreak fires correctly
 *  - blank-string fallback (`isBlank`) catches both empty and whitespace-only values
 *
 * Pure JVM — no Compose runtime, no Android framework.
 * Citation: `memory/proposed/campaign_rite_of_the_wired_witness.md` §Test Surface (rev4).
 */
class WiredWitnessTest {

    private val repo: MusicRepository by lazy {
        val f = createTempFile("wired_witness_test", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        MusicRepository(syncMgr)
    }

    // ── Fixture builder ───────────────────────────────────────────────────────────

    private fun song(
        id: Long,
        title: String = "Track $id",
        artist: String = "Artist $id",
        albumArtist: String? = null,
        album: String = "Album",
    ) = Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 1L,
        durationMs = 200_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        albumArtist = albumArtist,
    )

    // ── Assertion 1: sorts by albumArtist when present ────────────────────────────

    /**
     * TW1: Three songs — one tagged `albumArtist = "Beatles"` (artist "Lennon"),
     * two tagged `albumArtist = "Various Artists"` (artists "Madonna", "Prince").
     * Sorted by ALBUM_ARTIST, Beatles cohort must precede Various Artists cohort (B < V).
     */
    @Test
    fun `sorts by albumArtist when present`() {
        val beatlesSong = song(id = 1L, artist = "Lennon", albumArtist = "Beatles")
        val madonnaSong = song(id = 2L, artist = "Madonna", albumArtist = "Various Artists")
        val princeSong = song(id = 3L, artist = "Prince", albumArtist = "Various Artists")

        val result = repo.sorted(listOf(madonnaSong, princeSong, beatlesSong), SortMode.ALBUM_ARTIST)

        assertEquals(beatlesSong, result[0])
        assertEquals(2, result.drop(1).size)
        assertEquals(setOf(madonnaSong, princeSong), result.drop(1).toSet())
    }

    // ── Assertion 2: falls back to artist when albumArtist null ──────────────────

    /**
     * TW2: Mix of null-albumArtist rows (fall back to `artist`) and non-null rows.
     * Null rows must appear at their artist-sort position interleaved with non-null rows.
     */
    @Test
    fun `falls back to artist when albumArtist null`() {
        val aSong = song(id = 1L, artist = "Alpha", albumArtist = null)       // sorts under Alpha
        val bSong = song(id = 2L, artist = "Beta", albumArtist = "Gamma")     // sorts under Gamma
        val cSong = song(id = 3L, artist = "Delta", albumArtist = null)       // sorts under Delta

        val result = repo.sorted(listOf(bSong, cSong, aSong), SortMode.ALBUM_ARTIST)

        // Alpha < Delta < Gamma — artist fallback sorts correctly
        assertEquals(aSong, result[0])
        assertEquals(cSong, result[1])
        assertEquals(bSong, result[2])
    }

    // ── Assertion 3: falls back to artist when albumArtist blank ─────────────────

    /**
     * TW3: Two rows with blank albumArtist — one empty `""`, one whitespace-only `"   "`.
     * Both must sort under their respective `artist` values, proving `takeUnless { it.isBlank() }`
     * catches both cases (not just null). Cements the contract against future `isBlank()` → `isEmpty()`.
     */
    @Test
    fun `falls back to artist when albumArtist blank (empty and whitespace)`() {
        val emptySong = song(id = 1L, artist = "Muse", albumArtist = "")      // effectiveAlbumArtist = "Muse"
        val spaceSong = song(id = 2L, artist = "Rush", albumArtist = "   ")   // effectiveAlbumArtist = "Rush"
        val taggedSong = song(id = 3L, artist = "Zappa", albumArtist = "Zappa Band")

        val result = repo.sorted(listOf(spaceSong, taggedSong, emptySong), SortMode.ALBUM_ARTIST)

        // Muse < Rush < Zappa Band — blank fallback sorts correctly
        assertEquals(emptySong, result[0])
        assertEquals(spaceSong, result[1])
        assertEquals(taggedSong, result[2])
    }

    // ── Assertion 4: title tertiary tiebreak fires ────────────────────────────────

    /**
     * TW4: Two songs with identical `albumArtist = "Various Artists"`, titles "Aria" and "Zephyr".
     * Input is reverse collator order (Zephyr first). Output must be [Aria, Zephyr] — only passes
     * if `.thenBy(collator) { it.title }` tertiary actually fires.
     *
     * Closes the path-level proof gap surfaced by Logis rev3 P0.
     * Rev4 fixture-reorder: input is intentionally reversed per Adnector rev3 P2.
     */
    @Test
    fun `title tertiary tiebreak fires when albumArtist is identical`() {
        val ariaSong = song(id = 1L, title = "Aria", artist = "Artist A", albumArtist = "Various Artists")
        val zephyrSong = song(id = 2L, title = "Zephyr", artist = "Artist B", albumArtist = "Various Artists")

        // Deliberately reverse collator order to prove tertiary fires
        val result = repo.sorted(listOf(zephyrSong, ariaSong), SortMode.ALBUM_ARTIST)

        assertEquals(ariaSong, result[0])
        assertEquals(zephyrSong, result[1])
    }

    // ── Assertion 5: unknown sentinel sorts to bottom ─────────────────────────────

    /**
     * TW5: A song with `albumArtist = "<unknown>"` must sort below all normal entries.
     * Verifies the `isUnknown` gate pushes the sentinel to the bottom of the list.
     */
    @Test
    fun `unknown albumArtist sorts to bottom`() {
        val unknownSong = song(id = 1L, artist = "Artist", albumArtist = "<unknown>")
        val alphaSong = song(id = 2L, artist = "Alpha", albumArtist = "Alpha")
        val zetaSong = song(id = 3L, artist = "Zeta", albumArtist = "Zeta")

        val result = repo.sorted(listOf(unknownSong, zetaSong, alphaSong), SortMode.ALBUM_ARTIST)

        assertEquals(alphaSong, result[0])
        assertEquals(zetaSong, result[1])
        assertEquals(unknownSong, result[2])
    }

    // ── Minimal stub ─────────────────────────────────────────────────────────────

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
