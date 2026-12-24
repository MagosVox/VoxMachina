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

package com.voxmachinaaudio.player.ui.screens

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.ArtistSummary
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.MusicRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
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
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Integration test for the Tracks-tab Artist sort chain introduced at Gate 2 of the
 * Rite of the Stripped Preface (2026-05-28).
 *
 * Exercises the full chain:
 *   [MusicRepository.sorted] (SortMode.ARTIST, strip=true/false)
 *     → [buildLibraryItems]
 *     → [buildLetterIndexMap]
 *
 * Fixture: ["The Beatles", "Radiohead", "4 Non Blondes"] — one article-prefixed artist,
 * one plain artist, one non-letter-initial artist.
 *
 * Invariants verified:
 *   I1 — Sort/Scrubber Coherence: comparator order and letter-index agree on bucket char
 *        per artist when strip=true. "The Beatles" sorted at B, scrubber 'B' points there.
 *   I2 — Display Preservation (section-header extension): section-header text reads
 *        "The Beatles" raw (groupKey UNWRAPPED per G2.5 doctrine).
 *   I3 / Non-letter bucket guard: "4 Non Blondes" files under '#' (not under '4').
 *   I4 — Default-Off counterexample: strip=false sorts "The Beatles" at T, scrubber 'T'.
 *
 * Rite of the Stripped Preface — Gate 2 (2026-05-28).
 */
class ArticleAwareSortCoherenceTest {

    // ── Fixture songs ────────────────────────────────────────────────────────────────────────

    private fun song(id: Long, artist: String, title: String = "Track"): Song = Song(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        bitDepth = null,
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
        fileSize = null,
    )

    private val theBeatles = song(id = 1L, artist = "The Beatles", title = "Come Together")
    private val radiohead   = song(id = 2L, artist = "Radiohead",   title = "Creep")
    private val fourNonBlondes = song(id = 3L, artist = "4 Non Blondes", title = "What's Up")

    private val fixtures = listOf(theBeatles, radiohead, fourNonBlondes)

    // ── MusicRepository construction (mirrors MusicRepositoryTest.makeRepo()) ───────────────

