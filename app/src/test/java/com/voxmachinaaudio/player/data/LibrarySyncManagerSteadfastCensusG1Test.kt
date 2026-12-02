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
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
import com.voxmachinaaudio.player.data.scan.FirstCriticalPhase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Manager-level wiring proof for the Rite of the Steadfast Census — Gate G1: does
 * [LibrarySyncManager.sync]'s `changedIds` block actually DISPATCH to the new
 * [com.voxmachinaaudio.player.data.db.SongDao.findAnyRowHoldingCanonicalKey] /
 * [com.voxmachinaaudio.player.data.db.SongDao.repossessCanonicalKeyAndUpsert] primitives,
 * apply the source-gated sidecar exemption correctly, and pair art-file cleanup — end to end,
 * against a REAL Room database (not a hand-rolled fake), the same way a live device would run it.
 *
 * `memory/proposed/campaign_rite_of_the_steadfast_census.md` §3/§4 G1.
 *
 * DAO-level SQL-semantics correctness for the two new primitives is separately proven against
 * an in-memory Room DB by [com.voxmachinaaudio.player.data.db.SongDaoCanonicalKeyRepossessionTest].
 * This file exercises the *orchestration* seam: [LibrarySyncManager.sync]'s changedIds loop must
 * actually call those primitives (not silently continue to plain-upsert-and-crash), the
 * `isSidecarAuthoritative` exemption must fire ONLY when the loser is `SOURCE_FILESYSTEM`, and
 * [LibrarySyncManager] (private `deleteArtFiles`) must clean up the repossessed loser's art file
 * outside the SQLite transaction.
 *
 * Real [AppDatabase] (Robolectric-hosted, process-singleton — same cross-class discipline as
 * [com.voxmachinaaudio.player.ui.viewmodel.StableAnchorRecoveryHappyPathWiringTest]):
 * `songDao()` IS the manager's [com.voxmachinaaudio.player.data.db.SongDao], and a granted
 * [LibraryRootEntity] at `/storage/emulated/0/Music` supplies the scope prefix `sync()` requires
 * (`isWithinGrantedScope` fails closed on an empty scope list — a real grant is not optional
 * scaffolding here). [LibrarySyncManager.queryMediaStoreIdModified] /
 * [LibrarySyncManager.queryMediaStoreSongs] / [LibrarySyncManager.acquireMediaStoreVersionMap]
 * are overridden (existing `internal open` test seams) to inject the MediaStore-side diff
 * without a real ContentResolver.
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): see per-test asserted behavior below.
 * TA2 (user-observable): a repointed MediaStore `_ID` does not crash the sync, does not lose a
 *   library row, and does not invert sidecar (SAF) authority for DSD files — end to end through
 *   the real `sync()` entry point, not just the DAO primitive in isolation. A user's manual song
 *   split decision (`song_split_override`) survives a repossession re-key driven through the
 *   real `sync()` orchestration — a repointed MediaStore `_ID` no longer silently reverses the
 *   user's split.
 * TA3 (invariant): Gilded Census single-row-per-file (`(canonicalLocation, fileName)` unique
 *   index) holds after every scenario; the corrected changedIds invariant (repossession fires
 *   source-gated, never source-blind) is proven by the MS-vs-MS-DSD scenario specifically. Also
 *   preserves the Rite of Collation split-override invariant (a user's manual split decision is
 *   durable user data, not derived state) via the FK-cascade-transfer inside
 *   [com.voxmachinaaudio.player.data.db.SongDao.repossessCanonicalKeyAndUpsert], exercised
 *   here through the manager's real `sync()` call path rather than the DAO primitive alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerSteadfastCensusG1Test {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File

    @Suppress("DEPRECATION")
    @Before
    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("steadfast_g1")

        // Grant a root at the canonical prefix all test fixtures live under, so
        // isWithinGrantedScope (fail-closed on empty scope) admits the changed rows.
        db.libraryRootDao().add(
            LibraryRootEntity(
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic",
                displayName = "Music",
                authority = CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY,
                grantedAt = 0L,
            ),
        )

        // FirstCriticalPhase.complete is a process-lifetime singleton normally completed by
        // VoxMachinaApplication's init flow; JVM/Robolectric tests never run that flow, so complete it
        // here (idempotent-guarded) or sync() would suspend forever awaiting it.
        if (!FirstCriticalPhase.complete.isCompleted) {
            FirstCriticalPhase.complete.complete(Unit)
        }
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        // Cross-class Robolectric harness discipline — see AppDatabase.resetForTest KDoc.
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    // -------------------------------------------------------------------------
    // Fixture builders
    // -------------------------------------------------------------------------

    private val musicPrefix = "/storage/emulated/0/Music"

    private fun makeContext(): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val storeFile = File(tempDir, "upgrade_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibraryUpgradeStateStore(ds)
    }

    private fun makeRuntimeStore(): LibrarySyncRuntimeStore {
        val storeFile = File(tempDir, "runtime_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        val store = LibrarySyncRuntimeStore(ds)
        runBlocking { store.setLastSeenMediaStoreVersionMap(mapOf("external" to "stable")) }
        return store
    }

    /** A no-op-passthrough Annalist — Tier-3-routed (.dsf/.dff/.wv) fixtures don't need
     *  real header extraction for THIS gate's wiring assertions. */
    private fun passthroughAnnalist(): MediaAnnalist = object : MediaAnnalist() {
        override suspend fun buildFromMediaStoreSeed(mediaStoreSongEntity: SongEntity): SongEntity =
            mediaStoreSongEntity
    }

    /** A capable (Tier 1 direct-eligible for non-sidecar extensions) MediaStore seed. */
    private fun capableSeed(
        id: Long,
        canonicalLocation: String,
        fileName: String,
        dateModified: Long,
        sourceType: Int = SongEntity.SOURCE_MEDIASTORE,
        title: String = "Title_$id",
    ): SongEntity = SongEntity(
        id = id,
        title = title,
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
        dateModified = dateModified,
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = if (fileName.substringAfterLast('.', "").lowercase() == "dsf") "audio/x-dsf" else "audio/flac",
        sourceType = sourceType,
    )

    /**
     * Build a testable [LibrarySyncManager] against the REAL [db]. `msEntities` is filtered
     * by id in the overridden [LibrarySyncManager.queryMediaStoreSongs] seam, mirroring the
     * `LibrarySyncManagerGate1Test.buildSyncManager` precedent.
     */
    private fun buildManager(
        mediaStoreIdModified: Map<Long, Long>,
        msEntities: List<SongEntity>,
    ): LibrarySyncManager = object : LibrarySyncManager(
        ctx = makeContext(),
        songDao = db.songDao(),
        mediaAnnalist = passthroughAnnalist(),
        upgradeStateStore = makeUpgradeStateStore(),
        librarySyncRuntimeStore = makeRuntimeStore(),
        sdkInt = 33,
    ) {
        override fun queryMediaStoreIdModified(): Map<Long, Long> = mediaStoreIdModified
        override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> =
            msEntities.filter { it.id in ids }
        override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition =
            VersionAcquisition(mapOf("external" to "stable"), false)
    }

    private fun artFile(id: Long): File = File(File(tempDir, "art"), "$id.jpg")

    private fun seedArtFile(id: Long) {
        val f = artFile(id)
        f.parentFile?.mkdirs()
        f.createNewFile()
    }

    /** Back-cover cache-file sibling of [artFile] — Rite of the Trued Obverse Gate 2. */
    private fun artBackFile(id: Long): File = File(File(tempDir, "art"), "${id}_back.jpg")

    private fun seedArtBackFile(id: Long) {
        val f = artBackFile(id)
        f.parentFile?.mkdirs()
        f.createNewFile()
    }

    // =========================================================================
    // CRASH-REPRO — plain MS-vs-MS collision, non-sidecar extension: repossess, no crash.
    // =========================================================================

    @Test
    fun `sync repossesses a changedIds collision against a persisted MS row - no crash, one row survives`() = runBlocking {
        // Y: a stable MS resident row at the key X is about to collide onto. Present unchanged
        // in both the cached DAO state and the fresh MediaStore map (dateModified 500 both
        // sides) — models "Y untouched this sync" while X's _ID silently repoints onto Y's key.
        db.songDao().upsert(
            listOf(
                capableSeed(id = 99L, canonicalLocation = musicPrefix, fileName = "track.flac", dateModified = 500L, title = "Y (stale, untouched)"),
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "x_old.flac", dateModified = 1000L, title = "X (pre-repoint)"),
            ),
        )

        val manager = buildManager(
            mediaStoreIdModified = mapOf(99L to 500L, 42L to 2000L), // Y unchanged, X changed
            msEntities = listOf(
                capableSeed(id = 99L, canonicalLocation = musicPrefix, fileName = "track.flac", dateModified = 500L, title = "Y (stale, untouched)"),
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "track.flac", dateModified = 2000L, title = "X (repointed)"),
            ),
        )

        manager.sync() // must not throw SQLiteConstraintException

        assertNull("Y (repossessed loser) must be gone", db.songDao().findSongById(99L))
        val survivor = db.songDao().findSongById(42L)
        assertEquals("X (repointed)", survivor?.title)
        assertEquals(musicPrefix, survivor?.canonicalLocation)
        assertEquals("track.flac", survivor?.fileName)

        // TA3 — exactly one row at the key.
        val holder = db.songDao().findAnyRowHoldingCanonicalKey(musicPrefix, "track.flac", excludeId = 42L)
        assertNull(holder)
    }

    // =========================================================================
    // song_split_override TRANSFER through the manager-level sync() path (Errant P1 hotfix).
    // =========================================================================

    @Test
    fun `sync transfers the repossessed loser's song_split_override to the winner id`() = runBlocking {
        // Same CRASH-REPRO shape as above, but Y (the loser about to be repossessed) also
        // carries a user split decision. The Errant showed this defect reaches production
        // through the real sync() orchestration, not just the DAO primitive in isolation —
        // the split override must survive under the winner's (X's) id after sync() returns.
        db.songDao().upsert(
            listOf(
                capableSeed(id = 99L, canonicalLocation = musicPrefix, fileName = "track.flac", dateModified = 500L, title = "Y (stale, user-split)"),
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "x_old.flac", dateModified = 1000L, title = "X (pre-repoint)"),
            ),
        )
        db.songDao().insertSplitOverrideIfAbsent(99L)

        val manager = buildManager(
            mediaStoreIdModified = mapOf(99L to 500L, 42L to 2000L), // Y unchanged, X changed
            msEntities = listOf(
                capableSeed(id = 99L, canonicalLocation = musicPrefix, fileName = "track.flac", dateModified = 500L, title = "Y (stale, user-split)"),
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "track.flac", dateModified = 2000L, title = "X (repointed)"),
            ),
        )

        manager.sync()

        assertNull("Y (repossessed loser) must be gone", db.songDao().findSongById(99L))
        assertEquals("X (repointed)", db.songDao().findSongById(42L)?.title)

        assertFalse("loser's split override must not survive under the dead id", db.songDao().hasSplitOverride(99L))
        assertTrue("winner id must inherit the transferred split override — user intent must survive the re-key", db.songDao().hasSplitOverride(42L))
    }

    // =========================================================================
    // SOURCE-GATE (a) — sidecar-authoritative FILESYSTEM twin: drop the MS change, SAF wins.
    // =========================================================================

    @Test
    fun `sync drops the changed row when the loser is a sidecar-authoritative FILESYSTEM twin - SAF wins`() = runBlocking {
        // Y is a SOURCE_FILESYSTEM row at a sidecar-authoritative extension (.dsf) — the SAF
        // twin covers this file; X colliding onto its key must be dropped, not repossessed.
        db.songDao().upsert(
            listOf(
                SongEntity(
                    id = 99L, title = "Y (SAF twin)", artist = "Artist", album = "Album", albumId = 0L,
                    durationMs = 180_000L, uri = "content://saf/99", albumArtUri = null, embeddedArtPath = null,
                    artResolved = false, canonicalLocation = musicPrefix, fileName = "album.dsf",
                    dateAdded = 0L, dateModified = 500L, bitDepth = null, sampleRate = null,
                    mimeType = "audio/x-dsf", sourceType = SongEntity.SOURCE_FILESYSTEM,
                ),
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "x_old.dsf", dateModified = 1000L, title = "X (pre-repoint)"),
            ),
        )
        seedArtFile(99L)
        seedArtBackFile(99L)

        val manager = buildManager(
            mediaStoreIdModified = mapOf(42L to 2000L), // Y is FS-sourced: never in the MS id map
            msEntities = listOf(
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "album.dsf", dateModified = 2000L, title = "X (repointed, should be dropped)"),
            ),
        )

        manager.sync()

        // X's change was DROPPED — its OLD row is untouched (no upsert applied for the dropped change).
        val x = db.songDao().findSongById(42L)
        assertEquals("X (pre-repoint)", x?.title)
        assertEquals("x_old.dsf", x?.fileName)

        // Y (the sidecar-authoritative FS twin) survives unrepossessed.
        val y = db.songDao().findSongById(99L)
        assertEquals("Y (SAF twin)", y?.title)
        assertEquals(SongEntity.SOURCE_FILESYSTEM, y?.sourceType)

        // Art cleanup must NOT fire for a dropped (non-repossessed) row.
        assertTrue("Y's art file must survive — it was dropped, not repossessed", artFile(99L).exists())
        assertTrue("Y's back-cover art file must ALSO survive", artBackFile(99L).exists())
    }

    // =========================================================================
    // SOURCE-GATE (b) — MS-vs-MS DSD collision: REPOSSESS, never silently drop.
    // =========================================================================

    @Test
    fun `sync repossesses an MS-vs-MS DSD collision rather than silently dropping it - no silent staleness`() = runBlocking {
        // Y is a SOURCE_MEDIASTORE .dsf row — extension alone must NOT trigger the sidecar
        // exemption (isSidecarAuthoritative is extension-only/source-blind); the source gate
        // (loser.sourceType == SOURCE_FILESYSTEM) must suppress the exemption here.
        db.songDao().upsert(
            listOf(
                capableSeed(id = 88L, canonicalLocation = musicPrefix, fileName = "album.dsf", dateModified = 500L, title = "Y (stale MS .dsf)"),
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "x_old.dsf", dateModified = 1000L, title = "X (pre-repoint)"),
            ),
        )
        seedArtFile(88L)
        seedArtBackFile(88L)

        val manager = buildManager(
            mediaStoreIdModified = mapOf(88L to 500L, 42L to 2000L), // Y unchanged, X changed
            msEntities = listOf(
                capableSeed(id = 88L, canonicalLocation = musicPrefix, fileName = "album.dsf", dateModified = 500L, title = "Y (stale MS .dsf)"),
                capableSeed(id = 42L, canonicalLocation = musicPrefix, fileName = "album.dsf", dateModified = 2000L, title = "X (repointed, fresh .dsf)"),
            ),
        )

        manager.sync()

        assertNull("Y (MS .dsf loser) must be repossessed, never left silently stale", db.songDao().findSongById(88L))
        val survivor = db.songDao().findSongById(42L)
        assertEquals("X (repointed, fresh .dsf)", survivor?.title)

        // Art cleanup DOES fire for a repossessed row.
        assertFalse("Y's art file must be cleaned up on repossession", artFile(88L).exists())
        // Gate 2 Veritas cure round (Juris [P0]): deleteArtFiles must remove BOTH slots.
        assertFalse("Y's back-cover art file must ALSO be cleaned up on repossession", artBackFile(88L).exists())
    }

    // =========================================================================
    // INTRA-BATCH DUPLICATE — two DIFFERENT changed ids converging on the SAME free key that
    // no persisted row holds. Magos Juris P1 fixup: without seenInBatch dedup, both pass the
    // per-entity findAnyRowHoldingCanonicalKey check with holder==null (nothing persisted holds
    // the key while the first's upsert is only deferred) and both land in plainUpsertChanged —
    // the final batch upsert throws SQLiteConstraintException, the exact crash class this gate
    // exists to close.
    // =========================================================================

    @Test
    fun `sync drops an intra-batch duplicate changed row converging on a free key - no crash, one row survives`() = runBlocking {
        // A and B are two DIFFERENT ids, each with its OWN cached row at a distinct filename —
        // neither currently holds "shared.flac". This cycle both re-derive onto "shared.flac"
        // (e.g. two MediaStore rows for one physical file, or an NFC-path collision). No
        // persisted row holds "shared.flac", so the per-entity DB check alone would pass BOTH.
        db.songDao().upsert(
            listOf(
                capableSeed(id = 10L, canonicalLocation = musicPrefix, fileName = "a_old.flac", dateModified = 1000L, title = "A old"),
                capableSeed(id = 20L, canonicalLocation = musicPrefix, fileName = "b_old.flac", dateModified = 1000L, title = "B old"),
            ),
        )

        val manager = buildManager(
            mediaStoreIdModified = mapOf(10L to 2000L, 20L to 2000L),
            msEntities = listOf(
                capableSeed(id = 10L, canonicalLocation = musicPrefix, fileName = "shared.flac", dateModified = 2000L, title = "A (converged)"),
                capableSeed(id = 20L, canonicalLocation = musicPrefix, fileName = "shared.flac", dateModified = 2000L, title = "B (converged)"),
            ),
        )

        manager.sync() // must not throw SQLiteConstraintException

        // TA3 — exactly one row survives at the converged key; the other id's row is untouched
        // (dropped entirely this cycle — first-writer-wins, crash-safe resolution).
        val a = db.songDao().findSongById(10L)
        val b = db.songDao().findSongById(20L)
        val winners = listOfNotNull(a, b).filter { it.fileName == "shared.flac" }
        val losers = listOfNotNull(a, b).filter { it.fileName != "shared.flac" }
        assertEquals("exactly one row must hold the converged key", 1, winners.size)
        assertEquals("the other id's row must remain untouched from before this sync", 1, losers.size)
        assertTrue(
            "the dropped id's row must still be at its OLD filename (unmutated this cycle)",
            losers.single().fileName == "a_old.flac" || losers.single().fileName == "b_old.flac",
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(musicPrefix, "shared.flac", excludeId = winners.single().id)
        assertNull(holder)
    }

    // =========================================================================
    // NO-COLLISION — the common case: plain upsert, nothing dropped or deleted.
    // =========================================================================

    @Test
    fun `sync plain-upserts a changed row when no collision exists`() = runBlocking {
        db.songDao().upsert(
            listOf(capableSeed(id = 1L, canonicalLocation = musicPrefix, fileName = "solo.flac", dateModified = 1000L, title = "Original")),
        )

        val manager = buildManager(
            mediaStoreIdModified = mapOf(1L to 2000L),
            msEntities = listOf(
                capableSeed(id = 1L, canonicalLocation = musicPrefix, fileName = "solo.flac", dateModified = 2000L, title = "Updated"),
            ),
        )

        manager.sync()

        assertEquals("Updated", db.songDao().findSongById(1L)?.title)
    }
}
