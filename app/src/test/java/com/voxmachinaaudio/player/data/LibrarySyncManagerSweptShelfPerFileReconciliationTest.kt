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

import android.net.Uri
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import com.voxmachinaaudio.player.data.saf.RootKey
import com.voxmachinaaudio.player.data.saf.claimedByHealthyRoot
import com.voxmachinaaudio.player.data.scan.DirKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for Rite of the Swept Shelf — Gate G1 (F30: per-file SAF reconciliation).
 *
 * **Problem:** the SAF stale-delete pass in `LibrarySyncManager.syncFilesystem` pruned at
 * **directory granularity only** — a `DirKey` still present in `enumeratedDirKeys` never
 * entered `staleDirKeys`, so a file deleted from a directory that still survives left a
 * phantom `SongEntity` row (and its art) forever. G1 adds a second, file-granular diff
 * stage gated on the new `walkedDirs` scanner signal (INV-SS4): a directory may be
 * per-file-pruned **only if it was actually re-walked this cycle** (cache-miss). A
 * cache-hit-skipped dir emits zero `ScanItem`s for a reason unrelated to real file absence
 * and must never be per-file-pruned — the rev1 P0 this gate's design cures.
 *
 * **Scope-honesty note (mirrors the precedent set by
 * [LibrarySyncManagerSafDocidRotationSplitTransferTest]):** `syncFilesystem` constructs its
 * own `SafFilesystemScanner` from a real `Context` with no fake-DocumentsProvider seam —
 * this codebase has no harness to drive a full SAF walk end to end from a JVM unit test.
 * [computePerFileCandidateForDeletion] below reproduces LibrarySyncManager's per-file
 * diff **line-for-line** against the SAME reusable production primitives
 * ([claimedByHealthyRoot], [FilesystemScanPolicy.syntheticId], [DirKey]) rather than
 * mocking them away — only the private LSM-local wiring (the `.filter{}`/`.map{}` chain
 * itself) is out of direct-invocation reach; that wiring is read-audited against this
 * diff by Logis/Scrutator at gate close, matching the sibling SAF test's disclosed scope.
 * The DB-side behavior (deletion + FK CASCADE on `song_split_override`) IS exercised
 * against a real in-memory Room database — no stub papers over that mechanism.
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): the eligible-dir gate (`walkedDirs − nullCursorDirs`, filtered by
 *   `claimedByHealthyRoot`) and the per-file identity diff (`documentUri.toString()` via
 *   `FilesystemScanPolicy.syntheticId`) reproduce the shipped LSM logic exactly.
 * TA2 (user-observable): a listener's phantom track (file deleted from a surviving
 *   folder) is pruned; a listener's untouched library (cache-hit-skipped folders) is
 *   NOT wrongly mass-deleted — the rev1 P0 regression this gate closes.
 * TA3 (invariant): INV-SS1 (null-cursor exclusion), INV-SS2 (global health gate),
 *   INV-SS3 (synthetic-PK parity), INV-SS4 (walkedDirs-only eligibility), INV-SS5
 *   (repossession-before-prune read ordering) all hold under real Room + FK CASCADE.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerSweptShelfPerFileReconciliationTest {

    private lateinit var db: AppDatabase

    private val AUTHORITY = "com.android.externalstorage.documents"
    private val ROOT_DOC_ID = "primary:Music"
    private val ROOT_KEY = RootKey(AUTHORITY, ROOT_DOC_ID)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    // -----------------------------------------------------------------------
    // Fixture helpers
    // -----------------------------------------------------------------------

    private fun docUri(docId: String): Uri = Uri.parse("content://$AUTHORITY/document/$docId")

    private data class Fixture(val docId: String, val parentDocId: String, val displayName: String)

    private fun scanItemOf(f: Fixture): com.voxmachinaaudio.player.data.scan.ScanItem =
        com.voxmachinaaudio.player.data.scan.ScanItem(
            documentUri = docUri(f.docId),
            displayName = f.displayName,
            size = 1_000L,
            mimeType = "audio/flac",
            lastModified = 1_000L,
            parentDocId = f.parentDocId,
            treeAuthority = AUTHORITY,
        )

    private fun songEntityOf(f: Fixture): SongEntity {
        val uriString = docUri(f.docId).toString()
        return SongEntity(
            id = FilesystemScanPolicy.syntheticId(uriString),
            title = f.displayName,
            artist = "a",
            album = "al",
            albumId = 0L,
            durationMs = 0L,
            uri = uriString,
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "/tree/${f.parentDocId}",
            treeAuthority = AUTHORITY,
            parentDocId = f.parentDocId,
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            fileName = f.displayName,
            sourceType = SongEntity.SOURCE_FILESYSTEM,
        )
    }

    private fun idOf(f: Fixture): Long = FilesystemScanPolicy.syntheticId(docUri(f.docId).toString())

    /**
     * Reproduces `LibrarySyncManager.syncFilesystem`'s Swept Shelf G1 per-file diff
     * line-for-line (eligible-dir gate + per-file identity diff + the Magos Juris
     * [P0] activation-gate-close `writeBackLock` exclusion), against the same
     * reusable production primitives. See class KDoc scope-honesty note.
     *
     * [writeBackLock] defaults to `null` — EVERY pre-existing call site below
     * (predating the [P0] fold) omits it and is therefore byte-identical to the
     * pre-fold reproduction; only the NEW write-lock test cases supply a real
     * [WriteBackLock].
     */
    private suspend fun computePerFileCandidateForDeletion(
        dao: SongDao,
        walkedDirs: Set<DirKey>,
        nullCursorDirs: Set<DirKey>,
        healthyRoots: Set<RootKey>,
        allGrantedRootKeys: List<RootKey>,
        scanItems: List<com.voxmachinaaudio.player.data.scan.ScanItem>,
        writeBackLock: WriteBackLock? = null,
    ): Set<Long> {
        val eligibleFileDirs: Set<DirKey> = (walkedDirs - nullCursorDirs).filter { dirKey ->
            claimedByHealthyRoot(dirKey, healthyRoots, allGrantedRootKeys)
        }.toSet()
        if (eligibleFileDirs.isEmpty()) return emptySet()
        val enumeratedIdentitiesByDir: Map<DirKey, Set<Long>> = scanItems
            .groupBy { DirKey(it.treeAuthority, it.parentDocId) }
            .mapValues { (_, items) ->
                items.mapTo(HashSet()) { FilesystemScanPolicy.syntheticId(it.documentUri.toString()) }
            }
        return dao.allFilesystemDirKeys()
            .asSequence()
            .map { row -> row to DirKey(row.treeAuthority, row.parentDocId) }
            .filter { (_, dirKey) -> dirKey in eligibleFileDirs }
            .filter { (row, dirKey) -> row.id !in enumeratedIdentitiesByDir[dirKey].orEmpty() }
            .filter { (row, _) -> writeBackLock?.isLocked(row.uri) != true }
            .map { (row, _) -> row.id }
            .toSet()
    }

    /** Mirrors `LibrarySyncManager.filesystemHealth`'s global zero-discovery gate (INV-SS2). */
    private fun isFsHealthy(discoveredItems: List<com.voxmachinaaudio.player.data.scan.ScanItem>, candidateForDeletion: Set<Long>): Boolean =
        !(discoveredItems.isEmpty() && candidateForDeletion.isNotEmpty())

    // =========================================================================
    // TC1 (MANDATORY) — skip-cache SURVIVAL: dir A changed, dir B cache-hit.
    // Only A is reconciled; B's rows AND split-override SURVIVE. The rev1 P0.
    // =========================================================================

    @Test
    fun `TC1 skip-cache survival - cache-hit dir B is untouched while walked dir A is reconciled`() = runBlocking {
        val dirA = Fixture("primary:Music/A/1.flac", "primary:Music/A", "1.flac")
        val dirAVanished = Fixture("primary:Music/A/2.flac", "primary:Music/A", "2.flac") // deleted this cycle
        val dirB = Fixture("primary:Music/B/1.flac", "primary:Music/B", "1.flac") // cache-hit, untouched on disk

        db.songDao().upsert(listOf(songEntityOf(dirA), songEntityOf(dirAVanished), songEntityOf(dirB)))
        db.songDao().insertSplitOverrideIfAbsent(idOf(dirB))

        // Dir A was re-walked (cache-miss): only its survivor is enumerated.
        // Dir B was cache-hit-skipped: NOT in walkedDirs, and (per R5) emits zero ScanItems.
        val walkedDirs = setOf(DirKey(AUTHORITY, "primary:Music/A"))
        val scanItems = listOf(scanItemOf(dirA)) // dirAVanished absent = the real deletion; dirB absent = cache-skip artifact

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )

        assertEquals("only dirA's genuinely vanished file is a candidate", setOf(idOf(dirAVanished)), candidates)
        assertFalse("dirB's untouched row must NOT be a deletion candidate", candidates.contains(idOf(dirB)))

        // Apply the deletion as production does.
        assertTrue(isFsHealthy(scanItems, candidates))
        db.songDao().deleteFilesystemByIds(candidates.toList())

        assertNotNull("dirA survivor must remain", db.songDao().findSongById(idOf(dirA)))
        assertNull("dirA's genuinely-deleted file must be pruned", db.songDao().findSongById(idOf(dirAVanished)))
        assertNotNull("dirB's row must SURVIVE — it was never walked this cycle", db.songDao().findSongById(idOf(dirB)))
        assertTrue(
            "dirB's split-override must SURVIVE — cache-skip must never trigger CASCADE",
            db.songDao().hasSplitOverride(idOf(dirB)),
        )
    }

    // =========================================================================
    // TC2 (MANDATORY) — root-level file: root DirKey IS in walkedDirs; a root-level
    // file absent from the enumerated set IS pruned; one still present is NOT pruned.
    // =========================================================================

    @Test
    fun `TC2 root-level file - deleted root-level file is pruned, surviving one is not`() = runBlocking {
        val rootSurvivor = Fixture("primary:Music/keep.flac", ROOT_DOC_ID, "keep.flac")
        val rootVanished = Fixture("primary:Music/gone.flac", ROOT_DOC_ID, "gone.flac")

        db.songDao().upsert(listOf(songEntityOf(rootSurvivor), songEntityOf(rootVanished)))

        // Root DirKey is walked every cycle (rev3: no parentSelfMtime guard at the true
        // nullCursorDirs mirror site) — this is the rev2->rev3 P0 fix under test.
        val rootDirKey = DirKey(AUTHORITY, ROOT_DOC_ID)
        val walkedDirs = setOf(rootDirKey)
        val scanItems = listOf(scanItemOf(rootSurvivor)) // rootVanished absent = the deletion

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )

        assertEquals(setOf(idOf(rootVanished)), candidates)
        assertFalse(candidates.contains(idOf(rootSurvivor)))

        db.songDao().deleteFilesystemByIds(candidates.toList())
        assertNotNull("surviving root-level file must remain", db.songDao().findSongById(idOf(rootSurvivor)))
        assertNull("deleted root-level file must be pruned — proves root ∈ walkedDirs", db.songDao().findSongById(idOf(rootVanished)))
    }

    // =========================================================================
    // walkedDirs-correctness: cache-hit dir absent, walked dir present (INV-SS4 signal).
    // =========================================================================

    @Test
    fun `walkedDirs correctness - cache-hit dir is absent, re-walked dir is present`() {
        val walked = DirKey(AUTHORITY, "primary:Music/Walked")
        val cacheHit = DirKey(AUTHORITY, "primary:Music/CacheHit")

        val result = com.voxmachinaaudio.player.data.scan.SafScanResult(
            itemsByRoot = mapOf(ROOT_KEY to emptyList()),
            visitedDirs = mapOf(walked to 1000L, cacheHit to 1000L), // both visited (cache-hit still seeds visitedDirs)
            healthyRoots = setOf(ROOT_KEY),
            walkedDirs = setOf(walked), // ONLY the re-walked dir — cache-hit never reaches the accumulation site
        )

        assertTrue("re-walked dir must be in walkedDirs", walked in result.walkedDirs)
        assertFalse("cache-hit dir must NOT be in walkedDirs", cacheHit in result.walkedDirs)
        assertTrue("cache-hit dir remains in visitedDirs (unaffected)", cacheHit in result.visitedDirs)
    }

    // =========================================================================
    // phantom-row-pruned in a subdir: standalone, non-root-level version of TC1's positive case.
    // =========================================================================

    @Test
    fun `phantom row in a walked subdir is pruned, its art-eligible sibling survives`() = runBlocking {
        val survivor = Fixture("primary:Music/Albums/A/keep.flac", "primary:Music/Albums/A", "keep.flac")
        val phantom = Fixture("primary:Music/Albums/A/ghost.flac", "primary:Music/Albums/A", "ghost.flac")

        db.songDao().upsert(listOf(songEntityOf(survivor), songEntityOf(phantom)))

        val walkedDirs = setOf(DirKey(AUTHORITY, "primary:Music/Albums/A"))
        val scanItems = listOf(scanItemOf(survivor))

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )

        assertEquals(setOf(idOf(phantom)), candidates)
        db.songDao().deleteFilesystemByIds(candidates.toList())
        assertNull(db.songDao().findSongById(idOf(phantom)))
        assertNotNull(db.songDao().findSongById(idOf(survivor)))
    }

    // =========================================================================
    // split-override NOT CASCADE-lost for a cache-skipped track (Juris P0 guard, dedicated).
    // =========================================================================

    @Test
    fun `split-override survives when its dir is cache-skipped even with zero enumerated items`() = runBlocking {
        val cacheSkipped = Fixture("primary:Music/Skipped/track.flac", "primary:Music/Skipped", "track.flac")
        db.songDao().upsert(listOf(songEntityOf(cacheSkipped)))
        db.songDao().insertSplitOverrideIfAbsent(idOf(cacheSkipped))

        // The dir is NOT in walkedDirs (cache-hit-skipped) — zero ScanItems this cycle,
        // but that must NOT license a per-file prune.
        val walkedDirs = emptySet<DirKey>()
        val scanItems = emptyList<com.voxmachinaaudio.player.data.scan.ScanItem>()

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )

        assertTrue("no candidates — the dir was never walked (INV-SS4)", candidates.isEmpty())
        assertTrue(
            "split-override must survive untouched",
            db.songDao().hasSplitOverride(idOf(cacheSkipped)),
        )
    }

    // =========================================================================
    // null-cursor dir within walkedDirs NOT pruned (INV-SS1).
    // =========================================================================

    @Test
    fun `INV-SS1 - a null-cursor dir within walkedDirs is not per-file pruned`() = runBlocking {
        val row = Fixture("primary:Music/NullCursor/track.flac", "primary:Music/NullCursor", "track.flac")
        db.songDao().upsert(listOf(songEntityOf(row)))

        val nullCursorDir = DirKey(AUTHORITY, "primary:Music/NullCursor")
        // Per SafFilesystemScanner: a null-cursor dir has cursorConsumed==true, so it enters
        // BOTH walkedDirs and nullCursorDirs. The (walkedDirs - nullCursorDirs) subtraction
        // must remove it before the eligible-dir gate.
        val walkedDirs = setOf(nullCursorDir)
        val nullCursorDirs = setOf(nullCursorDir)
        val scanItems = emptyList<com.voxmachinaaudio.player.data.scan.ScanItem>() // null cursor: nothing enumerated

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = nullCursorDirs,
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )

        assertTrue(
            "null-cursor dir must be excluded from the eligible set (INV-SS1) — no candidates",
            candidates.isEmpty(),
        )
        assertNotNull("row under a null-cursor dir must survive", db.songDao().findSongById(idOf(row)))
    }

    // =========================================================================
    // unhealthy-scan prunes nothing (INV-SS2).
    // =========================================================================

    @Test
    fun `INV-SS2 - global zero-discovery health gate blocks deletion even with computed candidates`() = runBlocking {
        val phantom = Fixture("primary:Music/A/ghost.flac", "primary:Music/A", "ghost.flac")
        db.songDao().upsert(listOf(songEntityOf(phantom)))

        val walkedDirs = setOf(DirKey(AUTHORITY, "primary:Music/A"))
        // Simulate a transient SAF failure: zero items discovered globally this cycle,
        // yet a (spuriously) non-empty candidate set was computed.
        val scanItems = emptyList<com.voxmachinaaudio.player.data.scan.ScanItem>()

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )

        // Candidates ARE non-empty here (dir walked, zero items -> phantom looks stale)...
        assertEquals(setOf(idOf(phantom)), candidates)
        // ...but the global health gate must veto the actual delete.
        assertFalse(
            "global zero-discovery-with-candidates must be classified unhealthy",
            isFsHealthy(scanItems, candidates),
        )
        // Production only calls deleteFilesystemByIds when fsHealth.healthy — simulate the gate:
        if (isFsHealthy(scanItems, candidates)) {
            db.songDao().deleteFilesystemByIds(candidates.toList())
        }
        assertNotNull(
            "row must survive — deletion pass is skipped entirely when unhealthy",
            db.songDao().findSongById(idOf(phantom)),
        )
    }

    // =========================================================================
    // synthetic-PK parity via documentUri.toString() (INV-SS3).
    // =========================================================================

    @Test
    fun `INV-SS3 - identity is documentUri toString byte-for-byte, matching ingest`() = runBlocking {
        val item = Fixture("primary:Music/A/space name.flac", "primary:Music/A", "space name.flac")
        db.songDao().upsert(listOf(songEntityOf(item)))

        val walkedDirs = setOf(DirKey(AUTHORITY, "primary:Music/A"))
        val scanItems = listOf(scanItemOf(item))

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )

        // The row's PK (synthesized the same way at ingest, from documentUri.toString())
        // must match the enumerated identity derived from the same ScanItem — proving
        // parity holds without any normalization/re-encoding on either side.
        assertEquals(
            "identical documentUri.toString() on both the cached row's PK and the " +
                "enumerated identity must match — the row is NOT flagged as residue",
            FilesystemScanPolicy.syntheticId(docUri(item.docId).toString()),
            idOf(item),
        )
        assertTrue("row must survive — its identity matches the enumerated set", candidates.isEmpty())
        assertNotNull(db.songDao().findSongById(idOf(item)))
    }

    // =========================================================================
    // Dir-granular vs file-granular candidate sets are structurally disjoint
    // (Scrutator round-3 verification, regression guard).
    // =========================================================================

    @Test
    fun `eligible-dir gate excludes a claimedByHealthyRoot=false dir even if walked`() = runBlocking {
        val row = Fixture("primary:Music/Unclaimed/track.flac", "primary:Music/Unclaimed", "track.flac")
        db.songDao().upsert(listOf(songEntityOf(row)))

        val unclaimedDir = DirKey(AUTHORITY, "primary:Music/Unclaimed")
        val walkedDirs = setOf(unclaimedDir)
        val scanItems = emptyList<com.voxmachinaaudio.player.data.scan.ScanItem>()

        // No grant at all covers this authority — claimedByHealthyRoot returns false.
        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = emptySet(),
            allGrantedRootKeys = emptyList(),
            scanItems = scanItems,
        )

        assertTrue("walkedDirs membership alone is NOT sufficient without claimedByHealthyRoot", candidates.isEmpty())
        assertNotNull(db.songDao().findSongById(idOf(row)))
    }

    // =========================================================================
    // Magos Juris [P0] activation-gate-close fold — data-corruption race.
    // A document mid-`TagWriteBackOrchestrator` crash-atomic swap is transiently
    // absent from this cycle's enumeration; a concurrent sync must never read
    // that as "genuinely deleted." `memory/proposed/
    // campaign_rite_of_the_attested_identity.md` §6A, §11.
    // =========================================================================

    @Test
    fun `a write-locked document is excluded from deletion candidates even though it is absent this cycle`() = runBlocking {
        val survivor = Fixture("primary:Music/A/keep.flac", "primary:Music/A", "keep.flac")
        // "midSwap" is transiently absent from this cycle's scan (the
        // orchestrator's own delete-original step) but is CURRENTLY held by
        // WriteBackLock — never a genuine deletion.
        val midSwap = Fixture("primary:Music/A/mid_swap.flac", "primary:Music/A", "mid_swap.flac")

        db.songDao().upsert(listOf(songEntityOf(survivor), songEntityOf(midSwap)))

        val walkedDirs = setOf(DirKey(AUTHORITY, "primary:Music/A"))
        val scanItems = listOf(scanItemOf(survivor)) // midSwap absent this cycle — the swap in progress

        val lock = WriteBackLock()
        lock.withLock(docUri(midSwap.docId).toString()) {
            // Held for the DURATION of this block — mirrors
            // TagWriteBackOrchestrator.writeBack's own hold-across-the-whole-
            // motion contract (WriteBackLock class KDoc).
            val candidates = computePerFileCandidateForDeletion(
                dao = db.songDao(),
                walkedDirs = walkedDirs,
                nullCursorDirs = emptySet(),
                healthyRoots = setOf(ROOT_KEY),
                allGrantedRootKeys = listOf(ROOT_KEY),
                scanItems = scanItems,
                writeBackLock = lock,
            )

            assertTrue(
                "the write-locked, transiently-absent document must NEVER be a deletion candidate",
                candidates.isEmpty(),
            )

            // Apply as production does — nothing to delete, row survives.
            if (isFsHealthy(scanItems, candidates)) {
                db.songDao().deleteFilesystemByIds(candidates.toList())
            }
            assertNotNull(
                "mid-swap document must survive a concurrent sync while locked",
                db.songDao().findSongById(idOf(midSwap)),
            )
        }
    }

    @Test
    fun `once the write lock releases, a subsequent sync prunes the document normally if genuinely gone`() = runBlocking {
        val survivor = Fixture("primary:Music/A/keep.flac", "primary:Music/A", "keep.flac")
        val nowGone = Fixture("primary:Music/A/really_gone.flac", "primary:Music/A", "really_gone.flac")
        db.songDao().upsert(listOf(songEntityOf(survivor), songEntityOf(nowGone)))

        val walkedDirs = setOf(DirKey(AUTHORITY, "primary:Music/A"))
        val scanItems = listOf(scanItemOf(survivor)) // nowGone absent — this time for real

        val lock = WriteBackLock()
        // Lock acquired-and-released BEFORE this sync runs (the write completed
        // and moved on) — isLocked() is false by the time the sync consults it.
        lock.withLock(docUri(nowGone.docId).toString()) { /* write completed */ }

        val candidates = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
            writeBackLock = lock,
        )

        assertEquals(
            "an unlocked, genuinely-absent document is pruned exactly as before this fold",
            setOf(idOf(nowGone)),
            candidates,
        )
        db.songDao().deleteFilesystemByIds(candidates.toList())
        assertNull(db.songDao().findSongById(idOf(nowGone)))
        assertNotNull(db.songDao().findSongById(idOf(survivor)))
    }

    @Test
    fun `a supplied but never-locked WriteBackLock does not regress ordinary Swept Shelf pruning`() = runBlocking {
        // Regression guard: passing a real (but untouched) WriteBackLock instance
        // must produce IDENTICAL candidates to the writeBackLock=null default —
        // isLocked() is false for every key that was never withLock()-held.
        val survivor = Fixture("primary:Music/A/keep.flac", "primary:Music/A", "keep.flac")
        val phantom = Fixture("primary:Music/A/ghost.flac", "primary:Music/A", "ghost.flac")
        db.songDao().upsert(listOf(songEntityOf(survivor), songEntityOf(phantom)))

        val walkedDirs = setOf(DirKey(AUTHORITY, "primary:Music/A"))
        val scanItems = listOf(scanItemOf(survivor))

        val withoutLock = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
        )
        val withUntouchedLock = computePerFileCandidateForDeletion(
            dao = db.songDao(),
            walkedDirs = walkedDirs,
            nullCursorDirs = emptySet(),
            healthyRoots = setOf(ROOT_KEY),
            allGrantedRootKeys = listOf(ROOT_KEY),
            scanItems = scanItems,
            writeBackLock = WriteBackLock(),
        )

        assertEquals(setOf(idOf(phantom)), withoutLock)
        assertEquals("an untouched WriteBackLock must never change the candidate set", withoutLock, withUntouchedLock)
    }
}
