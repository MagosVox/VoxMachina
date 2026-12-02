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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Wiring-level churn-matrix proof — Rite of the Unbidden Level, Gate 1.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §16 churn matrix
 * (the G1-reachable cells): rescan/rebuild re-key via the anchor cascade,
 * metadata-only retag (fileSize-only delta → tier-2 accept + reverifyPending),
 * title/artist retag (fingerprint changes → orphan → re-measure), duplicate
 * anchors (two identical rips → drop both).
 *
 * Exercises the full DAO → [LoudnessAnchor.resolve] → DAO seam a pure
 * [LoudnessAnchorTest] cannot reach: a real Room-backed candidate query
 * feeding the resolver, and the resolver's verdict driving a real
 * [LoudnessMeasurementDao.bulkRemap] / orphan decision. Every cell asserts
 * no-wrong-gain (campaign §16): a dropped/orphaned row is inert, never
 * silently misassigned to the wrong live song.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessAnchorChurnMatrixRobolectricTest {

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
        fingerprint: String,
        bitDepth: Int? = 16,
        sampleRate: Int? = 44100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
    ) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = fingerprint,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
        integratedLufs = -18.0,
        truePeakDbtp = -1.0,
        measuredAtMs = 1_000L,
        provenance = LoudnessProvenance.SCANNED,
    )

    /** Runs the anchor cascade for one live song against whatever is stored
     *  under its fingerprint, returning the resolver's verdict — mirrors the
     *  shape a future sync-reconciliation caller would use. */
    private suspend fun resolveLive(
        dao: LoudnessMeasurementDao,
        liveStamp: LoudnessAnchor.Stamp,
    ): LoudnessAnchor.MatchResult {
        val candidates = dao.anchorCandidatesByFingerprint(liveStamp.fingerprint)
            .map { it.toAnchorCandidate() }
        return LoudnessAnchor.resolve(liveStamp, candidates)
    }

    // =========================================================================
    // Rescan/rebuild re-key — strict match, songId churns, everything else stable
    // =========================================================================

    @Test
    fun `rebuild re-key — strict anchor match remaps to the new live songId, no wrong gain`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        // Pre-rebuild: measured under stale songId 500.
        dao.upsert(row(songId = 500L, fingerprint = "song|artist|180000"))

        // Post-rebuild: MediaStore re-key assigns the same file songId 900.
        // Anchor is identical (bitDepth/sampleRate/mimeType/fileSize all agree).
        val liveStamp = LoudnessAnchor.Stamp(
            fingerprint = "song|artist|180000",
            bitDepth = 16,
            sampleRate = 44100,
            mimeType = "audio/flac",
            fileSize = 40_000_000L,
        )
        val verdict = resolveLive(dao, liveStamp)
        val matched = verdict as? LoudnessAnchor.MatchResult.Matched
        assertEquals(LoudnessAnchor.MatchTier.STRICT, matched?.tier)
        assertEquals(500L, matched?.songId)

        dao.bulkRemap(listOf(RemapEntry(oldSongId = matched!!.songId, newSongId = 900L, refreshFileSize = null)))

        assertNull(dao.findBySongId(500L))
        val remapped = dao.findBySongId(900L)
        assertEquals(900L, remapped?.songId)
        assertEquals(-18.0, remapped!!.integratedLufs, 0.0)
    }

    // =========================================================================
    // Metadata-only retag — fileSize-only delta -> tier-2 accept + reverifyPending
    // =========================================================================

    @Test
    fun `metadata-only retag — fileSize-only delta accepts at tier 2, refreshes fileSize, flags reverify`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 500L, fingerprint = "song|artist|180000", fileSize = 40_000_000L))

        // Tag-block rewrite bumped the container size a few KB; audio untouched.
        val liveStamp = LoudnessAnchor.Stamp(
            fingerprint = "song|artist|180000",
            bitDepth = 16,
            sampleRate = 44100,
            mimeType = "audio/flac",
            fileSize = 40_006_144L,
        )
        val verdict = resolveLive(dao, liveStamp)
        val matched = verdict as? LoudnessAnchor.MatchResult.Matched
        assertEquals(LoudnessAnchor.MatchTier.METADATA_RETAG, matched?.tier)
        assertEquals(500L, matched?.songId)

        dao.bulkRemap(
            listOf(
                RemapEntry(
                    oldSongId = matched!!.songId,
                    newSongId = 500L, // songId itself may not have changed for a pure retag
                    refreshFileSize = liveStamp.fileSize,
                ),
            ),
        )

        val result = dao.findBySongId(500L)
        assertEquals(40_006_144L, result!!.fileSize)
        assertEquals(
            "Tier-2 acceptance must flag the row for a future low-priority re-verify pass",
            true,
            result.reverifyPending,
        )
        assertEquals(
            "The measured value itself must survive a metadata-only retag unchanged",
            -18.0,
            result.integratedLufs,
            0.0,
        )
    }

    // =========================================================================
    // Title/artist retag -> fingerprint itself changes -> orphan, re-measure later
    // =========================================================================

    @Test
    fun `title-artist retag changes the fingerprint — stored row becomes an unreachable orphan`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        dao.upsert(row(songId = 500L, fingerprint = "old title|old artist|180000"))

        // The retag changed title/artist, so the live fingerprint no longer
        // matches ANY stored row — the query itself returns zero candidates.
        val liveStamp = LoudnessAnchor.Stamp(
            fingerprint = "new title|new artist|180000",
            bitDepth = 16,
            sampleRate = 44100,
            mimeType = "audio/flac",
            fileSize = 40_000_000L,
        )
        val verdict = resolveLive(dao, liveStamp)

        assertEquals(
            "A fingerprint change orphans the stored row — no candidate exists to match, drop and re-measure",
            LoudnessAnchor.MatchResult.Dropped,
            verdict,
        )

        // The stale row is untouched (still sitting under its old songId,
        // reachable ONLY by the now-dead fingerprint) — a future orphan-sweep
        // (deleteByIds) is what eventually clears it; G1 never guesses.
        val stale = dao.findBySongId(500L)
        assertEquals("old title|old artist|180000", stale?.fingerprint)
    }

    // =========================================================================
    // Duplicate anchors (two identical rips) -> ambiguous -> drop both
    // =========================================================================

    @Test
    fun `duplicate anchors — two identical rips both strict-match and drop, neither wins`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        // Two byte-identical rips, ingested as distinct library rows (e.g. one
        // on internal storage, one on an SD card) — both measured independently.
        dao.upsert(row(songId = 501L, fingerprint = "song|artist|180000", fileSize = 40_000_000L))
        dao.upsert(row(songId = 502L, fingerprint = "song|artist|180000", fileSize = 40_000_000L))

        val liveStamp = LoudnessAnchor.Stamp(
            fingerprint = "song|artist|180000",
            bitDepth = 16,
            sampleRate = 44100,
            mimeType = "audio/flac",
            fileSize = 40_000_000L,
        )
        val verdict = resolveLive(dao, liveStamp)

        assertEquals(
            "Ambiguous duplicate anchors must drop — never re-merge/guess which rip a live file is",
            LoudnessAnchor.MatchResult.Dropped,
            verdict,
        )

        // Both stored rows remain exactly as they were — no wrong-gain remap
        // was ever applied to either.
        assertEquals(501L, dao.findBySongId(501L)?.songId)
        assertEquals(502L, dao.findBySongId(502L)?.songId)
    }
}
