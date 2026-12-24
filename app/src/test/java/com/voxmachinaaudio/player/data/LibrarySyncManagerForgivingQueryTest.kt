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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking

/**
 * Unit tests for the Rite of the Forgiving Query — Gate 1.
 *
 * Granted Tree resurrection: MinimalSongDao stub updated for current SongDao interface.
 * All test logic preserved unchanged — the forgiving-query seam (rawQueryMediaStoreSongs)
 * survives the Granted Tree migration.
 */
class LibrarySyncManagerForgivingQueryTest {

    // -------------------------------------------------------------------------
    // Column sets — mirrors LSM companion-object construction at runtime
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

    private val EXTENDED_COLUMNS: Array<String> = BASE_COLUMNS + arrayOf("bits_per_sample", "samplerate")

    // -------------------------------------------------------------------------
    // Pure-JVM cursor stub
    // -------------------------------------------------------------------------

    private class StubCursor(
        private val columnNames: Array<String>,
        private val values: Map<String, Any?>,
    ) : Cursor {
        private var position = -1
        private var closed = false

        override fun getColumnIndex(columnName: String): Int =
            columnNames.indexOf(columnName)

        override fun getColumnIndexOrThrow(columnName: String): Int {
            val idx = columnNames.indexOf(columnName)
            if (idx < 0) throw IllegalArgumentException("Column '$columnName' not found")
            return idx
        }

        override fun moveToNext(): Boolean = false  // Zero rows — row-iteration body never fires

        override fun getLong(columnIndex: Int): Long =
            (values[columnNames[columnIndex]] as? Number)?.toLong() ?: 0L

        override fun getInt(columnIndex: Int): Int =
            (values[columnNames[columnIndex]] as? Number)?.toInt() ?: 0

        override fun getString(columnIndex: Int): String? =
            values[columnNames[columnIndex]]?.toString()

        override fun close() { closed = true }
        override fun isClosed(): Boolean = closed

        // ---- Unused interface methods ----
        override fun getCount(): Int = 1
        override fun getPosition(): Int = position
        override fun move(offset: Int): Boolean = throw UnsupportedOperationException()
        override fun moveToPosition(position: Int): Boolean = throw UnsupportedOperationException()
        override fun moveToFirst(): Boolean = throw UnsupportedOperationException()
        override fun moveToLast(): Boolean = throw UnsupportedOperationException()
        override fun isFirst(): Boolean = position == 0
        override fun isLast(): Boolean = position == 0
        override fun isBeforeFirst(): Boolean = position < 0
        override fun isAfterLast(): Boolean = position > 0
        override fun getColumnName(columnIndex: Int): String = columnNames[columnIndex]
        override fun getColumnNames(): Array<String> = columnNames
        override fun getColumnCount(): Int = columnNames.size
        override fun getBlob(columnIndex: Int): ByteArray? = null
        override fun getShort(columnIndex: Int): Short = throw UnsupportedOperationException()
        override fun getFloat(columnIndex: Int): Float = throw UnsupportedOperationException()
        override fun getDouble(columnIndex: Int): Double = throw UnsupportedOperationException()
        override fun moveToPrevious(): Boolean = throw UnsupportedOperationException()
        override fun getType(columnIndex: Int): Int = throw UnsupportedOperationException()
        override fun isNull(columnIndex: Int): Boolean = values[columnNames[columnIndex]] == null
        @Deprecated("Deprecated in Cursor interface")
        override fun deactivate(): Unit = Unit
        @Deprecated("Deprecated in Cursor interface")
        override fun requery(): Boolean = throw UnsupportedOperationException()
        override fun registerContentObserver(observer: ContentObserver): Unit = Unit
        override fun unregisterContentObserver(observer: ContentObserver): Unit = Unit
        override fun registerDataSetObserver(observer: DataSetObserver): Unit = Unit
        override fun unregisterDataSetObserver(observer: DataSetObserver): Unit = Unit
        override fun setNotificationUri(cr: android.content.ContentResolver?, uri: Uri?): Unit = Unit
        override fun getNotificationUri(): Uri? = null
        override fun getWantsAllOnMoveCalls(): Boolean = false
        override fun setExtras(extras: Bundle?): Unit = Unit
        override fun getExtras(): Bundle? = null
        override fun respond(extras: Bundle?): Bundle? = null
        override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer): Unit =
            throw UnsupportedOperationException()
    }

    private fun buildCursor(columns: Array<String>): Cursor {
        val values = buildMap<String, Any?> {
            for (col in columns) {
                put(col, when (col) {
                    MediaStore.Audio.Media._ID           -> 1L
                    MediaStore.Audio.Media.TITLE         -> "Test Track"
                    MediaStore.Audio.Media.ARTIST        -> "Test Artist"
                    MediaStore.Audio.Media.ALBUM         -> "Test Album"
                    MediaStore.Audio.Media.ALBUM_ID      -> 10L
                    MediaStore.Audio.Media.DURATION      -> 180_000L
                    MediaStore.Audio.Media.DATA          -> ""
                    MediaStore.Audio.Media.DATE_ADDED    -> 1_000L
                    MediaStore.Audio.Media.DATE_MODIFIED -> 1_000L
                    MediaStore.Audio.Media.MIME_TYPE     -> "audio/flac"
                    MediaStore.Audio.Media.TRACK         -> 1
                    MediaStore.Audio.Media.SIZE          -> 10_000_000L
                    MediaStore.Audio.Media.YEAR          -> 2024
                    "bits_per_sample"                    -> 24
                    "samplerate"                         -> 96_000
                    else                                 -> null
                })
            }
        }
        return StubCursor(columns, values)
    }

    // -------------------------------------------------------------------------
    // Minimal DAO stub — current SongDao interface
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
        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: SongEntity) {}
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) {}
        override suspend fun deleteByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteByTreeAndPrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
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
    // Context stub — supplies a no-op ContentResolver
    // -------------------------------------------------------------------------

    private fun makeContext(): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = File(System.getProperty("java.io.tmpdir")!!, "fq_ctx_${System.nanoTime()}")
            .also { it.mkdirs() }
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    // -------------------------------------------------------------------------
    // UpgradeStateStore factory
    // -------------------------------------------------------------------------

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val storeFile = File(
            System.getProperty("java.io.tmpdir")!!,
            "fq_upgrade_${System.nanoTime()}.preferences_pb",
        )
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibraryUpgradeStateStore(ds)
    }

    // -------------------------------------------------------------------------
    // Test harness — subclasses LibrarySyncManager, overrides rawQueryMediaStoreSongs ONLY
    // -------------------------------------------------------------------------

    private inner class LibrarySyncManagerForgivingQueryHarness(
        private val onExtendedProjection: (Array<String>, String, Array<String>?) -> Cursor?,
        private val onBaseProjection: (Array<String>, String, Array<String>?) -> Cursor?,
    ) : LibrarySyncManager(
        ctx = makeContext(),
        songDao = MinimalSongDao(),
        mediaAnnalist = MediaAnnalist(),
        upgradeStateStore = makeUpgradeStateStore(),
        accessor = DefaultFileSystemAccessor(),
        sdkInt = 31,
    ) {
        val projectionCallCount: AtomicInteger = AtomicInteger(0)
        val baseProjectionCallCount: AtomicInteger = AtomicInteger(0)

        override fun rawQueryMediaStoreSongs(
            projection: Array<String>,
            selection: String,
            selectionArgs: Array<String>?,
        ): Cursor? {
            return if (!extendedProjectionRejected.get()) {
                projectionCallCount.incrementAndGet()
                onExtendedProjection(projection, selection, selectionArgs)
            } else {
                baseProjectionCallCount.incrementAndGet()
                onBaseProjection(projection, selection, selectionArgs)
            }
        }
    }

    // =========================================================================
    // C1 — Capable provider: first call succeeds on extended projection
    // =========================================================================

    @Test
    fun `C1 capable provider extended projection succeeds no latch flip`() {
        val harness = LibrarySyncManagerForgivingQueryHarness(
            onExtendedProjection = { _, _, _ -> buildCursor(EXTENDED_COLUMNS) },
            onBaseProjection = { _, _, _ ->
                throw AssertionError("BASE_PROJECTION must not be called on capable provider")
            },
        )

        val result = runBlocking { harness.queryMediaStoreSongs(setOf(1L)) }

        assertEquals(1, harness.projectionCallCount.get())
        assertEquals(0, harness.baseProjectionCallCount.get())

        assertFalse(
            "extendedProjectionRejected must remain false on capable provider",
            harness.extendedProjectionRejected.get(),
        )

        assertTrue("result must be empty list when cursor has no rows (JVM-test limitation)", result.isEmpty())
    }

    // =========================================================================
    // C2 — Incapable provider: IAE on extended projection, degrade to base
    // =========================================================================

    @Test
    fun `C2 incapable provider IAE on extended projection degrades to base projection`() {
        val harness = LibrarySyncManagerForgivingQueryHarness(
            onExtendedProjection = { _, _, _ ->
                throw IllegalArgumentException("Invalid column bits_per_sample")
            },
            onBaseProjection = { _, _, _ -> buildCursor(BASE_COLUMNS) },
        )

        val result = runBlocking { harness.queryMediaStoreSongs(setOf(1L)) }

        assertEquals(1, harness.projectionCallCount.get())
        assertEquals(1, harness.baseProjectionCallCount.get())

        assertTrue(
            "extendedProjectionRejected must be true after IAE",
            harness.extendedProjectionRejected.get(),
        )

        assertTrue("result must be empty list when cursor has no rows (JVM-test limitation)", result.isEmpty())
    }

    // =========================================================================
    // C3 — Subsequent call after latch set: extended projection skipped entirely
    // =========================================================================

    @Test
    fun `C3 subsequent call after latch set skips extended projection entirely`() {
        val harness = LibrarySyncManagerForgivingQueryHarness(
            onExtendedProjection = { _, _, _ ->
                throw AssertionError("Extended projection must not be called after latch is set")
            },
            onBaseProjection = { _, _, _ -> buildCursor(BASE_COLUMNS) },
        )
        // Simulate latch already set (verdict from a prior query in this process lifetime)
        harness.extendedProjectionRejected.set(true)

        val result = runBlocking { harness.queryMediaStoreSongs(setOf(1L)) }

        assertEquals(0, harness.projectionCallCount.get())
        assertEquals(1, harness.baseProjectionCallCount.get())

        assertTrue("result must be empty list when cursor has no rows (JVM-test limitation)", result.isEmpty())
    }

    // =========================================================================
    // C4 — IAE on both projections: latch flips before second call propagates
    // =========================================================================

    @Test
    fun `C4 IAE on base projection propagates and latch still flipped`() {
        val harness = LibrarySyncManagerForgivingQueryHarness(
            onExtendedProjection = { _, _, _ ->
                throw IllegalArgumentException("Invalid column bits_per_sample")
            },
            onBaseProjection = { _, _, _ ->
                throw IllegalArgumentException("Base projection also rejected")
            },
        )

        try {
            runBlocking { harness.queryMediaStoreSongs(setOf(1L)) }
            throw AssertionError("Expected IllegalArgumentException was not thrown")
        } catch (e: IllegalArgumentException) {
            // Expected — the second IAE (from BASE_PROJECTION) propagates
        }

        assertEquals(1, harness.projectionCallCount.get())
        assertEquals(1, harness.baseProjectionCallCount.get())

        assertTrue(
            "extendedProjectionRejected must be true even when base projection also throws IAE",
            harness.extendedProjectionRejected.get(),
        )
    }

    // =========================================================================
    // Rite of the Steadfast Census — G2: queryMediaStoreIdModified must survive a
    // transient volume-unavailable throw, while a real missing-column regression stays fatal.
    //
    // TA1 (mechanical): overriding rawQueryMediaStoreIdModifiedCursor to throw
    //   IllegalArgumentException makes queryMediaStoreIdModified() return null; a null cursor
    //   also returns null; a cursor missing _ID re-throws IllegalArgumentException (not swallowed);
    //   a healthy cursor returns a non-null map.
    // TA2 (user-observable): a listener whose external_primary volume is transiently unavailable
    //   (remount/eject/boot race) no longer crashes the library sync — the destructive diff is
    //   skipped (cache preserved) and self-heals next sync, instead of an app crash.
    // TA3 (invariant): the null-return degrade contract of queryMediaStoreIdModified
    //   (null = query failure → msQueryIpcFailed → skip destructive diff) is extended to the
    //   thrown volume-not-found cause; the catch is scoped to the query() call only, so a genuine
    //   missing-column regression (getColumnIndexOrThrow) MUST still surface as a crash. Steadfast
    //   Census G2; field crash on v2.0.2 (LibrarySyncManager.kt:5794, IllegalArgumentException).
    // =========================================================================

    private inner class SteadfastG2Harness(
        private val onRawCursor: () -> Cursor?,
    ) : LibrarySyncManager(
        ctx = makeContext(),
        songDao = MinimalSongDao(),
        mediaAnnalist = MediaAnnalist(),
        upgradeStateStore = makeUpgradeStateStore(),
        accessor = DefaultFileSystemAccessor(),
        sdkInt = 31,
    ) {
        override fun rawQueryMediaStoreIdModifiedCursor(): Cursor? = onRawCursor()
    }

    @Test
    fun `SC-G2 query throws volume-not-found IAE returns null not crash`() {
        val harness = SteadfastG2Harness(onRawCursor = {
            throw IllegalArgumentException("Volume external_primary not found")
        })
        assertNull(
            "volume-not-found must degrade to null (query failure → skip diff), not crash the sync",
            harness.queryMediaStoreIdModified(),
        )
    }

    @Test
    fun `SC-G2 null cursor still returns null (existing IPC-failure contract preserved)`() {
        val harness = SteadfastG2Harness(onRawCursor = { null })
        assertNull(harness.queryMediaStoreIdModified())
    }

    @Test
    fun `SC-G2 missing _ID column stays FATAL (getColumnIndexOrThrow not swallowed)`() {
        // Query returned a cursor, but it lacks the _ID column — a genuine schema/column
        // regression. This must surface as a crash, NOT be masked as a skipped diff. The catch
        // is scoped to the query() call only; getColumnIndexOrThrow lives outside it.
        val badCursor: Cursor = StubCursor(
            arrayOf(MediaStore.Audio.Media.DATE_MODIFIED),
            mapOf(MediaStore.Audio.Media.DATE_MODIFIED to 1L),
        )
        val harness = SteadfastG2Harness(onRawCursor = { badCursor })
        try {
            harness.queryMediaStoreIdModified()
            fail("missing _ID column must throw IllegalArgumentException (stay fatal), not return null")
        } catch (e: IllegalArgumentException) {
            // Expected — the getColumnIndexOrThrow IAE propagates, not swallowed by the query catch.
        }
    }

    @Test
    fun `SC-G2 healthy cursor returns non-null map (happy path unaffected)`() {
        val goodCursor: Cursor = buildCursor(
            arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATE_MODIFIED),
        )
        val harness = SteadfastG2Harness(onRawCursor = { goodCursor })
        assertNotNull(
            "a healthy query must return a (possibly empty) map, never null",
            harness.queryMediaStoreIdModified(),
        )
    }
}
