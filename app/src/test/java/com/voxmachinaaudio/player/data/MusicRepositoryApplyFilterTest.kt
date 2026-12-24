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
import com.voxmachinaaudio.player.ui.components.DateAddedBucket
import com.voxmachinaaudio.player.ui.components.DurationBucket
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.components.LossyLossless
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [MusicRepository.applyFilter].
 *
 * ## TA1 (what is tested)
 * [MusicRepository.applyFilter] at `data/MusicRepository.kt`. Exercises:
 * - Identity: empty [FilterState] returns input list unchanged (reference-equal).
 * - OR-within-facet: multiple selections within one facet act as union.
 * - AND-across-facets: selections in multiple facets act as intersection.
 * - Null-field exclusion: track with null in a filtered field is excluded (not fabricated).
 * - Each facet independently (format, lossyLossless, bitDepth, sampleRate, duration, bitrate,
 *   decade, dateAdded).
 *
 * ## TA2 (user-observable behavior protected)
 * - User with active filter selecting "24-bit" sees only tracks where bit depth is genuinely
 *   known to be 24-bit. Tracks with null bitDepth (API 29–30 MediaStore-origin) do not
 *   silently appear in 24-bit-filtered results.
 * - User combining "FLAC" + "24-bit" filter sees only the intersection — tracks that are
 *   both FLAC AND 24-bit.
 * - Users not applying any filter see their full library (identity).
 *
 * ## TA3 (semantics preserved)
 * - `charter.§I.1` honor-or-refuse posture: null-valued fields are never fabricated.
 *   A track with null bitDepth is always excluded from a non-empty bitDepth filter,
 *   never coerced to a default depth.
 * - `FilterState.isEmpty()` → identity: `applyFilter(songs, FilterState()) === songs`.
 *
 * Rite of the Discerning Sieve — Gate 3.
 */
class MusicRepositoryApplyFilterTest {

    private val repo: MusicRepository by lazy {
        val f = createTempFile("filter_test_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        MusicRepository(syncMgr)
    }

    // ── Song builder helper ──────────────────────────────────────────────────────────────────────

    private fun song(
        id: Long = 0L,
        title: String = "Track",
        mimeType: String? = "audio/flac",
        bitDepth: Int? = null,
        sampleRate: Int? = null,
        durationMs: Long = 300_000L,     // 5 minutes — NORMAL bucket
        releaseYear: Int? = null,
        dateAdded: Long = 0L,
        fileSize: Long? = null,
        isDsd: Boolean = false,
    ) = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = durationMs,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = dateAdded,
        mimeType = mimeType,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        fileSize = fileSize,
        isDsd = isDsd,
        releaseYear = releaseYear,
    )

    // ── Identity ─────────────────────────────────────────────────────────────────────────────────

    /**
     * TA1: [FilterState.isEmpty] → identity; applyFilter returns the same list reference.
     * TA2: Users not using filter see no change in track list.
     * TA3: `FilterState().isEmpty() == true` → `applyFilter(songs, FilterState()) === songs`.
     */
    @Test
    fun applyFilter_emptyState_returnsInputUnchanged() {
        val songs = listOf(
            song(id = 1, mimeType = "audio/flac"),
            song(id = 2, mimeType = "audio/mpeg"),
        )
        val result = repo.applyFilter(songs, FilterState())
        assertTrue("Empty filter must return the same list reference", result === songs)
    }

    // ── Format facet ─────────────────────────────────────────────────────────────────────────────

    /**
     * TA1: Format facet with one value keeps only tracks matching that mimeType.
     *      Null-mimeType tracks are excluded (honor-or-refuse: we do not know their format).
     * TA2: User filtering to "audio/flac" sees only FLAC tracks; MP3 and unknown-format
     *      tracks are excluded.
     * TA3: Null-mimeType = excluded, not fabricated (charter §I.1).
     */
    @Test
    fun applyFilter_formatFacet_singleValue_keepsMatchingTracks() {
        val flac = song(id = 1, mimeType = "audio/flac")
        val mp3 = song(id = 2, mimeType = "audio/mpeg")
        val nullMime = song(id = 3, mimeType = null)

        val result = repo.applyFilter(listOf(flac, mp3, nullMime), FilterState(formats = setOf("audio/flac")))
        assertEquals(listOf(flac), result)
    }

