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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
import java.io.File

/**
 * Rite of the Basshead's Coda G3 gate-close cure, at the view model's narrowest real path (the pattern of [BenedictionStaleRowLineTest]: the real in-memory Room DAOs, the real
 * `lacksLowBandScalars()`, the real [deriveBenedictionReadout]; the collector's predicate restated and its flag pinned by source).
 *
 * TA1 (what tested; the collector itself is unreachable here, see [lines]): the same track is shown as Identity(NOT_MEASURED) with every other input fixed; its row is stale (the line "awaits renewal"), then the row is upserted complete (the low-band
 * scalars present): the line becomes "This track has now been measured; BassPrint takes effect on it once another track has played." with NO other input changed; a parked stale row reads "could not be
 * measured", no row reads "has not yet been measured". The collector source carries `heardTrackNowMeasured =`.
 * TA2 (user-observable): a track measured while it plays stops saying its measurement awaits renewal and says it has now been measured, without a skip, a seek or a setting touched.
 * TA3 (semantics): the Regent's "Make the line true here"; the G5 stale-row decision (NOT_MEASURED && row exists && stale / parked / complete).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BenedictionNowMeasuredViewModelLineTest {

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

    /**
     * The collector's derivation, restated over the REAL observed flow: the playing track's display is fixed at Identity(NOT_MEASURED) and every other input is constant; only the Room row
     * (`observeBySongId`, the production DAO query the collector's `flatMapLatest` collects) changes. The collector itself lives in `PlaybackViewModel`'s engine-bound init (it needs a bound
     * engine, its publisher and the preference stores) and cannot be reached in a unit test; this is the nearest real path, and the source pin below holds the restatement to the collector.
     */
    private fun lines(songId: Long): kotlinx.coroutines.flow.Flow<String> = db.loudnessMeasurementDao().observeBySongId(songId).map { row ->
        var stale = false
        var parked = false
        var complete = false
        if (row != null && row.lacksLowBandScalars()) {
            parked = db.loudnessScanFailureDao().findBySongId(songId)?.parked == true
            stale = !parked
        } else if (row != null) {
            complete = true
        }
        val display = TemperedDisplay(TemperedResolution.Identity(IdentityReason.NOT_MEASURED), notch = 7, songId = songId)
        deriveBenedictionReadout(
            BenedictionReadoutInputs(
                enabled = true, display = display, liveNotch = 7, sourceIsDsd = false, policyRefuses = false, heretical = false, demotesAtRememberedNotch = false,
                heardTrackHasStaleRow = stale, heardTrackLowBandParked = parked, heardTrackNowMeasured = complete, gate = BenedictionGate.OPEN,
            ),
        ).heardLine
    }

    private val awaiting = "This track's measurement is out of date and awaits renewal; BassPrint leaves it unaltered."
    private val now = "This track has now been measured; BassPrint takes effect on it once another track has played."
    private val plain = "This track has not yet been measured; BassPrint leaves it unaltered."

    /** Collects the live flow into a list on a background job; waits (bounded) until [n] lines have arrived. */
    private suspend fun kotlinx.coroutines.CoroutineScope.collecting(songId: Long, into: MutableList<String>) =
        launch(Dispatchers.Default) { lines(songId).collect { synchronized(into) { into += it } } }

    private suspend fun awaitCount(into: List<String>, n: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (synchronized(into) { into.size } >= n) return
            kotlinx.coroutines.delay(20)
        }
        throw AssertionError("expected $n lines, got ${synchronized(into) { into.toList() }}")
    }

    @Test
    fun `a stale row written complete while the track plays turns the line, nothing else changed`() = runBlocking {
        db.songDao().upsert(listOf(song(1)))
        db.loudnessMeasurementDao().upsert(row(1).copy(lowPeakDbtp = null))
        val seen = mutableListOf<String>()
        val job = collecting(1L, seen)
        awaitCount(seen, 1)
        assertEquals(awaiting, synchronized(seen) { seen.last() })
        db.loudnessMeasurementDao().upsert(row(1))
        awaitCount(seen, 2)
        assertEquals(now, synchronized(seen) { seen.last() })
        job.cancel()
    }

    @Test
    fun `an absent row reads not yet measured, and a complete row written while the track plays turns it`() = runBlocking {
        db.songDao().upsert(listOf(song(1)))
        val seen = mutableListOf<String>()
        val job = collecting(1L, seen)
        awaitCount(seen, 1)
        assertEquals(plain, synchronized(seen) { seen.last() })
        db.loudnessMeasurementDao().upsert(row(1))
        awaitCount(seen, 2)
        assertEquals(now, synchronized(seen) { seen.last() })
        job.cancel()
    }

    /**
     * The caveat, on record: a stale row's PARKED flag lives in the scan-failure table, which the collector does not observe. When the track is parked with no write to its measurement row, the
     * line the listener sees stays "awaits renewal" (its last derivation), though a fresh derivation would read "could not be measured". Asserted as the PRESENT behaviour: no new line is emitted
     * on the parked write alone; the next measurement-row write (or a track change) corrects it.
     */
    @Test
    fun `a parked flag changed with no row write does not re-derive the line (the known limit)`() = runBlocking {
        db.songDao().upsert(listOf(song(1)))
        db.loudnessMeasurementDao().upsert(row(1).copy(lowPeakDbtp = null))
        val seen = mutableListOf<String>()
        val job = collecting(1L, seen)
        awaitCount(seen, 1)
        assertEquals(awaiting, synchronized(seen) { seen.last() })
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 5, lastFailedAtMs = 0L, parked = true))
        kotlinx.coroutines.delay(500)
        assertEquals("no second emission on the parked write alone", listOf(awaiting), synchronized(seen) { seen.toList() })
        // a fresh derivation would now read the parked line: the displayed line is stale until the row is next written
        db.loudnessMeasurementDao().upsert(row(1).copy(lowPeakDbtp = null, measuredAtMs = 1L))
        awaitCount(seen, 2)
        assertTrue(synchronized(seen) { seen.last() }.contains("could not be measured"))
        job.cancel()
    }

    @Test
    fun `the collector carries the new flag`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var src: String? = null
        while (dir != null && src == null) {
            for (f in listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt"), File(dir, "src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt"))) {
                if (f.exists()) src = f.readText().lineSequence().filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
            }
            dir = dir.parentFile
        }
        assertTrue("PlaybackViewModel.kt found", src != null)
        assertTrue("the collector sets heardTrackNowMeasured", src!!.contains("heardTrackNowMeasured = completeRow"))
        assertTrue("the collector observes the row", src.contains("db.loudnessMeasurementDao().observeBySongId(songId)"))
        assertTrue("the collector re-derives per emission", src.contains("flatMapLatest"))
    }
}
