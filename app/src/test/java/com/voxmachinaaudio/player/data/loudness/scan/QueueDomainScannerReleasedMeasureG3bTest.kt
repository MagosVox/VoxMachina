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
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Released Measure G3b, parts 3 and 4 (invariants I16, I19) — the queue arm: the cache-first reads carry
 * their own guard (a throw skips the track uncharged and the scanner measures on; CancellationException still
 * cancels), and the re-anchor debounce runs on the injected monotonic clock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueDomainScannerReleasedMeasureG3bTest {

    private lateinit var db: AppDatabase
    private val scanJobs = kotlinx.coroutines.Job()
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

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
        cancelAndJoinScanJobs(scanJobs)
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun admittedInputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = false, batteryLevelPercent = 80, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    /** Governor halts (battery under the floor), so workers idle and never touch the store: used by the clock tests. */
    private fun haltedInputs() = admittedInputs().copy(batteryLevelPercent = 5)

    private fun decoderFactory(): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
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
                attempts.getOrPut(uriString.substringAfterLast("/").toLong()) { AtomicInteger(0) }.incrementAndGet()
                return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
            }
        }
    }

    /** First [LoudnessMeasurementDao.findBySongId] call throws [firstFault]; every later call is the real read. */
    private class FirstReadFaults(real: LoudnessMeasurementDao, private val firstFault: Throwable) : LoudnessMeasurementDao by real {
        private val delegate = real
        val calls = AtomicInteger(0)
        @Volatile var faultedSongId: Long? = null
        override suspend fun findBySongId(songId: Long): LoudnessMeasurementEntity? {
            if (calls.incrementAndGet() == 1) {
                faultedSongId = songId
                throw firstFault
            }
            return delegate.findBySongId(songId)
        }
    }

    private fun scanner(
        loudnessDao: LoudnessMeasurementDao = db.loudnessMeasurementDao(),
        inputs: () -> ScanGovernor.ScanGovernorInputs = ::admittedInputs,
        publisher: QueueOrderPublisher = QueueOrderPublisher(
            MutableStateFlow(PlaybackDiagnostics(queue = null)), CoroutineScope(Dispatchers.Unconfined),
        ),
        elapsedRealtime: () -> Long = { 0L },
    ) = QueueDomainScanner(
        queueOrderPublisher = publisher,
        songDao = db.songDao(),
        loudnessDao = loudnessDao,
        decoderFactory = decoderFactory(),
        broker = LoudnessDecodeBroker(),
        governorInputs = inputs,
        workerCount = { 1 },
        failureDao = db.loudnessScanFailureDao(),
        elapsedRealtime = elapsedRealtime,
    )

    private suspend fun awaitUntil(timeoutMs: Long = 8_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            kotlinx.coroutines.delay(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", predicate())
    }

    private fun anchored(s: QueueDomainScanner, ids: List<Long>) =
        s.forceAnchorForTest(QueueOrderSnapshot(playOrderSongIds = ids, generation = 1L, currentDisplayIndex = 0))

    // TA1: three queued songs, one worker; the FIRST cache-first read throws IllegalStateException (a store fault).
    //      Asserts the faulted track holds no measurement and no ledger row (uncharged), and that the other two
    //      tracks ARE measured by that same worker (the scanner job continued).
    // TA2: a flaky store read costs one track one pass, not the whole background scan and not a strike.
    // TA3: I16 and campaign W8 — "a throw skips the track uncharged, the scanner job continues".
    @Test
    fun `a cache-first read that throws skips that track uncharged and the scanner measures the next`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val faulting = FirstReadFaults(db.loudnessMeasurementDao(), IllegalStateException("store fault"))
        val s = scanner(loudnessDao = faulting)
        anchored(s, listOf(1L, 2L, 3L))
        val controller = s.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            awaitUntil { db.loudnessMeasurementDao().count() >= 2 }
            val skipped = faulting.faultedSongId!!
            assertNull("the skipped track holds no measurement", db.loudnessMeasurementDao().findBySongId(skipped))
            assertNull("a store fault is never charged", db.loudnessScanFailureDao().findBySongId(skipped))
            assertEquals("the skipped track was never decoded", 0, attempts[skipped]?.get() ?: 0)
            for (other in listOf(1L, 2L, 3L) - skipped) {
                assertNotNull("track $other measured after the fault", db.loudnessMeasurementDao().findBySongId(other))
            }
        } finally {
            controller.stop()
        }
    }

    // TA1: same shape, but the first read throws CancellationException. Asserts the faulted track is uncharged and
    //      undecoded and that the worker did NOT go on to measure another track (cancellation propagates, so the
    //      single worker coroutine ends). The negative half waits one bounded 400 ms grace window.
    // TA3: I16 — CancellationException still cancels; the per-track guard does not swallow it.
    @Test
    fun `a cache-first read that throws CancellationException cancels the worker and charges nothing`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val faulting = FirstReadFaults(db.loudnessMeasurementDao(), CancellationException("cooperative cancellation"))
        val s = scanner(loudnessDao = faulting)
        anchored(s, listOf(1L, 2L, 3L))
        val controller = s.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            awaitUntil { faulting.calls.get() >= 1 }
            kotlinx.coroutines.delay(400)
            assertEquals("the cancelled worker made no further store read", 1, faulting.calls.get())
            assertEquals("no track was measured", 0, db.loudnessMeasurementDao().count())
            assertEquals("nothing was charged", 0, db.loudnessScanFailureDao().countParked())
            assertNull(db.loudnessScanFailureDao().findBySongId(faulting.faultedSongId!!))
            assertTrue("no decode attempted", attempts.isEmpty())
        } finally {
            controller.stop()
        }
    }

    // ---- I19: the re-anchor debounce follows the injected monotonic clock ----

    private fun queueSnapshot(ids: List<Long>): QueueSnapshot {
        val entries = ids.mapIndexed { i, id ->
            QueueDisplayEntry(i, i, id, OneFilePlaybackRequest(id = id, uriString = "content://stub/$id", displayName = "T$id"))
        }
        return QueueSnapshot(
            currentIndex = 0, queueSize = ids.size, currentTrack = entries.first().request, nextTrack = null,
            previousTrack = null, repeatMode = RepeatMode.OFF, shuffleMode = ShuffleMode.OFF,
            transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT, prewarmState = "Idle", transitionFeasibility = null,
            lastCommitPath = null, currentGeneration = 1L, displayOrder = entries, currentDisplayIndex = 0,
        )
    }

    // TA1: the injected clock starts at 5,000,000 (no relation to any wall epoch) and is read by the observer on every
    //      poll (counted). Held at that value across three observed polls, the stable queue does NOT commit; stepping
    //      the injected clock forward by SKIP_BURST_DEBOUNCE_MS commits it at the next poll, after a few ms of real
    //      time (the real debounce is 2.5 s, so only the injected clock can have moved the decision). A further
    //      injected-clock step BACKWARD is read as no new stability (no second commit). The queue is the only input.
    // TA2: skipping through the queue re-anchors after a stable, monotonic-measured interval; a wall-clock jump
    //      cannot fire or starve the re-anchor.
    // TA3: I19 (W9). A real wall-clock jump is unreachable on the JVM (System.currentTimeMillis cannot be shifted);
    //      the source pin below shows the observer no longer reads it.
    @Test
    fun `the re-anchor debounce commits on the injected clock and not on elapsed real time`() = kotlinx.coroutines.runBlocking {
        var now = 5_000_000L
        val reads = AtomicInteger(0)
        val clock: () -> Long = { reads.incrementAndGet(); now }
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = queueSnapshot(listOf(1L, 2L, 3L))))
        val publisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Default))
        val s = scanner(inputs = ::haltedInputs, publisher = publisher, elapsedRealtime = clock)
        awaitUntil { publisher.queueOrder.value.playOrderSongIds.isNotEmpty() }
        val controller = s.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            awaitUntil { reads.get() >= 3 }
            assertTrue("the injected clock is the observer's time source", reads.get() >= 3)
            assertEquals("stable but the injected clock has not moved: no commit", 0, s.currentWorkList().size)

            now += QueueDomainScanner.SKIP_BURST_DEBOUNCE_MS
            awaitUntil(timeoutMs = 3_000L) { s.currentWorkList().isNotEmpty() }
            assertEquals("committed after the injected clock stepped one debounce window", 3, s.currentWorkList().size)
        } finally {
            controller.stop()
        }
    }

    // TA1: a backward step of the injected clock (the shape a wall-clock rollback would have, applied to the observer's
    //      own time source) never commits a not-yet-stable queue and never throws: the observer survives and the
    //      later forward step still commits.
    // TA3: I19 — backward time cannot make an unstable queue commit.
    @Test
    fun `a backward clock step does not commit and the observer survives it`() = kotlinx.coroutines.runBlocking {
        var now = 9_000_000L
        val reads = AtomicInteger(0)
        val clock: () -> Long = { reads.incrementAndGet(); now }
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = queueSnapshot(listOf(1L, 2L))))
        val publisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Default))
        val s = scanner(inputs = ::haltedInputs, publisher = publisher, elapsedRealtime = clock)
        awaitUntil { publisher.queueOrder.value.playOrderSongIds.isNotEmpty() }
        val controller = s.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            awaitUntil { reads.get() >= 2 }
            now -= 8_000_000L
            val before = reads.get()
            awaitUntil { reads.get() >= before + 2 }
            assertEquals("a backward step alone commits nothing", 0, s.currentWorkList().size)
            assertTrue("the observer is still polling", controller.isRunning)

            now += 8_000_000L + QueueDomainScanner.SKIP_BURST_DEBOUNCE_MS
            awaitUntil(timeoutMs = 3_000L) { s.currentWorkList().isNotEmpty() }
            assertEquals(2, s.currentWorkList().size)
        } finally {
            controller.stop()
        }
    }

    // TA1: source pin (comments stripped) on QueueDomainScanner.kt: observeReanchor feeds the debouncer from the
    //      injected `elapsedRealtime()`, and neither observeReanchor nor the AndroidScanGovernorInputs dwell reads
    //      System.currentTimeMillis.
    // TA3: I19 — the wall clock is not a time source for either decision.
    @Test
    fun `source pin - the re-anchor debounce and thermal dwell read no wall clock`() {
        val scanner = readCode("src/main/java/com/voxmachinaaudio/player/data/loudness/scan/QueueDomainScanner.kt")
        val observer = scanner.substring(scanner.indexOf("private suspend fun observeReanchor()"))
            .substringBefore("internal inner class WorkListCursor")
        assertTrue(observer.contains("debouncer.observe(snapshot, elapsedRealtime())"))
        assertFalse(observer.contains("currentTimeMillis"))
        val inputs = readCode("src/main/java/com/voxmachinaaudio/player/data/loudness/scan/AndroidScanGovernorInputs.kt")
        assertFalse("the dwell reads no wall clock", inputs.contains("currentTimeMillis"))
    }

    private fun readCode(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return f.readText().lineSequence()
                    .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }
                    .joinToString("\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
