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
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.BoundedCallPool
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.MeasureEndReason
import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
 * Rite of the Released Measure G3a, I20: the queue arm through the REAL `QueueDomainScanner` controller chain, real
 * in-memory Room, and a REAL [LoudnessMeasurementDecoder.measure] refused by a REAL full [BoundedCallPool]. Song 1 goes
 * through the real decoder (REJECTED); song 2, the current track visited last, goes through a measuring double. Same
 * scaffold as [QueueDomainScannerVolumeGuardTest].
 *
 * TA1: song 1's real reason is REJECTED; it has no failure-ledger row; the scanner moves on and measures song 2.
 * TA2: a scan that finds every bounded-call thread stranded gives no strike to the track it could not try, and does not
 *      stop on it.
 * TA3: I20 (a rejected open is uncharged and skipped for the pass).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueDomainScannerBoundedCallsTest {

    private lateinit var db: AppDatabase
    private val scanJobs = kotlinx.coroutines.Job()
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
        cancelAndJoinScanJobs(scanJobs)
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/1111-2222/$id.flac", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100,
        dateModified = 0L, mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun admittedInputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = false, batteryLevelPercent = 80, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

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

    private fun makeScanner(pool: BoundedCallPool, rejectedId: Long): QueueDomainScanner {
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = null))
        return QueueDomainScanner(
            queueOrderPublisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Unconfined)),
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            decoderFactory = decoderFactory(pool, rejectedId),
            broker = LoudnessDecodeBroker(),
            governorInputs = ::admittedInputs,
            workerCount = { 1 },
            failureDao = db.loudnessScanFailureDao(),
            volumeProvider = Volumes(listOf(VolumeSnapshot("1111-2222", "v", isRemovable = true, state = "mounted"))),
        )
    }

    private suspend fun awaitUntil(timeoutMs: Long = 8_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            kotlinx.coroutines.delay(20)
        }
        assertTrue("condition not met within ${timeoutMs}ms", predicate())
    }

    private suspend fun runPass(scanner: QueueDomainScanner, songIds: List<Long>, done: suspend () -> Boolean) {
        scanner.forceAnchorForTest(
            QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = 0),
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            awaitUntil(predicate = done)
            kotlinx.coroutines.delay(300)
        } finally {
            controller.stop()
        }
    }

    // TA1: queue order [2, 1] (index 0 is the current track, visited last); asserts song 1 was attempted, ended REJECTED
    //      through the real decoder, has no failure row and no measurement, and song 2 is measured after it.
    @Test
    fun `a pool-rejected track is uncharged and the scanner moves on to the next track`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val pool = BoundedCallPool(poolSize = 1, closeThreads = 1, closeQueueCap = 1)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val holder = thread(isDaemon = true) {
            pool.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); gate.await(); 0 }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val scanner = makeScanner(pool, rejectedId = 1L)

        try {
            runPass(scanner, listOf(2L, 1L)) { db.loudnessMeasurementDao().findBySongId(2L) != null }
        } finally {
            gate.countDown()
            holder.join(10_000)
        }

        assertTrue("song 1 was attempted", (attempts[1L]?.get() ?: 0) >= 1)
        assertEquals(MeasureEndReason.REJECTED, reasons[1L])
        assertNull("rejected is no strike", db.loudnessScanFailureDao().findBySongId(1L))
        assertNull(db.loudnessMeasurementDao().findBySongId(1L))
        assertNotNull("the scanner moved on", db.loudnessMeasurementDao().findBySongId(2L))
    }
}