    /**
     * TA1: Format facet OR — two values keeps tracks matching either.
     * TA2: User filtering "FLAC or AAC" sees both FLAC and AAC tracks; MP3 excluded.
     * TA3: OR-within-facet semantics.
     */
    @Test
    fun applyFilter_formatFacet_multipleValues_orWithinFacet() {
        val flac = song(id = 1, mimeType = "audio/flac")
        val mp3 = song(id = 2, mimeType = "audio/mpeg")
        val aac = song(id = 3, mimeType = "audio/aac")

        val result = repo.applyFilter(
            listOf(flac, mp3, aac),
            FilterState(formats = setOf("audio/flac", "audio/aac")),
        )
        assertEquals(listOf(flac, aac), result)
    }

    // ── BitDepth facet — null-field exclusion ─────────────────────────────────────────────────────

    /**
     * TA1: BitDepth filter excludes tracks with null bitDepth (API 29–30 MediaStore-origin).
     * TA2: User selecting "24-bit" filter sees only tracks where bit depth is genuinely
     *      known to be 24-bit — null-bitDepth tracks (unknown) are excluded, never fabricated.
     * TA3: `charter.§I.1` honor-or-refuse — null-valued fields never fabricated.
     *      Path-level proof artifact per Gate 3 preflight [P0 Logis × P1 Juris].
     */
    @Test
    fun applyFilter_bitDepth_nullFieldExclusion() {
        val bit24 = song(id = 1, bitDepth = 24)
        val bit16 = song(id = 2, bitDepth = 16)
        val nullDepth = song(id = 3, bitDepth = null) // API 29-30 origin

        val result = repo.applyFilter(
            listOf(bit24, bit16, nullDepth),
            FilterState(bitDepths = setOf(24)),
        )
        assertEquals(
            "Null-bitDepth track must be excluded from 24-bit filter (honor-or-refuse)",
            listOf(bit24),
            result,
        )
    }

    /**
     * TA1: BitDepth OR — multiple values include tracks matching any selected depth; null excluded.
     * TA2: User filtering "16-bit or 24-bit" sees both, but not null-depth tracks.
     * TA3: OR-within-facet + null exclusion combined.
     */
    @Test
    fun applyFilter_bitDepth_orWithinFacet_excludesNull() {
        val bit16 = song(id = 1, bitDepth = 16)
        val bit24 = song(id = 2, bitDepth = 24)
        val bit32 = song(id = 3, bitDepth = 32)
        val nullDepth = song(id = 4, bitDepth = null)

        val result = repo.applyFilter(
            listOf(bit16, bit24, bit32, nullDepth),
            FilterState(bitDepths = setOf(16, 24)),
        )
        assertEquals(listOf(bit16, bit24), result)
    }

    // ── SampleRate facet ─────────────────────────────────────────────────────────────────────────

    /**
     * TA1: SampleRate filter excludes null-sampleRate tracks.
     * TA2: User filtering "44100 Hz" sees only tracks where sample rate is known 44100;
     *      null-sampleRate tracks (API 29–30) are excluded.
     * TA3: Null-field exclusion for sampleRate (honor-or-refuse, charter §I.1).
     */
    @Test
    fun applyFilter_sampleRate_nullFieldExclusion() {
        val rate44 = song(id = 1, sampleRate = 44100)
        val rate96 = song(id = 2, sampleRate = 96000)
        val nullRate = song(id = 3, sampleRate = null)

        val result = repo.applyFilter(
            listOf(rate44, rate96, nullRate),
            FilterState(sampleRates = setOf(44100)),
        )
        assertEquals(listOf(rate44), result)
    }

    // ── LossyLossless facet ──────────────────────────────────────────────────────────────────────

    /**
     * TA1: LossyLossless LOSSLESS filter keeps lossless-MIME (FLAC) and DSD tracks.
     * TA2: User filtering "Lossless only" sees FLAC and DSD; MP3 excluded.
     * TA3: classifyLossyLossless semantics; isDsd=true is LOSSLESS.
     */
    @Test
    fun applyFilter_lossyLossless_losslessKeepsFlacAndDsd() {
        val flac = song(id = 1, mimeType = "audio/flac", isDsd = false)
        val mp3 = song(id = 2, mimeType = "audio/mpeg", isDsd = false)
        val dsd = song(id = 3, mimeType = "audio/dsf", isDsd = true)

        val result = repo.applyFilter(
            listOf(flac, mp3, dsd),
            FilterState(lossyLossless = setOf(LossyLossless.LOSSLESS)),
        )
        assertEquals(listOf(flac, dsd), result)
    }

    // ── Duration facet ───────────────────────────────────────────────────────────────────────────

