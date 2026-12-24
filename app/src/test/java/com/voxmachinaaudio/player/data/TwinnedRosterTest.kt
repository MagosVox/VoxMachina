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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the Rite of the Twinned Roster (2026-07-02).
 *
 * Verifies [MusicRepository.albumArtists] — the album-artist grouping variant of
 * [MusicRepository.artists], keyed on [Song.effectiveAlbumArtist] instead of raw
 * [Song.artist]:
 *  - featured-guest permutations collapse under a shared `albumArtist` (both facets
 *    coexist — raw `artists()` over the same fixture is unaffected)
 *  - blank `albumArtist` (null and empty-string) falls back to `artist` (Fallback Doctrine)
 *  - "Various Artists"-tagged tracks collapse to one row
 *  - genuine tag-debt bifurcation (one track blank, sibling tagged) surfaces as two rows,
 *    never silently reconciled
 *  - the drill-in predicate ([matchesArtist] over [Song.effectiveAlbumArtist]) matches a
 *    `feat.`-tagged track against its shared album-artist
 *  - [P0-B, Logis] display-name election: the winning row's `.name` is the plurality
 *    *album-artist* casing, not the plurality *raw-artist* casing — this is the assertion
 *    that catches the reintroduced-pollution defect the campaign closes.
 *
 * Pure JVM — no Compose runtime, no Android framework.
 * Citation: `memory/proposed/campaign_rite_of_the_twinned_roster.md` §Test Surface (rev3).
 */
class TwinnedRosterTest {

    private val repo: MusicRepository by lazy {
        val f = createTempFile("twinned_roster_test", ".preferences_pb").also { it.deleteOnExit() }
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

    // ── Assertion 1: collapses features; both facets coexist ─────────────────────

    @Test
    fun `collapses features under shared album artist while raw artists facet is unaffected`() {
        val s1 = song(id = 1L, artist = "2Pac feat. Danny Boy", albumArtist = "2Pac")
        val s2 = song(id = 2L, artist = "2Pac feat. Dr. Dre", albumArtist = "2Pac")
        val s3 = song(id = 3L, artist = "2Pac", albumArtist = "2Pac")
        val fixture = listOf(s1, s2, s3)

        val albumArtistRows = repo.albumArtists(fixture)
        assertEquals(1, albumArtistRows.size)
        assertEquals(3, albumArtistRows[0].trackCount)

        // Raw artists() facet, unmodified, still fragments into three rows.
        val rawArtistRows = repo.artists(fixture)
        assertEquals(3, rawArtistRows.size)
    }

    // ── Assertion 2: blank fallback (null and empty string) ──────────────────────

    @Test
    fun `blank album artist falls back to artist`() {
        val nullTagged = song(id = 1L, artist = "Radiohead", albumArtist = null)
        val emptyTagged = song(id = 2L, artist = "Radiohead", albumArtist = "")
        val fixture = listOf(nullTagged, emptyTagged)

        val rows = repo.albumArtists(fixture)
        assertEquals(1, rows.size)
        assertEquals("Radiohead", rows[0].name)
        assertEquals(2, rows[0].trackCount)
    }

    // ── Assertion 3: "Various Artists" collapses ──────────────────────────────────

    @Test
    fun `various artists tag collapses distinct raw artists into one row`() {
        val s1 = song(id = 1L, artist = "Madonna", albumArtist = "Various Artists")
        val s2 = song(id = 2L, artist = "Prince", albumArtist = "Various Artists")

        val rows = repo.albumArtists(listOf(s1, s2))
        assertEquals(1, rows.size)
        assertEquals(2, rows[0].trackCount)
    }

    // ── Assertion 4: bifurcation surfaced, not reconciled ─────────────────────────

    @Test
    fun `honest tag-debt bifurcation surfaces as two rows`() {
        val blankTagged = song(id = 1L, artist = "Madonna", albumArtist = null)
        val variousTagged = song(id = 2L, artist = "Madonna", albumArtist = "Various Artists")

        val rows = repo.albumArtists(listOf(blankTagged, variousTagged))
        assertEquals(2, rows.size)
    }

    // ── Assertion 5: drill-in predicate parity ────────────────────────────────────

    @Test
    fun `matchesArtist over effectiveAlbumArtist matches a feat track against its album artist`() {
        val featTrack = song(id = 1L, artist = "2Pac feat. Dr. Dre", albumArtist = "2Pac")
        assertTrue(matchesArtist(featTrack.effectiveAlbumArtist(), "2Pac"))
    }

    // ── Assertion 6 [P0-B, Logis]: display-name elects album-artist, not raw plurality ──

    @Test
    fun `display name elects album artist casing not the majority raw artist casing`() {
        val drDreTracks = (1..5).map { i ->
            song(id = i.toLong(), artist = "2Pac feat. Dr. Dre", albumArtist = "2Pac")
        }
        val dannyBoyTracks = (6..7).map { i ->
            song(id = i.toLong(), artist = "2Pac feat. Danny Boy", albumArtist = "2Pac")
        }
        val lowercaseTrack = listOf(song(id = 8L, artist = "2pac", albumArtist = "2Pac"))
        val fixture = drDreTracks + dannyBoyTracks + lowercaseTrack

        val rows = repo.albumArtists(fixture)
        assertEquals(1, rows.size)
        assertEquals(8, rows[0].trackCount)
        // Must be the album-artist tag "2Pac" — NOT "2Pac feat. Dr. Dre", the raw-artist
        // plurality casing. A regression here reintroduces the pollution this rite cures,
        // and additionally causes the drill-in predicate (which filters on
        // effectiveAlbumArtist) to resolve to zero songs against the mislabeled name.
        assertEquals("2Pac", rows[0].name)
    }

    // ── Assertion 7 [rev4 — Gate 3 Scrutator finding]: AlbumSummary.artistName parity ──

    /**
     * Internal-coherence completion — the same P0-B-class display-name defect fixed in
     * [MusicRepository.mostFrequentCasing]/[MusicRepository.albumArtists] (assertion #6)
     * also existed, unfixed, in [MusicRepository.majorityArtist] — consumed by
     * [MusicRepository.albums] to elect [AlbumSummary.artistName]. Same fixture shape as
     * assertion #6 (mixed raw-artist casing, shared `albumArtist="2Pac"`), all sharing
     * the fixture builder's default `album`/`albumId` so they collapse into ONE
     * [AlbumSummary] row. [MusicRepository.albumsByAlbumArtist] must elect `artistName`
     * from the album-artist cohort, not the raw-artist plurality.
     */
    @Test
    fun `albumsByAlbumArtist elects album artist casing for AlbumSummary artistName`() {
        val drDreTracks = (1..5).map { i ->
            song(id = i.toLong(), artist = "2Pac feat. Dr. Dre", albumArtist = "2Pac")
        }
        val dannyBoyTracks = (6..7).map { i ->
            song(id = i.toLong(), artist = "2Pac feat. Danny Boy", albumArtist = "2Pac")
        }
        val lowercaseTrack = listOf(song(id = 8L, artist = "2pac", albumArtist = "2Pac"))
        val fixture = drDreTracks + dannyBoyTracks + lowercaseTrack

        val albums = repo.albumsByAlbumArtist(fixture, "2Pac")
        assertEquals(1, albums.size)
        assertEquals("2Pac", albums[0].artistName)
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
