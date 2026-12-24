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
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.BoundedCallPool
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.MeasureEndReason
import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Rite of the Released Measure G3a, I20: the Backfill arm through the REAL `BackfillPass.run`, real in-memory Room store
 * and ledger, and a REAL [LoudnessMeasurementDecoder.measure] that is refused by a REAL full [BoundedCallPool] (its only
 * permit is held by a latch-blocked call). Song 1 goes through the real decoder and is rejected; song 2 goes through a
 * measuring double. Same scaffold as [BackfillPassVolumeGuardTest].
 *
 * TA1: song 1 ends REJECTED (asserted on the decoder, read from the real measure) and is never charged; the pass goes
 *      on and measures song 2; the pass's work count (onPassProgress) counts song 2 only.
 * TA2: a scan that finds every bounded-call thread stranded does not strike the track, does not count the attempt as
 *      progress (which would re-chain the worker for nothing), and does not stop; the track is tried again on a later
 *      pass.
 * TA3: I20 (a rejected open charges nothing, is skipped for the pass, and is no pass work).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassBoundedCallsTest {

    private lateinit var db: AppDatabase
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()
    private val reasons = ConcurrentHashMap<Long, MeasureEndReason>()

    private class Volumes(val volumes: List<VolumeSnapshot>) : StorageVolumeProvider {
        override fun getStorageVolumes(): List<VolumeSnapshot> = volumes
    }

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
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/1111-2222/$id.flac", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100,
        dateModified = 0L, mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun inputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    /** Song [rejectedId] runs the REAL measure() against [pool] (full, so REJECTED); every other song measures. */
    private fun decoderFactory(pool: BoundedCallPool, rejectedId: Long): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), calls = pool) {
            override fun measure(
                uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
                requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val id = uriString.substringAfterLast("/").toLong()
                attempts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet()
                if (id != rejectedId) return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
                val r = super.measure(
                    uriString, displayName, requestMimeType, producerPriority, requestCompressionType, durationMs,
                    onProgress, fingerprintTap, tempoTap,
                )
                reasons[id] = endReason
                return r
            }
        }
    }

    private suspend fun runPass(pool: BoundedCallPool, rejectedId: Long, onWork: (Int) -> Unit) = BackfillPass.run(
        songDao = db.songDao(),
        loudnessDao = db.loudnessMeasurementDao(),
        failureDao = db.loudnessScanFailureDao(),
        broker = LoudnessDecodeBroker(),
        decoderFactory = decoderFactory(pool, rejectedId),
        governorInputs = { inputs() },
        workerCount = 1,
        volumeProvider = Volumes(listOf(VolumeSnapshot("1111-2222", "v", isRemovable = true, state = "mounted"))),
        onPassProgress = onWork,
    )

    private fun fullPool(): Triple<BoundedCallPool, CountDownLatch, Thread> {
        val pool = BoundedCallPool(poolSize = 1, closeThreads = 1, closeQueueCap = 1)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val holder = thread(isDaemon = true) {
            pool.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); gate.await(); 0 }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        return Triple(pool, gate, holder)
    }

    // TA1: songs 1 and 2; song 1 through the real measure with a full pool, song 2 a measuring double; asserts song 1's
    //      real reason is REJECTED, it was attempted once, it has no failure-ledger row, song 2 is measured in the same
    //      pass, and the work count is exactly 1 (song 2).
    @Test
    fun `a pool-rejected track is uncharged, not counted as work, and the pass continues to the next track`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val (pool, gate, holder) = fullPool()
        var work = -1
        try {
            runPass(pool, rejectedId = 1L) { work = it }
        } finally {
            gate.countDown()
            holder.join(10_000)
        }

        assertEquals(MeasureEndReason.REJECTED, reasons[1L])
        assertEquals("tried once and skipped for the pass", 1, attempts[1L]?.get())
        assertNull("rejected is no strike", db.loudnessScanFailureDao().findBySongId(1L))
        assertNull("and no measurement row", db.loudnessMeasurementDao().findBySongId(1L))
        assertNotNull("the pass continued", db.loudnessMeasurementDao().findBySongId(2L))
        assertEquals("only song 2 is pass work", 1, work)
    }

    // TA1: a pass whose only track is pool-rejected; asserts no ledger row and a work count of 0 (so the wake-storm
    //      guard sees no progress and does not re-chain).
    // TA2: a stranded pool cannot make Backfill spin or strike a healthy track.
    // TA3: I20 with the F7 progress floor (a REJECTED decode is no pass work).
    @Test
    fun `a pass of only pool-rejected tracks reports zero work and no strike`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val (pool, gate, holder) = fullPool()
        var work = -1
        try {
            runPass(pool, rejectedId = 1L) { work = it }
        } finally {
            gate.countDown()
            holder.join(10_000)
        }

        assertEquals(MeasureEndReason.REJECTED, reasons[1L])
        assertNull(db.loudnessScanFailureDao().findBySongId(1L))
        assertEquals(0, work)
    }
}
