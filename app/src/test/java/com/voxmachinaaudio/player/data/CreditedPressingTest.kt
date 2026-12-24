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
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * JVM unit tests for the Rite of the Credited Pressing (2026-07-11).
 *
 * Verifies [MusicRepository.albums] when bound to the album-artist selector
 * (`artistSelector = { it.effectiveAlbumArtist() }`) — the delta landed at
 * `PlaybackViewModel.albums:2759` for the top-level Library Albums tab. Prior to this
 * rite the top-level [albums] call bound the default `{ it.artist }` selector, so
 * [AlbumSummary.artistName] was elected from the raw per-track artist plurality instead
 * of the credited album-artist tag.
 *
 * Both the Albums-tab row ([com.voxmachinaaudio.player.ui.screens.LibraryScreen])
 * and the album-detail header (`AlbumDetailRoute` resolving `albums.find { it.albumId
 * == effectiveAlbumId }`) read `AlbumSummary.artistName` off this ONE
 * `MusicRepository.albums()` call — see campaign doc Blast Radius B1/B3. A
 * repository-level assertion against `albums()` therefore covers both UI consumers;
 * see I-COH below.
 *
 * Pure JVM — no Compose runtime, no Android framework.
 * Citation: `memory/proposed/campaign_rite_of_the_credited_pressing.md` §Invariants / Test Surface.
 */
class CreditedPressingTest {

    private val repo: MusicRepository by lazy {
        val f = createTempFile("credited_pressing_test", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        MusicRepository(syncMgr)
    }

    // ── Fixture builder (mirrors TwinnedRosterTest's idiom) ───────────────────────

    private fun song(
        id: Long,
        title: String = "Track $id",
        artist: String = "Artist $id",
        albumArtist: String? = null,
        album: String = "Album",
        albumId: Long = 1L,
    ) = Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 200_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        albumArtist = albumArtist,
    )

    private fun creditedAlbums(songs: List<Song>) =
        repo.albums(songs, artistSelector = { it.effectiveAlbumArtist() })

    // ── I-VA: tagged compilation elects "Various Artists" ─────────────────────────

    @Test
    fun `tagged compilation elects Various Artists`() {
        val s1 = song(id = 1L, artist = "Madonna", albumArtist = "Various Artists")
        val s2 = song(id = 2L, artist = "Prince", albumArtist = "Various Artists")
        val s3 = song(id = 3L, artist = "David Bowie", albumArtist = "Various Artists")

        val rows = creditedAlbums(listOf(s1, s2, s3))
        assertEquals(1, rows.size)
        assertEquals("Various Artists", rows[0].artistName)
    }

    // ── I-FEAT: feat-collapse elects the credited album artist, not raw plurality ─

    @Test
    fun `feat heavy album elects credited album artist not raw plurality`() {
        val drDreTracks = (1..3).map { i ->
            song(id = i.toLong(), artist = "2Pac feat. Dre", albumArtist = "2Pac")
        }
        val snoopTracks = (4..5).map { i ->
            song(id = i.toLong(), artist = "2Pac feat. Snoop", albumArtist = "2Pac")
        }
        val plainTrack = listOf(song(id = 6L, artist = "2Pac", albumArtist = "2Pac"))
        val fixture = drDreTracks + snoopTracks + plainTrack

        val rows = creditedAlbums(fixture)
        assertEquals(1, rows.size)
        // Must be the credited album artist "2Pac" — NOT "2Pac feat. Dre", the raw-artist
        // plurality (3 of 6 tracks), which is what the pre-rite selector elected.
        assertEquals("2Pac", rows[0].artistName)
        assertNotEquals("2Pac feat. Dre", rows[0].artistName)
    }

    // ── I-BLANK: untagged compilation degrades to raw-artist plurality (surfaced, ──
    // ── not synthesized) ────────────────────────────────────────────────────────

    @Test
    fun `untagged compilation with null album artist degrades to raw plurality not Various Artists`() {
        val winner = (1..3).map { i -> song(id = i.toLong(), artist = "Loudest Act", albumArtist = null) }
        val loser = listOf(song(id = 4L, artist = "Quiet Act", albumArtist = null))
        val fixture = winner + loser

        val rows = creditedAlbums(fixture)
        assertEquals(1, rows.size)
        assertEquals("Loudest Act", rows[0].artistName)
        assertNotEquals("Various Artists", rows[0].artistName)
    }

