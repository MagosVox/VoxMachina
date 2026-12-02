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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Round-trip proof for [LoudnessMeasurementDao] — Rite of the Unbidden
 * Level, Gate 1 ("The Cached Level").
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §13 G1, §16
 * churn-matrix cells: DAO round-trip, bulk-remap correctness.
 *
 * Same in-memory Room + Robolectric pattern as
 * [com.voxmachinaaudio.player.data.db.ChartaProvenanceDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDaoTest {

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

    private fun row(
        songId: Long,
        fingerprint: String = "a song|an artist|180000",
        bitDepth: Int? = 16,
        sampleRate: Int? = 44100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
        integratedLufs: Double = -18.0,
        truePeakDbtp: Double = -1.0,
        measuredAtMs: Long = 1_000L,
        provenance: LoudnessProvenance = LoudnessProvenance.SCANNED,
        reverifyPending: Boolean = false,
    ) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = fingerprint,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
        integratedLufs = integratedLufs,
        truePeakDbtp = truePeakDbtp,
        measuredAtMs = measuredAtMs,
        provenance = provenance,
        reverifyPending = reverifyPending,
    )

    // =========================================================================
    // Point lookup / upsert round-trip
    // =========================================================================

    @Test
    fun `upsert then findBySongId round-trips every field`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        val original = row(
            songId = 1L,
            integratedLufs = -16.4,
            truePeakDbtp = -0.8,
            provenance = LoudnessProvenance.SCANNED,
        )
        dao.upsert(original)

        val result = dao.findBySongId(1L)

        assertEquals(original, result)
    }

    @Test
    fun `findBySongId returns null for a never-measured songId`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        assertNull(dao.findBySongId(999L))
    }

    @Test
    fun `upsert replaces the prior row wholesale on re-measure`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 5L, integratedLufs = -20.0, provenance = LoudnessProvenance.SCANNED))
        dao.upsert(row(songId = 5L, integratedLufs = -14.5, provenance = LoudnessProvenance.ASSAY_HARVEST))

        val result = dao.findBySongId(5L)

        assertEquals(-14.5, result!!.integratedLufs, 0.0)
        assertEquals(LoudnessProvenance.ASSAY_HARVEST, result.provenance)
    }

    // =========================================================================
    // Anchor-candidate query
    // =========================================================================

    @Test
    fun `anchorCandidatesByFingerprint returns every row sharing the fingerprint, none other`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 1L, fingerprint = "same|same|180000"))
        dao.upsert(row(songId = 2L, fingerprint = "same|same|180000", fileSize = 41_000_000L))
        dao.upsert(row(songId = 3L, fingerprint = "different|different|180000"))

        val candidates = dao.anchorCandidatesByFingerprint("same|same|180000")

        assertEquals(2, candidates.size)
        assertEquals(setOf(1L, 2L), candidates.map { it.songId }.toSet())
    }

    @Test
    fun `AnchorCandidateRow maps onto LoudnessAnchor Candidate verbatim`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 9L, fingerprint = "fp", bitDepth = 24, sampleRate = 96000, mimeType = "audio/flac", fileSize = 123L))

        val candidateRow = dao.anchorCandidatesByFingerprint("fp").single()
        val mapped = candidateRow.toAnchorCandidate()

        assertEquals(9L, mapped.songId)
        assertEquals(
            LoudnessAnchor.Stamp(
                fingerprint = "fp",
                bitDepth = 24,
                sampleRate = 96000,
                mimeType = "audio/flac",
                fileSize = 123L,
            ),
            mapped.stamp,
        )
    }

    // =========================================================================
    // Bulk remap correctness
    // =========================================================================

    @Test
    fun `bulkRemap strict-tier entry re-keys songId without touching fileSize or reverifyPending`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 100L, fileSize = 40_000_000L, reverifyPending = false))

        dao.bulkRemap(listOf(RemapEntry(oldSongId = 100L, newSongId = 200L, refreshFileSize = null)))

        assertNull("Old songId must no longer resolve after remap", dao.findBySongId(100L))
        val remapped = dao.findBySongId(200L)
        assertEquals(40_000_000L, remapped!!.fileSize)
        assertTrue(
            "Strict-tier remap must not flag reverifyPending",
            !remapped.reverifyPending,
        )
    }

    @Test
    fun `bulkRemap tier-2 entry re-keys songId, refreshes fileSize, and sets reverifyPending`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 101L, fileSize = 40_000_000L, reverifyPending = false))

        dao.bulkRemap(
            listOf(RemapEntry(oldSongId = 101L, newSongId = 201L, refreshFileSize = 40_500_000L)),
        )

        assertNull(dao.findBySongId(101L))
        val remapped = dao.findBySongId(201L)
        assertEquals(40_500_000L, remapped!!.fileSize)
        assertTrue(
            "Tier-2 (metadata-retag) remap must flag reverifyPending",
            remapped.reverifyPending,
        )
    }

    @Test
    fun `bulkRemap applies every entry, each in its own per-row transaction`() = runBlocking {
        // Veritas Wave 1 fixup [P0] — bulkRemap no longer wraps the whole list
        // in ONE all-or-nothing transaction (see remapOne's own KDoc); this
        // test proves the ordinary multi-entry no-collision case still
        // applies every entry correctly under the new per-row shape.
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 1L))
        dao.upsert(row(songId = 2L, fingerprint = "other|other|180000"))

        val applied = dao.bulkRemap(
            listOf(
                RemapEntry(oldSongId = 1L, newSongId = 11L, refreshFileSize = null),
                RemapEntry(oldSongId = 2L, newSongId = 12L, refreshFileSize = null),
            ),
        )

        assertEquals("both entries must apply — no collision in this scenario", 2, applied)
        assertNull(dao.findBySongId(1L))
        assertNull(dao.findBySongId(2L))
        assertEquals(11L, dao.findBySongId(11L)?.songId)
        assertEquals(12L, dao.findBySongId(12L)?.songId)
    }

    // =========================================================================
    // Destination-collision guard (Veritas Wave 1 fixup [P0], INV-12 amendment)
    // =========================================================================

    @Test
    fun `bulkRemap SKIPS an entry whose destination already has a fresh row — never throws, never rolls back siblings`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        // Two orphans, both to be remapped.
        dao.upsert(row(songId = 100L, fingerprint = "a|a|180000", integratedLufs = -20.0))
        dao.upsert(row(songId = 200L, fingerprint = "b|b|180000", integratedLufs = -21.0))
        // A concurrent writer (BackfillWorker/QueueDomainScanner) already
        // measured songId=100's destination FRESH, between this reconciler's
        // read and its write — simulated by pre-inserting a row at the
        // destination songId before bulkRemap runs.
        dao.upsert(row(songId = 900L, fingerprint = "a|a|180000", integratedLufs = -14.0, provenance = LoudnessProvenance.SCANNED))

        val applied = dao.bulkRemap(
            listOf(
                RemapEntry(oldSongId = 100L, newSongId = 900L, refreshFileSize = null), // collides
                RemapEntry(oldSongId = 200L, newSongId = 800L, refreshFileSize = null), // no collision
            ),
        )

        assertEquals("only the non-colliding entry must apply", 1, applied)

        // Colliding entry: skipped — no throw, the fresh row at 900L is
        // untouched (still its OWN fresh value, never overwritten), and the
        // stale orphan at 100L is left in place (becomes eligible for
        // deleteByIds, never silently lost).
        val freshRow = dao.findBySongId(900L)
        assertEquals("the fresh row at the destination must be UNTOUCHED by the skipped remap", -14.0, freshRow!!.integratedLufs, 0.0)
        assertEquals(
            "the stale orphan (skipped, not remapped) must remain at its OLD songId — " +
                "never silently dropped, so it is still eligible for deleteByIds",
            100L,
            dao.findBySongId(100L)?.songId,
        )

        // Non-colliding entry: applied normally, sibling to the collision —
        // proving one collision does NOT roll back the rest of the batch
        // (the exact defect the prior single-transaction bulkRemap carried).
        assertNull("the non-colliding entry's old songId must no longer resolve", dao.findBySongId(200L))
        val remapped = dao.findBySongId(800L)
        assertEquals(-21.0, remapped!!.integratedLufs, 0.0)
    }

    @Test
    fun `a collision-skipped orphan is cleaned up by deleteByIds afterward — never inflates the store`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 100L, fingerprint = "a|a|180000"))
        dao.upsert(row(songId = 900L, fingerprint = "a|a|180000", provenance = LoudnessProvenance.SCANNED))

        dao.bulkRemap(listOf(RemapEntry(oldSongId = 100L, newSongId = 900L, refreshFileSize = null)))
        // Mirrors LoudnessAnchorReconciler's own post-bulkRemap deleteByIds
        // call — the skipped orphan (still at songId=100, which is not a
        // live song) must be cleaned up, never left as permanent numerator
        // inflation. deleteByIds takes the orphan id list directly (invert-
        // then-IN — Rite of the Sealed Breach, G1), not the live set.
        dao.deleteByIds(songIds = listOf(100L))

        assertNull(
            "the skipped-collision orphan must be deleted by the post-remap deleteByIds pass",
            dao.findBySongId(100L),
        )
        assertEquals(900L, dao.findBySongId(900L)?.songId)
    }

    @Test
    fun `remapOne returns false on collision and true on success`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 1L, fingerprint = "a|a|180000"))
        dao.upsert(row(songId = 900L, fingerprint = "a|a|180000"))

        val collided = dao.remapOne(RemapEntry(oldSongId = 1L, newSongId = 900L, refreshFileSize = null))
        assertTrue("remapOne must return false on a destination collision", !collided)

        dao.upsert(row(songId = 2L, fingerprint = "b|b|180000"))
        val succeeded = dao.remapOne(RemapEntry(oldSongId = 2L, newSongId = 999L, refreshFileSize = null))
        assertTrue("remapOne must return true when the remap actually applies", succeeded)
        assertEquals(999L, dao.findBySongId(999L)?.songId)
    }

    @Test
    fun `remapOne with oldSongId equal to newSongId (metadata-only retag, no re-key) is never treated as a collision`() = runBlocking {
        // Regression guard — this exact scenario broke during Veritas Wave 1
        // fixup construction: a metadata-only retag whose songId did NOT
        // change (LoudnessAnchorChurnMatrixRobolectricTest's own "metadata-only
        // retag" cell) would otherwise find its OWN current row at
        // findBySongId(newSongId) and be wrongly skipped as a "collision"
        // with itself.
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 500L, fileSize = 40_000_000L, reverifyPending = false))

        val applied = dao.remapOne(
            RemapEntry(oldSongId = 500L, newSongId = 500L, refreshFileSize = 40_006_144L),
        )

        assertTrue(
            "oldSongId == newSongId must NEVER be treated as a destination collision",
            applied,
        )
        val result = dao.findBySongId(500L)
        assertEquals(40_006_144L, result!!.fileSize)
        assertTrue("tier-2 retag must flag reverifyPending", result.reverifyPending)
    }

    // =========================================================================
    // Orphan cleanup + counts
    // =========================================================================

    @Test
    fun `deleteByIds removes exactly the rows named, none other`() = runBlocking {
        /**
         * TA1 (what tested): Upserts three rows (songId 1,2,3), calls
         *   `dao.deleteByIds(songIds = listOf(2L))`, asserts songId 2 is gone
         *   and 1/3 are untouched.
         * TA2 (user-observable): A single removed/re-keyed track's cached
         *   loudness measurement disappears from the store; every other
         *   track's cached gain/measurement is unaffected.
         * TA3 (semantics): Preserves the G1 invert-then-IN contract (Rite of
         *   the Sealed Breach, G1) — `deleteByIds` takes the explicit id list
         *   to remove (union/`IN` semantics), never the live/keep set.
         */
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 1L))
        dao.upsert(row(songId = 2L, fingerprint = "b|b|180000"))
        dao.upsert(row(songId = 3L, fingerprint = "c|c|180000"))

        dao.deleteByIds(songIds = listOf(2L))

        assertEquals(1L, dao.findBySongId(1L)?.songId)
        assertNull("songId 2 was named for deletion — must be dropped", dao.findBySongId(2L))
        assertEquals(3L, dao.findBySongId(3L)?.songId)
    }

    @Test
    fun `deleteByIds with an empty id list is a no-op`() = runBlocking {
        /**
         * TA1 (what tested): Upserts three rows, calls
         *   `dao.deleteByIds(songIds = emptyList())`, asserts `count() == 3`
         *   and every row is still individually resolvable.
         * TA2 (user-observable): A reconciliation pass that finds zero
         *   orphans this cycle never touches the loudness store — no cached
         *   gain measurement is ever lost when there is nothing to clean up.
         * TA3 (semantics): Preserves the `emptyList()` short-circuit guard
         *   (Logis [P2] fixup, retained across the G1 rewrite) — belt-and-
         *   suspenders even though `IN ()` is itself vacuously FALSE (unlike
         *   the retired `NOT IN ()`, which was vacuously TRUE and would have
         *   wiped the table).
         */
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 1L))
        dao.upsert(row(songId = 2L, fingerprint = "b|b|180000"))
        dao.upsert(row(songId = 3L, fingerprint = "c|c|180000"))

        dao.deleteByIds(songIds = emptyList())

        assertEquals(
            "An empty orphan-id list must never touch the store",
            3,
            dao.count(),
        )
        assertEquals(1L, dao.findBySongId(1L)?.songId)
        assertEquals(2L, dao.findBySongId(2L)?.songId)
        assertEquals(3L, dao.findBySongId(3L)?.songId)
    }

    @Test
    fun `deleteByIds past the SQLite bind cap deletes only genuine orphans — live rows SURVIVE`() = runBlocking {
        /**
         * TA1 (what tested): Populates 1200 LIVE rows (songId 1..1200,
         *   distinct fingerprints so no anchor-cascade cross-talk) plus 3
         *   genuinely-orphaned rows (songId 90001..90003) — 1200 exceeds
         *   [com.voxmachinaaudio.player.data.FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS]
         *   (999), so the orphan id list alone does not overflow, but this
         *   proves the LIVE rows are never named in the delete call and thus
         *   can never be swept up regardless of library size. Calls
         *   `dao.deleteByIds(songIds = orphanIds)` with only the 3 orphan
         *   ids, then asserts: all 1200 live rows individually resolve via
         *   `findBySongId` (spot-checked at the boundary + both ends), the 3
         *   orphans are gone, and `count() == 1200`.
         * TA2 (user-observable): A listener with a large library (the
         *   audiophile norm — the target device already holds 672 tracks,
         *   larger is common) never loses ANY cached loudness measurement
         *   during ordinary post-scan reconciliation, no matter how many
         *   tracks they own. Before this fix, a library whose SIZE (not
         *   orphan count) crossed the bind cap either threw at
         *   reconciliation or (under the rejected naive "chunk the NOT IN"
         *   fix) silently wiped the ENTIRE loudness_measurements table —
         *   every track's cached ReplayGain-equivalent measurement lost,
         *   forcing a full re-decode of every song in the library.
         * TA3 (semantics): Preserves the Rite of the Sealed Breach G1
         *   contract — `deleteByIds` chunks an explicit orphan-id list under
         *   `IN (...)` union semantics, which is safe to chunk at any
         *   boundary (unlike the retired `NOT IN (:liveSongIds)` form, whose
         *   naive chunking would delete every live row whose id sits in a
         *   DIFFERENT chunk than the one being evaluated). This is the
         *   anti-table-wipe assertion the campaign doc requires — NOT merely
         *   "no crash."
         */
        val dao = db.loudnessMeasurementDao()
        val liveCount = 1200
        for (songId in 1L..liveCount.toLong()) {
            dao.upsert(row(songId = songId, fingerprint = "live-$songId|artist-$songId|180000"))
        }
        val orphanIds = listOf(90_001L, 90_002L, 90_003L)
        for (orphanId in orphanIds) {
            dao.upsert(row(songId = orphanId, fingerprint = "orphan-$orphanId|artist|180000"))
        }

        dao.deleteByIds(songIds = orphanIds)

        assertEquals(
            "every live row must survive a delete pass that named only orphan ids, " +
                "regardless of how far the library exceeds the SQLite bind cap",
            liveCount,
            dao.count(),
        )
        // Spot-check both ends and the bind-cap boundary itself.
        assertEquals(1L, dao.findBySongId(1L)?.songId)
        assertEquals(999L, dao.findBySongId(999L)?.songId)
        assertEquals(1000L, dao.findBySongId(1000L)?.songId)
        assertEquals(liveCount.toLong(), dao.findBySongId(liveCount.toLong())?.songId)
        for (orphanId in orphanIds) {
            assertNull("genuine orphan $orphanId must be removed", dao.findBySongId(orphanId))
        }
    }

    @Test
    fun `deleteByIds chunks internally when the orphan id list itself exceeds the bind cap`() = runBlocking {
        /**
         * TA1 (what tested): Populates 1500 orphan rows (songId 1..1500) and
         *   200 live rows (songId 90001..90200), calls
         *   `dao.deleteByIds(songIds = (1..1500))` — the orphan id LIST
         *   itself exceeds
         *   [com.voxmachinaaudio.player.data.FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS]
         *   (999), forcing [LoudnessMeasurementDao.deleteByIds]'s own
         *   internal `.chunked(...)` loop across multiple `DELETE ... WHERE
         *   songId IN (:chunk)` statements. Asserts all 1500 named ids are
         *   gone and all 200 unrelated live rows survive untouched.
         * TA2 (user-observable): A library re-key/rescan event that orphans
         *   more than ~999 measurements in one pass (e.g. a full SD-card
         *   remount re-indexing every songId) completes cleanup correctly —
         *   no exception, no partial cleanup, no unrelated track's cached
         *   measurement disturbed.
         * TA3 (semantics): Preserves the G1 bounded-chunk contract — an `IN`
         *   list is safe to chunk at ANY boundary (union semantics per
         *   chunk), so a multi-chunk `deleteByIds` call is equivalent to one
         *   unbounded call, unlike the retired `NOT IN` form which was
         *   actively WRONG once chunked.
         */
        val dao = db.loudnessMeasurementDao()
        val orphanCount = 1500
        for (songId in 1L..orphanCount.toLong()) {
            dao.upsert(row(songId = songId, fingerprint = "orphan-$songId|artist-$songId|180000"))
        }
        val liveIds = (90_001L..90_200L).toList()
        for (liveId in liveIds) {
            dao.upsert(row(songId = liveId, fingerprint = "live-$liveId|artist|180000"))
        }

        dao.deleteByIds(songIds = (1L..orphanCount.toLong()).toList())

        assertEquals(
            "all live rows must survive an internally-chunked multi-statement delete",
            liveIds.size,
            dao.count(),
        )
        for (liveId in liveIds) {
            assertEquals(liveId, dao.findBySongId(liveId)?.songId)
        }
        assertNull("first-chunk orphan must be gone", dao.findBySongId(1L))
        assertNull("bind-cap-boundary orphan must be gone", dao.findBySongId(999L))
        assertNull("last-chunk orphan must be gone", dao.findBySongId(orphanCount.toLong()))
    }

    @Test
    fun `count and countReverifyPending reflect stored rows`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 1L, reverifyPending = false))
        dao.upsert(row(songId = 2L, fingerprint = "b|b|180000", reverifyPending = true))
        dao.upsert(row(songId = 3L, fingerprint = "c|c|180000", reverifyPending = true))

        assertEquals(3, dao.count())
        assertEquals(2, dao.countReverifyPending())
    }
}
