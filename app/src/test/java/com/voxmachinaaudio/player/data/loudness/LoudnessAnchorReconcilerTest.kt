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

package com.voxmachinaaudio.player.data.loudness

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Composition proof for [LoudnessAnchorReconciler] — Rite of the Unbidden
 * Level, Remediation Wave 1 [P0] cure (CLAVE VERDICTS (5), Warmaster-ruled
 * BUILD). `memory/proposed/campaign_rite_of_the_unbidden_level.md` §3, §13
 * G1 ("else INV-9 is dead on arrival"), G6 carried.
 *
 * Real in-memory Room (same house pattern as [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIoTest] /
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorChurnMatrixRobolectricTest])
 * — [LoudnessAnchorReconciler.runReconcile] runs against a REAL `songs` table
 * and a REAL `loudness_measurements` table, calling the REAL
 * [LoudnessAnchor.resolve] cascade, never a mocked resolver.
 *
 * Mirrors [com.voxmachinaaudio.player.data.sanctum.SanctumReconcilerTest]'s
 * split: algorithm tests (a)-(e) invoke [LoudnessAnchorReconciler.runReconcile]
 * directly; test (f) covers the `.drop(1)` subscription discipline via
 * `runTest` + [UnconfinedTestDispatcher] with an overridden `runReconcile`.
 *
 * The re-key scenario mirrors [com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIoTest]'s
 * own DELETE+reinsert-under-new-songId idiom exactly (simulating a MediaStore
 * re-key: the stored measurement's songId no longer names a live row; a NEW
 * row with a different songId but the SAME anchor now exists).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessAnchorReconcilerTest {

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

    private fun songEntity(
        id: Long,
        title: String = "Song",
        artist: String = "Artist",
        durationMs: Long = 180_000L,
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
    ) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 1L,
        durationMs = durationMs,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        fileName = "track$id.flac",
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
    )

    private fun measurementRow(
        songId: Long,
        fingerprint: String = "song|artist|180000",
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
        integratedLufs: Double = -18.0,
        provenance: LoudnessProvenance = LoudnessProvenance.SCANNED,
    ) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = fingerprint,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
        integratedLufs = integratedLufs,
        truePeakDbtp = -1.0,
        measuredAtMs = 1_000L,
        provenance = provenance,
    )

    private fun reconciler(scanFlow: MutableStateFlow<Long> = MutableStateFlow(0L)) =
        LoudnessAnchorReconciler(
            scanGeneration = scanFlow,
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
        )

    // =========================================================================
    // (a) Re-key scenario — a stored measurement's songId no longer names a
    // live song, but a live song with the SAME anchor exists under a NEW
    // songId (the DELETE+reinsert-under-new-songId idiom).
    // =========================================================================

    @Test
    fun `(a) a re-keyed live song remaps its orphaned measurement to the new songId`() = runBlocking {
        // Pre-rekey: measured under stale songId 500 — then that song row is
        // DELETED (simulating a MediaStore re-key tearing down the old row)
        // and a NEW songs row with the SAME anchor is inserted under songId 900.
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 500L))
        db.songDao().upsert(listOf(songEntity(id = 900L))) // the re-keyed live row only

        reconciler().runReconcile()

        assertNull("the stale songId=500 row must be remapped away", db.loudnessMeasurementDao().findBySongId(500L))
        val remapped = db.loudnessMeasurementDao().findBySongId(900L)
        assertNotNull("the measurement must now be keyed to the live songId=900", remapped)
        assertEquals(-18.0, remapped!!.integratedLufs, 0.0)
    }

    // =========================================================================
    // (b) Metadata-only retag through the reconciler — tier 2, fileSize refresh.
    // =========================================================================

    @Test
    fun `(b) a metadata-only retag accepts at tier 2 and refreshes fileSize`() = runBlocking {
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 500L, fileSize = 40_000_000L))
        // Re-keyed live row: same anchor except fileSize (tag-block rewrite).
        db.songDao().upsert(listOf(songEntity(id = 900L, fileSize = 40_006_144L)))

        reconciler().runReconcile()

        val remapped = db.loudnessMeasurementDao().findBySongId(900L)
        assertNotNull(remapped)
        assertEquals(40_006_144L, remapped!!.fileSize)
        assertEquals("tier-2 accept must flag reverifyPending", true, remapped.reverifyPending)
    }

    // =========================================================================
    // (c) Ambiguity — two live songs share the fingerprint, orphan drops.
    // =========================================================================

    @Test
    fun `(c) an ambiguous anchor (two live songs sharing the fingerprint) drops — never a wrong assignment`() = runBlocking {
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 500L))
        // Two DIFFERENT live songs both share the same fingerprint/anchor —
        // genuinely ambiguous; the resolver must drop, not guess.
        db.songDao().upsert(
            listOf(
                songEntity(id = 901L),
                songEntity(id = 902L),
            ),
        )

        reconciler().runReconcile()

        // Neither live song is wrongly remapped; the orphan is cleaned up
        // (it matches no single live song) rather than guessed onto one.
        assertNull(db.loudnessMeasurementDao().findBySongId(901L))
        assertNull(db.loudnessMeasurementDao().findBySongId(902L))
        assertNull("a dropped orphan must not remain at its stale songId either — it is cleaned up", db.loudnessMeasurementDao().findBySongId(500L))
    }

    @Test
    fun `(c2) duplicate stored anchors (two orphans sharing the fingerprint) for ONE live song drop both`() = runBlocking {
        // The symmetric ambiguity case LoudnessAnchor.resolve's OWN per-call
        // contract already detects: one live song, but TWO stored candidates
        // share its fingerprint — the resolver itself returns Dropped (never
        // this reconciler's reverse-ambiguity guard, which only fires on the
        // OTHER direction). Proves both ambiguity directions are covered.
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 500L))
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 501L))
        db.songDao().upsert(listOf(songEntity(id = 900L)))

        reconciler().runReconcile()

        assertNull("neither duplicate orphan may be guessed onto the live song", db.loudnessMeasurementDao().findBySongId(900L))
        assertEquals(
            "both duplicate orphans must be cleaned up (dropped, never remapped)",
            0,
            db.loudnessMeasurementDao().count(),
        )
    }

    // =========================================================================
    // (d) Genuinely dead orphan — no live song shares its fingerprint at all
    // — cleaned up by deleteByIds, never left as permanent numerator inflation.
    // =========================================================================

    @Test
    fun `(d) an orphan matching no live song at all is deleted — never inflates the coverage numerator`() = runBlocking {
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 500L, fingerprint = "deleted song|artist|180000"))
        // A live song exists, but shares NO fingerprint with the orphan.
        db.songDao().upsert(listOf(songEntity(id = 1L, title = "Unrelated Song")))

        assertEquals(1, db.loudnessMeasurementDao().count())
        reconciler().runReconcile()

        assertEquals(
            "the genuinely-dead orphan must be deleted, not left inflating the store",
            0,
            db.loudnessMeasurementDao().count(),
        )
    }

    // =========================================================================
    // (e) A sync with no changes (no orphans) is a no-op.
    // =========================================================================

    @Test
    fun `(e) a sync with no orphaned measurements is a no-op`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L)))
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 1L))

        reconciler().runReconcile()

        val row = db.loudnessMeasurementDao().findBySongId(1L)
        assertNotNull("the already-correctly-keyed row must be untouched", row)
        assertEquals(-18.0, row!!.integratedLufs, 0.0)
        assertEquals(1, db.loudnessMeasurementDao().count())
    }

    @Test
    fun `(e2) an empty library (no live songs yet) is a no-op — never wipes the store`() = runBlocking {
        // No songs rows at all — a transient empty snapshot must never drive
        // deleteByIds pass with an empty/zero orphan set, which must be a no-op.
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 500L))

        reconciler().runReconcile()

        assertEquals(
            "an empty live-song snapshot must never delete existing measurements",
            1,
            db.loudnessMeasurementDao().count(),
        )
    }

    // =========================================================================
    // (g) Concurrent-destination-collision — Veritas Wave 1 fixup [P0],
    // INV-12 amendment (the reconciler is a FIFTH writer against
    // loudness_measurements and must carry the same write-time guard the
    // other four writers already do).
    // =========================================================================

    @Test
    fun `(g) a concurrent writer's fresh row at the destination is never collided with — skip, not throw, batch completes, orphan deleted`() = runBlocking {
        // Two orphans share DIFFERENT fingerprints, both destined to remap
        // onto live songs. One destination (900L) already has a FRESH row —
        // simulating a concurrent BackfillWorker/QueueDomainScanner pass that
        // measured that exact live song between this reconciler's read and
        // its write. The prior unguarded bulkRemap would have thrown an
        // SQLiteConstraintException on THIS entry and rolled back the ENTIRE
        // batch, discarding the sibling (non-colliding) remap too.
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 100L, fingerprint = "colliding|artist|180000"))
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 200L, fingerprint = "clean|artist|180000", integratedLufs = -21.0))
        // The concurrent writer's fresh row, already sitting at the live
        // destination songId (900L) that the colliding orphan (100L) would
        // otherwise remap onto.
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 900L, fingerprint = "colliding|artist|180000", integratedLufs = -14.0, provenance = LoudnessProvenance.SCANNED),
        )

        db.songDao().upsert(
            listOf(
                songEntity(id = 900L, title = "Colliding", artist = "Artist"), // shares the colliding orphan's fingerprint
                songEntity(id = 800L, title = "Clean", artist = "Artist"), // shares the clean orphan's fingerprint
            ),
        )

        // Must not throw.
        reconciler().runReconcile()

        // Colliding entry: the fresh row at 900L is untouched (its OWN fresh
        // value survives, never overwritten by the stale remap), and the
        // stale orphan (100L) has been cleaned up by deleteByIds (it is
        // not a live songId, so it falls through — never silently retained
        // as permanent numerator inflation, but also never wrongly remapped
        // onto the fresh row).
        val freshRow = db.loudnessMeasurementDao().findBySongId(900L)
        assertNotNull("the concurrent writer's fresh row must survive untouched", freshRow)
        assertEquals(-14.0, freshRow!!.integratedLufs, 0.0)
        assertNull(
            "the collision-skipped stale orphan must be cleaned up by the post-remap deleteByIds pass",
            db.loudnessMeasurementDao().findBySongId(100L),
        )

        // Non-colliding entry: applied normally — proving the collision on
        // the OTHER entry did not roll back this sibling remap.
        assertNull("the non-colliding orphan's old songId must no longer resolve", db.loudnessMeasurementDao().findBySongId(200L))
        val remapped = db.loudnessMeasurementDao().findBySongId(800L)
        assertNotNull("the non-colliding remap must have applied despite the sibling collision", remapped)
        assertEquals(-21.0, remapped!!.integratedLufs, 0.0)
    }

    // =========================================================================
    // (f) .drop(1) subscription discipline — mirrors SanctumReconcilerTest's
    // own test (e) exactly.
    // =========================================================================

    @Test
    fun `(f) scanGeneration does not fire on subscription and fires once per increment`() =
        runTest(UnconfinedTestDispatcher()) {
            val scanFlow = MutableStateFlow(0L)
            var reconcileCallCount = 0

            val reconciler = object : LoudnessAnchorReconciler(
                scanGeneration = scanFlow,
                songDao = db.songDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                reconcilerScope = backgroundScope,
            ) {
                override suspend fun runReconcile() {
                    reconcileCallCount++
                }
            }

            reconciler.start()
            advanceUntilIdle()

            assertEquals(
                "Subscription alone must NOT trigger runReconcile (.drop(1) regression guard)",
                0,
                reconcileCallCount,
            )

            scanFlow.value = 1L
            advanceUntilIdle()

            assertEquals(
                "First scanGeneration increment must trigger exactly one runReconcile call",
                1,
                reconcileCallCount,
            )

            scanFlow.value = 2L
            advanceUntilIdle()

            assertEquals(
                "Second scanGeneration increment must trigger exactly one additional call",
                2,
                reconcileCallCount,
            )
        }
}
