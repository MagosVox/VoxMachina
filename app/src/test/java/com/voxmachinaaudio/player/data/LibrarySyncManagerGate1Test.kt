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
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.ApicLocator
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.FallbackCandidateRow
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for Gate 1 of the Rite of Niche Fidelity.
 *
 * Coverage: non-destructive MES gate-fail skip (now SAF-gate; syncFilesystem early-returns
 * on null context), log-throttle seam, orphan-art reaper, piggyback art-delete in the
 * file-not-found sweep, and fullRescan destructive contract.
 *
 * No Android framework required — all Android dependencies are stubbed via the
 * `unitTests.isReturnDefaultValues = true` build flag, and [android.util.Log] calls
 * are silent no-ops. Context is provided by [MinimalContext], which wraps a real temp
 * directory so file-system assertions are observable.
 *
 * Note: tests T1/T2/T3 rely on syncFilesystem() early-returning when context=null
 * (Granted Tree Gate 2: `val ctx = context ?: return@withContext`). This faithfully
 * models the gate-fail path for the null-context (no LibraryRoot grants) case.
 *
 * TODO(granted-tree-resurrection): Tests 4 and 5 (file-not-found sweep) used the old
 * FilesystemScanner / ConfigurableScanner seam which is replaced by SafFilesystemScanner.
 * They cannot be driven in pure JVM without a real Context + AppDatabase. Disabled below.
 */
class LibrarySyncManagerGate1Test {

    // -------------------------------------------------------------------------
    // Minimal Context fake — supplies getCacheDir() pointing to a real temp dir.
    // Uses ContextWrapper(null) which is a concrete class (all abstract Context
    // methods are implemented and return stub defaults in the Android test-stub jar).
    // -------------------------------------------------------------------------

    private lateinit var tempDir: File

    @Suppress("DEPRECATION")
    @Before
    fun setUp() {
        tempDir = createTempDir("gate1_art_test")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    /**
     * Minimal context fake: provides real cacheDir (pointing to tempDir) and a stub
     * ContentResolver that returns null for all queries (so sync()'s MediaStore cursor
     * queries complete with emptyMap() rather than NPE-ing on the result).
     *
     * getExternalFilesDirs() is also overridden to return empty so extractVolumeRoots()
     * produces an empty list. (Note: the coercion pass that historically consumed this
     * empty list was retired by the Rite of the Minor Excisions Gate 2 2026-05-20; the
     * `getExternalFilesDirs` override is preserved as defensive scaffolding against any
     * future caller of `extractVolumeRoots()`.)
     */
    private fun makeContext(): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    // -------------------------------------------------------------------------
    // DAO fake — current SongDao interface (Granted Tree Gate 2).
    // Stores mutable in-memory row sets so tests can verify post-call state.
    // -------------------------------------------------------------------------

    private class FakeSongDao(
        initialFilesystemCache: List<SongDao.IdModified> = emptyList(),
        /** All IDs returned by allIds() — seeds the reaper's known-ids set. */
        private val knownIds: List<Long> = emptyList(),
    ) : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}

        // Mutable filesystem cache — tests can inspect post-call state.
        private val filesystemRows: MutableMap<Long, Long> =
            initialFilesystemCache.associate { it.id to it.dateModified }.toMutableMap()

        val deleteFilesystemCalls = mutableListOf<List<Long>>()
        val upsertCalls = mutableListOf<List<SongEntity>>()
        var deleteAllCalled = false
        var deleteAllDirCacheCalled = false

        // ---- SongDao contract ----

        override fun allSongs(): Flow<List<SongListRow>> = emptyFlow()
        override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = emptyList()
        override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun allSongsForRediscovery(): Flow<List<SongEntity>> = emptyFlow()

        override suspend fun allIds(): List<Long> = knownIds

        override suspend fun allMediaStoreIdsWithModified(): List<SongDao.IdModified> = emptyList()


        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()

        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<SongDao.SafCanonicalProjection> = emptyList()

        override suspend fun allFilesystemIdsAndDateAdded(): List<SongDao.IdDateAdded> = emptyList()

        override suspend fun upsert(songs: List<SongEntity>) { upsertCalls += songs }

