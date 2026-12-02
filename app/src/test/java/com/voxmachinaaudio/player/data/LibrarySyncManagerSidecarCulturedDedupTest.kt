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
 * Unit tests for the sidecar-cultured dedup gate ([applySidecarCulturedDedupGate], G5) —
 * ADAPTED by the Rite of the Faithful Cleave, Gate G3 (2026-07-14).
 *
 * **Why this file switched from a hand-rolled [SongDao] fake to a real (in-memory) Room
 * database:** pre-rite, the gate's sidecar branch was a bare [SongDao.deleteMediaStoreById]
 * call — a fake tracking the call list was sufficient. Post-rite, the branch routes through
 * [SongDao.repossessCanonicalKeyAndUpsert], whose whole purpose is to atomically transfer a
 * `song_split_override` row across the CASCADE-triggering delete (Rite of the Steadfast
 * Census — Gate G1) — that FK-cascade transfer is genuine SQLite behavior no fake DAO can
 * exercise. Same in-memory Room + Robolectric pattern as
 * [com.voxmachinaaudio.player.data.db.SongDaoCanonicalKeyRepossessionTest] /
 * [LibrarySyncManagerSteadfastCensusG1Test].
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): the sidecar-collision branch (`msRowId != null`) now calls
 *   [SongDao.repossessCanonicalKeyAndUpsert] (not a bare delete) and returns `false` — the
 *   caller's batch must exclude the entity because it is upserted INSIDE that call. The
 *   `key !in mediaStoreKeys` (`true`), non-sidecar (`false`), and `msRowId == null` (`true`)
 *   paths are byte-for-byte untouched — still directly assertable without Room.
 * TA2 (user-observable): a listener who split a track whose MediaStore-seed row is later
 *   superseded by a SAF twin for a sidecar-cultured `{dsf,dff,wv}` file (Charter A1.1) no
 *   longer has that split silently reversed by the authority handoff — the split survives
 *   under the SAF entity's id (site: MS→SAF sidecar handoff, Rite of the Faithful Cleave G3).
 * TA3 (invariant): the Rite of Collation split-override invariant (a user's manual split
 *   decision is durable user data, not derived state) holds across this re-key seam, matching
 *   the sibling invariant Steadfast G1 defended on the `changedIds` leg and Faithful Cleave G2
 *   defends on the SAF docid-rotation leg. Failure-injection: a repossession throw does not
 *   propagate past the gate (the `.filter{}` blast-radius the `runCatching` wrap exists to
 *   contain) and the stale MS row is left exactly as the rolled-back `@Transaction` would
 *   leave it — untouched.
 *
 * Rite of the Folder Witnesses — Gate 5. Sidecar branch adapted: Rite of the Faithful Cleave —
 * Gate G3.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerSidecarCulturedDedupTest {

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
     *  rolling back before any row mutation is observable (the failure-injection shape the
     *  gate's `runCatching` wrap exists to contain). */
    private class ThrowingRepossessDao(private val delegate: SongDao) : SongDao by delegate {
        override suspend fun repossessCanonicalKeyAndUpsert(staleId: Long, staleSourceType: Int, replacement: SongEntity) {
            throw IllegalStateException("simulated repossession failure for staleId=$staleId")
        }
    }

    private fun msSeed(id: Long, fileName: String, title: String = "ms seed $id"): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = "a",
        album = "al",
        albumId = 0L,
        durationMs = 0L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        fileName = fileName,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    private fun safEntity(id: Long, fileName: String, title: String = "t"): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = "a",
        album = "al",
        albumId = 0L,
        durationMs = 0L,
        uri = "content://saf/$fileName",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        fileName = fileName,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
    )

    // =========================================================================
    // TA1 — gate flip control flow (repossess instead of bare delete; false always for the
    // sidecar-collision branch; other branches byte-for-byte untouched)
    // =========================================================================

    @Test
    fun `gate flip - saf wins for dff when ms key collides, repossesses and excludes entity from batch`() = runBlocking {
        db.songDao().upsert(listOf(msSeed(id = 42L, fileName = "track.dff")))
        val entity = safEntity(id = -900L, fileName = "track.dff", title = "SAF winner")
        val key = entity.canonicalLocation to entity.fileName
        val msKeys = setOf(key)
        val keyToId = mapOf(key to 42L)

        val pass = applySidecarCulturedDedupGate(db.songDao(), entity, key, msKeys, keyToId)

        assertFalse(
            "sidecar-cultured .dff SAF entity must be EXCLUDED from the caller's batch — it is " +
                "already upserted inside repossessCanonicalKeyAndUpsert",
            pass,
        )
        assertNull("MS-seed loser (id 42) must be gone", db.songDao().findSongById(42L))
        val survivor = db.songDao().findSongById(-900L)
        assertEquals("SAF winner must survive under its own id", "SAF winner", survivor?.title)
        assertEquals(SongEntity.SOURCE_FILESYSTEM, survivor?.sourceType)
    }

    @Test
    fun `gate flip - mainstream mp3 still loses to ms - untouched path`() = runBlocking {
        db.songDao().upsert(listOf(msSeed(id = 42L, fileName = "track.mp3")))
        val entity = safEntity(id = -901L, fileName = "track.mp3")
        val key = entity.canonicalLocation to entity.fileName
        val msKeys = setOf(key)
        val keyToId = mapOf(key to 42L)

        val pass = applySidecarCulturedDedupGate(db.songDao(), entity, key, msKeys, keyToId)

        assertFalse("mainstream .mp3 SAF entity must be filtered out when MS owns the key", pass)
        assertEquals(
            "no repossession should fire for mainstream extensions — MS row untouched",
            "ms seed 42",
            db.songDao().findSongById(42L)?.title,
        )
    }

    @Test
    fun `gate flip - null msRowId skips repossess cleanly - untouched path`() = runBlocking {
        val entity = safEntity(id = -902L, fileName = "track.dsf")
        val key = entity.canonicalLocation to entity.fileName
        val msKeys = setOf(key)
        // keyToId intentionally missing the entry — simulates the dedup-gate race where
        // mediaStoreKeys carries the key but the id-projection map does not.
        val keyToId = emptyMap<Pair<String, String>, Long>()

        val pass = applySidecarCulturedDedupGate(db.songDao(), entity, key, msKeys, keyToId)

        assertTrue("sidecar-cultured .dsf SAF entity must still pass even when msRowId is missing", pass)
    }

    // =========================================================================
    // TA2/TA3 — split-survival (the rite's new guarantee)
    // =========================================================================

    @Test
    fun `split survives the MS-to-SAF sidecar handoff under the SAF entity's id`() = runBlocking {
        db.songDao().upsert(listOf(msSeed(id = 77L, fileName = "album.dff", title = "MS seed, user-split")))
        db.songDao().insertSplitOverrideIfAbsent(77L)
        val entity = safEntity(id = -903L, fileName = "album.dff", title = "SAF winner")
        val key = entity.canonicalLocation to entity.fileName

        val pass = applySidecarCulturedDedupGate(
            db.songDao(), entity, key, setOf(key), mapOf(key to 77L),
        )

        assertFalse(pass)
        assertNull("MS-seed loser must be gone", db.songDao().findSongById(77L))
        assertFalse(
            "loser's split override must not survive under the dead MS id",
            db.songDao().hasSplitOverride(77L),
        )
        assertTrue(
            "the SAF winner id must inherit the transferred split override — a user's manual " +
                "split must survive the MS→SAF sidecar authority handoff",
            db.songDao().hasSplitOverride(-903L),
        )
    }

    // =========================================================================
    // Failure-injection (second-pass Logis P2 — MANDATORY): a throwing repossession must not
    // propagate past the gate, and the stale row must be left exactly as a rolled-back
    // @Transaction would leave it.
    // =========================================================================

    @Test
    fun `failure-injection - a throwing repossession does not crash and the stale ms row survives untouched`() = runBlocking {
        db.songDao().upsert(listOf(msSeed(id = 55L, fileName = "album.wv", title = "MS seed (pre-throw)")))
        val throwingDao = ThrowingRepossessDao(db.songDao())
        val entity = safEntity(id = -904L, fileName = "album.wv", title = "SAF winner (should not land)")
        val key = entity.canonicalLocation to entity.fileName

        val pass = applySidecarCulturedDedupGate(
            throwingDao, entity, key, setOf(key), mapOf(key to 55L),
        )

        assertFalse("gate must still exclude the entity from the batch on failure (skip-this-cycle)", pass)
        assertEquals(
            "the stale MS row must be untouched — no partial mutation from the failed repossession",
            "MS seed (pre-throw)",
            db.songDao().findSongById(55L)?.title,
        )
        assertNull(
            "the SAF entity must NOT have landed in the DB — repossession threw before its upsert ran",
            db.songDao().findSongById(-904L),
        )
    }

    // =========================================================================
    // Gate F re-arm seam (Rite of the Unwearied Witness — Gate F, second-round
    // seam-coverage fixup, Scrutator P0): the `onRepossessed` callback must fire
    // ONLY on the branch that actually COMMITS the MS-seed→SAF authority handoff,
    // never on a plain pass-through `true` branch and never on `.onFailure`.
    // =========================================================================

    @Test
    fun `onRepossessed fires on a committed sidecar repossession`() = runBlocking {
        db.songDao().upsert(listOf(msSeed(id = 42L, fileName = "track.dff")))
        val entity = safEntity(id = -900L, fileName = "track.dff", title = "SAF winner")
        val key = entity.canonicalLocation to entity.fileName
        var fired = false

        val pass = applySidecarCulturedDedupGate(
            db.songDao(), entity, key, setOf(key), mapOf(key to 42L),
            onRepossessed = { fired = true },
        )

        assertFalse(pass)
        assertTrue("onRepossessed must fire when the repossession actually commits", fired)
    }

    @Test
    fun `onRepossessed does NOT fire on the no-collision pass-through branch`() = runBlocking {
        val entity = safEntity(id = -905L, fileName = "track.dff")
        val key = entity.canonicalLocation to entity.fileName
        var fired = false

        val pass = applySidecarCulturedDedupGate(
            db.songDao(), entity, key, mediaStoreKeys = emptySet(), mediaStoreCanonicalKeyToId = emptyMap(),
            onRepossessed = { fired = true },
        )

        assertTrue("no collision — entity passes through", pass)
        assertFalse("onRepossessed must NOT fire — nothing was repossessed", fired)
    }

    @Test
    fun `onRepossessed does NOT fire on the defensive null-msRowId pass-through branch`() = runBlocking {
        val entity = safEntity(id = -902L, fileName = "track.dsf")
        val key = entity.canonicalLocation to entity.fileName
        var fired = false

        val pass = applySidecarCulturedDedupGate(
            db.songDao(), entity, key, mediaStoreKeys = setOf(key), mediaStoreCanonicalKeyToId = emptyMap(),
            onRepossessed = { fired = true },
        )

        assertTrue(pass)
        assertFalse("onRepossessed must NOT fire — the defensive branch commits nothing", fired)
    }

    @Test
    fun `onRepossessed does NOT fire when the repossession throws`() = runBlocking {
        db.songDao().upsert(listOf(msSeed(id = 55L, fileName = "album.wv", title = "MS seed (pre-throw)")))
        val throwingDao = ThrowingRepossessDao(db.songDao())
        val entity = safEntity(id = -904L, fileName = "album.wv")
        val key = entity.canonicalLocation to entity.fileName
        var fired = false

        val pass = applySidecarCulturedDedupGate(
            throwingDao, entity, key, setOf(key), mapOf(key to 55L),
            onRepossessed = { fired = true },
        )

        assertFalse(pass)
        assertFalse("onRepossessed must NOT fire — the @Transaction rolled back", fired)
    }

    // --- Arbiter-seam exemption (rev2.7 P0 corrective patch): closes MS↔SAF churn loop.
    // Pure functions — unaffected by the Faithful Cleave G3 adaptation. ---

    @Test
    fun `arbiter exemption - sidecar-cultured dff with existing FS row skips migration`() {
        val skip = applySidecarCulturedArbiterExemption(fsRowId = 42L, entity = safEntity(id = -1L, fileName = "track.dff"))
        assertTrue("sidecar-cultured .dff with SAF twin must skip MS→FS migration (Charter A1.1)", skip)
    }

    @Test
    fun `arbiter exemption - mainstream mp3 with existing FS row does not skip`() {
        val skip = applySidecarCulturedArbiterExemption(fsRowId = 42L, entity = safEntity(id = -1L, fileName = "track.mp3"))
        assertFalse("mainstream .mp3 must NOT skip — Arbiter migrates FS→MS as before", skip)
    }

    @Test
    fun `arbiter exemption - sidecar-cultured dff with no FS row (I25) does not skip`() {
        val skip = applySidecarCulturedArbiterExemption(fsRowId = null, entity = safEntity(id = -1L, fileName = "track.dff"))
        assertFalse("no FS twin (I25 no-SAF-coverage): MS row must enter the cache normally", skip)
    }

    @Test
    fun `arbiter exemption - steady-state proof helper returns true twice for same SAF-covered dff`() {
        // Steady-state no-churn proof (Logis mandate): calling the predicate twice for the same
        // (fsRowId, sidecar-cultured entity) is idempotent. The Arbiter therefore cannot oscillate
        // sync-to-sync — the MS candidate is dropped every time SAF coverage exists.
        val entity = safEntity(id = -1L, fileName = "track.dff")
        val first = applySidecarCulturedArbiterExemption(fsRowId = 42L, entity = entity)
        val second = applySidecarCulturedArbiterExemption(fsRowId = 42L, entity = entity)
        assertTrue("first call must skip", first)
        assertTrue("second call must also skip (no churn)", second)
    }
}
