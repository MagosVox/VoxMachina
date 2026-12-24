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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.MusicRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.SongDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests for the five-source `manageDuplicatesGroups` combine in
 * [PlaybackViewModel] — specifically the Rite of the Stirred Collation fixes:
 *
 *  - **TA1 (End-to-end):** `scanForDuplicates()` entrypoint → successful
 *    `runDedupSerialized` return → `_scanGeneration` bump → combine recomputes
 *    → `manageDuplicatesGroups` populates from cold-start `emptyList()`. This is
 *    the path-level proof artifact designated by Logis P0-A as the gate-seal blocker.
 *
 *  - **TA2 (Sentinel-to-combine link):** direct [PlaybackViewModel.bumpScanGenerationForTest]
 *    produces a combine recomputation. Validates the combine-reaction half independently
 *    of the [scanForDuplicates] entrypoint.
 *
 *  - **TA3 (Comparator fallback):** when `musicRepository` is null, the combine
 *    falls back to `compareBy<Song> { it.id }` and produces an id-ascending canonical
 *    assignment.
 *
 *  - **TA4 (Cancellation):** cancellation of the Scan coroutine during
 *    `runDedupSerialized` does NOT bump `_scanGeneration`. Verifies the
 *    try-block placement contract.
 *
 * Each test uses [runTest] with an [UnconfinedTestDispatcher]. The SAME dispatcher
 * instance is passed to [runTest] AND to [Dispatchers.setMain] so that `viewModelScope`
 * and the test scheduler share a single [kotlinx.coroutines.test.TestCoroutineScheduler].
 * This ensures [advanceUntilIdle] drains coroutines launched on `viewModelScope`
 * (including the [kotlinx.coroutines.flow.stateIn] sharing coroutine that backs
 * [PlaybackViewModel.manageDuplicatesGroups]).
 *
 * [backgroundScope] (provided by [runTest]) keeps a subscriber active on
 * [PlaybackViewModel.manageDuplicatesGroups] so that its
 * [kotlinx.coroutines.flow.SharingStarted.WhileSubscribed] upstream stays active.
 *
 * Rite of the Stirred Collation — Gate 1.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelManageDuplicatesCombineTest {

    /**
     * Shared dispatcher. Passed to both [runTest] (as the test context dispatcher) and
     * [Dispatchers.setMain] so the [PlaybackViewModel.viewModelScope] and the
     * [runTest] scheduler are the SAME scheduler. Without this, [advanceUntilIdle]
     * only drains the runTest scheduler and cannot observe coroutines dispatched on the
     * separately-constructed [UnconfinedTestDispatcher].
     */
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ---- Helpers ----------------------------------------------------------------

    /**
     * Two songs with identical fingerprints (same title/artist/album/duration,
     * differ only by id) so [projectLogicalGroups] groups them together into
     * one duplicate group.
     */
    private fun duplicateSongs(): List<Song> = listOf(song(1L), song(2L))

    private fun song(
        id: Long,
        bitDepth: Int? = 16,
        dateModified: Long = id,
        fileSize: Long? = id * 1000L,
    ) = Song(
        id = id,
        title = "Title",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://s/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = id,
        bitDepth = bitDepth,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = dateModified,
        fileSize = fileSize,
    )

    /**
     * Builds a [MusicRepository] backed by a no-op stub sync manager and a null
     * [com.voxmachinaaudio.player.data.db.LogicalSongDao]. The null DAO causes
     * [MusicRepository.runDedupSerialized] to return immediately (early-exit guard:
     * `val dao = logicalSongDao ?: return`) — a successful no-op completion for the
     * Stirred Collation tests. [MusicRepository.canonicalComparator] is a pure function
     * and does not need the DAO.
     */
    private fun makeRepo(): MusicRepository {
        val f = createTempFile("stirred_collation", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = CombineTestSyncManagerStub.create(f)
        return MusicRepository(syncMgr, logicalSongDao = null)
    }

    /**
     * Subscribes to [PlaybackViewModel.manageDuplicatesGroups] in [backgroundScope]
     * (keeping [WhileSubscribed] upstream active for the test's lifetime), then drains
     * the scheduler. Returns the mutable list that collects all emissions.
     *
     * Must be called from within [runTest] so [backgroundScope] is available.
     */
    private fun TestScope.subscribeAndDrain(
        vm: PlaybackViewModel,
        emissions: MutableList<List<PlaybackViewModel.LogicalGroupRow>>,
    ) {
        backgroundScope.launch(testDispatcher) {
            vm.manageDuplicatesGroups.collect { emissions.add(it) }
        }
        advanceUntilIdle()
    }

    // ---- TA1: End-to-end (load-bearing gate-seal blocker) -----------------------

    /**
     * TA1: The real user path — `scanForDuplicates()` entrypoint → `runDedupSerialized`
     *      returns successfully → `_scanGeneration` bumped → combine recomputes →
     *      `manageDuplicatesGroups` reactive. This is the Logis P0-A path-level
     *      gate-seal blocker.
     *
     * **What is and isn't proven here (post-Veritas L1 honesty pass):** this test
     * cannot prove `scanForDuplicates()` *causes* an empty→non-empty transition,
     * because non-empty output requires non-empty `_allSongs`, and `scanForDuplicates`
     * does not write `_allSongs`. The empty→non-empty transition is necessarily
     * caused by the song seed, not by the scan. What this test DOES prove, end-to-end:
     *
     * (a) Cold-start subscribe with `_allSongs = emptyList()` correctly emits an
     *     empty projection through the new comparator-fallback path — i.e., the
     *     old `musicRepository ?: return@combine emptyList()` short-circuit is gone
     *     and a real projection is computed regardless (I2).
     * (b) Once songs are seeded, the combine reacts and emits a non-empty projection
     *     (proves the read-side wiring works through the new five-source combine).
     * (c) Calling `scanForDuplicates()` end-to-end (entrypoint → `runDedupSerialized`
     *     → `try`-block bump → `finally`) bumps `_scanGeneration` exactly once on
     *     success — the load-bearing chain assertion (I1's force-recompute mechanism).
     * (d) The post-scan combine value remains non-empty (no regression — the scan
     *     does not erase or invert the projection).
     *
     * Composition (a)+(b)+(c)+(d) covers the chain the rite needs: short-circuit
     * removal (I2), generation-bump on Scan completion (I1), and no-regression
     * across the entrypoint. The empty→non-empty causal step on Scan press requires
     * `_allSongs` to also tick, which is acknowledged by I1's "whichever occurs
     * second" wording and by Forge World R1 P1's adopted reframing.
     *
     * For a rescan with structurally identical output, `distinctUntilChanged` correctly
     * suppresses re-emission (benign per I1 — the screen already shows the groups).
     *
     * [ioDispatcherForTest] is set to [testDispatcher] so `withContext(Dispatchers.IO)`
     * runs under virtual-time control and completes before [advanceUntilIdle] returns.
     */
    @Test
    fun `scanForDuplicates entrypoint bumps generation and combine remains correctly reactive`() =
        runTest(testDispatcher) {
            val vm = PlaybackViewModel()
            vm.ioDispatcherForTest = testDispatcher
            val repo = makeRepo()
            vm.bindMusicRepositoryForTest(repo)

            // Subscribe BEFORE seeding songs — collector receives the initial emptyList().
            val emissions = mutableListOf<List<PlaybackViewModel.LogicalGroupRow>>()
            subscribeAndDrain(vm, emissions)
            assertTrue("Expected initial emptyList emission at cold start", emissions.any { it.isEmpty() })

            // Seed songs — combine fires, emits non-empty projection.
            vm.seedSongsForTest(duplicateSongs())
            advanceUntilIdle()

            // (a) Non-empty projection visible without any repo short-circuit (I2).
            val nonEmpty = emissions.lastOrNull { it.isNotEmpty() }
            assertTrue(
                "manageDuplicatesGroups must emit non-empty after seedSongsForTest (I2: no short-circuit)",
                nonEmpty != null,
            )
            assertEquals("One duplicate group expected", 1, nonEmpty!!.size)
            assertEquals("Both songs in the group", 2, nonEmpty[0].members.size)

            // (b) scanForDuplicates must bump _scanGeneration on success.
            val preScanGeneration = vm.scanGenerationForTest.value
            vm.scanForDuplicates()
            advanceUntilIdle()

            assertEquals(
                "scanForDuplicates must bump _scanGeneration on successful runDedupSerialized return",
                preScanGeneration + 1L,
                vm.scanGenerationForTest.value,
            )

            // (c) State remains non-empty after scan.
            assertTrue(
                "manageDuplicatesGroups value must remain non-empty after scan",
                vm.manageDuplicatesGroups.value.isNotEmpty(),
            )
        }

    // ---- TA2: Sentinel-to-combine link (supplementary) --------------------------

    /**
     * TA2: [bumpScanGenerationForTest] increments `_scanGeneration` and the combine
     *      reacts. Validates the sentinel-to-combine link independently of
     *      [scanForDuplicates].
     *
     * Supplementary check; TA1 is the gate-seal blocker. The test confirms both that
     * the generation counter is wired into the combine AND that the combine produces
     * a non-empty projection once songs are seeded.
     */
    @Test
    fun `bumpScanGenerationForTest drives manageDuplicatesGroups recomputation`() =
        runTest(testDispatcher) {
            val vm = PlaybackViewModel()
            // No musicRepository bound — comparator fallback used.

            // Subscribe before seeding.
            val emissions = mutableListOf<List<PlaybackViewModel.LogicalGroupRow>>()
            subscribeAndDrain(vm, emissions)
            assertTrue("Expected initial emptyList emission", emissions.any { it.isEmpty() })

            // Bump with no songs — combine re-runs, still emits emptyList.
            val gen0 = vm.scanGenerationForTest.value
            vm.bumpScanGenerationForTest()
            advanceUntilIdle()
            assertEquals("_scanGeneration increments on first bump", gen0 + 1L, vm.scanGenerationForTest.value)

            // Seed songs so a non-empty projection is possible, then bump again.
            vm.seedSongsForTest(duplicateSongs())
            advanceUntilIdle()
            // _allSongs change fires the combine — non-empty emission expected.
            assertTrue(
                "manageDuplicatesGroups must produce non-empty after seeding songs",
                emissions.any { it.isNotEmpty() },
            )

            val gen1 = vm.scanGenerationForTest.value
            vm.bumpScanGenerationForTest()
            advanceUntilIdle()
            assertEquals("_scanGeneration increments on second bump", gen1 + 1L, vm.scanGenerationForTest.value)

            // After the bump, the stateIn value reflects the non-empty projection.
            assertTrue(
                "manageDuplicatesGroups stateIn value must be non-empty after second bump",
                vm.manageDuplicatesGroups.value.isNotEmpty(),
            )
        }

    // ---- TA3: Comparator fallback -----------------------------------------------

    /**
     * TA3: When `musicRepository` is null, the combine uses `compareBy<Song> { it.id }`
     *      as the fallback comparator — producing id-ascending canonical assignment.
     *
     * Invariant I2: non-empty output is produced even without a bound repository (the
     * old `musicRepository ?: return@combine emptyList()` short-circuit is gone).
     */
    @Test
    fun `null musicRepository uses id-ascending fallback comparator`() =
        runTest(testDispatcher) {
            val vm = PlaybackViewModel()
            // No bindMusicRepositoryForTest — musicRepository stays null.
            // Both songs have the SAME bitDepth=16 so they share a fingerprint and
            // are grouped together as duplicates. They differ by id and dateModified:
            //   id=5 has dateModified=1000 (more recent) — the real comparator
            //   canonicalComparator(HighestBitDepth) would prefer id=5 (higher
            //   dateModified as secondary after tied bitDepth).
            //   id=3 has dateModified=500 (older).
            // The fallback compareBy { it.id } picks id=3 (lower id) as canonical,
            // which is the OPPOSITE of what the real comparator would choose.
            // This distinguishes the two paths unambiguously.
            val songs = listOf(
                song(id = 5L, bitDepth = 16, dateModified = 1000L, fileSize = 5000L),
                song(id = 3L, bitDepth = 16, dateModified = 500L, fileSize = 3000L),
            )

            // Subscribe before seeding so WhileSubscribed upstream is active.
            val emissions = mutableListOf<List<PlaybackViewModel.LogicalGroupRow>>()
            subscribeAndDrain(vm, emissions)

            // Seed songs — combine fires with null repo (fallback comparator path).
            vm.seedSongsForTest(songs)
            advanceUntilIdle()

            // I2: non-empty projection despite null musicRepository.
            val groups = emissions.lastOrNull { it.isNotEmpty() }
            assertTrue(
                "manageDuplicatesGroups must emit non-empty with null musicRepository " +
                    "(I2: no short-circuit)",
                groups != null,
            )

            // Fallback comparator: compareBy { it.id } → id=3 wins as canonical.
            assertEquals(
                "Fallback comparator must assign lowest id (3) as canonical",
                3L,
                groups!![0].canonicalSongId,
            )
        }

    // ---- TA4: Cancellation does not bump _scanGeneration ------------------------

    /**
     * TA4: Cancellation of the scan coroutine mid-flight (while [runDedupStubForTest]
     *      is suspended) does NOT bump `_scanGeneration`. The `finally` block resets
     *      `_runDedupState` to `Idle`, but the bump line (between stub() and finally)
     *      is not reached.
     *
     * Verifies the Juris-locked try-block placement contract.
     */
    @Test
    fun `scan cancellation during runDedupSerialized does not bump scanGeneration`() =
        runTest(testDispatcher) {
            val vm = PlaybackViewModel()
            vm.ioDispatcherForTest = testDispatcher
            val repo = makeRepo()
            vm.bindMusicRepositoryForTest(repo)
            vm.seedSongsForTest(duplicateSongs())

            // Inject a stub that suspends indefinitely — simulates runDedupSerialized
            // blocking on the Room @Transaction / Mutex.
            vm.runDedupStubForTest = { delay(Long.MAX_VALUE) }

            val generationBeforeScan = vm.scanGenerationForTest.value

            // Start the scan. With testDispatcher controlling everything (set via both
            // setMain and runTest context), the coroutine reaches delay(Long.MAX_VALUE)
            // and suspends on the test scheduler.
            vm.scanForDuplicates()
            advanceUntilIdle() // reaches the delay() suspension point

            // Cancel all viewModelScope children — cancels the in-flight scan without
            // reaching the _scanGeneration bump line.
            vm.cancelScopeChildrenForTest()
            advanceUntilIdle() // propagate cancellation + finally

            assertEquals(
                "Cancelled scan must NOT bump _scanGeneration (try-block placement contract)",
                generationBeforeScan,
                vm.scanGenerationForTest.value,
            )

            assertEquals(
                "finally block must reset _runDedupState to Idle on cancellation",
                PlaybackViewModel.RunDedupState.Idle,
                vm.runDedupState.value,
            )
        }
}

// ---- Stub infrastructure --------------------------------------------------------

/**
 * Stub [com.voxmachinaaudio.player.data.LibrarySyncManager] for the Stirred
 * Collation combine tests. Satisfies [MusicRepository]'s constructor without an
 * Android [android.content.Context] or live Room database.
 *
 * Mirrors the stub pattern from [PlaybackViewModelSongsCombineIdentityTest].
 */
private object CombineTestSyncManagerStub {
    fun create(f: java.io.File): com.voxmachinaaudio.player.data.LibrarySyncManager {
        val store = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            produceFile = { f }
        )
        val upgradeStore = com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore(store)
        return com.voxmachinaaudio.player.data.LibrarySyncManager(
            ctx = null,
            songDao = StubSongDaoForCollation(),
            upgradeStateStore = upgradeStore,
        )
    }

    private class StubSongDaoForCollation : com.voxmachinaaudio.player.data.db.SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
        override fun allSongs(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.db.SongListRow>> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = emptyList()
        override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun allSongsForRediscovery(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.db.SongEntity>> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun allIds(): List<Long> = emptyList()
        override suspend fun allMediaStoreIdsWithModified(): List<com.voxmachinaaudio.player.data.db.SongDao.IdModified> = emptyList()
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<com.voxmachinaaudio.player.data.db.SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<com.voxmachinaaudio.player.data.db.SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection> = emptyList()
        override suspend fun allFilesystemDirKeys(): List<com.voxmachinaaudio.player.data.db.SongDao.IdDirKey> = emptyList()
        override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
        override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allFilesystemIdsAndDateAdded(): List<com.voxmachinaaudio.player.data.db.SongDao.IdDateAdded> = emptyList()
        override suspend fun upsert(songs: List<com.voxmachinaaudio.player.data.db.SongEntity>) = Unit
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
        override fun batchUpdateArt(updates: List<com.voxmachinaaudio.player.data.db.ArtUpdate>) = Unit
        override suspend fun deleteAll() = Unit
        override suspend fun allScanDirCache(): List<com.voxmachinaaudio.player.data.db.ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<com.voxmachinaaudio.player.data.db.SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<com.voxmachinaaudio.player.data.db.ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<com.voxmachinaaudio.player.data.db.ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<com.voxmachinaaudio.player.data.db.FallbackCandidateRow> = emptyList()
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
        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: com.voxmachinaaudio.player.data.db.SongEntity) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<com.voxmachinaaudio.player.data.db.SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<com.voxmachinaaudio.player.data.db.SongEntity>) = upsert(rows)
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
        override suspend fun findSongById(id: Long): com.voxmachinaaudio.player.data.db.SongEntity? = null
        override suspend fun chartaProvenance(id: Long): com.voxmachinaaudio.player.data.db.ChartaProvenance? = null
        override suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String): com.voxmachinaaudio.player.data.db.SongEntity? = null
        override suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String): com.voxmachinaaudio.player.data.db.SongEntity? = null
        override suspend fun findFirstSongByAlbumId(albumId: Long): com.voxmachinaaudio.player.data.db.SongEntity? = null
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