    @Test
    fun `untagged compilation with blank string album artist degrades to raw plurality not Various Artists`() {
        val winner = (1..3).map { i -> song(id = i.toLong(), artist = "Loudest Act", albumArtist = "") }
        val loser = listOf(song(id = 4L, artist = "Quiet Act", albumArtist = ""))
        val fixture = winner + loser

        val rows = creditedAlbums(fixture)
        assertEquals(1, rows.size)
        assertEquals("Loudest Act", rows[0].artistName)
        assertNotEquals("Various Artists", rows[0].artistName)
    }

    // ── I-NR: no-regression — byte-identical to pre-rite election when albumArtist ─
    // ── is blank ────────────────────────────────────────────────────────────────

    @Test
    fun `single artist album with blank album artist is byte identical to pre-rite raw-artist election`() {
        val fixture = (1..4).map { i -> song(id = i.toLong(), artist = "Radiohead", albumArtist = null) }

        val creditedRows = creditedAlbums(fixture)
        val preRiteRows = repo.albums(fixture, artistSelector = { it.artist })

        assertEquals(1, creditedRows.size)
        assertEquals("Radiohead", creditedRows[0].artistName)
        assertEquals(preRiteRows[0].artistName, creditedRows[0].artistName)
    }

    // ── I-CASE: casing-divergent single-artist album re-cases to the album-artist ─
    // ── spine (intentional delta — pins it so it can't silently regress either way) ─

    @Test
    fun `single artist album re-cases to album artist spine differing from raw-artist casing`() {
        val fixture = (1..4).map { i -> song(id = i.toLong(), artist = "radiohead", albumArtist = "Radiohead") }

        val creditedRows = creditedAlbums(fixture)
        val preRiteRows = repo.albums(fixture, artistSelector = { it.artist })

        assertEquals("Radiohead", creditedRows[0].artistName)
        assertEquals("radiohead", preRiteRows[0].artistName)
        assertNotEquals(preRiteRows[0].artistName, creditedRows[0].artistName)
    }

    // ── I-COH: row and detail header agree — both read the one albums() list by ──
    // ── albumId (Blast Radius B1/B3); a repository-level assertion on the single ─
    // ── albums() call is sufficient since LibraryScreen's row and AlbumDetailRoute's ─
    // ── header both source from viewModel.albums (this same call), resolved by ──
    // ── albumId — see campaign doc Blast Radius table. ────────────────────────────

    @Test
    fun `single albums call yields stable artistName by albumId for both row and detail header consumers`() {
        val fixture = (1..3).map { i ->
            song(id = i.toLong(), artist = "2Pac feat. Dre", albumArtist = "2Pac", albumId = 42L)
        }

        val rows = creditedAlbums(fixture)
        assertEquals(1, rows.size)
        val row = rows.find { it.albumId == 42L }
        assertEquals("2Pac", row?.artistName)
    }

    // ── Minimal stub (mirrors TwinnedRosterTest) ──────────────────────────────────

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
        override suspend fun songIdsByAlbum(albumId: Long): List<Long> = emptyList()
        override suspend fun songIdsByNormalizedArtist(normalizedArtist: String): List<Long> = emptyList()
        override suspend fun songIdsByCanonicalLocation(canonicalLocation: String): List<Long> = emptyList()
        override suspend fun backfillCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleTruePeakCandidates(cutoffMs: Long): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleDsdDecimatorCandidates(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun lowBandUnmeasuredCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countLowBandUnmeasured(): Int = 0
        override suspend fun countLowBandReady(): Int = 0
        override suspend fun tempoUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countTempoUnmeasured(): Int = 0
        override suspend fun countStaleTruePeak(cutoffMs: Long): Int = 0
        override suspend fun countStaleDsdDecimator(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): Int = 0
        override suspend fun loudnessAnchorScanRows(): List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow> = emptyList()
        override suspend fun albumChartaProvenance(albumId: Long): List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow> = emptyList()
    }
}
