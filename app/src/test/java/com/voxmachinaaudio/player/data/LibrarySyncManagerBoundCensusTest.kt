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
import android.content.ContextWrapper
import android.database.CharArrayBuffer
import android.database.ContentObserver
import android.database.Cursor
import android.database.DataSetObserver
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit tests for the Rite of the Gilded Census — Gate 5: The Bound Census.
 *
 * Verifies that `queryMediaStoreSongs(ids)` issues per-chunk `_ID IN (?,...)`-filtered
 * IPC calls rather than full-library scans, that the SQL selection string is correctly
 * parenthesized (P0 closure — B8), and that the Forgiving Query probe/latch/retry
 * semantics are preserved under chunking (G5.I3/G5.I4).
 *
 * **Seam:** `rawQueryMediaStoreSongs(projection, selection, selectionArgs)` is overridden.
 * `openMediaStoreSongsCursor` is `private` and NOT overridden — it contains the
 * catch/latch/retry behavior under test (G5.I4). `queryMediaStoreSongs` is NOT overridden
 * in the harness — that would bypass the chunk loop and prove nothing.
 *
 * **JVM-test structural limitation (inherited from Forgiving Query):** The row-iteration
 * body in `queryMediaStoreSongs` calls `ContentUris.withAppendedId(...).toString()`
 * unconditionally. `ContentUris.withAppendedId` is a static Android method that returns
 * `null` under `isReturnDefaultValues = true`; calling `.toString()` on null yields NPE.
 * As a result, `StubCursor` vends zero rows (`moveToNext() = false`) for all tests.
 * Row-content assertions ("result contains exactly the three rows") are deferred to
 * instrumented tests. The B-class tests focus exclusively on call-graph behavior:
 * call counts, selection-string shape, selectionArgs values, and latch-state semantics.
 */
class LibrarySyncManagerBoundCensusTest {

    // -------------------------------------------------------------------------
    // Stub cursor — zero rows; models cursor shape the row-iteration body expects
    // -------------------------------------------------------------------------

