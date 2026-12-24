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
 * Rite of the Cased Cohort (2026-05-26) — unit tests for the case-blind Library
 * artist cohort + most-frequent-casing display selector.
 *
 * Fixtures TA1-TA4 + TA3b per `memory/proposed/campaign_rite_of_the_cased_cohort.md` §3.6:
 *
 *  - TA1: `["Madonna" × 2, "madonna" × 1, "MADONNA" × 1]` collapses to ONE ArtistSummary;
 *         `name == "Madonna"` (most-frequent casing within cohort); `trackCount == 4`.
 *  - TA2: `[" Radiohead", "Radiohead"]` collapses to ONE ArtistSummary; `name == "Radiohead"`
 *         (single bucket after trim — no tie-break case exercised).
 *  - TA3:  `majorityArtist` over `["Madonna" × 2, "madonna" × 3]` returns `"madonna"`
 *          (lowercase variant wins both cohort election and most-frequent within cohort).
 *  - TA3b: `majorityArtist` over `["Madonna" × 3, "madonna" × 2]` returns `"Madonna"`
 *          (uppercase variant wins most-frequent within the winning lowercase cohort).
 *  - TA4: `albumCount` no-inflation under case-variant collapse — cohort
 *         `["Madonna" album="Greatest Hits", "madonna" album="GREATEST HITS"]` with shared
 *         `albumId` produces `albumCount == 1` under the new `distinctBy { it.albumId }.size`
 *         reducer. This exposes the Errant P0 — without §3.1 line 479 change, this fails.
 *
 * `majorityArtist` is private; TA3/TA3b drive it through `albums()` where
 * `AlbumSummary.artistName = tracks.majorityArtist()`.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]] — pure JVM, no Room, no
 * coroutines, no Android. Reuses the StubSongDao/makeRepo pattern from MusicRepositoryTest.
 */
class CasedCohortTest {

    private fun song(
        id: Long,
        artist: String,
        album: String = "Album",
        albumId: Long = 100L,
    ): Song = Song(
        id = id,
        title = "Track $id",
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = 0L,
        fileSize = 0L,
    )