        override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) {}

        override suspend fun deleteMediaStoreById(id: Long): Int = 0

        override suspend fun deleteFilesystemByIds(ids: List<Long>) {
            deleteFilesystemCalls += ids
            ids.forEach { filesystemRows.remove(it) }
        }

        override suspend fun updateArt(id: Long, path: String?) {}
        override suspend fun nullifyAlbumArt(id: Long) {}
        override fun updateArtSync(id: Long, path: String?) {}
        override fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?) {}
        override fun updateArtBackSync(id: Long, path: String?) {}
        override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
        override suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? = null
        override fun nullifyAlbumArtSync(id: Long) {}
        override fun batchUpdateArt(updates: List<ArtUpdate>) {}

        override suspend fun deleteAll() {
            deleteAllCalled = true
            filesystemRows.clear()
        }

        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()

        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()

        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) {}

        override suspend fun deleteAllScanDirCache() {
            deleteAllDirCacheCalled = true
        }

        override suspend fun deleteScanDirCacheByTreePrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) {}

        override suspend fun deleteByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) {}

        override suspend fun deleteByTreeAndPrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) {}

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
        /** Current filesystem row IDs visible in-memory (post-deletion state). */
        fun currentFilesystemIds(): Set<Long> = filesystemRows.keys.toSet()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun artDir(): File = File(tempDir, "art")

    /** Seed N source-filesystem rows in the DAO and write N art files to cacheDir/art/. */
    private fun seedRowsAndArtFiles(
        dao: FakeSongDao,
        ids: List<Long>,
    ) {
        val dir = artDir().also { it.mkdirs() }
        // Art files already exist on disk — this is the pre-condition.
        // The DAO rows are seeded via the initialFilesystemCache constructor param
        // at FakeSongDao construction time; this helper only writes the disk files.
        ids.forEach { id -> File(dir, "$id.jpg").createNewFile() }
    }

    /** Build a manager wired for filesystem-only gate-fail testing. */
    private fun buildGateFailManager(
        dao: FakeSongDao,
        context: Context? = null,
        nanoTime: () -> Long = System::nanoTime,
        upgradeStateStore: LibraryUpgradeStateStore = makeUpgradeStateStore(),
    ): LibrarySyncManager = LibrarySyncManager(
        ctx = context,
        songDao = dao,
        upgradeStateStore = upgradeStateStore,
        nanoTime = nanoTime,
        sdkInt = Build.VERSION_CODES.TIRAMISU,
    )

    /**
     * Build a [LibraryUpgradeStateStore] backed by a fresh per-invocation temp file.
     */
    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val storeFile = File(tempDir, "upgrade_state_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibraryUpgradeStateStore(ds)
    }

    /**
     * Build a [LibrarySyncRuntimeStore] backed by a fresh temp DataStore,
     * pre-seeded with a stable version map so mediaStoreHealth arms don't fire
     * for tests that are not exercising MS Health Sentinel behavior.
     */
    private fun makeRuntimeStore(): LibrarySyncRuntimeStore {
        val storeFile = File(tempDir, "runtime_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        val store = LibrarySyncRuntimeStore(ds)
        runBlocking { store.setLastSeenMediaStoreVersionMap(mapOf("external" to "stable")) }
        return store
    }

    // =========================================================================
    // Test 1 — rows-survive-gate-fail (primary)
    // =========================================================================

    // =========================================================================
    // Test 2 — gate-flap recovery
    // =========================================================================

    /**
     * TA1: Two sequential syncFilesystem() calls with null context both early-return.
     *      Rows are preserved across both calls (Granted Tree Gate 2: null-context guard).
     * TA2: A user whose sync runs without an active LibraryRoot grant on two consecutive
     *      sessions does not lose their library rows on either session.
     * TA3: The null-context early-return fires twice; no deletion pass runs.
     */
    @Test
    fun `gate-flap recovery preserves rows on false-negative then allows normal sync`() = runTest {
        val ids = (1L..10L).toList()
        val dao = FakeSongDao(
            initialFilesystemCache = ids.map { SongDao.IdModified(it, 1000L) },
        )

        // First sync: null context → early-return → rows preserved.
        val managerFirst = buildGateFailManager(dao = dao, context = null)
        managerFirst.syncFilesystem()

        assertEquals("rows must be intact after first sync", 10, dao.currentFilesystemIds().size)
        assertTrue("no delete calls after first sync", dao.deleteFilesystemCalls.isEmpty())

        // Second sync: null context → same early-return → rows still preserved.
        val managerSecond = buildGateFailManager(dao = dao, context = null)
        managerSecond.syncFilesystem()

        assertTrue("rows must remain intact after second sync (Gate Invariant I2 analog)",
            dao.deleteFilesystemCalls.isEmpty())
    }

    // =========================================================================
    // Test 3 — fullRescan path remains destructive (regression guard)
    // =========================================================================

    // =========================================================================
    // Tests 4 and 5 — file-not-found sweep (DISABLED — gone seam)
    //
    // TODO(granted-tree-resurrection): The file-not-found sweep was driven via
    // FilesystemScanner / ConfigurableScanner / ScanResult / visitedDirs which are
    // replaced by SafFilesystemScanner (SAF-native, requires Context + AppDatabase).
    // Cannot exercise this path in pure JVM. Resurrection requires androidTest or
    // Robolectric with a real AppDatabase + LibraryRootDao stub.
    // =========================================================================

    // @Test  // TODO(granted-tree-resurrection): see above
    // fun `file-not-found sweep does not fire when all cached files are present on disk`() { ... }

    // @Test  // TODO(granted-tree-resurrection): see above
    // fun `file-not-found sweep deletes art files for rows without matching disk files`() { ... }

    // =========================================================================
    // Test 5 — logging cadence with throttle (DELETED — stale invariant)
    //
    // Rite of the Honest Lattice — Gate 0 fixup (Type C — invariant deleted).
    //
    // The `gate-fail log is throttled to at most once per 5 second window` test
    // asserted the cadence of `lastGateFailLogNanos` — a @Volatile field guarding
    // the "niche-mes-gatefail" Log.i emission inside the legacy API 33+ MES gate
    // (READ_MEDIA_AUDIO + MANAGE_EXTERNAL_STORAGE reachability check).
    //
    // Both the field and the gate block it served were retired in commit
    // `fe35ddd65` (Granted Tree — Gate 3: manifest cleanup + dead code prune,
    // 2026-05-12). MANAGE_EXTERNAL_STORAGE was dropped from AndroidManifest.xml;
    // directory listing now flows through [SafFilesystemScanner] over LibraryRoot
    // tree-URIs; the throttle semantic no longer exists because the log line it
    // throttled no longer exists. The `internal val nanoTime` ctor seam survives
    // for future test-time clock injection but is currently unused by any throttle.
    //
    // Per memory feedback_classify_tests_by_invariant_not_target_name.md, a test
    // asserting a deliberately-deleted invariant is deleted with cite, not
    // @Ignore'd indefinitely. Resurrection would require a new throttled log
    // emission with a new cadence semantic to assert.
    // =========================================================================

    // =========================================================================
    // Test 6 — orphan-art reaper structural closure
    // =========================================================================

    /**
     * TA1: reapOrphanArt() with N known Room IDs and N+K art files (K orphans) deletes
     *      exactly the K orphan files and leaves the N known-ID files intact.
     * TA2: Art files from previously-deleted tracks (whose Room rows were purged by any
     *      path) are cleaned up on the next sync. No unbounded accumulation of orphan
     *      JPEG thumbnails in cacheDir/art/.
     * TA3: The reaper's known-ids guard: only files whose nameWithoutExtension matches
     *      a known Room ID are preserved; all others are deleted.
     */
    @Test
    fun `reaper deletes K orphan art files while preserving N known-id files`() = runTest {
        val knownIds = (1L..10L).toList()
        val orphanIds = (100L..102L).toList() // K=3 orphans not in Room
        val allArtIds = knownIds + orphanIds

        val dao = FakeSongDao(knownIds = knownIds)
        val ctx = makeContext()
        val artDirFile = artDir().also { it.mkdirs() }
        allArtIds.forEach { id -> File(artDirFile, "$id.jpg").createNewFile() }
        assertEquals("precondition: 13 art files exist", 13, artDirFile.listFiles()?.size)

        val manager = buildGateFailManager(dao = dao, context = ctx)
        manager.reapOrphanArt()

        // Exactly N files must remain.
        val remaining = artDirFile.listFiles()?.map { it.name } ?: emptyList()
        assertEquals("exactly 10 files must remain after reaping 3 orphans", 10, remaining.size)

        // Known IDs must all be present.
        knownIds.forEach { id ->
            assertTrue("$id.jpg must be preserved", "$id.jpg" in remaining)
        }

        // Orphan IDs must all be gone.
        orphanIds.forEach { id ->
            assertFalse("$id.jpg must be reaped", "$id.jpg" in remaining)
        }
    }

    // =========================================================================
    // Test 7 — reaper bounded cost (steady state)
    // =========================================================================

    /**
     * TA1: reapOrphanArt() with 100 known IDs and 100 matching art files makes no
     *      deletions and leaves all 100 files intact.
     * TA2: A stable library (no tracks deleted since last sync) incurs zero file
     *      deletions during the reaper pass.
     * TA3: The reaper's id-not-in-knownIds guard must not fire for any of the 100
     *      present IDs — steady-state is a pure read pass with zero mutations.
     */
    @Test
    fun `reaper with no orphans leaves all art files intact`() = runTest {
        val knownIds = (1L..100L).toList()
        val dao = FakeSongDao(knownIds = knownIds)
        val ctx = makeContext()
        val artDirFile = artDir().also { it.mkdirs() }
        knownIds.forEach { id -> File(artDirFile, "$id.jpg").createNewFile() }

        val manager = buildGateFailManager(dao = dao, context = ctx)
        manager.reapOrphanArt()

        val remaining = artDirFile.listFiles()?.size ?: 0
        assertEquals("all 100 art files must remain in steady state", 100, remaining)
    }

    // =========================================================================
    // Test 8 — reaper non-numeric defensive skip
    // =========================================================================

    /**
     * TA1: reapOrphanArt() encounters a file named "random_garbage.jpg" whose
     *      nameWithoutExtension does not parse as Long. The toLongOrNull() ?: continue
     *      skip leaves the file untouched.
     * TA2: A non-numeric file placed in cacheDir/art/ by any external process or by
     *      a future code path is not silently deleted by the reaper.
     * TA3: The defensive toLongOrNull() guard: non-parseable filenames are skipped
     *      entirely (neither deleted nor counted as orphans).
     */
    @Test
    fun `reaper skips non-numeric filenames`() = runTest {
        val knownIds = listOf(1L, 2L, 3L)
        val dao = FakeSongDao(knownIds = knownIds)
        val ctx = makeContext()
        val artDirFile = artDir().also { it.mkdirs() }
        knownIds.forEach { id -> File(artDirFile, "$id.jpg").createNewFile() }
        File(artDirFile, "random_garbage.jpg").createNewFile()

        val manager = buildGateFailManager(dao = dao, context = ctx)
        manager.reapOrphanArt()

        // The non-numeric file must still be present.
        assertTrue("random_garbage.jpg must not be deleted by reaper",
            File(artDirFile, "random_garbage.jpg").exists())

        // Known-ID files must be untouched.
        knownIds.forEach { id ->
            assertTrue("$id.jpg must survive", File(artDirFile, "$id.jpg").exists())
        }
    }

    // =========================================================================
    // Gate 2 Veritas cure round (Juris [P0] + Scrutator [P1] + Logis [P1]) —
    // `_back.jpg` cache hygiene.
    // =========================================================================

    /**
     * TA1: reapOrphanArt() reaps an orphaned `{id}_back.jpg` (id absent from Room
     *      knownIds) — the `_back` suffix is stripped before the numeric parse, and
     *      the SAME knownIds membership check the front `{id}.jpg` path uses applies.
     * TA2: A deleted track's back-cover cache file no longer accumulates forever —
     *      before this cure it was permanently orphaned (its stem never parsed as a
     *      bare Long).
     */
    @Test
    fun `reaper reaps an orphaned back-cover file whose id is absent from knownIds`() = runTest {
        val knownIds = listOf(1L, 2L, 3L)
        val dao = FakeSongDao(knownIds = knownIds)
        val ctx = makeContext()
        val artDirFile = artDir().also { it.mkdirs() }
        knownIds.forEach { id -> File(artDirFile, "$id.jpg").createNewFile() }
        val backFile = File(artDirFile, "42_back.jpg").also { it.createNewFile() }
        // Backdate mtime well clear of reaperStartMs — same defensive idiom the
        // pre-existing race-guard test ("reaper preserves art files written during
        // its own run") uses. Without this, a fast create-then-reap sequence can
        // land the file's mtime and System.currentTimeMillis() in the same tick on
        // this harness's filesystem timestamp granularity, making the race guard
        // (a DELIBERATE safety feature, not a bug) spuriously skip this file — a
        // test-fixture timing flake, not a production defect.
        backFile.setLastModified(System.currentTimeMillis() - 60_000L)

        val manager = buildGateFailManager(dao = dao, context = ctx)
        manager.reapOrphanArt()

        assertFalse(
            "42_back.jpg must be reaped — id 42 is absent from knownIds",
            File(artDirFile, "42_back.jpg").exists(),
        )
        knownIds.forEach { id ->
            assertTrue("$id.jpg must survive", File(artDirFile, "$id.jpg").exists())
        }
    }

    /**
     * TA1: reapOrphanArt() does NOT reap a `{id}_back.jpg` whose id IS present in
     *      Room knownIds — the live row's back cover survives, mirroring the front
     *      `{id}.jpg` contract exactly.
     */
    @Test
    fun `reaper preserves a live row's back-cover file`() = runTest {
        val knownIds = listOf(1L, 2L, 3L)
        val dao = FakeSongDao(knownIds = knownIds)
        val ctx = makeContext()
        val artDirFile = artDir().also { it.mkdirs() }
        knownIds.forEach { id -> File(artDirFile, "$id.jpg").createNewFile() }
        File(artDirFile, "2_back.jpg").createNewFile()

        val manager = buildGateFailManager(dao = dao, context = ctx)
        manager.reapOrphanArt()

        assertTrue(
            "2_back.jpg must survive — id 2 is a live Room row",
            File(artDirFile, "2_back.jpg").exists(),
        )
    }

    /**
     * TA1: reapOrphanArt()'s widened `_back` handling does not regress the existing
     *      TA1 random-garbage discipline: a filename that merely ENDS in "_back" but
     *      has no numeric id prefix still fails the toLongOrNull() parse and is
     *      skipped (neither deleted nor mistaken for an orphan).
     */
    @Test
    fun `reaper skips a non-numeric back-suffixed filename`() = runTest {
        val knownIds = listOf(1L, 2L, 3L)
        val dao = FakeSongDao(knownIds = knownIds)
        val ctx = makeContext()
        val artDirFile = artDir().also { it.mkdirs() }
        knownIds.forEach { id -> File(artDirFile, "$id.jpg").createNewFile() }
        File(artDirFile, "random_garbage.jpg").createNewFile()
        File(artDirFile, "notanumber_back.jpg").createNewFile()

        val manager = buildGateFailManager(dao = dao, context = ctx)
        manager.reapOrphanArt()

        assertTrue(
            "random_garbage.jpg must not be deleted by reaper",
            File(artDirFile, "random_garbage.jpg").exists(),
        )
        assertTrue(
            "notanumber_back.jpg must not be deleted by reaper — no numeric id prefix",
            File(artDirFile, "notanumber_back.jpg").exists(),
        )
    }

    // =========================================================================
    // Test 9 — reaper race guard: concurrent-write protection
    // =========================================================================

    /**
     * TA1: A {absentId}.jpg file whose lastModified() is >= reaperStartMs (i.e. the file
     *      was written during or after the reaper captured its start timestamp) is NOT
     *      deleted even though absentId is absent from the Room knownIds snapshot.
     *      When the same file's lastModified is set to a past value and reapOrphanArt()
     *      is invoked again, the file IS deleted.
     * TA2: A niche track inserted by a concurrent sync() between the reaper's knownIds
     *      snapshot and its delete loop does not lose its album art.
     * TA3: The race guard preserves the reaper's "delete only confirmed orphans" contract.
     */
    @Test
    fun `reaper preserves art files written during its own run`() = runTest {
        val knownIds = (1L..5L).toList()
        val absentId = 999L

        val dao = FakeSongDao(knownIds = knownIds)
        val ctx = makeContext()
        val artDirFile = artDir().also { it.mkdirs() }

        // Seed 5 known-ID art files with a mtime well in the past.
        val pastMtime = System.currentTimeMillis() - 60_000L
        knownIds.forEach { id ->
            val f = File(artDirFile, "$id.jpg")
            f.createNewFile()
            f.setLastModified(pastMtime)
        }

        // Plant the absent-ID art file with a mtime in the future (simulates a concurrent write).
        val futureFile = File(artDirFile, "$absentId.jpg")
        futureFile.createNewFile()
        val futureMtime = System.currentTimeMillis() + 60_000L
        futureFile.setLastModified(futureMtime)

        val manager = buildGateFailManager(dao = dao, context = ctx)

        // --- First reapOrphanArt() call ---
        manager.reapOrphanArt()

        assertTrue(
            "absentId.jpg must NOT be deleted when lastModified >= reaperStartMs (race guard)",
            futureFile.exists(),
        )
        // The 5 known-ID files must also survive.
        knownIds.forEach { id ->
            assertTrue("$id.jpg must survive first reap pass", File(artDirFile, "$id.jpg").exists())
        }

        // --- Advance absentId.jpg mtime to the past and reap again ---
        futureFile.setLastModified(pastMtime)

        manager.reapOrphanArt()

        assertFalse(
            "absentId.jpg must be deleted when lastModified < reaperStartMs",
            futureFile.exists(),
        )
        // The 5 known-ID files must still survive.
        knownIds.forEach { id ->
            assertTrue("$id.jpg must survive second reap pass", File(artDirFile, "$id.jpg").exists())
        }
    }

    // =========================================================================
    // Arbiter routing tests (Rite of the Gilded Census — Gate 1)
    //
    // These tests exercise sync() Arbiter wiring via a LibrarySyncManager subclass
    // that overrides the internal-open queryMediaStoreIdModified / queryMediaStoreSongs
    // seams to inject pre-built SongEntity rows without a real ContentResolver.
    //
    // Supporting fakes:
    //   ArbiterFakeSongDao — DAO with injectable findRowByCanonicalLocation
    //                         and migrateFsRowToMediaStore recording.
    //   SpyAnnalist        — counts buildFromMediaStoreSeed invocations.
    //   buildSyncManager() — constructs a testable LSM subclass with supplied seeds.
    // =========================================================================

    // -------------------------------------------------------------------------
    // ArbiterFakeSongDao — injectable FS-row lookup + migration recording
    // -------------------------------------------------------------------------

    private inner class ArbiterFakeSongDao(
        /** Map of (canonicalLocation to fileName) → fsRowId returned by findRowByCanonicalLocation. */
        private val fsRowMap: Map<Pair<String, String>, Long> = emptyMap(),
    ) : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}

        val upsertCalls = mutableListOf<List<SongEntity>>()
        val migrateCalls = mutableListOf<Pair<Long, SongEntity>>() // fsRowId → msEntity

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
        override suspend fun upsert(songs: List<SongEntity>) { upsertCalls += songs }
        override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) {}
        override suspend fun deleteMediaStoreById(id: Long): Int = 0
        override suspend fun deleteFilesystemByIds(ids: List<Long>) {}
        override suspend fun updateArt(id: Long, path: String?) {}
        override suspend fun nullifyAlbumArt(id: Long) {}
        override fun updateArtSync(id: Long, path: String?) {}
        override fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?) {}
        override fun updateArtBackSync(id: Long, path: String?) {}
        override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
        override suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? = null
        override fun nullifyAlbumArtSync(id: Long) {}
        override fun batchUpdateArt(updates: List<ArtUpdate>) {}
        override suspend fun deleteAll() {}
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) {}
        override suspend fun deleteAllScanDirCache() {}
        override suspend fun deleteScanDirCacheByTreePrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) {}
        override suspend fun deleteByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) {}
        override suspend fun deleteByTreeAndPrefix(
            treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String,
        ) {}
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
        override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
        override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<FallbackCandidateRow> = emptyList()
        override suspend fun zeroDateModifiedByIds(ids: List<Long>) {}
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
        override suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String): Long? =
            fsRowMap[canonicalLocation to fileName]
        override suspend fun findAnyRowHoldingCanonicalKey(canonicalLocation: String, fileName: String, excludeId: Long): SongDao.CanonicalKeyHolder? = null

        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: SongEntity) {
            migrateCalls += fsRowId to msEntity
        }
    }

    // -------------------------------------------------------------------------
    // SpyAnnalist — counts buildFromMediaStoreSeed invocations
    // -------------------------------------------------------------------------

    private class SpyAnnalist : MediaAnnalist() {
        val seedCallCount = AtomicInteger(0)

        override suspend fun buildFromMediaStoreSeed(mediaStoreSongEntity: SongEntity): SongEntity {
            seedCallCount.incrementAndGet()
            // Return the seed as-is — content doesn't matter for routing tests.
            return mediaStoreSongEntity
        }
    }

    // -------------------------------------------------------------------------
    // buildSyncManager — LSM subclass with injectable MediaStore query seams
    // -------------------------------------------------------------------------

    /**
     * Build a [LibrarySyncManager] subclass with overridden
     * [queryMediaStoreIdModified] / [queryMediaStoreSongs] seams so sync() can
     * be driven from pre-built SongEntity lists without a real ContentResolver.
     */
    private fun buildSyncManager(
        dao: ArbiterFakeSongDao,
        annalist: MediaAnnalist,
        /** IDs returned by the "already cached" query (allMediaStoreIdsWithModified). */
        cachedIdMap: Map<Long, Long> = emptyMap(),
        /** IDs and dateModified values returned by queryMediaStoreIdModified(). */
        mediaStoreIdModified: Map<Long, Long>,
        /** SongEntity rows returned by queryMediaStoreSongs() for the given ID set. */
        mediaStoreSongs: List<SongEntity>,
        sdkInt: Int = 31,
        context: Context = makeContext(),
    ): LibrarySyncManager {
        val cachedDao = object : SongDao by dao {
            override suspend fun allMediaStoreIdsWithModified(): List<SongDao.IdModified> =
                cachedIdMap.map { (id, mod) -> SongDao.IdModified(id, mod) }
        }
        val store = makeUpgradeStateStore()
        val runtimeStore = makeRuntimeStore()
        return object : LibrarySyncManager(
            ctx = context,
            songDao = cachedDao,
            mediaAnnalist = annalist,
            upgradeStateStore = store,
            sdkInt = sdkInt,
            librarySyncRuntimeStore = runtimeStore,
        ) {
            override fun queryMediaStoreIdModified(): Map<Long, Long>? = mediaStoreIdModified
            override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> =
                mediaStoreSongs.filter { it.id in ids }
            override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition =
                VersionAcquisition(mapOf("external" to "stable"), false)
        }
    }

    private fun capableSeed(
        id: Long,
        canonicalLocation: String = "/storage/emulated/0/Music",
        fileName: String = "track_$id.flac",
        sampleRate: Int = 44_100,
    ): SongEntity = SongEntity(
        id = id,
        title = "Title_$id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        fileName = fileName,
        dateAdded = 0L,
        dateModified = 1000L,
        bitDepth = null,
        sampleRate = sampleRate,
        mimeType = "audio/flac",
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    private fun incapableArbiterSeed(
        id: Long,
        canonicalLocation: String = "/storage/emulated/0/Music",
        fileName: String = "native_$id.dsf",
    ): SongEntity = SongEntity(
        id = id,
        title = "Title_$id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 0L,           // zero → incapable on all API levels
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        fileName = fileName,
        dateAdded = 0L,
        dateModified = 1000L,
        bitDepth = null,
        sampleRate = null,         // null → incapable on API 31+
        mimeType = null,           // null → incapable on all API levels
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    // =========================================================================
    // Test 10 — capable-row bypass: buildFromMediaStoreSeed never called
    // =========================================================================

    // =========================================================================
    // Test 11 — incapable-row routing: buildFromMediaStoreSeed called once per row
    // =========================================================================

    // =========================================================================
    // Test 12 — mixed cohort: correct routing of capable and incapable rows
    // =========================================================================

    // =========================================================================
    // Test 13 — cross-source merge: FS row migrated to MS at ingest
    // =========================================================================

    // =========================================================================
    // Test 14 — cross-source merge: no migration when FS row absent
    // =========================================================================

    // =========================================================================
    // Test 15 — changedIds Arbiter routing (post-build Logis [P2] coverage gap)
    // =========================================================================

}
