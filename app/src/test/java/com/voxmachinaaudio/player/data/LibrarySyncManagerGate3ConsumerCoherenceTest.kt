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
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.ui.components.FilterState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Gate 3 — Consumer Coherence (Rite of the Gilded Census).
 *
 * Verifies that [MusicRepository] consumers — sort and filter — behave identically
 * whether a row was sourced from MediaStore (capable path) or from the Annalist
 * (incapable-row enrichment path), and that newly-populated Annalist rows correctly
 * enter the filter universe.
 *
 * Fingerprint stability is covered separately in
 * [com.voxmachinaaudio.player.data.dedup.FingerprinterLoosenedFormatTest]
 * (and the helper-vs-entity agreement pinned by
 * [com.voxmachinaaudio.player.data.dedup.FingerprintMirrorAgreementTest])
 * where the package-internal `fingerprintOf` / `computeFingerprint` are directly
 * callable. (The pre-Loosened-Collation `Gate3FingerprintCoherenceTest` was
 * retired 2026-05-11 — its post-Annalist-vs-MS-tier coherence boundary became
 * structurally trivial once mimeType/bitDepth were dropped from the fingerprint.)
 *
 * All [SongEntity] / [Song] instances represent the post-Gilded-Census steady state:
 * Annalist fills every field that [MediaStoreCapability.isCapable(apiLevel = 31)] requires,
 * matching the semantics of [apiLevel = 31] explicitly per Gate 1/2/4 precedent.
 *
 * **TA1:** Filter and sort behaviours are identical for capable rows pre- and post-
 *   Annalist scope expansion. Cites [Doctrine/charter.md §I.1].
 *
 * **TA2:** A user whose library mixes capable MediaStore rows with Annalist-filled rows
 *   sees no inconsistency in filter chip results, sort order, or dedup grouping.
 *   Subtabs render uniformly — no null-crash on previously-incapable rows.
 *
 * **TA3:** The Song domain model carries no sourceType field; all MusicRepository
 *   consumer logic is source-type-agnostic by construction. Filter inclusion of
 *   Annalist-populated rows is strict improvement over the previous null-rendered
 *   state. Cites [Doctrine/charter.md §I.1].
 *
 * Rite of the Gilded Census — Gate 3.
 */
class LibrarySyncManagerGate3ConsumerCoherenceTest {

    // -------------------------------------------------------------------------
    // Repo construction — mirrors MusicRepositoryApplyFilterTest pattern exactly
    // -------------------------------------------------------------------------

    private val repo: MusicRepository by lazy {
        val f = createTempFile("gate3_coherence", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        MusicRepository(syncMgr)
    }

    // -------------------------------------------------------------------------
    // Song factory helpers
    //
    // "entityOf" builds a Song via SongEntity.toSong() to keep the entity→domain
    // conversion in the loop. Both MediaStore and Annalist rows end up as
    // SOURCE_MEDIASTORE after ingest (Arbiter writes incapable results back as
    // SOURCE_MEDIASTORE); only the id and the path by which fields were populated
    // differ between the two source paths.
    // -------------------------------------------------------------------------

    private fun entityOf(
        id: Long,
        title: String = "Album Track",
        artist: String = "Artist One",
        album: String = "Great Album",
        durationMs: Long = 180_000L,
        mimeType: String? = "audio/flac",
        bitDepth: Int? = 24,
        sampleRate: Int? = 96_000,
        releaseYear: Int? = 2019,
        dateAdded: Long = 1_700_000_000L,
        canonicalLocation: String = "/storage/emulated/0/Music",
        fileName: String = "01 - Album Track.flac",
        discNumber: Int? = 1,
        trackNumber: Int? = 1,
        albumArtist: String? = "Artist One",
    ): Song = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 100L,
        durationMs = durationMs,
        uri = "content://media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = dateAdded,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        discNumber = discNumber,
        trackNumber = trackNumber,
        albumArtist = albumArtist,
        fileName = fileName,
        releaseYear = releaseYear,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    ).toSong()

    // =========================================================================
    // Sort stability across mixed-source library
    // =========================================================================