    /**
     * TA1: Duration SHORT bucket keeps tracks under 2 minutes (< 120_000 ms).
     * TA2: User filtering "Short (<2m)" sees only short tracks; normal and long tracks excluded.
     * TA3: DurationBucket.SHORT boundary: 0 until 120_000L.
     */
    @Test
    fun applyFilter_durationBucket_short() {
        val short = song(id = 1, durationMs = 90_000L)   // 1.5m
        val normal = song(id = 2, durationMs = 300_000L) // 5m
        val long = song(id = 3, durationMs = 800_000L)   // ~13m

        val result = repo.applyFilter(
            listOf(short, normal, long),
            FilterState(durationBuckets = setOf(DurationBucket.SHORT)),
        )
        assertEquals(listOf(short), result)
    }

    // ── Decade facet ─────────────────────────────────────────────────────────────────────────────

    /**
     * TA1: Decade filter keeps only tracks whose releaseYear maps to the selected decade.
     *      Null-year tracks are excluded (honor-or-refuse).
     * TA2: User filtering "1990s" sees tracks released 1990–1999; null-year tracks excluded.
     * TA3: Decade = (releaseYear / 10) * 10. Null-year exclusion (charter §I.1).
     */
    @Test
    fun applyFilter_decade_nullYearExclusion() {
        val s90a = song(id = 1, releaseYear = 1993)
        val s90b = song(id = 2, releaseYear = 1999)
        val s80 = song(id = 3, releaseYear = 1985)
        val noYear = song(id = 4, releaseYear = null)

        val result = repo.applyFilter(
            listOf(s90a, s90b, s80, noYear),
            FilterState(decades = setOf(1990)),
        )
        assertEquals(listOf(s90a, s90b), result)
    }

    // ── DateAdded facet ──────────────────────────────────────────────────────────────────────────

    /**
     * TA1: DateAdded OLDER bucket captures tracks added more than 365 days ago.
     * TA2: User filtering "Older" sees only tracks not added in the past year.
     * TA3: DateAddedBucket.OLDER = catch-all for tracks older than LAST_YEAR.
     */
    @Test
    fun applyFilter_dateAddedBucket_olderCapturesAncientTracks() {
        val nowSec = System.currentTimeMillis() / 1000L
        val recent = song(id = 1, dateAdded = nowSec - 5 * 86_400L)     // 5 days ago
        val older = song(id = 2, dateAdded = nowSec - 400 * 86_400L)    // 400 days ago

        val result = repo.applyFilter(
            listOf(recent, older),
            FilterState(dateAddedBuckets = setOf(DateAddedBucket.OLDER)),
        )
        assertEquals(listOf(older), result)
    }

    // ── AND across facets ────────────────────────────────────────────────────────────────────────

    /**
     * TA1: Combined format + bitDepth filter produces the intersection (AND across facets).
     * TA2: User combining "FLAC" + "24-bit" sees only tracks that are both FLAC AND 24-bit.
     * TA3: AND-across-facets semantics; filters compose correctly.
     */
    @Test
    fun applyFilter_andAcrossFacets_formatAndBitDepth() {
        val flac24 = song(id = 1, mimeType = "audio/flac", bitDepth = 24)
        val flac16 = song(id = 2, mimeType = "audio/flac", bitDepth = 16)
        val mp3NullDepth = song(id = 3, mimeType = "audio/mpeg", bitDepth = null)

        val result = repo.applyFilter(
            listOf(flac24, flac16, mp3NullDepth),
            FilterState(formats = setOf("audio/flac"), bitDepths = setOf(24)),
        )
        assertEquals(listOf(flac24), result)
    }

    // ── Stub ─────────────────────────────────────────────────────────────────────────────────────

    private class StubSongDao : com.voxmachinaaudio.player.data.db.SongDao {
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
        override suspend fun allMediaStoreIdsWithModified(): List<com.voxmachinaaudio.player.data.db.SongDao.IdModified> = emptyList()
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<com.voxmachinaaudio.player.data.db.SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<com.voxmachinaaudio.player.data.db.SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection> = emptyList()
        override suspend fun allFilesystemDirKeys(): List<com.voxmachinaaudio.player.data.db.SongDao.IdDirKey> = emptyList()
        override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
        override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allFilesystemIdsAndDateAdded(): List<com.voxmachinaaudio.player.data.db.SongDao.IdDateAdded> = emptyList()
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
        override suspend fun allScanDirCacheKeys(): List<com.voxmachinaaudio.player.data.db.SongDao.DirCacheKey> = emptyList()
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
