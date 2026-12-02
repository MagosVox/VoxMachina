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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * TA statement (JVM unit tier, Robolectric in-memory Room, real SQL): the P2-5 count. `LoudnessScanFailureDao.countLowBandParked()`
 * counts exactly the rows that have a loudness row, lack the low-band scalars and are retry-parked; the ready
 * (`countLowBandReady`, which counts a complete row parked or not), unmeasured (`countLowBandUnmeasured`) and parked lanes are
 * disjoint and sum EXACTLY to the measured rows. Proves the SQL over the shared SongDao constants; it does not prove
 * the view model's wiring of the count. Same pattern as [StaleRemeasureCountQueryTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LowBandParkedCountQueryTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 200_000L,
        uri = "content://song/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "loc/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100,
        mimeType = "audio/flac", compressionType = null,
    )

    private val fresh = maxOf(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS) + 1L

    private fun fullRow(songId: Long) = LoudnessMeasurementEntity(
        songId = songId, fingerprint = "f", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileSize = 1_000L,
        integratedLufs = -18.0, truePeakDbtp = -1.0, measuredAtMs = fresh, provenance = LoudnessProvenance.SCANNED,
        lowBandLevelDb = -6.0, lowCornerHz = 50.0, lowPeakDbtp = -9.0, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100,
        shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25,
        emptyBand40Db = -9.0, synthBand40Db = -15.0, shapingPeakDbtp = 2.5, bandReferenceDb = -20.0,
        shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005,
        upperPeakDbtp = -12.0, upperLoudnessCross = 0.25, upperShelfLoudnessCross = -0.0625, upperShapingLoudnessCross = -0.03125, upperLoudnessPower = 0.25,
    )

    private fun parked(id: Long) =
        LoudnessScanFailureEntity(songId = id, failCount = 5, lastFailedAtMs = 0L, parked = true)

    /**
     * TA1: scalars absent + parked -> 1; scalars present + parked -> 0; scalars absent + unparked -> 0 (counted by
     *   `countLowBandUnmeasured` instead).
     * TA2: a track BassPrint can never prepare is counted once, and only that track.
     * TA3: the shared `LOW_BAND_PARKED_WHERE` predicate, `lsf.parked = 1`.
     */
    @Test
    fun `parked count takes only measured parked rows lacking scalars`() = runBlocking {
        db.songDao().upsert(listOf(song(1)))
        db.loudnessMeasurementDao().upsert(fullRow(1).copy(lowPeakDbtp = null))
        db.loudnessScanFailureDao().upsert(parked(1))
        assertEquals("parked, scalars absent", 1, db.loudnessScanFailureDao().countLowBandParked())

        db.loudnessMeasurementDao().upsert(fullRow(1)) // scalars now present
        assertEquals("parked, scalars present", 0, db.loudnessScanFailureDao().countLowBandParked())
        assertEquals("a parked complete row is READY", 1, db.songDao().countLowBandReady())

        db.loudnessMeasurementDao().upsert(fullRow(1).copy(lowPeakDbtp = null))
        db.loudnessScanFailureDao().upsert(parked(1).copy(parked = false))
        assertEquals("unparked, scalars absent", 0, db.loudnessScanFailureDao().countLowBandParked())
        assertEquals("it is the unmeasured lane's", 1, db.songDao().countLowBandUnmeasured())
    }

    /** TA1: a parked failure row with no loudness row is not a measured track, so it is not counted. */
    @Test
    fun `a parked failure row with no loudness row is not counted`() = runBlocking {
        db.songDao().upsert(listOf(song(1)))
        db.loudnessScanFailureDao().upsert(parked(1))
        assertEquals(0, db.loudnessScanFailureDao().countLowBandParked())
    }

    /**
     * TA1: songs 1 ready; 2 complete but parked (ready too); 3 unmeasured lane; 4 and 5 parked lacking scalars;
     *   6 parked with no loudness row. The lanes are disjoint: ready 2 + unmeasured 1 + parked 2 = 5 measured rows.
     * TA2: the tab's figures never double-count a track.
     */
    @Test
    fun `ready unmeasured and parked lanes are disjoint and cover the measured rows`() = runBlocking {
        db.songDao().upsert((1L..6L).map { song(it) })
        val m = db.loudnessMeasurementDao()
        m.upsert(fullRow(1))
        m.upsert(fullRow(2))
        m.upsert(fullRow(3).copy(lowPeakDbtp = null))
        m.upsert(fullRow(4).copy(lowPeakDbtp = null))
        m.upsert(fullRow(5).copy(shapingPeakDbtp = null))
        val f = db.loudnessScanFailureDao()
        f.upsert(parked(2)); f.upsert(parked(4)); f.upsert(parked(5)); f.upsert(parked(6))

        val ready = db.songDao().countLowBandReady()
        val unmeasured = db.songDao().countLowBandUnmeasured()
        val lowBandParked = f.countLowBandParked()
        assertEquals(2, ready)
        assertEquals(1, unmeasured)
        assertEquals(2, lowBandParked)
        assertEquals(5, m.count())
        assertEquals("lanes sum to the measured rows", m.count(), ready + unmeasured + lowBandParked)
    }

    /**
     * TA1 (what tested): the Basshead's Coda G1 truth table, evaluated in SQL through every query that carries
     *   `LOW_BAND_SCALARS_ABSENT_PREDICATE` (`lowBandUnmeasuredCandidates`, `countLowBandUnmeasured`, `countLowBandReady` and,
     *   with every row parked, `countLowBandParked`) over the same rows as the Kotlin `lacksLowBandScalars()`: a post-rite
     *   row; a pre-rite row (96 kHz, no `upperPeakDbtp`); low-rate rows at 6 000 and 4 000 Hz with the peak NULL; a 6 001 Hz
     *   row with it NULL; a NULL-scan-rate row (admissible corner, then an inadmissible one) with it NULL; an
     *   archive-imported row (every older scalar, no upper figure); a NULL-scan-rate row WITH the peak and an inadmissible
     *   corner. The SQL set must equal the Kotlin set, and the Kotlin expectation per row is also written out by hand.
     * TA2: the library is re-measured once for the upper band and a file the scan cannot give a high-pass peak never is again;
     *   the tab's lanes agree with the worker's.
     * TA3: the one predicate `lowBandScalarsAbsent`, Kotlin and SQL (`6000 = 2 * TemperedConstants.UPPER_CORNER_HZ` written out in
     *   SQL), disjoint lanes summing to the measured rows.
     */
    @Test
    fun `the upper-band truth table agrees between Kotlin and every SQL query that uses the predicate`() = runBlocking {
        val cases = listOf(
            // id, row, hand-written expectation: absent?
            Triple(1L, fullRow(1), false), // post-rite
            Triple(2L, fullRow(2).copy(scanSampleRateHz = 96_000, upperPeakDbtp = null), true), // pre-rite
            Triple(3L, fullRow(3).copy(scanSampleRateHz = 6_000, upperPeakDbtp = null), false), // Nyquist at the corner
            Triple(4L, fullRow(4).copy(scanSampleRateHz = 4_000, upperPeakDbtp = null), false), // below
            Triple(5L, fullRow(5).copy(scanSampleRateHz = 6_001, upperPeakDbtp = null), true), // just above
            Triple(6L, fullRow(6).copy(scanSampleRateHz = null, upperPeakDbtp = null), true), // null rate, admissible corner
            Triple(7L, fullRow(7).copy(lowCornerHz = 31.5, sourceEnvelopePeakDbtp = null, scanSampleRateHz = null, upperPeakDbtp = null), true), // null rate, inadmissible
            Triple(8L, fullRow(8).copy(upperLoudnessCross = null, upperShelfLoudnessCross = null, upperShapingLoudnessCross = null, upperLoudnessPower = null, upperPeakDbtp = null), true), // archive-imported
            Triple(9L, fullRow(9).copy(lowCornerHz = 31.5, sourceEnvelopePeakDbtp = null, scanSampleRateHz = null), false), // null rate, peak present, inadmissible corner
        )
        db.songDao().upsert(cases.map { song(it.first) })
        for ((_, row, expected) in cases) {
            assertEquals("row ${row.songId} (Kotlin)", expected, row.lacksLowBandScalars())
            db.loudnessMeasurementDao().upsert(row)
        }
        val kotlinAbsent = cases.filter { it.second.lacksLowBandScalars() }.map { it.first }.sorted()
        assertEquals("unmeasured candidates (SQL)", kotlinAbsent, db.songDao().lowBandUnmeasuredCandidates().map { it.id }.sorted())
        assertEquals("countLowBandUnmeasured (SQL)", kotlinAbsent.size, db.songDao().countLowBandUnmeasured())
        assertEquals("countLowBandReady (SQL)", cases.size - kotlinAbsent.size, db.songDao().countLowBandReady())
        assertEquals("nothing is parked yet", 0, db.loudnessScanFailureDao().countLowBandParked())
        val f = db.loudnessScanFailureDao()
        for ((id, _, _) in cases) f.upsert(parked(id))
        assertEquals("parked and absent (SQL)", kotlinAbsent.size, f.countLowBandParked())
        assertEquals("parked rows leave the unmeasured lane", 0, db.songDao().countLowBandUnmeasured())
        assertEquals("a parked complete row is still ready", cases.size - kotlinAbsent.size, db.songDao().countLowBandReady())
    }
}