    /**
     * TA1: sorted(TITLE) on a library mixing MS-sourced and Annalist-sourced rows
     *   returns deterministic alphabetical order.
     * TA2: A user with a mixed library sees consistent alphabetical sort.
     * TA3: [MusicRepository.sorted] reads title/artist/album/folderPath/dateAdded/fileName;
     *   all populated by the Annalist for enriched rows. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `sort by TITLE is stable across mixed-source library`() {
        val songs = listOf(
            entityOf(id = 30L, title = "Zyxt"),
            entityOf(id = 31L, title = "Alpha"),
            entityOf(id = 32L, title = "Midnight"),
            entityOf(id = 33L, title = "Beta"),
        )
        val sorted = repo.sorted(songs, SortMode.TITLE)
        assertEquals(listOf("Alpha", "Beta", "Midnight", "Zyxt"), sorted.map { it.title })
    }

    /**
     * TA1: sorted(ARTIST) places Annalist-sourced rows by their artist string with
     *   unknown-artist rows sorted to the bottom, same as capable MS rows.
     * TA2: Library artist tab presents a coherent view regardless of source path.
     * TA3: Sort comparator uses only Song domain-model fields; sourceType is absent
     *   from the Song model. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `sort by ARTIST places Annalist rows correctly and sorts unknown to bottom`() {
        val songs = listOf(
            entityOf(id = 40L, artist = "<unknown>", title = "Ghost Track"),
            entityOf(id = 41L, artist = "Zephyr", title = "Wind"),
            entityOf(id = 42L, artist = "Alpha", title = "First"),
        )
        val sorted = repo.sorted(songs, SortMode.ARTIST)
        // "Alpha" < "Zephyr" < "<unknown>" (unknown sorts to bottom via isUnknown guard)
        assertEquals("Alpha", sorted[0].artist)
        assertEquals("Zephyr", sorted[1].artist)
        assertEquals("<unknown>", sorted[2].artist)
    }

    /**
     * TA1: sorted(ALBUM) on a mixed-source library with disc/track numbers uses those
     *   fields correctly for Annalist-sourced rows.
     * TA2: Album view shows correct track ordering even when album entries were enriched
     *   by the Annalist.
     * TA3: disc/trackNumber are populated by the Annalist for niche-format rows and
     *   correctly forwarded through SongEntity.toSong(). Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `sort by ALBUM uses disc and track numbers from Annalist-sourced rows`() {
        val songs = listOf(
            entityOf(id = 50L, album = "Rift", discNumber = 1, trackNumber = 3, title = "C"),
            entityOf(id = 51L, album = "Rift", discNumber = 1, trackNumber = 1, title = "A"),
            entityOf(id = 52L, album = "Rift", discNumber = 1, trackNumber = 2, title = "B"),
        )
        val sorted = repo.sorted(songs, SortMode.ALBUM)
        assertEquals(listOf("A", "B", "C"), sorted.map { it.title })
    }

    // =========================================================================
    // Filter inclusion of newly-populated rows (strict improvement)
    // =========================================================================

    /**
     * TA1: applyFilter with a sampleRate facet includes an Annalist-populated row with
     *   sampleRate non-null, whereas the same row with sampleRate=null (the pre-Gilded-
     *   Census incapable state) was excluded.
     * TA2: A user filtering on "96 kHz" now sees their niche-format DSF tracks.
     * TA3: [MusicRepository.applyFilter] honors-or-refuses on null fields.
     *   A non-null Annalist-filled sampleRate is evidence extracted from the file.
     *   Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `filter on sampleRate includes Annalist-populated rows previously excluded as null`() {
        val enrichedRow = entityOf(id = 60L, sampleRate = 96_000)
        val preCensusRow = enrichedRow.copy(sampleRate = null)

        val filterState = FilterState(sampleRates = setOf(96_000))

        val withAnnalist = repo.applyFilter(listOf(enrichedRow), filterState)
        val withoutAnnalist = repo.applyFilter(listOf(preCensusRow), filterState)

        assertTrue("Annalist-populated sampleRate row must appear in filter results", withAnnalist.isNotEmpty())
        assertTrue("Pre-Census null-sampleRate row must be excluded by filter", withoutAnnalist.isEmpty())
    }

    /**
     * TA1: applyFilter with a mimeType facet includes an Annalist-sourced row with a
     *   populated mimeType; a row with null mimeType (pre-Census incapable state) is excluded.
     * TA2: Users filtering on "audio/dsf" find their DSF tracks after Annalist enrichment.
     * TA3: mimeType.isNullOrBlank() honor-or-refuse clause is unchanged; strict improvement
     *   comes from the Annalist populating the field. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `filter on mimeType includes Annalist-populated rows previously excluded as null`() {
        val enrichedRow = entityOf(id = 70L, mimeType = "audio/dsf", sampleRate = 2_822_400)
        val preCensusRow = enrichedRow.copy(mimeType = null)

        // Triune Witness I18: FilterState.formats carries canonical "audio/dsd" key for DSD variants.
        val filterState = FilterState(formats = setOf("audio/dsd"))

        val withAnnalist = repo.applyFilter(listOf(enrichedRow), filterState)
        val withoutAnnalist = repo.applyFilter(listOf(preCensusRow), filterState)

        assertTrue("Annalist-populated mimeType row must appear in format filter results", withAnnalist.isNotEmpty())
        assertTrue("Pre-Census null-mimeType row must be excluded by format filter", withoutAnnalist.isEmpty())
    }

    /**
     * TA1: applyFilter with a decade facet includes an Annalist-sourced row with releaseYear
     *   populated; a null-year row is excluded.
     * TA2: Users filtering by decade now see niche-format tracks whose release year the
     *   Annalist extracted from embedded tags.
     * TA3: Honor-or-refuse on null releaseYear is unchanged; improvement comes from
     *   Annalist population. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `filter on decade includes Annalist-populated releaseYear rows previously excluded as null`() {
        val enrichedRow = entityOf(id = 80L, releaseYear = 2019)
        val preCensusRow = enrichedRow.copy(releaseYear = null)

        val filterState = FilterState(decades = setOf(2010))

        val withAnnalist = repo.applyFilter(listOf(enrichedRow), filterState)
        val withoutAnnalist = repo.applyFilter(listOf(preCensusRow), filterState)

        assertTrue("Annalist-populated releaseYear row must appear in decade filter results", withAnnalist.isNotEmpty())
        assertTrue("Pre-Census null-releaseYear row must be excluded by decade filter", withoutAnnalist.isEmpty())
    }

    /**
     * TA1: applyFilter with a bitDepth facet includes an Annalist-sourced row with bitDepth
     *   populated; a null-bitDepth row (pre-Census incapable state) is excluded.
     * TA2: Users filtering on "24-bit" see niche tracks where the Annalist extracted bit
     *   depth from the container.
     * TA3: Honor-or-refuse on null bitDepth is unchanged.
     *   Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `filter on bitDepth includes Annalist-populated rows previously excluded as null`() {
        val enrichedRow = entityOf(id = 90L, bitDepth = 24)
        val preCensusRow = enrichedRow.copy(bitDepth = null)

        val filterState = FilterState(bitDepths = setOf(24))

        val withAnnalist = repo.applyFilter(listOf(enrichedRow), filterState)
        val withoutAnnalist = repo.applyFilter(listOf(preCensusRow), filterState)

        assertTrue("Annalist-populated bitDepth row must appear in bitDepth filter results", withAnnalist.isNotEmpty())
        assertTrue("Pre-Census null-bitDepth row must be excluded by bitDepth filter", withoutAnnalist.isEmpty())
    }

    /**
     * TA1: An empty FilterState returns the full song list unchanged for both MS-sourced
     *   and Annalist-sourced rows (identity path).
     * TA2: A user with no filter chips active sees all library tracks regardless of source.
     * TA3: applyFilter short-circuits to the input list when FilterState.isEmpty() is true.
     *   Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `empty filter returns all songs regardless of source path`() {
        val songs = listOf(entityOf(id = 100L), entityOf(id = 101L))
        val result = repo.applyFilter(songs, FilterState())
        assertEquals("Empty filter must return all songs unchanged", songs, result)
    }

    /**
     * TA1: A mixed-source library filtered by sampleRate returns exactly the rows that
     *   have the matching sampleRate, irrespective of the source path that populated it.
     * TA2: Filter chip results are consistent across a library where some tracks were
     *   enriched by the Annalist and others came directly from capable MediaStore rows.
     * TA3: Filter logic is a pure function of Song domain-model fields; sourceType is
     *   absent from the Song model. Cites [Doctrine/charter.md §I.1].
     */
    @Test
    fun `filter on mixed-source library returns only matching rows regardless of source path`() {
        val songs = listOf(
            entityOf(id = 110L, sampleRate = 44_100),
            entityOf(id = 111L, sampleRate = 96_000),
            entityOf(id = 112L, sampleRate = 96_000),
            entityOf(id = 113L, sampleRate = 44_100),
            entityOf(id = 114L, sampleRate = 192_000),
        )
        val filterState = FilterState(sampleRates = setOf(96_000))
        val result = repo.applyFilter(songs, filterState)
        assertEquals(2, result.size)
        assertTrue(result.all { it.sampleRate == 96_000 })
    }

    // -------------------------------------------------------------------------
    // Stub DAO — minimal no-op implementation; MusicRepository.sorted /
    // applyFilter never call into the DAO, so all methods return safe defaults.
    // Current SongDao interface (Granted Tree Gate 2).
    // -------------------------------------------------------------------------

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
        override suspend fun deleteScanDirCacheByTreePrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) = Unit
        override suspend fun deleteByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteByTreeAndPrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) = Unit
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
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
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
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