    private fun makeRepo(): MusicRepository {
        val f = createTempFile("article_sort_coherence_test", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        return MusicRepository(syncManager = syncMgr, logicalSongDao = null)
    }

    // ── Tests ────────────────────────────────────────────────────────────────────────────────

    /**
     * strip=true: "The Beatles" sorts at B (after "4 Non Blondes" at '#', before "Radiohead").
     * Letter-index 'B' points at the "The Beatles" section; '#' points at the "4 Non Blondes"
     * section. Section-header text reads raw "The Beatles" (I2 display preservation).
     * Non-letter bucket guard: "4 Non Blondes" files under '#', not '4'.
     */
    @Test
    fun `strip=true - The Beatles sorts at B and scrubber B points to correct index`() {
        val repo = makeRepo()

        // Full chain: sorted → buildLibraryItems → buildLetterIndexMap
        val sorted = repo.sorted(fixtures, SortMode.ARTIST, stripArticleOnArtistSort = true)
        val items = buildLibraryItems(sorted, SortMode.ARTIST)
        val letterIndex = buildLetterIndexMap(items, SortMode.ARTIST, stripArticleOnArtistSort = true)

        // (a) "The Beatles" sorts at B position:
        //     Expected order by stripped key: "4 Non Blondes" (#), "Beatles" (B), "Radiohead" (R)
        //     Songs are interleaved with Headers in items.
        val artistOrder = sorted.map { it.artist }
        val beatlesIdx  = artistOrder.indexOf("The Beatles")
        val radioheadIdx = artistOrder.indexOf("Radiohead")
        val fourIdx     = artistOrder.indexOf("4 Non Blondes")

        // "4 Non Blondes" (key "4 Non Blondes" — stripped key unchanged, non-article) comes first
        // (non-letter sorts before letter in standard Collator ordering — collator-dependent,
        //  but at SECONDARY strength "4 ..." sorts before "B...").
        // "The Beatles" (stripped key "Beatles") comes before "Radiohead".
        assert(beatlesIdx < radioheadIdx) {
            "Expected 'The Beatles' before 'Radiohead' in strip=true ARTIST sort; " +
                "order was: $artistOrder"
        }
        assert(fourIdx < beatlesIdx) {
            "Expected '4 Non Blondes' before 'The Beatles' in strip=true ARTIST sort; " +
                "order was: $artistOrder"
        }

        // (b) letterIndexMap['B'] points at the "The Beatles" section header or first track.
        val bIndex = letterIndex['B']
        assertNotNull("Expected 'B' bucket in letterIndex for The Beatles with strip=true", bIndex)
        // The item at bIndex must be either the The Beatles header or The Beatles track.
        val itemAtB = items[bIndex!!]
        val artistAtB = when (itemAtB) {
            is LibraryItem.Header -> itemAtB.text
            is LibraryItem.Track  -> itemAtB.song.artist
        }
        assertEquals(
            "letterIndex['B'] should point at 'The Beatles' section/track with strip=true",
            "The Beatles",
            artistAtB,
        )

        // (c) letterIndexMap['#'] files "4 Non Blondes" correctly — non-letter bucket guard.
        val hashIndex = letterIndex['#']
        assertNotNull("Expected '#' bucket in letterIndex for '4 Non Blondes' with strip=true", hashIndex)
        val itemAtHash = items[hashIndex!!]
        val artistAtHash = when (itemAtHash) {
            is LibraryItem.Header -> itemAtHash.text
            is LibraryItem.Track  -> itemAtHash.song.artist
        }
        assertEquals(
            "letterIndex['#'] should point at '4 Non Blondes' section/track",
            "4 Non Blondes",
            artistAtHash,
        )
        // (c-neg) Negative guard: '4' must NOT appear as a raw-digit bucket — the non-letter
        //   bucket guard must redirect '4' → '#'. Absence of '4' proves the guard held.
        assertEquals(
            "letterIndex['4'] must be absent — '4 Non Blondes' must file under '#', not '4'",
            null,
            letterIndex['4'],
        )

        // (d) Section-header text reads raw "The Beatles" (I2 — display preservation;
        //     groupKey UNWRAPPED per G2.5 doctrine).
        val beatlesHeader = items.filterIsInstance<LibraryItem.Header>()
            .firstOrNull { it.text == "The Beatles" }
        assertNotNull(
            "Expected a section Header with text 'The Beatles' (raw, not stripped) with strip=true",
            beatlesHeader,
        )
    }

    /**
     * Counterexample — strip=false: "The Beatles" sorts at T (not B).
     * Scrubber 'T' points at the "The Beatles" section; 'B' is absent.
     * Verifies I4 default-off contract on the full Tracks-tab chain.
     */
    @Test
    fun `strip=false counterexample - The Beatles sorts at T and scrubber T points to correct index`() {
        val repo = makeRepo()

        val sorted = repo.sorted(fixtures, SortMode.ARTIST, stripArticleOnArtistSort = false)
        val items = buildLibraryItems(sorted, SortMode.ARTIST)
        val letterIndex = buildLetterIndexMap(items, SortMode.ARTIST, stripArticleOnArtistSort = false)

        // "The Beatles" sorts under T — raw name used as comparator key.
        val artistOrder = sorted.map { it.artist }
        val beatlesIdx  = artistOrder.indexOf("The Beatles")
        val radioheadIdx = artistOrder.indexOf("Radiohead")

        // With strip=false, "The Beatles" sorts at T — after Radiohead (R < T lexicographically).
        assert(radioheadIdx < beatlesIdx) {
            "Expected 'Radiohead' before 'The Beatles' in strip=false ARTIST sort; " +
                "order was: $artistOrder"
        }

        // Scrubber 'T' must exist and point at "The Beatles".
        val tIndex = letterIndex['T']
        assertNotNull("Expected 'T' bucket for 'The Beatles' with strip=false", tIndex)
        val itemAtT = items[tIndex!!]
        val artistAtT = when (itemAtT) {
            is LibraryItem.Header -> itemAtT.text
            is LibraryItem.Track  -> itemAtT.song.artist
        }
        assertEquals(
            "letterIndex['T'] should point at 'The Beatles' section/track with strip=false",
            "The Beatles",
            artistAtT,
        )

        // Scrubber 'B' must be absent — no artist sorts at B without stripping.
        val bIndex = letterIndex['B']
        assertEquals(
            "letterIndex['B'] should be absent with strip=false (no artist sorts at B)",
            null,
            bIndex,
        )
    }

    /**
     * Identity-tier purity: [MusicRepository.artists] groupBy key is the raw (lowercased) artist
     * string — it NEVER strips articles during aggregation. "The Beatles" and "Beatles" are
     * therefore separate [ArtistSummary] cohorts under any [stripArticle] value.
     *
     * This encodes the load-bearing doctrinal claim from the Rite of the Stripped Preface formal
     * Magi traces: strip is a SORT/DISPLAY transform only — identity aggregation uses raw artist.
     *
     * Regression guard: if a future refactor moved [articleAwareSortKey] into the [groupBy] key
     * expression, these two artists would silently collapse into one cohort and this test would
     * catch it.
     */
    @Test
    fun `artists() - The Beatles and Beatles remain separate cohorts under any strip value`() {
        val repo = makeRepo()
        val theBeatlesSong  = song(id = 10L, artist = "The Beatles", title = "Come Together")
        val beatlesSong     = song(id = 11L, artist = "Beatles",     title = "Hey Jude")
        val input = listOf(theBeatlesSong, beatlesSong)

        for (strip in listOf(false, true)) {
            val summaries = repo.artists(input, stripArticle = strip)
            val names = summaries.map { it.name }
            assertEquals(
                "strip=$strip: expected 2 distinct ArtistSummary cohorts for 'The Beatles' vs 'Beatles'",
                2,
                summaries.size,
            )
            assert("The Beatles" in names) {
                "strip=$strip: 'The Beatles' cohort absent — got $names"
            }
            assert("Beatles" in names) {
                "strip=$strip: 'Beatles' cohort absent — got $names"
            }
        }
    }

    /**
     * Default-parameter equivalence: [MusicRepository.sorted] with two-arg call (mode only)
     * must produce identical ordering to the explicit three-arg call with
     * [stripArticleOnArtistSort]=false.
     *
     * This protects the rite's test-preservation strategy: existing callers that omit the third
     * parameter must remain byte-for-byte equivalent to strip=false behavior. A future default
     * value change (e.g., defaulting to true) would break this assertion.
     *
     * Verified on SortMode.ARTIST because that is the only mode where the parameter has
     * semantic effect — confirming equivalence on the sensitive axis is more meaningful than
     * confirming it on TITLE where both paths are identical by construction.
     */
    @Test
    fun `sorted() two-arg call equals explicit strip=false on ARTIST mode`() {
        val repo = makeRepo()
        val twoArg   = repo.sorted(fixtures, SortMode.ARTIST)
        val threeArg = repo.sorted(fixtures, SortMode.ARTIST, stripArticleOnArtistSort = false)
        assertEquals(
            "sorted(songs, ARTIST) must equal sorted(songs, ARTIST, false) — default-parameter equivalence",
            twoArg,
            threeArg,
        )
    }

    // ── Minimal SongDao stub (mirrors MusicRepositoryTest.StubSongDao) ───────────────────────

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
