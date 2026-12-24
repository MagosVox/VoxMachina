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

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import androidx.room.Room
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Released Measure, G1 — the Backfill half (`memory/proposed/campaign_rite_of_the_released_measure.md`
 * §4.4, §4.3; invariant I6; the Regent's actual symptom: "we never even get to backfilling for BassPrint").
 *
 * Path tests through the REAL `BackfillPass.run` with a real in-memory Room store and failure ledger. The stalling
 * double's `measure` drives the REAL [LoudnessMeasurementDecoder.runAccumulationLoop] over a starving source with an
 * injected clock, so the stall is ended by production code at the production ceiling, not scripted by the test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassReleasedMeasureTest {

    private lateinit var db: AppDatabase
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

    /** What the real loop reported for each stalled decode: its end reason and the fake clock at the end. */
    private val stallReasons = java.util.Collections.synchronizedList(mutableListOf<Pair<com.voxmachinaaudio.player.data.loudness.MeasureEndReason, Long>>())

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

    private fun song(id: Long, mimeType: String = "audio/flac"): SongEntity = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = mimeType, fileSize = 40_000_000L,
    )

    private fun inputs(sessionActive: Boolean = false) = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = sessionActive,
        assayInFlight = false, isInteractive = false,
    )

    /** A stored pre-cutoff row: carries a sample peak, so the song sits in the stale lane (re-measured in place). */
    private fun staleRow(songId: Long) = LoudnessMeasurementEntity(
        songId = songId, fingerprint = "f", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
        fileSize = 1_000L, integratedLufs = -20.0, truePeakDbtp = -3.01, measuredAtMs = 0L,
        provenance = LoudnessProvenance.SCANNED,
    )

    private class FakeClock {
        var ns = 0L
        val reader: () -> Long = { ns }
    }

    private class StarvingSource(private val clock: FakeClock, private val decoder: LoudnessMeasurementDecoder) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        private var reads = 0
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            clock.ns += 1_000_000_000L
            // Valve: a regression that removes the fuse ends CANCELLED (an assertion failure), not a hung suite.
            if (++reads >= 3_000) decoder.cancel()
            return 0
        }
        override fun close() {}
    }

    /** Songs in [stalling] end through the real loop's stall fuse; every other song measures. */
    private fun decoderFactory(stalling: Set<Long>): () -> LoudnessMeasurementDecoder = {
        val clock = FakeClock()
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader) {
            override fun measure(
                uriString: String,
                displayName: String,
                requestMimeType: String?,
                producerPriority: Int,
                requestCompressionType: String?,
                durationMs: Long,
                onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val songId = uriString.substringAfterLast("/").toLong()
                attempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet()
                return if (songId in stalling) {
                    val stalled = runAccumulationLoop(
                        source = StarvingSource(clock, this),
                        displayName = displayName,
                        durationMs = durationMs,
                        onProgress = onProgress,
                        fingerprintTap = fingerprintTap,
                        onCancelledQuiesce = {},
                    )
                    stallReasons.add(endReason to clock.ns / 1_000_000L)
                    stalled
                } else {
                    Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
                }
            }
        }
    }

    private suspend fun runPass(stalling: Set<Long> = emptySet(), governor: () -> ScanGovernor.ScanGovernorInputs = { inputs() }) =
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = decoderFactory(stalling),
            governorInputs = governor,
            workerCount = 1,
        )

    private fun attemptsOf(id: Long) = attempts[id]?.get() ?: 0

    // TA1: two fresh DSD rows (unmeasured .dsf songs, so they sit in the fresh candidate list) and one stale-lane
    //      PCM row (a pre-cutoff measurement), with a playback session active, which the general governor admits. The
    //      pass order is fresh list then stale list. Asserts each DSD row is decoded once and its measurement stored,
    //      and the stale row, which follows them, is still re-measured in place; no failure row is written.
    // TA2: with music playing, the library's DSD files are measured, and BassPrint's stale lanes behind them are still
    //      reached in the same pass.
    // TA3: Rite of the Common Measure L1 (a DSD candidate is measured on the general governor verdict alone; a
    //      playback session does not hold it back); Rite of the Released Measure L3 (a DSD row does not end the pass,
    //      so the stale lane behind it is still reached).
    @Test
    fun `DSD rows ahead of the stale lane are measured with a session active and the stale lane is still reached`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, "audio/dsf"), song(2L), song(3L, "audio/dsf")))
        db.loudnessMeasurementDao().upsert(staleRow(2L))

        runPass(governor = { inputs(sessionActive = true) })

        assertEquals("the DSD row is measured with a session active", 1, attemptsOf(1L))
        assertEquals("the DSD row is measured with a session active", 1, attemptsOf(3L))
        assertNotNull("the DSD measurement is stored", db.loudnessMeasurementDao().findBySongId(1L))
        assertNotNull("the DSD measurement is stored", db.loudnessMeasurementDao().findBySongId(3L))
        assertEquals("the stale row behind the DSD rows must still be processed", 1, attemptsOf(2L))
        val row = db.loudnessMeasurementDao().findBySongId(2L)
        assertNotNull(row)
        assertTrue("the stale row was overwritten in place", row!!.measuredAtMs >= LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS)
        assertNull("a measured DSD row is never a failure", db.loudnessScanFailureDao().findBySongId(1L))
    }

    // TA1: song 1 stalls through the real loop (endReason STALLED), song 2 measures; three passes with the backoff
    //      window backdated between them; asserts the stalled song is charged 1, 2, 3 and parked on the third, that
    //      song 2 is measured on the first pass (the pass was not held), and that after the park the stalled song is
    //      out of the work list.
    // TA2: the Regent's symptom: a track whose decode yields nothing no longer freezes coverage; it is released,
    //      charged three times, parked, and Backfill moves on.
    // TA3: L1/L2 with ruling F2(a) (a stall charges and parks like FAILED), through the shared
    //      LoudnessFailureLedger.recordFailure; I5 (third strike parks).
    @Test
    fun `a stalled Backfill track is charged each pass, parks on the third strike and does not hold the pass`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val threshold = LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD

        for (pass in 1..threshold) {
            db.loudnessScanFailureDao().findBySongId(1L)?.let { db.loudnessScanFailureDao().upsert(it.copy(lastFailedAtMs = 0L)) }
            runPass(stalling = setOf(1L))
            val row = db.loudnessScanFailureDao().findBySongId(1L)
            assertNotNull("pass $pass must charge the stalled track", row)
            assertEquals(pass, row!!.failCount)
            assertEquals("parked only on the third strike (pass $pass)", pass == threshold, row.parked)
            assertNotNull("the pass was not held: song 2 is measured (pass $pass)", db.loudnessMeasurementDao().findBySongId(2L))
        }
        assertEquals(threshold, attemptsOf(1L))
        assertEquals(threshold, stallReasons.size)
        for ((reason, elapsedMs) in stallReasons) {
            assertEquals("the REAL fuse ended the decode (a valve cancel would read CANCELLED)", com.voxmachinaaudio.player.data.loudness.MeasureEndReason.STALLED, reason)
            assertTrue("ended at the 5 s ceiling, not before or long after ($elapsedMs ms)", elapsedMs >= 5_000L && elapsedMs <= 8_000L)
        }
        assertTrue("a parked track leaves the work list", db.songDao().backfillCandidates().none { it.id == 1L })
        assertNull("no measurement is ever written for a stalled decode", db.loudnessMeasurementDao().findBySongId(1L))
    }
}
