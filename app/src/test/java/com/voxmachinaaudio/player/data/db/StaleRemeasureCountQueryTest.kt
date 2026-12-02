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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Basshead's Benediction G5, build list item 4: the COUNT twins of the three BACKFILL stale lanes
 * ([SongDao.lowBandUnmeasuredCandidates], [SongDao.staleTruePeakCandidates], [SongDao.staleDsdDecimatorCandidates])
 * carry each lane's row predicate EXACTLY: over one mixed fixture, every count equals its list's size, and the
 * absolute figures are pinned so a drift in either direction fails.
 *
 * G5-API (guesses): `SongDao.countLowBandUnmeasured()`, `SongDao.countStaleTruePeak(cutoffMs)`,
 * `SongDao.countStaleDsdDecimator(cutoffMs, dsdMimeTypes, dsdCompressionTypes)`. Also, every hand-written `SongDao`
 * fake in app/src/test (PlaybackViewModelSongsCombineIdentityTest, PlaybackViewModelManageDuplicatesCombineTest,
 * PlaybackViewModelAlbumChartaTest, ArticleAwareSortCoherenceTest, ...) overrides the three lane lists, so the new
 * abstract COUNT methods will break their compilation until each fake gains the overrides: phase 2 must add them.
 *
 * Same in-memory Room + Robolectric pattern as [BackfillWorkListQueryTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StaleRemeasureCountQueryTest {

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

    private fun song(id: Long, mimeType: String = "audio/flac", compressionType: String? = null) = SongEntity(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 200_000L,
        uri = "content://song/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "loc/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100,
        mimeType = mimeType, compressionType = compressionType,
    )

    private val fresh = maxOf(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS, LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS) + 1L

    /** A fully scanned row: in no stale lane unless [measuredAtMs] is before a cutoff. */
    private fun fullRow(songId: Long, measuredAtMs: Long = fresh) = LoudnessMeasurementEntity(
        songId = songId, fingerprint = "f", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileSize = 1_000L,
        integratedLufs = -18.0, truePeakDbtp = -1.0, measuredAtMs = measuredAtMs, provenance = LoudnessProvenance.SCANNED,
        lowBandLevelDb = -6.0, lowCornerHz = 50.0, lowPeakDbtp = -9.0, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100,
        shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25,
        emptyBand40Db = -9.0, synthBand40Db = -15.0, shapingPeakDbtp = 2.5, bandReferenceDb = -20.0,
        shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005,        upperPeakDbtp = -12.0, upperLoudnessCross = 0.25, upperShelfLoudnessCross = -0.0625, upperShapingLoudnessCross = -0.03125, upperLoudnessPower = 0.25,
    )

    /**
     * Fixture (song ids): 1 fresh and complete (in no lane); 2 low-band NULL scalars but fresh (low-band lane only);
     * 3 complete but measured before the true-peak cutoff (true-peak lane only, unless that cutoff is also past the
     * decimator's, which is a FLAC row so never the DSD lane); 4 stale AND parked (in no lane); 5 a DSD (audio/dsf)
     * row measured before the decimator cutoff (the decimator lane); 6 never measured (in no lane: not a stale row);
     * 7 corner 63 Hz with no sourceEnvelopePeakDbtp (low-band lane via the admissible-corner clause); 8 a gated corner
     * with no shelfLoudnessCross (low-band lane via the shelf clause); 9 a WVDSD-compression row before the decimator
     * cutoff (the decimator lane through the compression set).
     */
    private suspend fun seed() {
        db.songDao().upsert(
            listOf(
                song(1), song(2), song(3), song(4), song(5, mimeType = "audio/dsf"), song(6), song(7), song(8),
                song(9, mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
            ),
        )
        val m = db.loudnessMeasurementDao()
        m.upsert(fullRow(1))
        m.upsert(fullRow(2).copy(lowPeakDbtp = null))
        m.upsert(fullRow(3, measuredAtMs = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS - 1))
        m.upsert(fullRow(4, measuredAtMs = 0L))
        m.upsert(fullRow(5, measuredAtMs = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS - 1))
        m.upsert(fullRow(7).copy(lowCornerHz = 63.0, sourceEnvelopePeakDbtp = null))
        m.upsert(fullRow(8).copy(shelfLoudnessCross = null))
        m.upsert(fullRow(9, measuredAtMs = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS - 1))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 4L, failCount = 5, lastFailedAtMs = 0L, parked = true))
    }

    /**
     * TA1 (what tested): over the fixture, `countLowBandUnmeasured()` equals `lowBandUnmeasuredCandidates().size`, and
     *   the ids behind it are exactly {2, 7, 8} (null scalar; admissible corner without the envelope peak; gated
     *   corner without the shelf ratio), so the count is 3; the parked stale row 4 and the never-measured row 6 are
     *   not counted.
     * TA2 (user-observable): The tab's "N of M ready" counts exactly the tracks the Backfill will re-measure for the
     *   low band, no more (a parked file is not owed) and no fewer.
     * TA3 (semantics): "the same WHERE clause" as `lowBandUnmeasuredCandidates`; INV-17 (parked excluded); INV-14
     *   (a standing predicate).
     */
    @Test
    fun `low-band count equals its candidate list`() = runBlocking {
        seed()
        val list = db.songDao().lowBandUnmeasuredCandidates()
        assertEquals(setOf(2L, 7L, 8L), list.map { it.id }.toSet())
        assertEquals(list.size, db.songDao().countLowBandUnmeasured())
        assertEquals(3, db.songDao().countLowBandUnmeasured())
    }

    /**
     * TA1 (what tested): `countStaleTruePeak(TRUE_PEAK_CUTOFF_MS)` equals `staleTruePeakCandidates(...)` size; row 3
     *   is in it, the parked row 4 is not, the fresh rows are not; and the count is exactly the list's size whatever
     *   the DSD rows contribute (they are measured before their own, possibly earlier, cutoff).
     * TA2 (user-observable): Tracks measured before the true-peak cure are counted as work owed until re-measured;
     *   fresh and parked ones are not.
     * TA3 (semantics): the `staleTruePeakCandidates` predicate, `measuredAtMs < cutoff` with the parked exclusion.
     */
    @Test
    fun `true-peak count equals its candidate list`() = runBlocking {
        seed()
        val cutoff = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS
        val list = db.songDao().staleTruePeakCandidates(cutoff)
        assertTrue(3L in list.map { it.id })
        assertTrue(4L !in list.map { it.id })
        assertEquals(list.size, db.songDao().countStaleTruePeak(cutoff))
    }

    /**
     * TA1 (what tested): `countStaleDsdDecimator(DSD_DECIMATOR_CUTOFF_MS, SongEntity.DSD_MIME_TYPES,
     *   SongEntity.DSD_COMPRESSION_TYPES)` equals the candidate list's size; the ids behind it include the audio/dsf
     *   row 5 and the WVDSD row 9 and exclude the FLAC rows (3 is stale for the true peak but is not DSD) and the
     *   parked row 4.
     * TA2 (user-observable): DSD tracks measured through the old decimator are counted as owed, PCM tracks never are by
     *   this lane.
     * TA3 (semantics): the `staleDsdDecimatorCandidates` predicate (mime set case-folded, compression set RTRIM'd,
     *   parked excluded), passed the sets so it cannot drift from them.
     */
    @Test
    fun `DSD decimator count equals its candidate list`() = runBlocking {
        seed()
        val cutoff = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS
        val mimes = SongEntity.DSD_MIME_TYPES
        val comps = SongEntity.DSD_COMPRESSION_TYPES
        val list = db.songDao().staleDsdDecimatorCandidates(cutoff, mimes, comps)
        assertEquals(setOf(5L, 9L), list.map { it.id }.toSet())
        assertEquals(list.size, db.songDao().countStaleDsdDecimator(cutoff, mimes, comps))
    }

    /**
     * TA1 (what tested): over the seeded fixture plus a tenth song that is parked AND missing its scalars, `countLowBandReady()`
     *   is 5 (the complete rows {1, 3, 4, 5, 9}, parked or not); the three classes partition the 9 measured rows exactly:
     *   ready (5) + stale (`countLowBandUnmeasured()` = 3: {2, 7, 8}) + parked lacking scalars (1: {10}) = 9 = the measured count;
     *   never-measured song 6 is in none. The parked complete row (4) is READY; the parked stale row (10) is in neither ready nor stale.
     * TA2 (user-observable): The tab's "N of M ready" never counts a track the Engine cannot act on, and never counts a
     *   parked file as waiting; the ready and waiting counts add up to the measured library.
     * TA3 (semantics): "measured, scalars present, not parked": the stale predicate negated, over one shared constant
     *   (INV-17: parked rows excluded from every list); the partition is what makes N honest.
     */
    @Test
    fun `ready plus stale plus parked partitions the measured rows`() = runBlocking {
        seed()
        db.songDao().upsert(listOf(song(10)))
        db.loudnessMeasurementDao().upsert(fullRow(10).copy(lowPeakDbtp = null))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 10L, failCount = 5, lastFailedAtMs = 0L, parked = true))
        val ready = db.songDao().countLowBandReady()
        val stale = db.songDao().countLowBandUnmeasured()
        val measured = db.loudnessMeasurementDao().count()
        assertEquals(9, measured)
        assertEquals("a parked complete row (4) is READY", 5, ready)
        assertEquals(3, stale)
        assertEquals("ready + stale + parked-lacking-scalars(1: song 10) = measured", measured, ready + stale + 1)
    }
}