    private fun makeRepo(): MusicRepository {
        val f = createTempFile("cased_cohort_test", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        return MusicRepository(syncManager = syncMgr, logicalSongDao = null)
    }

    // ── TA1: case-variant collapse + most-frequent casing display ─────────────

    @Test
    fun `TA1 case-variant cohort collapses to one ArtistSummary with most-frequent casing`() {
        val repo = makeRepo()
        // "Madonna" × 2, "madonna" × 1, "MADONNA" × 1 — same albumId so albumCount is also 1.
        val songs = listOf(
            song(id = 1, artist = "Madonna"),
            song(id = 2, artist = "Madonna"),
            song(id = 3, artist = "madonna"),
            song(id = 4, artist = "MADONNA"),
        )
        val artists = repo.artists(songs)
        assertEquals("Case-variant cohort must collapse to ONE ArtistSummary", 1, artists.size)
        val summary = artists.single()
        assertEquals("Display name must be most-frequent exact casing", "Madonna", summary.name)
        assertEquals("Track count must sum across all case-variants", 4, summary.trackCount)
    }

    // ── TA2: whitespace-asymmetric cohort collapses on trim ────────────────────

    @Test
    fun `TA2 whitespace-asymmetric cohort collapses to one ArtistSummary`() {
        val repo = makeRepo()
        val songs = listOf(
            song(id = 1, artist = " Radiohead"),
            song(id = 2, artist = "Radiohead"),
        )
        val artists = repo.artists(songs)
        assertEquals(1, artists.size)
        // After trim, both inputs are the same exact string "Radiohead" — single bucket
        // of count 2, no tie-break case exercised. Display name is "Radiohead".
        assertEquals("Radiohead", artists.single().name)
        assertEquals(2, artists.single().trackCount)
    }

    // ── TA3: majorityArtist election, lowercase variant wins ──────────────────

    @Test
    fun `TA3 majorityArtist returns lowercase variant when it has majority count`() {
        val repo = makeRepo()
        // ["Madonna" × 2, "madonna" × 3] all on the same album (albumId shared)
        // → albums() yields one AlbumSummary whose artistName = majorityArtist().
        val songs = listOf(
            song(id = 1, artist = "Madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 2, artist = "Madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 3, artist = "madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 4, artist = "madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 5, artist = "madonna", album = "Greatest Hits", albumId = 500L),
        )
        val albums = repo.albums(songs)
        assertEquals(1, albums.size)
        // Cohort election keys on lowercase — single bucket "madonna" wins by being the
        // only bucket. Most-frequent casing within the cohort is "madonna" (3 vs 2).
        assertEquals("madonna", albums.single().artistName)
    }

    // ── TA3b: majorityArtist election, uppercase variant wins within cohort ───

    @Test
    fun `TA3b majorityArtist returns uppercase variant when it has majority within cohort`() {
        val repo = makeRepo()
        // ["Madonna" × 3, "madonna" × 2] — single lowercase cohort wins; within it,
        // "Madonna" is the most-frequent exact casing.
        val songs = listOf(
            song(id = 1, artist = "Madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 2, artist = "Madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 3, artist = "Madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 4, artist = "madonna", album = "Greatest Hits", albumId = 500L),
            song(id = 5, artist = "madonna", album = "Greatest Hits", albumId = 500L),
        )
        val albums = repo.albums(songs)
        assertEquals(1, albums.size)
        assertEquals("Madonna", albums.single().artistName)
    }

    // ── TA4: albumCount uses distinctBy { albumId }, no inflation under case ──

    @Test
    fun `TA4 albumCount uses albumId distinct - no inflation under case-variant album tags`() {
        val repo = makeRepo()
        // Two case-variant artist rows tagged with case-variant album NAMES but the
        // SAME albumId — the new `distinctBy { it.albumId }.size` reducer must collapse
        // to 1, NOT 2 (which the pre-rite `map { it.album }.distinct().size` would yield).
        val songs = listOf(
            song(id = 1, artist = "Madonna", album = "Greatest Hits", albumId = 777L),
            song(id = 2, artist = "madonna", album = "GREATEST HITS", albumId = 777L),
        )
        val artists = repo.artists(songs)
        assertEquals(1, artists.size)
        assertEquals(
            "albumCount must reflect distinct albumId (1), not distinct raw album name (2)",
            1,
            artists.single().albumCount,
        )
    }

    // ── G1-U2: shared foldedExemplar extraction — one-card regression ─────────
    // Rite of the Single Tongue. artists()/albumArtists()/majorityArtist() now route
    // through the shared `foldedExemplar` helper (fold-key groupBy + mostFrequentCasing
    // + two-stage fallback, extracted verbatim). These tests prove the extraction
    // produced ZERO behavior change: case/whitespace-variant cohorts still collapse to
    // exactly ONE card across all three call sites.

    @Test
    fun `G1-U2 artists() case-variant cohort still collapses to exactly one card`() {
        val repo = makeRepo()
        val songs = listOf(
            song(id = 1, artist = "Radiohead"),
            song(id = 2, artist = "radiohead"),
            song(id = 3, artist = " RADIOHEAD "),
        )
        val artists = repo.artists(songs)
        assertEquals("Case/whitespace-variant cohort must still collapse to ONE card", 1, artists.size)
        assertEquals(3, artists.single().trackCount)
    }

    @Test
    fun `G1-U2 albumArtists() case-variant cohort still collapses to exactly one card`() {
        val repo = makeRepo()
        val songs = listOf(
            song(id = 1, artist = "irrelevant").copy(albumArtist = "Pink Floyd"),
            song(id = 2, artist = "irrelevant").copy(albumArtist = "pink floyd"),
            song(id = 3, artist = "irrelevant").copy(albumArtist = "PINK FLOYD"),
        )
        val albumArtists = repo.albumArtists(songs)
        assertEquals(
            "Case-variant albumArtist cohort must still collapse to ONE card",
            1,
            albumArtists.size,
        )
        assertEquals(3, albumArtists.single().trackCount)
    }

    @Test
    fun `G1-U2 albums() majorityArtist election through the shared helper still elects most-frequent casing`() {
        val repo = makeRepo()
        // Mirrors TA3b — same albumId, "Madonna" x3 vs "madonna" x2; most-frequent casing
        // within the winning (single, case-folded) cohort must still be "Madonna".
        val songs = listOf(
            song(id = 1, artist = "Madonna", album = "Greatest Hits", albumId = 900L),
            song(id = 2, artist = "Madonna", album = "Greatest Hits", albumId = 900L),
            song(id = 3, artist = "Madonna", album = "Greatest Hits", albumId = 900L),
            song(id = 4, artist = "madonna", album = "Greatest Hits", albumId = 900L),
            song(id = 5, artist = "madonna", album = "Greatest Hits", albumId = 900L),
        )
        val albums = repo.albums(songs)
        assertEquals(1, albums.size)
        assertEquals("Madonna", albums.single().artistName)
    }

    // ── Unaccented Tongue: diacritic-variant artist cohort collapse ───────────
    // Rite of the Unaccented Tongue (2026-07-11) — the case-fold above widened by one rule
    // (NFD-strip of combining diacritics via the shared foldForIdentity). Same aggregation
    // path; `"Tiësto"`/`"Tiesto"` now collapse exactly as `"Madonna"`/`"madonna"` do.

    @Test
    fun `UT diacritic-variant artist cohort collapses to one card with accent-preserved exemplar`() {
        val repo = makeRepo()
        // "Tiësto" × 2, "Tiesto" × 1 — the field-report scenario. One row; display keeps the
        // majority accented form (identity folds, display does NOT).
        val songs = listOf(
            song(id = 1, artist = "Tiësto"),
            song(id = 2, artist = "Tiësto"),
            song(id = 3, artist = "Tiesto"),
        )
        val artists = repo.artists(songs)
        assertEquals("Diacritic-variant cohort must collapse to ONE ArtistSummary", 1, artists.size)
        assertEquals("Display exemplar must keep the majority accented form", "Tiësto", artists.single().name)
        assertEquals(3, artists.single().trackCount)
    }

    @Test
    fun `UT albumsByArtist pulls diacritic-variant tracks through matchesArtist - no undercount`() {
        val repo = makeRepo()
        // Same album, mixed artist tags. Querying by EITHER form must return the album with
        // BOTH tracks — the Juris P0 the Gate 1 comparator widening exists to close. Pre-rite
        // (matchesArtist case-only), querying "Tiësto" matched only track 1 → trackCount 1.
        val songs = listOf(
            song(id = 1, artist = "Tiësto", album = "Club Life", albumId = 500L),
            song(id = 2, artist = "Tiesto", album = "Club Life", albumId = 500L),
        )
        val byAccented = repo.albumsByArtist(songs, "Tiësto")
        val byPlain = repo.albumsByArtist(songs, "Tiesto")
        assertEquals(1, byAccented.size)
        assertEquals(1, byPlain.size)
        assertEquals("Query by accented form must include BOTH tracks", 2, byAccented.single().trackCount)
        assertEquals("Query by plain form must include BOTH tracks", 2, byPlain.single().trackCount)
    }

    // ── Unaccented Tongue Gate 3: album-shelf grouping-key fold ───────────────
    // Rite of the Unaccented Tongue — Gate 3 (Regent field report 2026-07-12). `albums()`
    // now folds the album-name half of its groupBy key the same way `artists()` folds
    // artist — closing the G1/U2-deferred judgment call once a field defect surfaced:
    // same album ripped twice, one shared albumId, raw title differs by a diacritic.

    @Test
    fun `UT same albumId with diacritic-variant album titles collapses to ONE AlbumSummary`() {
        val repo = makeRepo()
        // "Club Life (Tiësto)" × 2, "Club Life (Tiesto)" × 1 — same albumId. Majority raw
        // form is the accented one, so that's the deterministic display exemplar.
        val songs = listOf(
            song(id = 1, artist = "Tiësto", album = "Club Life (Tiësto)", albumId = 600L),
            song(id = 2, artist = "Tiësto", album = "Club Life (Tiësto)", albumId = 600L),
            song(id = 3, artist = "Tiësto", album = "Club Life (Tiesto)", albumId = 600L),
        )
        val albums = repo.albums(songs)
        assertEquals("Diacritic-variant same-albumId cohort must collapse to ONE tile", 1, albums.size)
        val summary = albums.single()
        assertEquals(3, summary.trackCount)
        assertEquals(
            "Display name must be the majority RAW title, never the folded key",
            "Club Life (Tiësto)",
            summary.albumName,
        )
    }

    @Test
    fun `UT different albumIds stay separate tiles even when folded album names match`() {
        val repo = makeRepo()
        // "Drivé" and "Drive" fold to the same key, but the albumIds are genuinely
        // different (different pressings/releases) — the albumId half of the compound
        // key must still keep these as two tiles.
        val songs = listOf(
            song(id = 1, artist = "Artist A", album = "Drivé", albumId = 601L),
            song(id = 2, artist = "Artist B", album = "Drive", albumId = 602L),
        )
        val albums = repo.albums(songs)
        assertEquals(
            "Distinct albumIds must NOT merge just because folded album names match",
            2,
            albums.size,
        )
    }

    @Test
    fun `UT case-variant album titles on one albumId also collapse`() {
        val repo = makeRepo()
        // The Cased Cohort §3-deferred case — case-only variant, same fold path as the
        // diacritic case above.
        val songs = listOf(
            song(id = 1, artist = "Artist", album = "Greatest Hits", albumId = 603L),
            song(id = 2, artist = "Artist", album = "GREATEST HITS", albumId = 603L),
        )
        val albums = repo.albums(songs)
        assertEquals("Case-variant same-albumId cohort must collapse to ONE tile", 1, albums.size)
        assertEquals(2, albums.single().trackCount)
    }

    // ── Minimal SongDao stub (mirrors MusicRepositoryTest.StubSongDao) ───────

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
        override suspend fun countLowBandReady(): Int = 0
        override suspend fun tempoUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countTempoUnmeasured(): Int = 0
        override suspend fun countStaleTruePeak(cutoffMs: Long): Int = 0
        override suspend fun countStaleDsdDecimator(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): Int = 0
        override suspend fun loudnessAnchorScanRows(): List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow> = emptyList()
        // Rite of the Album Charta — Gate A.
        override suspend fun albumChartaProvenance(albumId: Long): List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow> = emptyList()
    }
}