    /**
     * Minimal read-only [Cursor] backed by column names only. Always returns zero rows
     * (`moveToNext() = false`) — row-content assertions are deferred to instrumented tests
     * per JVM structural limitation (see class KDoc). The cursor is adequate for call-count
     * and selection-string verification because the row loop never fires.
     */
    private class StubCursor(
        private val columnNames: Array<String>,
    ) : Cursor {
        private var closed = false

        override fun getColumnIndex(columnName: String): Int = columnNames.indexOf(columnName)
        override fun getColumnIndexOrThrow(columnName: String): Int {
            val idx = columnNames.indexOf(columnName)
            if (idx < 0) throw IllegalArgumentException("Column '$columnName' not found")
            return idx
        }
        override fun moveToNext(): Boolean = false
        override fun getLong(columnIndex: Int): Long = 0L
        override fun getInt(columnIndex: Int): Int = 0
        override fun getString(columnIndex: Int): String? = null
        override fun close() { closed = true }
        override fun isClosed(): Boolean = closed

        // ---- Unused interface methods ----
        override fun getCount(): Int = 0
        override fun getPosition(): Int = -1
        override fun move(offset: Int): Boolean = throw UnsupportedOperationException()
        override fun moveToPosition(position: Int): Boolean = throw UnsupportedOperationException()
        override fun moveToFirst(): Boolean = throw UnsupportedOperationException()
        override fun moveToLast(): Boolean = throw UnsupportedOperationException()
        override fun isFirst(): Boolean = false
        override fun isLast(): Boolean = false
        override fun isBeforeFirst(): Boolean = true
        override fun isAfterLast(): Boolean = false
        override fun getColumnName(columnIndex: Int): String = columnNames[columnIndex]
        override fun getColumnNames(): Array<String> = columnNames
        override fun getColumnCount(): Int = columnNames.size
        override fun getBlob(columnIndex: Int): ByteArray? = null
        override fun getShort(columnIndex: Int): Short = throw UnsupportedOperationException()
        override fun getFloat(columnIndex: Int): Float = throw UnsupportedOperationException()
        override fun getDouble(columnIndex: Int): Double = throw UnsupportedOperationException()
        override fun moveToPrevious(): Boolean = throw UnsupportedOperationException()
        override fun getType(columnIndex: Int): Int = throw UnsupportedOperationException()
        override fun isNull(columnIndex: Int): Boolean = true
        @Deprecated("Deprecated in Cursor interface")
        override fun deactivate(): Unit = Unit
        @Deprecated("Deprecated in Cursor interface")
        override fun requery(): Boolean = throw UnsupportedOperationException()
        override fun registerContentObserver(observer: ContentObserver): Unit = Unit
        override fun unregisterContentObserver(observer: ContentObserver): Unit = Unit
        override fun registerDataSetObserver(observer: DataSetObserver): Unit = Unit
        override fun unregisterDataSetObserver(observer: DataSetObserver): Unit = Unit
        override fun setNotificationUri(cr: ContentResolver?, uri: Uri?): Unit = Unit
        override fun getNotificationUri(): Uri? = null
        override fun getWantsAllOnMoveCalls(): Boolean = false
        override fun setExtras(extras: Bundle?): Unit = Unit
        override fun getExtras(): Bundle? = null
        override fun respond(extras: Bundle?): Bundle? = null
        override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer): Unit =
            throw UnsupportedOperationException()
    }

    // -------------------------------------------------------------------------
    // Minimal column set — mirrors LibrarySyncManager BASE_PROJECTION mandatory columns
    // -------------------------------------------------------------------------

    private val BASE_COLUMNS: Array<String> = arrayOf(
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
    )

    private fun makeStubCursor(): Cursor = StubCursor(BASE_COLUMNS)

    // -------------------------------------------------------------------------
    // Minimal DAO stub — current SongDao interface (Granted Tree Gate 2)
    // -------------------------------------------------------------------------

    private class MinimalSongDao : SongDao {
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
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun deleteAll() = Unit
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

    // -------------------------------------------------------------------------
    // Context stub
    // -------------------------------------------------------------------------

    private fun makeContext(): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = File(
            System.getProperty("java.io.tmpdir")!!, "bc_ctx_${System.nanoTime()}"
        ).also { it.mkdirs() }
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    // -------------------------------------------------------------------------
    // UpgradeStateStore factory
    // -------------------------------------------------------------------------

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val storeFile = File(
            System.getProperty("java.io.tmpdir")!!,
            "bc_upgrade_${System.nanoTime()}.preferences_pb",
        )
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibraryUpgradeStateStore(ds)
    }

    // -------------------------------------------------------------------------
    // Test harness — overrides rawQueryMediaStoreSongs ONLY (G5.I4 compliance)
    // -------------------------------------------------------------------------

    /**
     * Captured record of one invocation of `rawQueryMediaStoreSongs`.
     */
    private data class RawQueryCall(
        val projection: Array<String>,
        val selection: String,
        val selectionArgs: Array<String>?,
    )

    /**
     * Harness for Bound Census tests. Overrides `rawQueryMediaStoreSongs(projection, selection,
     * selectionArgs)` — the genuine test seam. `openMediaStoreSongsCursor` is NOT overridden
     * (G5.I4 — catch/latch/retry must stay lexically inside that private helper). Per-call
     * behavior is provided by [onCall]; each invocation is recorded in [calls].
     *
     * [onCall]: receives `(projection, selection, selectionArgs)` for each invocation.
     *   Return a cursor or throw IAE to model capable/incapable providers.
     *   Default behavior returns a zero-row stub cursor on the base columns.
     */
    private inner class BoundCensusHarness(
        private val onCall: (Array<String>, String, Array<String>?) -> Cursor? =
            { _, _, _ -> makeStubCursor() },
    ) : LibrarySyncManager(
        ctx = makeContext(),
        songDao = MinimalSongDao(),
        upgradeStateStore = makeUpgradeStateStore(),
        sdkInt = 31,
    ) {
        /** All invocations of rawQueryMediaStoreSongs in call order. */
        val calls: MutableList<RawQueryCall> = mutableListOf()

        override fun rawQueryMediaStoreSongs(
            projection: Array<String>,
            selection: String,
            selectionArgs: Array<String>?,
        ): Cursor? {
            calls.add(RawQueryCall(projection, selection, selectionArgs))
            return onCall(projection, selection, selectionArgs)
        }
    }

    // -------------------------------------------------------------------------
    // B1 — Single chunk: three IDs produce exactly one rawQuery invocation
    // -------------------------------------------------------------------------

    /**
     * TA1: `queryMediaStoreSongs(setOf(1L, 2L, 3L))` chunks into one slice of 3
     *   (well within SQLITE_MAX_BIND_PARAMS) and issues a single rawQueryMediaStoreSongs call.
     * TA2: IPC cost is proportional to ids.size — one Binder transaction for a 3-ID set.
     * TA3: Governing law: Rite of the Gilded Census — Gate 5, G5.I1/G5.I2.
     *
     * Row-content assertion ("result contains exactly the three rows") deferred to instrumented
     * tests — JVM-test structural limitation (see class KDoc; ContentUris.withAppendedId NPE).
     */
    @Test
    fun `B1 single chunk three ids produces exactly one rawQuery invocation`() {
        val harness = BoundCensusHarness()

        val result = runBlocking { harness.queryMediaStoreSongs(setOf(1L, 2L, 3L)) }

        // Exactly one IPC call for a sub-limit id set
        assertEquals(
            "Single chunk of 3 ids must invoke rawQueryMediaStoreSongs exactly once",
            1, harness.calls.size,
        )
        // Result is empty due to JVM-test structural limitation (zero-row stub cursor)
        assertTrue("Result must be empty list (JVM-test structural limitation)", result.isEmpty())
    }

    // -------------------------------------------------------------------------
    // B2 — Multi-chunk: 1500 IDs span two chunks
    // -------------------------------------------------------------------------

    /**
     * TA1: 1500 ids = 999 + 501. Two chunks: chunk-1 has 999 ids, chunk-2 has 501 ids.
     * TA2: Two rawQueryMediaStoreSongs calls, one per chunk. IPC cost proportional to ids.size.
     * TA3: Governing law: Rite of the Gilded Census — Gate 5, G5.I2; Juris [P2] arithmetic.
     */
    @Test
    fun `B2 multi-chunk 1500 ids spans two chunks with two rawQuery invocations`() {
        val ids = (1L..1500L).toSet()
        val harness = BoundCensusHarness()

        runBlocking { harness.queryMediaStoreSongs(ids) }

        assertEquals(
            "1500 ids must produce exactly 2 rawQueryMediaStoreSongs calls (999 + 501)",
            2, harness.calls.size,
        )
        // First chunk has SQLITE_MAX_BIND_PARAMS args (999), second has 501
        assertEquals(
            "Chunk 1 must have ${FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS} selectionArgs",
            FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS,
            harness.calls[0].selectionArgs?.size ?: 0,
        )
        assertEquals(
            "Chunk 2 must have 501 selectionArgs",
            501,
            harness.calls[1].selectionArgs?.size ?: 0,
        )
    }

    // -------------------------------------------------------------------------
    // B3 — Empty ids: early return, no rawQuery invocation
    // -------------------------------------------------------------------------

    /**
     * TA1: `queryMediaStoreSongs(emptySet())` returns emptyList() without touching the
     *   resolver or the chunk loop (existing early-return at LSM:1575).
     * TA2: Zero IPC cost for empty input.
     * TA3: Governing law: Rite of the Gilded Census — Gate 5 §Fix step "if (ids.isEmpty())".
     */
    @Test
    fun `B3 empty ids returns empty list without invoking rawQueryMediaStoreSongs`() {
        val harness = BoundCensusHarness()

        val result = runBlocking { harness.queryMediaStoreSongs(emptySet()) }

        assertEquals(
            "Empty ids must not invoke rawQueryMediaStoreSongs",
            0, harness.calls.size,
        )
        assertTrue("Empty ids must return emptyList()", result.isEmpty())
    }

    // -------------------------------------------------------------------------
    // B4 — Forgiving Query path preserved across chunks
    // -------------------------------------------------------------------------

    /**
     * TA1: First chunk throws IAE on PROJECTION (extended) → latch flips → chunk-1 retries with
     *   BASE_PROJECTION → chunk-2 uses BASE_PROJECTION directly (latch already true). Log fires once.
     * TA2: G5.I3 invariant: extendedProjectionRejected latches on chunk-1 IAE; chunks 2..N bypass
     *   probe via flag. Two total IPC calls on each chunk (chunk-1: 2 calls [probe+retry];
     *   chunk-2: 1 call [direct BASE_PROJECTION]). Total rawQuery calls: 3 (or 2+1).
     * TA3: Governing law: Rite of the Gilded Census — Gate 5, G5.I3; Rite of the Forgiving Query.
     *
     * Note: in JVM tests Build.VERSION.SDK_INT returns 0 so PROJECTION == BASE_PROJECTION by
     * column content; latch-state discrimination is used (same technique as C2 in ForgivingQuery).
     */
    @Test
    fun `B4 Forgiving Query latch preserved across chunks chunk1 IAE retries chunk2 fast-paths`() {
        val callCount = AtomicInteger(0)
        val harness = BoundCensusHarness(onCall = { _, _, _ ->
            val n = callCount.incrementAndGet()
            // Call 1: probe PROJECTION for chunk-1 — throw IAE to trigger latch
            // All subsequent calls (retry chunk-1 + all of chunk-2): return stub cursor
            if (n == 1) throw IllegalArgumentException("Simulated extended column rejection")
            makeStubCursor()
        })

        // Two chunks: use SQLITE_MAX_BIND_PARAMS + 1 ids
        val ids = (1L..(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS + 1L)).toSet()
        runBlocking { harness.queryMediaStoreSongs(ids) }

        // Latch must have flipped (chunk-1 IAE triggered compareAndSet)
        assertTrue(
            "extendedProjectionRejected must be true after chunk-1 IAE",
            harness.extendedProjectionRejected.get(),
        )
        // Total calls: chunk-1 probe (IAE) + chunk-1 retry (BASE) + chunk-2 direct (BASE) = 3
        assertEquals(
            "B4 expects 3 rawQuery calls: chunk-1 probe(IAE) + chunk-1 retry + chunk-2 direct",
            3, harness.calls.size,
        )
    }

    // -------------------------------------------------------------------------
    // B5 — SELECTION pass-through: production code passes selection to rawQuery
    // -------------------------------------------------------------------------

    /**
     * TA1: The production code builds `selectionWithIn` and passes it through
     *   `openMediaStoreSongsCursor` → `rawQueryMediaStoreSongs`. B5 proves the call-graph
     *   pass-through: the harness captures the selection string and asserts it is non-empty
     *   and contains the `_ID IN` fragment.
     * TA2: B5 proves call-graph correctness (selection is passed, not discarded). String
     *   correctness (parenthesized form) is proved by B8.
     * TA3: Governing law: Rite of the Gilded Census — Gate 5 §Fix step 3; Juris [P2]/Errant [P2-Q6].
     */
    @Test
    fun `B5 SELECTION pass-through rawQuery receives non-empty selection containing _ID IN`() {
        val harness = BoundCensusHarness()

        runBlocking { harness.queryMediaStoreSongs(setOf(1L, 2L)) }

        assertEquals("B5 expects exactly one rawQuery call", 1, harness.calls.size)
        val capturedSelection = harness.calls[0].selection
        assertTrue(
            "selection must be non-empty",
            capturedSelection.isNotEmpty(),
        )
        assertTrue(
            "selection must contain '_ID IN' fragment for id-filtering",
            capturedSelection.contains(MediaStore.Audio.Media._ID + " IN"),
        )
    }

    // -------------------------------------------------------------------------
    // B6 — Chunk-boundary order independence: result size equals ids.size
    // -------------------------------------------------------------------------

    /**
     * TA1: With 1500 ids spanning two chunks, the total rawQuery call count is 2 and
     *   both calls receive selection strings containing the _ID IN fragment. The chunk
     *   boundary split does not drop ids.
     * TA2: No duplicate rawQuery calls; chunk-2 ids are the remainder after chunk-1.
     * TA3: Governing law: Rite of the Gilded Census — Gate 5, G5.I1 (no omissions at boundary).
     *
     * Row-content assertion deferred to instrumented tests (JVM-test structural limitation).
     * Call-count + selectionArgs coverage is the JVM-level proof.
     */
    @Test
    fun `B6 chunk boundary two chunks together cover all 1500 ids no boundary omission`() {
        val ids = (1L..1500L).toSet()
        val harness = BoundCensusHarness()

        runBlocking { harness.queryMediaStoreSongs(ids) }

        assertEquals("B6 expects exactly 2 rawQuery calls for 1500 ids", 2, harness.calls.size)

        // Total selectionArgs across both chunks must equal ids.size
        val totalArgs = (harness.calls[0].selectionArgs?.size ?: 0) +
            (harness.calls[1].selectionArgs?.size ?: 0)
        assertEquals(
            "Total selectionArgs across both chunks must equal ids.size (${ids.size})",
            ids.size, totalArgs,
        )

        // Each arg in each chunk must be a valid long string
        for (call in harness.calls) {
            call.selectionArgs?.forEach { arg ->
                assertTrue("Each selectionArg must be parseable as Long", arg.toLongOrNull() != null)
            }
        }
    }

    // -------------------------------------------------------------------------
    // B7 — Chunked-IPC structural: SQLITE_MAX_BIND_PARAMS + 1 ids → 2 rawQuery calls
    // -------------------------------------------------------------------------

    /**
     * TA1: `ids.size == SQLITE_MAX_BIND_PARAMS + 1` (one over the limit) forces exactly 2 chunks
     *   on a capable provider. A post-filter regression (single unfiltered cursor, post-filtered)
     *   would produce 1 call — caught regardless of post-filter phrasing.
     * TA2: Call count == 2 proves the chunk loop fired twice, not once. If `if (id !in ids) continue`
     *   is accidentally reintroduced with an unfiltered cursor, call count would be 1.
     * TA3: Governing law: Rite of the Gilded Census — Gate 5, G5.I2; Errant [P2] B7 reframe.
     */
    @Test
    fun `B7 chunked IPC structural SQLITE_MAX_BIND_PARAMS plus 1 ids produces exactly 2 rawQuery calls`() {
        val ids = (1L..(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS + 1L)).toSet()
        assertEquals(
            "Precondition: ids.size must be SQLITE_MAX_BIND_PARAMS + 1",
            FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS + 1, ids.size,
        )

        val harness = BoundCensusHarness()
        runBlocking { harness.queryMediaStoreSongs(ids) }

        assertEquals(
            "SQLITE_MAX_BIND_PARAMS+1 ids must produce exactly 2 rawQuery calls (2 chunks)",
            2, harness.calls.size,
        )
        // Chunk-1 must be exactly SQLITE_MAX_BIND_PARAMS args
        assertEquals(
            "Chunk-1 must carry exactly SQLITE_MAX_BIND_PARAMS args",
            FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS,
            harness.calls[0].selectionArgs?.size ?: 0,
        )
        // Chunk-2 must carry exactly 1 arg
        assertEquals(
            "Chunk-2 must carry exactly 1 arg (the remainder)",
            1,
            harness.calls[1].selectionArgs?.size ?: 0,
        )
    }

    // -------------------------------------------------------------------------
    // B8 — SQL-string verification: parenthesized SELECTION (P0 closure)
    // -------------------------------------------------------------------------

    /**
     * TA1: `ids = setOf(1L, 2L, 3L)`. The captured `selection` string must equal
     *   `"($SELECTION) AND ${_ID} IN (?,?,?)"` — parenthesized SELECTION is mandatory.
     *   Without parentheses, SQL operator precedence parses as
     *   `IS_MUSIC != 0 OR (MIME_TYPE IN (...) AND _ID IN (...))` — the IS_MUSIC arm is
     *   unconstrained and every music row is returned regardless of _ID (P0 trap).
     *   With parentheses, the conjunction is `(IS_MUSIC != 0 OR MIME_TYPE IN (...)) AND _ID IN (...)`.
     * TA2: `selectionArgs` must equal `["1","2","3"]` in chunk-iteration order.
     * TA3: Governing law: P0 from Logis preflight; Rite of the Gilded Census — Gate 5 §Fix step 3.
     *
     * **This test is the critical P0 closure check.** Without B8, no test in B1-B7 can detect
     * a regression to the unparenthesized form because all stubs bypass real SQLite.
     *
     * The expected selection string is constructed from `LibrarySyncManager.selectionForTest()`
     * (the `@JvmStatic internal` companion accessor for the private `SELECTION` constant) to
     * avoid hard-coding the niche-MIME list and prevent drift if SELECTION changes.
     */
    @Test
    fun `B8 SQL string verification selection is parenthesized SELECTION AND _ID IN placeholders`() {
        val capturedSelection = AtomicReference<String>()
        val capturedArgs = AtomicReference<Array<String>?>()

        val harness = BoundCensusHarness(onCall = { _, selection, selectionArgs ->
            capturedSelection.set(selection)
            capturedArgs.set(selectionArgs)
            makeStubCursor()
        })

        val ids = setOf(1L, 2L, 3L)
        runBlocking { harness.queryMediaStoreSongs(ids) }

        // Build expected selection from the production SELECTION constant via its test accessor
        val productionSelection = LibrarySyncManager.selectionForTest()
        val placeholders = ids.toList().joinToString(",") { "?" }
        val expectedSelection = "($productionSelection) AND ${MediaStore.Audio.Media._ID} IN ($placeholders)"

        assertEquals(
            "B8: selection string must be parenthesized SELECTION AND _ID IN (P0 closure check)",
            expectedSelection,
            capturedSelection.get(),
        )

        // selectionArgs must be the string representations of the ids in chunk-iteration order
        val capturedArgsValue = capturedArgs.get()
        assertEquals("selectionArgs must have 3 elements", 3, capturedArgsValue?.size ?: 0)
        // The args must be the string forms of the ids (iteration order over the chunk list)
        val argSet = capturedArgsValue?.toSet() ?: emptySet()
        assertEquals(
            "selectionArgs must contain exactly {\"1\",\"2\",\"3\"}",
            setOf("1", "2", "3"),
            argSet,
        )
    }
}
