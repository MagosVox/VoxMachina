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

package com.voxmachinaaudio.player.data.db

import androidx.room.Room
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Round-trip proof for [SongDao.backfillCandidates] — the BACKFILL work-list
 * query. Rite of the Unbidden Level, Gate 3 ("The Long Tail"); DSD-inclusion
 * widened at Gate 4 (Warmaster fixup order). `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.2, §10, §13 G3/G4.
 *
 * Covers the surviving exclusion predicates against a REAL in-memory Room
 * database (behavioral proof, not drift protection — see
 * [SongDaoBackfillDsdDriftGuardTest] for the source-grep guard reworked at
 * Gate 4 to assert the DSD `mimeType` exclusion does NOT reappear):
 *  - measured (a `loudness_measurements` row exists) → excluded.
 *  - parked (`loudness_scan_failures.parked = 1`) → excluded.
 * **DSD rows (both cohorts) are now CANDIDATES, not excluded** — the
 * mime-based exclusion predicate this query carried through Gate 3 was
 * REMOVED at Gate 4 (Warmaster ruling: "a permanently DSD-blind BACKFILL is
 * a de facto deferral the Warmaster cannot grant"). Ordering DSD candidates
 * last is now [BackfillOrderingCascade]'s [BackfillOrderingCascade.Tier.DSD_LAST]
 * concern, not this query's — see that class's own test coverage.
 * And the narrow-projection cost/join-key columns
 * ([BackfillCandidateRow.durationMs]/[BackfillCandidateRow.bitDepth]/
 * [BackfillCandidateRow.sampleRate]/[BackfillCandidateRow.albumId]/
 * [BackfillCandidateRow.artist]/[BackfillCandidateRow.canonicalLocation]/
 * [BackfillCandidateRow.mimeType]/[BackfillCandidateRow.compressionType]).
 *
 * Same in-memory Room + Robolectric pattern as
 * [ChartaProvenanceDaoTest]/[IdentityRecomputeCandidatesRobolectricTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillWorkListQueryTest {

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
        durationMs: Long = 200_000L,
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
        albumId: Long = 1L,
        artist: String = "An Artist",
        canonicalLocation: String = "loc/$id",
        compressionType: String? = null,
    ) = SongEntity(
        id = id,
        title = "Title $id",
        artist = artist,
        album = "Album",
        albumId = albumId,
        durationMs = durationMs,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        compressionType = compressionType,
    )

    @Test
    fun `unmeasured non-DSD non-parked song is a candidate`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L)))

        val candidates = db.songDao().backfillCandidates()

        assertEquals(1, candidates.size)
        assertEquals(1L, candidates[0].id)
    }

    @Test
    fun `measured song is excluded`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L)))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L,
                fingerprint = "f",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1_000L,
                integratedLufs = -18.0,
                truePeakDbtp = -1.0,
                measuredAtMs = 0L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        val candidates = db.songDao().backfillCandidates()

        assertTrue("A measured song must not appear in the work list", candidates.isEmpty())
    }

    /** A measured row; [lowBand] false leaves the Tempered Foundation's scan scalars NULL (a pre-v41 row). */
    private fun measurement(songId: Long, measuredAtMs: Long, lowBand: Boolean = true) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = "f",
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 1_000L,
        integratedLufs = -18.0,
        truePeakDbtp = -1.0,
        measuredAtMs = measuredAtMs,
        provenance = LoudnessProvenance.SCANNED,
        lowBandLevelDb = if (lowBand) -6.0 else null,
        lowCornerHz = if (lowBand) 50.0 else null,
        lowPeakDbtp = if (lowBand) -9.0 else null,
        sourceEnvelopePeakDbtp = if (lowBand) -14.0 else null,
        scanSampleRateHz = if (lowBand) 44_100 else null,
        shelfLowCross = if (lowBand) 0.75 else null,
        shelfLowPower = if (lowBand) 0.625 else null,
        shelfLoudnessCross = if (lowBand) 0.375 else null,
        shelfLoudnessPower = if (lowBand) 0.25 else null,
        emptyBand40Db = if (lowBand) -9.0 else null,
        synthBand40Db = if (lowBand) -15.0 else null,
        shapingPeakDbtp = if (lowBand) 2.5 else null,
        bandReferenceDb = if (lowBand) -20.0 else null,
        shapingLoudnessCross = if (lowBand) 0.02 else null,
        shapingShelfLoudnessCross = if (lowBand) 0.01 else null,
        shapingLoudnessPower = if (lowBand) 0.005 else null,
        upperPeakDbtp = if (lowBand) -12.0 else null,
        upperLoudnessCross = if (lowBand) 0.25 else null,
        upperShelfLoudnessCross = if (lowBand) -0.0625 else null,
        upperShapingLoudnessCross = if (lowBand) -0.03125 else null,
        upperLoudnessPower = if (lowBand) 0.25 else null,
    )

    // =========================================================================
    // Stale-measurement lane — Rite of the True Boundary, G1
    // (SongDao.staleTruePeakCandidates).
    // =========================================================================

    /**
     * TA1 (what tested): Inserts three songs — one unmeasured, one measured
     *   at TRUE_PEAK_CUTOFF_MS − 1, one measured exactly at the cutoff — and
     *   asserts staleTruePeakCandidates(TRUE_PEAK_CUTOFF_MS) returns only
     *   the pre-cutoff one, while backfillCandidates still returns only the
     *   unmeasured one.
     * TA2 (user-observable): Every track measured before the true-peak cure
     *   is re-measured in the background; tracks measured after it, and
     *   tracks never measured, are not re-measured by this lane.
     * TA3 (semantics): Preserves the standing predicate of §6 G1 (Rite of
     *   the True Boundary) and INV-14 (Rite of the Unbidden Level: derived,
     *   never latched) — the lane is keyed on measuredAtMs alone, strictly
     *   below the de facto algorithm version.
     */
    @Test
    fun `stale lane returns only rows measured before the true-peak cutoff`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L), songEntity(id = 2L), songEntity(id = 3L)))
        db.loudnessMeasurementDao().upsert(measurement(2L, LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS - 1))
        db.loudnessMeasurementDao().upsert(measurement(3L, LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS))

        val stale = db.songDao().staleTruePeakCandidates(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS)
        assertEquals(listOf(2L), stale.map { it.id })

        val unmeasured = db.songDao().backfillCandidates()
        assertEquals(listOf(1L), unmeasured.map { it.id })
    }

    /**
     * TA1 (what tested): Inserts two pre-cutoff measured songs, one with a
     *   parked loudness_scan_failures row and one with an unparked failure
     *   row, and asserts staleTruePeakCandidates returns only the unparked
     *   one.
     * TA2 (user-observable): A file the Engine has given up on (parked) is
     *   never decoded again by the re-measure sweep, so it cannot fail its
     *   way back into the retry ledger.
     * TA3 (semantics): Preserves INV-17 (Rite of the Unbidden Level §6.6:
     *   parked rows are excluded from every work list by the same
     *   predicate), mirrored verbatim from backfillCandidates.
     */
    @Test
    fun `stale lane excludes a parked song exactly as the unmeasured lane does`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L), songEntity(id = 2L)))
        db.loudnessMeasurementDao().upsert(measurement(1L, 0L))
        db.loudnessMeasurementDao().upsert(measurement(2L, 0L))
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(songId = 1L, failCount = 5, lastFailedAtMs = 0L, parked = true),
        )
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(songId = 2L, failCount = 1, lastFailedAtMs = 0L, parked = false),
        )

        val stale = db.songDao().staleTruePeakCandidates(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS)
        assertEquals(listOf(2L), stale.map { it.id })
    }

    @Test
    fun `mime-keyed DSD song is now a candidate (Gate 4 — the mime exclusion was removed)`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(id = 1L, mimeType = "audio/dsf"),
                songEntity(id = 2L, mimeType = "audio/x-dff"),
                songEntity(id = 3L, mimeType = "AUDIO/DSD"),
            ),
        )

        val candidates = db.songDao().backfillCandidates()
        val ids = candidates.map { it.id }.toSet()

        assertTrue("audio/dsf must now be a candidate (Gate 4 DSD inclusion)", 1L in ids)
        assertTrue("audio/x-dff must now be a candidate", 2L in ids)
        assertTrue("AUDIO/DSD must now be a candidate", 3L in ids)
        assertEquals(3, candidates.size)
        // The projected row's own isDsd (case-folded, Kotlin-side) correctly
        // identifies all three — mirrors SongEntity.toSong's own
        // mimeType?.lowercase() idiom, unlike the removed SQL predicate's
        // former exact-literal case-sensitivity.
        assertTrue(candidates.all { it.isDsd })
    }

    @Test
    fun `WavPack-DSD row is a candidate — same inclusion as mime-keyed DSD (Gate 4)`() = runBlocking {
        // The SQL query never filtered on compressionType at all (Juris [P1]
        // origin: "mimeType alone is DSD-blind" to this cohort) — that
        // remains true at Gate 4, but the significance flips: pre-Gate-4 this
        // was the ONE DSD cohort the query admitted (an exception the WORKER
        // then filtered back out); post-Gate-4 it is simply THE SAME
        // inclusion both cohorts now share (the worker no longer filters
        // either cohort out — BackfillOrderingCascade orders both into
        // DSD_LAST instead).
        db.songDao().upsert(
            listOf(songEntity(id = 1L, mimeType = "audio/x-wavpack", compressionType = "WVDSD")),
        )

        val candidates = db.songDao().backfillCandidates()

        assertEquals(1, candidates.size)
        assertEquals("WVDSD", candidates.single().compressionType)
        assertTrue(
            "the projected row's own isWavPackDsd must correctly identify it",
            candidates.single().isWavPackDsd,
        )
        assertTrue(
            "the projected row's own isDsd (union predicate) must also identify it",
            candidates.single().isDsd,
        )
    }

    @Test
    fun `parked song is excluded`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L), songEntity(id = 2L)))
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(songId = 1L, failCount = 3, lastFailedAtMs = 0L, parked = true),
        )
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(songId = 2L, failCount = 1, lastFailedAtMs = 0L, parked = false),
        )

        val candidates = db.songDao().backfillCandidates()
        val ids = candidates.map { it.id }.toSet()

        assertTrue("A parked song must be excluded", 1L !in ids)
        assertTrue("A non-parked failure-ledger row must still be a candidate", 2L in ids)
    }

    @Test
    fun `candidate row carries cost and join-key columns verbatim`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(
                    id = 1L,
                    durationMs = 321_000L,
                    bitDepth = 24,
                    sampleRate = 96_000,
                    albumId = 42L,
                    artist = "Gustavo Cerati",
                    canonicalLocation = "music/bocanada",
                    compressionType = "DST",
                ),
            ),
        )

        val candidate = db.songDao().backfillCandidates().single()

        assertEquals(321_000L, candidate.durationMs)
        assertEquals(24, candidate.bitDepth)
        assertEquals(96_000, candidate.sampleRate)
        assertEquals(42L, candidate.albumId)
        assertEquals("Gustavo Cerati", candidate.artist)
        assertEquals("music/bocanada", candidate.canonicalLocation)
        assertEquals("audio/flac", candidate.mimeType)
        assertEquals("DST", candidate.compressionType)
    }

    @Test
    fun `null bitDepth and sampleRate are preserved (lossy cohort)`() = runBlocking {
        db.songDao().upsert(
            listOf(songEntity(id = 1L, bitDepth = null, sampleRate = null, mimeType = "audio/mpeg")),
        )

        val candidate = db.songDao().backfillCandidates().single()

        assertEquals(null, candidate.bitDepth)
        assertEquals(null, candidate.sampleRate)
    }

    // =========================================================================
    // DSD decimator stale lane - Rite of the Unfolded Descent, F-UD-M
    // (SongDao.staleDsdDecimatorCandidates): the DSD-scoped sibling of the stale lane above.
    // =========================================================================

    private fun staleDsd(cutoff: Long = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS) = runBlocking {
        db.songDao().staleDsdDecimatorCandidates(cutoff, SongEntity.DSD_MIME_TYPES, SongEntity.DSD_COMPRESSION_TYPES).map { it.id }.sorted()
    }

    /**
     * TA1 (what tested): Inserts nine songs, each with a measurement row dated one millisecond BEFORE DSD_DECIMATOR_CUTOFF_MS unless noted: DSD by MIME (audio/dsf, audio/x-dff, "AUDIO/DSD" in upper case),
     *   DSD by compression type only (a WavPack-DSD row, mime audio/x-wavpack, compression "WVDSD"; a DSDIFF-DST row with the trailing-space 4CC "DST "), a FLAC row, an MP3 row, a DSD row measured exactly AT the
     *   cutoff, and a DSD row with no measurement; asserts staleDsdDecimatorCandidates(DSD_DECIMATOR_CUTOFF_MS, ...) returns exactly the five pre-cutoff DSD ids.
     * TA2 (user-observable): After the DSD decimator is replaced, every DSD track's stored loudness figure (measured through the old decimator) is re-measured in the background; no PCM track is touched,
     *   a DSD track already measured by the new decimator is not decoded again, and WavPack-DSD / DST files are not forgotten because their MIME type looks like an ordinary file.
     * TA3 (semantics): F-UD-M (Rite of the Unfolded Descent, G2-A: a DSD-scoped stale-loudness cutoff and query); INV-14 (a standing predicate on measuredAtMs, derived and never latched); the
     *   SongEntity.DSD_MIME_TYPES / DSD_COMPRESSION_TYPES sets are the ONLY definition of DSD here.
     */
    @Test
    fun `DSD stale lane selects pre-cutoff DSD rows only, by MIME and by compression type`() = runBlocking {
        val before = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS - 1
        db.songDao().upsert(
            listOf(
                songEntity(id = 1L, mimeType = "audio/dsf"),
                songEntity(id = 2L, mimeType = "audio/x-dff"),
                songEntity(id = 3L, mimeType = "AUDIO/DSD"),
                songEntity(id = 4L, mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
                songEntity(id = 5L, mimeType = "application/octet-stream", compressionType = "DST "),
                songEntity(id = 6L, mimeType = "audio/flac"),
                songEntity(id = 7L, mimeType = "audio/mpeg"),
                songEntity(id = 8L, mimeType = "audio/dsf"),
                songEntity(id = 9L, mimeType = "audio/dsf"),
            ),
        )
        for (id in 1L..7L) db.loudnessMeasurementDao().upsert(measurement(id, before))
        db.loudnessMeasurementDao().upsert(measurement(8L, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS))   // at the cutoff: current
        // song 9: no measurement row at all (the unmeasured lane's, not this one's)

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), staleDsd())
        assertTrue("the unmeasured DSD song stays in backfillCandidates", 9L in db.songDao().backfillCandidates().map { it.id })
    }

    /**
     * TA1 (what tested): Inserts two pre-cutoff measured DSD songs, one with a parked loudness_scan_failures row and one with an unparked failure row; asserts only the unparked one is returned.
     * TA2 (user-observable): A DSD file the Engine has given up on is never decoded again by the re-measure sweep, so it cannot fail its way back into the retry ledger.
     * TA3 (semantics): INV-17 (Rite of the Unbidden Level 6.6: parked rows are excluded from every work list by the same predicate), mirrored from staleTruePeakCandidates.
     */
    @Test
    fun `DSD stale lane excludes a parked song`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L, mimeType = "audio/dsf"), songEntity(id = 2L, mimeType = "audio/dsf")))
        db.loudnessMeasurementDao().upsert(measurement(1L, 0L))
        db.loudnessMeasurementDao().upsert(measurement(2L, 0L))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 5, lastFailedAtMs = 0L, parked = true))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 2L, failCount = 1, lastFailedAtMs = 0L, parked = false))

        assertEquals(listOf(2L), staleDsd())
    }

    /**
     * TA1 (what tested): the row-level predicates. For a row dated DSD_DECIMATOR_CUTOFF_MS - 1 and one dated exactly at it (both after the True Boundary cutoff), asserts predatesDsdDecimator() is true/false,
     *   needsRemeasure { true } is true/false, and needsRemeasure { false } is false for the first (a PCM song is never stale by the DSD cutoff); for a sample-peak row (dated 0L) needsRemeasure is true and the
     *   DSD question is NOT asked (a throwing isDsd lambda is not called); for a current row the isDsd lambda is NOT asked either (a cache hit reads no song).
     * TA2 (user-observable): A track already measured by the current meters costs nothing on every scan, and a PCM track is never re-decoded because a DSD decimator changed.
     * TA3 (semantics): F-UD-M; the cache-first sites (BackfillWorker, QueueDomainScanner) share this one predicate; INV-14.
     */
    @Test
    fun `needsRemeasure is stale for DSD only and asks nothing of the song when the row is current`() {
        val justBefore = measurement(1L, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS - 1)
        val atCutoff = measurement(1L, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS)
        assertTrue(LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS > LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS)
        assertTrue(justBefore.predatesDsdDecimator())
        assertFalse(atCutoff.predatesDsdDecimator())
        assertTrue(justBefore.needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { true })
        assertFalse(justBefore.needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { false })
        assertFalse(atCutoff.needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { true })
        val samplePeak = measurement(1L, 0L)
        assertTrue(samplePeak.needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { throw AssertionError("a sample-peak row is stale for every song: the DSD question is not asked") })
        assertFalse(atCutoff.needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { throw AssertionError("a current row must not read the song") })
    }

    // =========================================================================
    // Low-band lane — Rite of the Tempered Foundation, G1
    // (SongDao.lowBandUnmeasuredCandidates, LoudnessMeasurementEntity.lacksLowBandScalars).
    // =========================================================================

    /**
     * TA1 (what tested): three songs — unmeasured, measured without the low-band scalars (a pre-v41 row), measured
     *   with them — and a fourth without them but parked; the low-band lane returns only the second.
     * TA2 (user-observable): every track measured before the Tempered Foundation is measured once more in the
     *   background, silently; a measured track and a track the Engine gave up on are not.
     * TA3 (semantics): the standing predicate of execution doc §5.2 ("a NULL predicate ... and a sibling candidate
     *   query"), with the parked exclusion of every work list (INV-17).
     */
    @Test
    fun `low-band lane returns only measured rows without the scalars, parked excluded`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L), songEntity(id = 2L), songEntity(id = 3L), songEntity(id = 4L)))
        db.loudnessMeasurementDao().upsert(measurement(2L, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS, lowBand = false))
        db.loudnessMeasurementDao().upsert(measurement(3L, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS))
        db.loudnessMeasurementDao().upsert(measurement(4L, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS, lowBand = false))
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(songId = 4L, failCount = 5, lastFailedAtMs = 0L, parked = true),
        )

        assertEquals(listOf(2L), db.songDao().lowBandUnmeasuredCandidates().map { it.id })
        assertEquals(listOf(1L), db.songDao().backfillCandidates().map { it.id })
    }

    /**
     * TA1 (what tested): a row measured before the shelf ratios joined v41 (`P_low` and `f_corner` present, the
     *   ratios NULL) is in the low-band lane and lacks the scalars; a measured row with no gated block (every level
     *   scalar NULL, `P_low` present) is not, and is the sentinel.
     * TA2 (user-observable): a track measured by an earlier build is measured once more instead of playing untouched
     *   forever; a silent track is not re-measured endlessly.
     * TA3 (semantics): the one predicate `lowBandScalarsAbsent`, in SQL and in Kotlin alike (Veritas, G2a).
     */
    @Test
    fun `a row measured before the shelf ratios is re-measured, an empty gate is not`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L), songEntity(id = 2L)))
        val current = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS
        val partial = measurement(1L, current).copy(
            shelfLowCross = null, shelfLowPower = null, shelfLoudnessCross = null, shelfLoudnessPower = null,
        )
        val emptyGate = measurement(2L, current).copy(
            lowBandLevelDb = null, lowCornerHz = null, sourceEnvelopePeakDbtp = null, scanSampleRateHz = null,
            shelfLowCross = null, shelfLowPower = null, shelfLoudnessCross = null, shelfLoudnessPower = null,
            bandReferenceDb = null, shapingLoudnessCross = null, shapingShelfLoudnessCross = null, shapingLoudnessPower = null,
        )
        db.loudnessMeasurementDao().upsert(partial)
        db.loudnessMeasurementDao().upsert(emptyGate)

        assertEquals(listOf(1L), db.songDao().lowBandUnmeasuredCandidates().map { it.id })

        // G3a: a row measured by a G2a build carries the shelf ratios but no P_shape; it is unmeasured, and in the lane.
        db.songDao().upsert(listOf(songEntity(id = 3L)))
        val preShaping = measurement(3L, current).copy(shapingPeakDbtp = null)
        db.loudnessMeasurementDao().upsert(preShaping)
        assertEquals(listOf(1L, 3L), db.songDao().lowBandUnmeasuredCandidates().map { it.id }.sorted())
        assertTrue(preShaping.lacksLowBandScalars())
        assertFalse(preShaping.measuredWithNoLowBand())
        // G3b: a row measured by a G3a build carries P_shape but none of the shaping's K products; unmeasured, in the lane.
        db.songDao().upsert(listOf(songEntity(id = 4L)))
        val preShapingLoudness = measurement(4L, current).copy(
            bandReferenceDb = null, shapingLoudnessCross = null, shapingShelfLoudnessCross = null, shapingLoudnessPower = null,
        )
        db.loudnessMeasurementDao().upsert(preShapingLoudness)
        assertEquals(listOf(1L, 3L, 4L), db.songDao().lowBandUnmeasuredCandidates().map { it.id }.sorted())
        assertTrue(preShapingLoudness.lacksLowBandScalars())
        assertFalse(preShapingLoudness.measuredWithNoLowBand())
        assertTrue(partial.lacksLowBandScalars())
        assertFalse(partial.measuredWithNoLowBand())
        assertFalse(emptyGate.lacksLowBandScalars())
        assertTrue(emptyGate.measuredWithNoLowBand())
    }

    /**
     * TA1 (what tested): for every low-band corner the scan can write (20, 25, 31.5, 40 inadmissible; 50, 63, 80, 100 admissible
     *   per [TemperedConstants.ADMISSIBLE_CORNERS_HZ]), a row with every other scalar present and `P_A`
     *   (`sourceEnvelopePeakDbtp`) NULL, and the same row with `P_A` present, are written; `lowBandUnmeasuredCandidates` (SQL)
     *   returns exactly the admissible-corner rows without `P_A`, and the Kotlin `lacksLowBandScalars()` agrees on every row.
     *   A parked admissible row without `P_A` is excluded as ever.
     * TA2: a track measured before G3d's divider (or restored from an older archive) is measured once more in the background and
     *   gets its sub-octave; a track whose corner has no tier 2 is never queued for a figure it cannot have.
     * TA3: the one predicate `lowBandScalarsAbsent` in SQL and in Kotlin alike (the SQL writes the corner list out, so a drift
     *   from [TemperedConstants.ADMISSIBLE_CORNERS_HZ] fails here); the parked exclusion of every work list (INV-17).
     */
    @Test
    fun `low-band lane selects an admissible corner without P_A and no other, SQL and Kotlin agreeing`() = runBlocking {
        val current = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS
        val corners = doubleArrayOf(20.0, 25.0, 31.5, 40.0) + TemperedConstants.ADMISSIBLE_CORNERS_HZ
        var id = 0L
        val expected = ArrayList<Long>()
        for (corner in corners) {
            val admissible = TemperedConstants.isAdmissibleCorner(corner)
            id++
            val withoutPA = measurement(id, current).copy(lowCornerHz = corner, sourceEnvelopePeakDbtp = null)
            id++
            val withPA = measurement(id, current).copy(lowCornerHz = corner)
            db.songDao().upsert(listOf(songEntity(id = id - 1), songEntity(id = id)))
            db.loudnessMeasurementDao().upsert(withoutPA)
            db.loudnessMeasurementDao().upsert(withPA)
            assertEquals("corner $corner without P_A (Kotlin)", admissible, withoutPA.lacksLowBandScalars())
            assertFalse("corner $corner with P_A (Kotlin)", withPA.lacksLowBandScalars())
            if (admissible) expected += id - 1
        }
        // A parked admissible row without P_A is excluded.
        id++
        db.songDao().upsert(listOf(songEntity(id = id)))
        db.loudnessMeasurementDao().upsert(measurement(id, current).copy(lowCornerHz = 63.0, sourceEnvelopePeakDbtp = null))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = id, failCount = 5, lastFailedAtMs = 0L, parked = true))

        assertEquals(expected, db.songDao().lowBandUnmeasuredCandidates().map { it.id }.sorted())
        assertEquals("four admissible corners", 4, expected.size)
    }

    /**
     * TA1: for every low-band corner the scan can write, a row with every scalar present and `scanSampleRateHz` NULL (tier 2's rate key),
     *   and the same row with the rate present, are written; `lowBandUnmeasuredCandidates` (SQL) returns exactly the admissible-corner
     *   rows without the rate, and the Kotlin `lacksLowBandScalars()` agrees on every row.
     * TA2: a row measured before G3d round two is measured once more and gets its rate key; an inadmissible corner is never queued for it.
     * TA3: the one predicate `lowBandScalarsAbsent` in SQL and Kotlin (`... AND (P_A IS NULL OR scanSampleRateHz IS NULL)`).
     */
    @Test
    fun `low-band lane selects an admissible corner without a scan rate and no other, SQL and Kotlin agreeing`() = runBlocking {
        val current = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS
        val corners = doubleArrayOf(20.0, 25.0, 31.5, 40.0) + TemperedConstants.ADMISSIBLE_CORNERS_HZ
        var id = 0L
        val expected = ArrayList<Long>()
        for (corner in corners) {
            val admissible = TemperedConstants.isAdmissibleCorner(corner)
            id++
            val withoutRate = measurement(id, current).copy(lowCornerHz = corner, scanSampleRateHz = null)
            id++
            val withRate = measurement(id, current).copy(lowCornerHz = corner)
            db.songDao().upsert(listOf(songEntity(id = id - 1), songEntity(id = id)))
            db.loudnessMeasurementDao().upsert(withoutRate)
            db.loudnessMeasurementDao().upsert(withRate)
            assertEquals("corner $corner without the scan rate (Kotlin)", admissible, withoutRate.lacksLowBandScalars())
            assertFalse("corner $corner with the scan rate (Kotlin)", withRate.lacksLowBandScalars())
            if (admissible) expected += id - 1
        }
        assertEquals(expected, db.songDao().lowBandUnmeasuredCandidates().map { it.id }.sorted())
        assertEquals("four admissible corners", 4, expected.size)
    }

    /**
     * TA1: with remeasureLowBand (Backfill), needsRemeasure is true for a current row without the low-band scalars,
     *   without asking the DSD question, and false once they are present. Without it (the queue scan), the same row
     *   is a cache hit, and a sample-peak row is still stale.
     * TA2: Backfill re-measures a pre-v41 row once, in the background, and never again; the queue scan never
     *   re-decodes beside playback a track that already carries loudness (the Regent's ruling, 2026-11-11).
     * TA3: exact booleans; the DSD lambda throws if asked.
     */
    @Test
    fun `needsRemeasure holds for a row without the low-band scalars only where the caller re-measures them`() {
        val current = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS
        val lacking = measurement(1L, current, lowBand = false)
        assertTrue(lacking.needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { throw AssertionError("not asked") })
        assertFalse(measurement(1L, current).needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { throw AssertionError("not asked") })
        assertFalse(lacking.needsRemeasure(remeasureLowBand = false, remeasureTempo = false) { throw AssertionError("not asked") })
        assertTrue(measurement(1L, 0L, lowBand = false).needsRemeasure(remeasureLowBand = false, remeasureTempo = false) { throw AssertionError("not asked") })
    }

    /**
     * TA1: the preserving upsert keeps a scan's scalars when a writer that cannot measure them (the assay harvest, a
     *   v1 archive restore) replaces the row for the same audio; NULLs them for different audio; and never overrides
     *   scalars the incoming row carries.
     * TA2: a harvest or a restore never costs a track its low-band measurement, nor carries one across to a
     *   different file.
     * TA3: execution doc §5.2: "a column-preserving update, never a REPLACE that NULLs them".
     */
    @Test
    fun `upsertPreserving keeps the scalars for the same audio only`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        val current = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS
        dao.upsert(measurement(1L, current))
        dao.upsertPreserving(measurement(1L, current + 5, lowBand = false).copy(integratedLufs = -12.0))
        val kept = dao.findBySongId(1L)!!
        assertEquals(-12.0, kept.integratedLufs, 0.0)
        assertEquals(-9.0, kept.lowPeakDbtp!!, 0.0)
        assertEquals(50.0, kept.lowCornerHz!!, 0.0)
        assertEquals(-6.0, kept.lowBandLevelDb!!, 0.0)
        assertEquals(-14.0, kept.sourceEnvelopePeakDbtp!!, 0.0)

        dao.upsertPreserving(measurement(1L, current, lowBand = false).copy(sampleRate = 96_000))
        assertTrue("different audio must not inherit the scalars", dao.findBySongId(1L)!!.lacksLowBandScalars())

        dao.upsert(measurement(2L, current))
        dao.upsertPreserving(measurement(2L, current).copy(lowPeakDbtp = -30.0))
        assertEquals(-30.0, dao.findBySongId(2L)!!.lowPeakDbtp!!, 0.0)
    }
}
