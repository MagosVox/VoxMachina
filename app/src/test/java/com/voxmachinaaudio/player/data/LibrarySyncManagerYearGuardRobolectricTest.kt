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

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Real-cursor, real-row proof for the U3 YEAR-column call site
 * (`LibrarySyncManager.kt:6029`, `releaseYear = readNullablePositiveInt(it, yearCol).asValidYear()`).
 *
 * **Why this file exists (Rite of the Single Tongue — G1 remediation, Logis P0).** Every prior
 * `queryMediaStoreSongs` test ([LibrarySyncManagerBoundCensusTest], [LibrarySyncManagerForgivingQueryTest])
 * is pure-JVM and documents the SAME structural limitation: the row-iteration body calls
 * `ContentUris.withAppendedId(...).toString()` unconditionally, which NPEs under the plain
 * `android.jar` stub-jar (`ContentUris.withAppendedId` returns `null` when
 * `isReturnDefaultValues = true`). Every existing harness therefore forces `moveToNext() = false`
 * (zero rows) and defers row-content assertions to "instrumented tests" that do not exist in
 * this repository's unit-test tree.
 *
 * **This file closes that gap without instrumentation.** Robolectric ([RobolectricTestRunner])
 * shadows the real Android framework classes — `ContentUris.withAppendedId` resolves for real,
 * so a cursor that actually yields a row can run the FULL row-iteration body, including the
 * `releaseYear` assignment at line 6029. The seam used is the same `rawQueryMediaStoreSongs`
 * override every sibling LSM test already uses (Rite of the Forgiving Query) — no
 * `ShadowContentResolver` registration needed, matching this repo's existing subclass-override
 * convention over Robolectric's provider-shadowing API.
 *
 * A real [MatrixCursor] backs the fixture (not a hand-rolled `Cursor` stub) — its `moveToNext()`
 * is the genuine Android implementation, exercising the row loop exactly as production does.
 *
 * Rite of the Single Tongue — G1/U3 (post-Veritas P0 closure).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerYearGuardRobolectricTest {

    private lateinit var upgradeStoreFile: File

    @Before
    fun setUp() {
        upgradeStoreFile = File.createTempFile("year_guard_test_upgrade", ".preferences_pb")
        upgradeStoreFile.deleteOnExit()
    }

    @After
    fun tearDown() {
        upgradeStoreFile.delete()
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val ds = PreferenceDataStoreFactory.create(produceFile = { upgradeStoreFile })
        return LibraryUpgradeStateStore(ds)
    }

    /**
     * The full-projection column set `queryMediaStoreSongs` requests at API 33 (PROJECTION,
     * not BASE_PROJECTION — mirrors [LibrarySyncManagerForgivingQueryTest.EXTENDED_COLUMNS]).
     */
    private val columns: Array<String> = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.ALBUM,
        MediaStore.Audio.Media.ALBUM_ID,
        MediaStore.Audio.Media.DURATION,
        MediaStore.Audio.Media.DATA,
        MediaStore.Audio.Media.DATE_ADDED,
        MediaStore.Audio.Media.DATE_MODIFIED,
        MediaStore.Audio.Media.MIME_TYPE,
        MediaStore.Audio.Media.TRACK,
        MediaStore.Audio.Media.SIZE,
        MediaStore.Audio.Media.YEAR,
        MediaStore.Audio.Media.RELATIVE_PATH,
        MediaStore.Audio.Media.VOLUME_NAME,
        "bits_per_sample",
        "samplerate",
    )

    /** Build a one-row [MatrixCursor] with [year] in the YEAR column; all other columns filled minimally. */
    private fun oneRowCursor(id: Long, year: Int): Cursor {
        val cursor = MatrixCursor(columns)
        cursor.addRow(
            listOf(
                id,                       // _ID
                "Track Title",            // TITLE
                "Track Artist",           // ARTIST
                "Track Album",            // ALBUM
                1L,                       // ALBUM_ID (raw OS id — art-URI only, not identity)
                180_000L,                 // DURATION
                "/storage/emulated/0/Music/track.flac",  // DATA
                1_700_000_000L,           // DATE_ADDED
                1_700_000_000L,           // DATE_MODIFIED
                "audio/flac",             // MIME_TYPE
                1,                        // TRACK
                4_000_000L,               // SIZE
                year,                     // YEAR — the field under test
                "Music/",                 // RELATIVE_PATH
                "external_primary",       // VOLUME_NAME
                16,                       // bits_per_sample
                44100,                    // samplerate
            ),
        )
        return cursor
    }

    private fun makeContext(): Context = RuntimeEnvironment.getApplication()

    /** Harness overriding the genuine test seam — mirrors [LibrarySyncManagerBoundCensusTest]. */
    private inner class YearGuardHarness(
        private val cursorForCall: () -> Cursor,
    ) : LibrarySyncManager(
        ctx = makeContext(),
        songDao = NoOpSongDaoDelegate,
        upgradeStateStore = makeUpgradeStateStore(),
        sdkInt = 33,
    ) {
        override fun rawQueryMediaStoreSongs(
            projection: Array<String>,
            selection: String,
            selectionArgs: Array<String>?,
        ): Cursor = cursorForCall()
    }

    // =========================================================================
    // U3 — releaseYear guard proof (real cursor, real row, real ContentUris path)
    // =========================================================================

    @Test
    fun `in-range year 1998 survives the real cursor row into releaseYear`() = runBlocking {
        val harness = YearGuardHarness { oneRowCursor(id = 42L, year = 1998) }

        val result = harness.queryMediaStoreSongs(setOf(42L))

        assertEquals("exactly one row must survive the real row-iteration body", 1, result.size)
        assertEquals("in-range year must survive asValidYear at the :4231 call site", 1998, result[0].releaseYear)
    }

    @Test
    fun `out-of-range year 42 is nulled by asValidYear at the real cursor call site`() = runBlocking {
        val harness = YearGuardHarness { oneRowCursor(id = 43L, year = 42) }

        val result = harness.queryMediaStoreSongs(setOf(43L))

        assertEquals(1, result.size)
        assertNull(
            "a 2-digit out-of-range year must be nulled by asValidYear, not admitted as 42",
            result[0].releaseYear,
        )
    }

    @Test
    fun `out-of-range year 99999 is nulled by asValidYear at the real cursor call site`() = runBlocking {
        val harness = YearGuardHarness { oneRowCursor(id = 44L, year = 99999) }

        val result = harness.queryMediaStoreSongs(setOf(44L))

        assertEquals(1, result.size)
        assertNull(
            "a 5-digit out-of-range year must be nulled by asValidYear, not admitted as 99999",
            result[0].releaseYear,
        )
    }

    @Test
    fun `zero year is nulled — MediaStore absence sentinel, guarded before asValidYear ever sees it`() = runBlocking {
        val harness = YearGuardHarness { oneRowCursor(id = 45L, year = 0) }

        val result = harness.queryMediaStoreSongs(setOf(45L))

        assertEquals(1, result.size)
        assertNull(
            "0 is MediaStore's absence sentinel — readNullablePositiveInt nulls it before asValidYear runs",
            result[0].releaseYear,
        )
    }

    /**
     * Negative control (load-bearing proof this test is not vacuous): confirms the harness
     * actually reaches the row body at all. If a future regression reverts the seam so the
     * row loop is skipped again (e.g. `moveToNext()` returns false), this assertion — not
     * just the null-vs-value assertions above — fails, catching a silent "test still green
     * because no rows ever proved anything" regression.
     */
    @Test
    fun `harness reaches the real row body — sanity control`() = runBlocking {
        val harness = YearGuardHarness { oneRowCursor(id = 46L, year = 2005) }

        val result = harness.queryMediaStoreSongs(setOf(46L))

        assertEquals("sanity: the row body must actually run and produce one SongEntity", 1, result.size)
        assertEquals("Track Title", result[0].title)
        assertEquals(2005, result[0].releaseYear)
    }
}

