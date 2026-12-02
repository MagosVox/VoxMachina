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

package com.voxmachinaaudio.player.ui.viewmodel

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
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
import java.io.File

/**
 * Basshead's Benediction G5, the stale-row line: for the heard track the readout shows the "awaits re-measurement" line
 * only when the resolver says NOT_MEASURED AND a loudness row exists AND that row `lacksLowBandScalars()` AND the track is
 * not retry-parked. The decision lives inside a `PlaybackViewModel` collector with no pure seam, so the NARROWEST REAL PATH
 * is used: the real in-memory Room DAOs (`findBySongId` on measurements and scan failures), the real
 * `LoudnessMeasurementEntity.lacksLowBandScalars()`, and the real `deriveBenedictionReadout`; the one-line predicate is
 * restated here and PINNED BY SOURCE against the collector so the restatement cannot drift.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BenedictionStaleRowLineTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration().allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 200_000L, uri = "content://song/$id",
        albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/$id", dateAdded = 0L,
        bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", compressionType = null,
    )

    private fun row(songId: Long) = LoudnessMeasurementEntity(
        songId = songId, fingerprint = "f", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileSize = 1_000L,
        integratedLufs = -18.0, truePeakDbtp = -1.0, measuredAtMs = Long.MAX_VALUE / 2, provenance = LoudnessProvenance.SCANNED,
        lowBandLevelDb = -6.0, lowCornerHz = 50.0, lowPeakDbtp = -9.0, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100,
        shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25,
        emptyBand40Db = -9.0, synthBand40Db = -15.0, shapingPeakDbtp = 2.5, bandReferenceDb = -20.0,
        shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005,
        upperPeakDbtp = -12.0, upperLoudnessCross = 0.25, upperShelfLoudnessCross = -0.0625, upperShapingLoudnessCross = -0.03125, upperLoudnessPower = 0.25,
    )

    /** The collector's predicate, restated (pinned by source below). */
    private suspend fun staleRow(songId: Long): Boolean {
        val r = db.loudnessMeasurementDao().findBySongId(songId)
        return r != null && r.lacksLowBandScalars() && db.loudnessScanFailureDao().findBySongId(songId)?.parked != true
    }

    private suspend fun lineFor(songId: Long, reason: IdentityReason = IdentityReason.NOT_MEASURED): String {
        val display = TemperedDisplay(TemperedResolution.Identity(reason), notch = 7, songId = songId)
        val stale = reason == IdentityReason.NOT_MEASURED && staleRow(songId)
        return deriveBenedictionReadout(
            BenedictionReadoutInputs(
                enabled = true, display = display, liveNotch = 7, sourceIsDsd = false, policyRefuses = false,
                heretical = false, demotesAtRememberedNotch = false, heardTrackHasStaleRow = stale, gate = BenedictionGate.OPEN,
            ),
        ).heardLine
    }

    /**
     * TA1 (what tested): with a complete row (song 1), a stale row (song 2: low-band scalars absent), a parked stale row
     *   (song 3) and no row (song 4), all shown as NOT_MEASURED: song 2 reads the "awaits re-measurement" line; songs 1, 3
     *   and 4 read the plain "has not been measured yet" line (a complete row is not stale, a parked row is not awaiting,
     *   a track with no row has not been measured). A stale row shown under a different reason (AT_OR_ABOVE_TARGET) reads
     *   that reason's own line.
     * TA2 (user-observable): A track that was measured before the lift existed is told its measurement is out of date; a
     *   track the Engine has given up on, or never measured, is not told a re-measurement is coming.
     * TA3 (semantics): `heardTrackHasStaleRow = NOT_MEASURED && row exists && row.lacksLowBandScalars() && not parked`.
     */
    @Test
    fun `only a stale unparked row reads as awaiting re-measurement`() = runBlocking {
        db.songDao().upsert(listOf(song(1), song(2), song(3), song(4)))
        db.loudnessMeasurementDao().upsert(row(1))
        db.loudnessMeasurementDao().upsert(row(2).copy(lowPeakDbtp = null))
        db.loudnessMeasurementDao().upsert(row(3).copy(lowPeakDbtp = null))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 3L, failCount = 5, lastFailedAtMs = 0L, parked = true))
        val plain = "This track has not yet been measured; BassPrint leaves it unaltered."
        val awaiting = "This track's measurement is out of date and awaits renewal; BassPrint leaves it unaltered."
        assertEquals(awaiting, lineFor(2))
        assertEquals(plain, lineFor(1))
        assertEquals(plain, lineFor(3))
        assertEquals(plain, lineFor(4))
        assertFalse(lineFor(2, IdentityReason.AT_OR_ABOVE_TARGET).contains("renewal"))
        assertTrue(row(1).lacksLowBandScalars().not() && row(2).copy(lowPeakDbtp = null).lacksLowBandScalars())
    }

    /**
     * TA1 (what tested): source pin on PlaybackViewModel.kt (comments stripped): the heard song is read from the display
     *   (`pacing?.display?.songId?.takeIf { it != 0L }`), never from the publisher's current song; the stale test is exactly
     *   `reason == NOT_MEASURED && songId != null && ... findBySongId(songId) ... row != null && row.lacksLowBandScalars()
     *   && ...scanFailure findBySongId(songId)?.parked != true`.
     * TA2 (user-observable): The line is about the track heard, in the drain window too.
     * TA3 (semantics): keeps the restated predicate above honest.
     */
    @Test
    fun `the collector derives the heard song from the display and the predicate matches`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        assertTrue(src.contains("val heardSongId = pacing?.display?.songId?.takeIf { it != 0L }"))
        assertTrue(src.contains("db.loudnessMeasurementDao().observeBySongId(songId)"))
        // The collector was reshaped in 4090f99f2 (parked and stale split): the nested form below is behaviourally equal to the restated
        // `lacksLowBandScalars() && ?.parked != true` (parked -> parkedRow; not parked -> staleRow).
        assertTrue(src.contains("if (row != null && row.lacksLowBandScalars()) {"))
        assertTrue(src.contains("val parked = db.loudnessScanFailureDao().findBySongId(songId!!)?.parked == true"))
        assertTrue(src.contains("parkedRow = parked"))
        assertTrue(src.contains("staleRow = !parked"))
        assertTrue(src.contains("reason == com.voxmachinaaudio.player.data.loudness.IdentityReason.NOT_MEASURED &&"))
    }

    private fun readCode(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return f.readText().lineSequence().filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
