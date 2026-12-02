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

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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

/**
 * DAO-level proof for the Rite of the Faithful Cleave — Gate G2 (SAF R6 docid-rotation
 * refresh, `LibrarySyncManager.kt` `syncFilesystem`'s `newEntities.toUpsert` filter).
 *
 * **Scope-honesty note (premise not witnessed end-to-end):** the docid-rotation snippet this
 * gate adapted is inline inside a `.filter{}` lambda closed over `syncFilesystem`'s local
 * `safByCanonical` map — it is not a top-level function the way [applySidecarCulturedDedupGate]
 * (G3's sibling site) is, and `syncFilesystem` constructs its `SafFilesystemScanner` directly
 * from a real `Context`, with no injectable seam for a fake SAF tree walk. This codebase has no
 * existing fake-DocumentsProvider harness to drive a full `syncFilesystem()` SAF walk end to
 * end (confirmed absent — no sibling test registers a `ShadowContentResolver` provider for
 * `SafFilesystemScanner`). Standing up one is out of scope for this gate (Antecessor: would be
 * NOVEL construction, not reuse).
 *
 * This file instead drives [SongDao.repossessCanonicalKeyAndUpsert] with the EXACT arguments
 * and EXACT `runCatching` + skip-this-cycle-on-failure control flow the G2 call site uses
 * (`staleId = existingPk`, `staleSourceType = SongEntity.SOURCE_FILESYSTEM`) against a real
 * (in-memory) Room database — the same DAO-level proof shape as
 * [com.voxmachinaaudio.player.data.db.SongDaoCanonicalKeyRepossessionTest] (G1's sibling
 * proof). It proves the primitive behaves correctly under G2's specific source-type argument
 * and that the fail-soft failure path leaves the stale row untouched; it does NOT prove the
 * `.filter{}` wiring at `LibrarySyncManager.kt` itself invokes this call (that seam is read-
 * audited by Logis/Scrutator against the diff, not executed by this test).
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): [SongDao.repossessCanonicalKeyAndUpsert] called with
 *   `staleSourceType = SOURCE_FILESYSTEM` deletes the stale-PK FS row and upserts the
 *   rotated-docId replacement under the new PK in one `@Transaction`; a `song_split_override`
 *   on the stale-PK row transfers atomically to the new PK.
 * TA2 (user-observable): a listener who split a SAF-sourced track survives a SAF provider
 *   docId rotation (revoke+re-grant re-issuing a different docId for the same physical file) —
 *   the split is not silently reversed on the next sync (site: SAF R6 docid-rotation refresh,
 *   Rite of the Faithful Cleave G2).
 * TA3 (invariant): the Rite of Collation split-override invariant holds across the docid-
 *   rotation re-key, matching the sibling invariant Steadfast G1 defended on `changedIds` and
 *   Faithful Cleave G3 defends on the MS→SAF sidecar handoff. Failure-injection: when the
 *   repossession throws, the stale row is left exactly as a rolled-back `@Transaction` would
 *   leave it — untouched, no crash propagates.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerSafDocidRotationSplitTransferTest {

    private lateinit var db: AppDatabase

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

    /** A [SongDao] that always throws from [repossessCanonicalKeyAndUpsert], delegating
     *  everything else to the real Room-backed [delegate] — simulates the `@Transaction`
     *  rolling back before any row mutation is observable. */
    private class ThrowingRepossessDao(private val delegate: SongDao) : SongDao by delegate {
        override suspend fun repossessCanonicalKeyAndUpsert(staleId: Long, staleSourceType: Int, replacement: SongEntity) {
            throw IllegalStateException("simulated repossession failure for staleId=$staleId")
        }
    }

    private fun safEntity(id: Long, fileName: String, title: String = "t", canonicalLocation: String = "/music"): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = "a",
        album = "al",
        albumId = 0L,
        durationMs = 0L,
        uri = "content://saf/docid/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        fileName = fileName,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
    )

    /** Mirrors the G2 call site's exact control flow (`LibrarySyncManager.kt`'s `toUpsert`
     *  filter, docid-rotation branch): wrap in `runCatching`, on success or failure the row is
     *  excluded from any further batch handling (this helper returns whether the row should be
     *  admitted to a hypothetical caller batch — always `false`, matching production). */
    private suspend fun driveDocidRotation(dao: SongDao, existingPk: Long, entity: SongEntity): Boolean {
        var admitted = true
        runCatching {
            dao.repossessCanonicalKeyAndUpsert(existingPk, SongEntity.SOURCE_FILESYSTEM, entity)
        }.onFailure {
            admitted = false
        }.onSuccess {
            admitted = false // production always excludes on success too (already upserted)
        }
        return admitted
    }

    // =========================================================================
    // TA1/TA2/TA3 — happy path: split survives a SAF docid rotation (new PK, same canonical key)
    // =========================================================================

    @Test
    fun `split survives a SAF docid rotation under the new PK`() = runBlocking {
        val stalePk = 555L
        db.songDao().upsert(listOf(safEntity(id = stalePk, fileName = "album.flac", title = "SAF row (pre-rotation, user-split)")))
        db.songDao().insertSplitOverrideIfAbsent(stalePk)

        val rotated = safEntity(id = 777L, fileName = "album.flac", title = "SAF row (post-rotation)")

        val admittedToBatch = driveDocidRotation(db.songDao(), stalePk, rotated)

        assertFalse(
            "the rotated row is excluded from any further batch handling — it is already " +
                "upserted inside repossessCanonicalKeyAndUpsert",
            admittedToBatch,
        )
        assertNull("stale-PK row must be gone after rotation", db.songDao().findSongById(stalePk))
        val survivor = db.songDao().findSongById(777L)
        assertEquals("SAF row (post-rotation)", survivor?.title)
        assertEquals(SongEntity.SOURCE_FILESYSTEM, survivor?.sourceType)

        assertFalse(
            "the stale PK's split override must not survive under the dead id",
            db.songDao().hasSplitOverride(stalePk),
        )
        assertTrue(
            "the new PK must inherit the transferred split override — a user's manual split " +
                "must survive a SAF provider docId rotation",
            db.songDao().hasSplitOverride(777L),
        )
    }

    // =========================================================================
    // Failure-injection (second-pass Logis P2 — MANDATORY): a throwing repossession must not
    // crash, and the stale row must be left exactly as a rolled-back @Transaction would leave it.
    // =========================================================================

    @Test
    fun `failure-injection - a throwing repossession does not crash and the stale row survives untouched`() = runBlocking {
        val stalePk = 556L
        db.songDao().upsert(listOf(safEntity(id = stalePk, fileName = "other.flac", title = "SAF row (pre-throw)")))
        val throwingDao = ThrowingRepossessDao(db.songDao())
        val rotated = safEntity(id = 778L, fileName = "other.flac", title = "SAF row (should not land)")

        val admittedToBatch = driveDocidRotation(throwingDao, stalePk, rotated)

        assertFalse("gate helper must exclude the row from batch handling on failure (skip-this-cycle)", admittedToBatch)
        assertEquals(
            "the stale-PK row must be untouched — no partial mutation from the failed repossession",
            "SAF row (pre-throw)",
            db.songDao().findSongById(stalePk)?.title,
        )
        assertNull(
            "the rotated row must NOT have landed in the DB — repossession threw before its upsert ran",
            db.songDao().findSongById(778L),
        )
    }

    // =========================================================================
    // Regression: an OTHER row in the same hypothetical batch is unaffected by one row's
    // repossession failure — proves the fail-soft "skip-this-row-only" semantics the campaign
    // mandates ("assert the batch is NOT aborted, other rows still upsert").
    // =========================================================================

    @Test
    fun `failure-injection - a throwing repossession for one row does not block another row's own repossession`() = runBlocking {
        val stalePkA = 601L
        val stalePkB = 602L
        db.songDao().upsert(
            listOf(
                safEntity(id = stalePkA, fileName = "a.flac", title = "A (pre-throw)"),
                safEntity(id = stalePkB, fileName = "b.flac", title = "B (pre-rotation)"),
            ),
        )
        db.songDao().insertSplitOverrideIfAbsent(stalePkB)
        val throwingDao = ThrowingRepossessDao(db.songDao())
        val rotatedA = safEntity(id = 701L, fileName = "a.flac", title = "A (should not land)")

        // Row A: repossession throws (via the throwing wrapper).
        val admittedA = driveDocidRotation(throwingDao, stalePkA, rotatedA)
        assertFalse(admittedA)
        assertEquals("A (pre-throw)", db.songDao().findSongById(stalePkA)?.title)
        assertNull(db.songDao().findSongById(701L))

        // Row B: repossession succeeds via the REAL dao (simulating "sibling rows in the same
        // sync cycle are unaffected by a different row's failure" — the .filter{} predicate
        // is per-row, so B's success is entirely independent of A's throw).
        val rotatedB = safEntity(id = 702L, fileName = "b.flac", title = "B (post-rotation)")
        val admittedB = driveDocidRotation(db.songDao(), stalePkB, rotatedB)
        assertFalse(admittedB)
        assertNull("B's stale row must be gone — its repossession succeeded", db.songDao().findSongById(stalePkB))
        assertEquals("B (post-rotation)", db.songDao().findSongById(702L)?.title)
        assertTrue(
            "B's split must survive its own successful repossession, unaffected by A's failure",
            db.songDao().hasSplitOverride(702L),
        )
    }
}