/**
 * All-unimplemented [SongDao] delegate target — [LibrarySyncManagerYearGuardRobolectricTest]
 * only drives `queryMediaStoreSongs`, which never touches the DAO, so every member throws if
 * accidentally invoked (fail-loud rather than fail-silent on an unexpected call path).
 */
private object NoOpSongDaoDelegate : SongDao {
    override suspend fun hasSplitOverride(songId: Long) = unreachable()
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) = unreachable()
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = unreachable()
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) = unreachable()
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) = unreachable()
    override suspend fun deletePendingEnrichment(songId: Long) = unreachable()
    private fun unreachable(): Nothing =
        throw UnsupportedOperationException("SongDao not wired for LibrarySyncManagerYearGuardRobolectricTest")

    // Eagerly read at LibrarySyncManager construction time (the `songs` property init).
    // Every other member is genuinely unreachable by this harness (queryMediaStoreSongs
    // never touches the DAO) and fails loud if invoked.
    override fun allSongs() = kotlinx.coroutines.flow.emptyFlow<List<com.voxmachinaaudio.player.data.db.SongListRow>>()
    override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = unreachable()
    override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = unreachable()
    override fun allSongsForRediscovery() = unreachable()
    override suspend fun allIds() = unreachable()
    override suspend fun allMediaStoreIdsWithModified() = unreachable()
    override suspend fun allMediaStoreCanonicalLocationAndFileNames() = unreachable()
    override suspend fun allFilesystemCanonicalLocationAndFileNames() = unreachable()
    override suspend fun allFilesystemCanonicalProjection() = unreachable()
    override suspend fun allFilesystemIdsAndDateAdded() = unreachable()
    override suspend fun upsert(songs: List<com.voxmachinaaudio.player.data.db.SongEntity>) = unreachable()
    override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) = unreachable()
    override suspend fun deleteMediaStoreById(id: Long) = unreachable()
    override suspend fun deleteFilesystemByIds(ids: List<Long>) = unreachable()
    override suspend fun updateArt(id: Long, path: String?) = unreachable()
    override suspend fun nullifyAlbumArt(id: Long) = unreachable()
    override fun updateArtSync(id: Long, path: String?) = unreachable()
    override fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?) {}
    override fun updateArtBackSync(id: Long, path: String?) {}
    override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
    override suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? = null
    override fun nullifyAlbumArtSync(id: Long) = unreachable()
    override fun batchUpdateArt(updates: List<com.voxmachinaaudio.player.data.db.ArtUpdate>) = unreachable()
    override suspend fun allFilesystemDirKeys() = unreachable()
    override suspend fun probeUrisForHierarchicalRoot(
        treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int,
    ) = unreachable()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int) = unreachable()
    override suspend fun deleteAll() = unreachable()
    override suspend fun apicLocatorsByIds(ids: List<Long>) = unreachable()
    override suspend fun fallbackCandidates() = unreachable()
    override suspend fun zeroDateModifiedByIds(ids: List<Long>) = unreachable()
    override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic> = unreachable()
    override suspend fun unresolvedArtCount(): Int = unreachable()
    override suspend fun allIdsPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun identityRecomputeCandidatesPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun scanDirCachePage(afterAuthority: String, afterDocId: String, limit: Int) = unreachable()
    override suspend fun scanDirCacheKeysPage(afterAuthority: String, afterDocId: String, limit: Int) = unreachable()
    override suspend fun albumArtUriToAlbumIdPage(afterId: Long, limit: Int) = emptyList<Nothing>()
    override suspend fun allFilesystemIdsAndDateAddedPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun fallbackCandidatesPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun staleDsdDecimatorCandidatesPage(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>, afterId: Long, limit: Int) = unreachable()
    override suspend fun allMediaStoreIdsWithModifiedPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun allMediaStoreCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun allFilesystemCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun allFilesystemCanonicalProjectionPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun allFilesystemDirKeysPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun resolvedArtForLivenessSweepPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun getSourceFilesystemRowsWithZeroAlbumIdPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun tagEnrichmentCandidatesPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun backfillCandidatesPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun staleTruePeakCandidatesPage(cutoffMs: Long, afterId: Long, limit: Int) = unreachable()
    override suspend fun lowBandUnmeasuredCandidatesPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun loudnessAnchorScanRowsPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun allSongsPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun allSongsForRediscoveryPage(afterId: Long, limit: Int) = unreachable()
    override suspend fun resolvedArtForLivenessSweep() = unreachable()
    override suspend fun rearmArtForLivenessSweep(ids: List<Long>) = unreachable()
    override suspend fun canonicalLocationById(id: Long) = unreachable()
    override suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String) = unreachable()
    override suspend fun findAnyRowHoldingCanonicalKey(canonicalLocation: String, fileName: String, excludeId: Long): SongDao.CanonicalKeyHolder? = null
    override suspend fun getSourceFilesystemRowsWithZeroAlbumId() = unreachable()
    override suspend fun backfillFilesystemAlbumIds(rows: List<com.voxmachinaaudio.player.data.db.SongEntity>) = unreachable()
    override suspend fun allScanDirCache() = unreachable()
    override suspend fun allScanDirCacheKeys() = unreachable()
    override suspend fun upsertDirCache(entries: List<com.voxmachinaaudio.player.data.db.ScanDirCacheEntity>) = unreachable()
    override suspend fun deleteAllScanDirCache() = unreachable()
    override suspend fun deleteScanDirCacheByTreePrefix(
        treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
    ) = unreachable()
    override suspend fun deleteByTreeAuthority(treeAuthority: String) = unreachable()
    override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) = unreachable()
    override suspend fun deleteByTreeAndPrefix(
        treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
    ) = unreachable()
    override suspend fun deletePlaylistRowsByMime(playlistMimes: Set<String>) = unreachable()
    override suspend fun deletePlaylistRowsBySuffix(suffixPattern: String) = unreachable()
    override suspend fun countAll() = unreachable()
    override suspend fun countLossless() = unreachable()
    override suspend fun losslessCensusRows() = unreachable()
    override suspend fun countDsd() = unreachable()
    override suspend fun findSongById(id: Long) = unreachable()
    override suspend fun chartaProvenance(id: Long) = unreachable()
    override suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String) = unreachable()
    override suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String) = unreachable()
    override suspend fun findFirstSongByAlbumId(albumId: Long) = unreachable()
    override suspend fun albumArtUriToAlbumId() = unreachable()
    override suspend fun tagEnrichmentCandidates() = unreachable()
    // Rite of the Kept Witness — G1.
    override fun updateCodecEnrichmentSync(songId: Long, codec: String?, lastEnrichedDateModified: Long) = Unit
    override fun updateTagEnrichmentSync(
        songId: Long, albumArtist: String?, genre: String?, composer: String?, compilation: Boolean?,
        bpm: Int?, initialKey: String?, albumMbid: String?, albumMedia: String?, albumVersion: String?,
        albumCatalogNumber: String?, albumBarcode: String?, recordLabel: String?,
        isrc: String?,
        releaseDate: String?, style: String?, country: String?, producer: String?,
        engineer: String?, mixer: String?,
        codec: String?,
        lastEnrichedDateModified: Long,
    ) = unreachable()
    override suspend fun identityRecomputeCandidates() = unreachable()
    override fun updateAlbumIdSync(songId: Long, albumId: Long) = unreachable()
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
