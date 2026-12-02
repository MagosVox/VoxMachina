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

package com.voxmachinaaudio.player.data.loudness.scan

import androidx.room.Room
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.data.dedup.computeFingerprint
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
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
 * Completion-conditional harvest tests for [AssayHarvest] — Rite of the
 * Unbidden Level, Gate 2. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.4, §12.3, INV-15, §16
 * ("harvest completion-conditional vs dismissed").
 *
 * Same in-memory Room + Robolectric pattern as [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AssayHarvestTest {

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

    private fun song(
        id: Long = 1L,
        title: String = "Title",
        artist: String = "Artist",
        durationMs: Long = 200_000L,
        mimeType: String? = "audio/flac",
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        fileSize: Long? = 40_000_000L,
    ): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 0L,
        durationMs = durationMs,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x",
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        dateModified = 0L,
        mimeType = mimeType,
        fileSize = fileSize,
    )

    @Test
    fun `sealed result with LUFS and true-peak writes a row with ASSAY_HARVEST provenance`() = runBlocking {
        val s = song()
        val result = AssayResult(sealed = true, integratedLoudnessLufs = -18.4, truePeakDbtp = -1.2)

        val wrote = AssayHarvest.harvest(db.loudnessMeasurementDao(), s, result)

        assertTrue(wrote)
        val row = db.loudnessMeasurementDao().findBySongId(s.id)
        assertNotNull(row)
        assertEquals(LoudnessProvenance.ASSAY_HARVEST, row!!.provenance)
        assertEquals(-18.4, row.integratedLufs, 0.0)
        assertEquals(-1.2, row.truePeakDbtp, 0.0)
        assertEquals(computeFingerprint(s), row.fingerprint)
        assertEquals(s.bitDepth, row.bitDepth)
        assertEquals(s.sampleRate, row.sampleRate)
        assertEquals(s.mimeType, row.mimeType)
        assertEquals(s.fileSize, row.fileSize)
    }

    @Test
    fun `unsealed result (mid-decode, never reached in production) writes nothing`() = runBlocking {
        val s = song()
        val result = AssayResult(sealed = false, integratedLoudnessLufs = -18.4, truePeakDbtp = -1.2)

        val wrote = AssayHarvest.harvest(db.loudnessMeasurementDao(), s, result)

        assertFalse(wrote)
        assertNull(db.loudnessMeasurementDao().findBySongId(s.id))
    }

    @Test
    fun `sealed result missing integratedLoudnessLufs (e_g_ silence-gated) writes nothing`() = runBlocking {
        val s = song()
        val result = AssayResult(sealed = true, integratedLoudnessLufs = null, truePeakDbtp = -1.2)

        val wrote = AssayHarvest.harvest(db.loudnessMeasurementDao(), s, result)

        assertFalse(wrote)
        assertNull(db.loudnessMeasurementDao().findBySongId(s.id))
    }

    @Test
    fun `sealed result missing truePeakDbtp writes nothing`() = runBlocking {
        val s = song()
        val result = AssayResult(sealed = true, integratedLoudnessLufs = -18.4, truePeakDbtp = null)

        val wrote = AssayHarvest.harvest(db.loudnessMeasurementDao(), s, result)

        assertFalse(wrote)
        assertNull(db.loudnessMeasurementDao().findBySongId(s.id))
    }

    @Test
    fun `DSD assay result (isDsd true, no loudness fields) writes nothing — dismissed-shaped, never a partial write`() = runBlocking {
        val s = song(mimeType = "audio/dsd")
        val result = AssayResult(sealed = true, isDsd = true, dsdFormatLabel = "DSD64 / 2.8224 MHz / 1-bit")

        val wrote = AssayHarvest.harvest(db.loudnessMeasurementDao(), s, result)

        assertFalse(wrote)
        assertNull(db.loudnessMeasurementDao().findBySongId(s.id))
    }

    @Test
    fun `harvest overwrites a prior SCANNED row wholesale (upsert, INV-13 whole-row-only)`() = runBlocking {
        val s = song()
        // Seed a prior SCANNED row (simulating the scanner having already
        // measured this file before the assay ran).
        AssayHarvest.harvest(
            db.loudnessMeasurementDao(),
            s,
            AssayResult(sealed = true, integratedLoudnessLufs = -20.0, truePeakDbtp = -3.0),
        )

        val second = AssayHarvest.harvest(
            db.loudnessMeasurementDao(),
            s,
            AssayResult(sealed = true, integratedLoudnessLufs = -17.5, truePeakDbtp = -0.9),
        )

        assertTrue(second)
        val row = db.loudnessMeasurementDao().findBySongId(s.id)
        assertNotNull(row)
        assertEquals(-17.5, row!!.integratedLufs, 0.0)
        assertEquals(-0.9, row.truePeakDbtp, 0.0)
        assertEquals(LoudnessProvenance.ASSAY_HARVEST, row.provenance)
    }

    /**
     * The low-band scan scalars survive a harvest (Rite of the Tempered Foundation G1, execution doc §5.2; Veritas
     * P1, Scrutator). TA1: a harvest over a SCANNED row of the same audio replaces the loudness figures and keeps
     * the scan's eight scalars, which the assay does not measure. TA2: a plain REPLACE here would NULL them and send
     * the track back through the re-measure lane. TA3: exact equality; the values pass through unchanged.
     */
    @Test
    fun `harvest over a scanned row keeps its low-band scalars`() = runBlocking {
        val s = song()
        db.loudnessMeasurementDao().upsert(
            com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity(
                songId = s.id, fingerprint = computeFingerprint(s), bitDepth = s.bitDepth, sampleRate = s.sampleRate,
                mimeType = s.mimeType, fileSize = s.fileSize, integratedLufs = -20.0, truePeakDbtp = -3.0,
                measuredAtMs = 1L, provenance = LoudnessProvenance.SCANNED,
                lowBandLevelDb = -4.25, lowCornerHz = 63.0, lowPeakDbtp = -9.5, sourceEnvelopePeakDbtp = -13.75, scanSampleRateHz = 44_100,
                shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25,
                emptyBand40Db = -9.0, emptyBand50Db = -2.0, emptyBand63Db = 1.0, emptyBand80Db = 0.5,
                synthBand40Db = -15.0, synthBand50Db = -1.0, shapingPeakDbtp = 2.5,
                bandReferenceDb = -21.0, shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005,
                upperPeakDbtp = -12.5, upperLoudnessCross = 0.25, upperShelfLoudnessCross = -0.0625, upperShapingLoudnessCross = -0.03125, upperLoudnessPower = 0.5,
            ),
        )

        assertTrue(
            AssayHarvest.harvest(
                db.loudnessMeasurementDao(), s, AssayResult(sealed = true, integratedLoudnessLufs = -17.5, truePeakDbtp = -0.9),
            ),
        )

        val row = db.loudnessMeasurementDao().findBySongId(s.id)!!
        assertEquals(-17.5, row.integratedLufs, 0.0)
        assertEquals(-4.25, row.lowBandLevelDb!!, 0.0)
        assertEquals(63.0, row.lowCornerHz!!, 0.0)
        assertEquals(-9.5, row.lowPeakDbtp!!, 0.0)
        assertEquals(-13.75, row.sourceEnvelopePeakDbtp!!, 0.0)
        assertEquals(0.75, row.shelfLowCross!!, 0.0)
        assertEquals(0.25, row.shelfLoudnessPower!!, 0.0)
        assertEquals(-9.0, row.emptyBand40Db!!, 0.0)
        assertEquals(-1.0, row.synthBand50Db!!, 0.0)
        assertEquals(2.5, row.shapingPeakDbtp!!, 0.0)
        assertEquals(-21.0, row.bandReferenceDb!!, 0.0)
        assertEquals(0.005, row.shapingLoudnessPower!!, 0.0)
        assertEquals("the upper-band figures survive the harvest (Coda G1)", -12.5, row.upperPeakDbtp!!, 0.0)
        assertEquals(0.25, row.upperLoudnessCross!!, 0.0)
        assertEquals(-0.0625, row.upperShelfLoudnessCross!!, 0.0)
        assertEquals(-0.03125, row.upperShapingLoudnessCross!!, 0.0)
        assertEquals(0.5, row.upperLoudnessPower!!, 0.0)
    }
}
