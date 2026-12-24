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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Abiding Measure G3 (L11; I-AM-18, I-AM-19's pass-level half, I-AM-24): the real [BackfillPass.run]
 * driven with fake decoders on real threads, cancelled from outside, and ended by its other exits.
 *
 * The decode is a blocking call made on the worker's own thread; the cancel arrives from the test thread, as
 * WorkManager's stop would. A fake decoder that never returns until its own `cancel()` is called is the proof that the
 * bridge reached it: if `cancel()` never arrives the fake waits five seconds, throws, and the assertions below read the
 * missing call, not a hang. Fakes override `cancel()` and `measure()` together (the decoder's own KDoc: overriding
 * `cancel()` alone is never lawful) and end through the REAL accumulation loop, so the end reason the arm reads is the
 * one production sets and not a value the test writes (the idiom of QueueDomainScannerReleasedMeasureTest).
 *
 * Figures are hand-written: ids, row counts, call counts. Nothing is derived from the production expression.
 * Worker counts above one run on the pass's own threads; L12 (the workers on Dispatchers.IO) is NOT proven here, only by the source pin in
 * AbidingMeasureWiringPinsTest: the pass cannot observe its own thread on the JVM.
 *
 * ADAPTATION POINT: the seam's parameter name lives only in production; this file never names it (the pass sets it).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassCancelBridgeTest {

    private lateinit var db: AppDatabase
    private val created: MutableList<ScriptedDecoder> = Collections.synchronizedList(mutableListOf())
    private val clock = AtomicLong(JOB_START)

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

    // ---- doubles ----------------------------------------------------------------------------------------------------

    private class FakeClock {
        @Volatile var ns = 0L
        val reader: () -> Long = { ns }
    }

    /** Zero-frame reads, one fake second apiece, never exhausted; a valve cancels after 3,000 reads so a broken fuse fails an assertion, not the suite. */
    private class StarvingSource(
        private val clock: FakeClock,
        private val onRead: (Int) -> Unit = {},
        override val sampleRateHz: Int = 8_000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 16,
    ) : PcmFloatSource {
        private var reads = 0
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            clock.ns += 1_000_000_000L
            onRead(reads)
            reads++
            return 0
        }
        override fun close() {}
    }

    private class ScriptedDecoder(
        private val script: (ScriptedDecoder, Long) -> LoudnessMeasurementDecoder.Result?,
        val fakeClock: FakeClock = FakeClock(),
    ) : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = fakeClock.reader) {
        val cancelCalls = AtomicInteger(0)
        val cancelSeen = CountDownLatch(1)
        @Volatile var entered = false
        @Volatile var songId = -1L

        override fun cancel() {
            cancelCalls.incrementAndGet()
            super.cancel()
            cancelSeen.countDown()
        }

        override fun measure(
            uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
            requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? {
            songId = uriString.substringAfterLast("/").toLong()
            entered = true
            return script(this, songId)
        }

        /** Ends through the real loop: CANCELLED when [cancel] was called, STALLED when the fake second-per-read clock passes the ceiling. */
        fun endThroughRealLoop(onRead: (Int) -> Unit = {}): Result? = runAccumulationLoop(
            source = StarvingSource(fakeClock, onRead = { onRead(it); if (it >= 3_000) cancel() }),
            displayName = "t",
            durationMs = 200_000L,
            onProgress = {},
            fingerprintTap = null,
            onCancelledQuiesce = {},
        )

        /** Waits until [cancel] is called (the proof the bridge reached this decoder), then ends through the real loop: null, CANCELLED. */
        fun waitForCancelThenEnd(): Result? {
            check(cancelSeen.await(5, TimeUnit.SECONDS)) { "cancel() never reached the decoder of song $songId" }
            return endThroughRealLoop()
        }
    }

    private class RecordingMarkers : ScanAttemptMarkers {
        val live: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        val marks = AtomicInteger(0)
        @Volatile var onMark: suspend (Long) -> Unit = {}
        override suspend fun mark(songId: Long) { live += songId; marks.incrementAndGet(); onMark(songId) }
        @Volatile var onClear: () -> Unit = {}
        override suspend fun clear(songId: Long) { live -= songId; onClear() }
        override fun snapshot(): Map<Long, Long> = live.associateWith { 0L }
        override fun clearIfWrittenAt(songId: Long, writeMs: Long) = Unit
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private suspend fun seed(count: Int) = db.songDao().upsert((1L..count).map { song(it) })

    private fun admitted() = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    private fun hot() = admitted().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE)

    private fun factory(script: (ScriptedDecoder, Long) -> LoudnessMeasurementDecoder.Result?): () -> LoudnessMeasurementDecoder = {
        ScriptedDecoder(script).also { created += it }
    }

    private fun measured() = LoudnessMeasurementDecoder.Result(integratedLufs = -18.0, truePeakDbtp = -1.0)

    private class PassHandles {
        val ends = AtomicBoolean(false)
        @Volatile var endList: List<BackfillWorkerEnd> = emptyList()
        @Volatile var work = -1
        @Volatile var processed = -1
        val completedNormally = AtomicBoolean(false)
        val sawCancellation = AtomicBoolean(false)
    }

    /** Starts the real pass on its own job (caller on [Dispatchers.Default]) and returns the job and what it reported. */
    private fun startPass(
        scope: CoroutineScope,
        handles: PassHandles,
        workers: Int,
        broker: LoudnessDecodeBroker,
        markers: ScanAttemptMarkers,
        decoderFactory: () -> LoudnessMeasurementDecoder,
        governor: () -> ScanGovernor.ScanGovernorInputs = { admitted() },
        boundMs: Long = BOUND,
    ): Job = scope.launch {
        try {
            BackfillPass.run(
                songDao = db.songDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                failureDao = db.loudnessScanFailureDao(),
                broker = broker,
                decoderFactory = decoderFactory,
                governorInputs = governor,
                workerCount = workers,
                attemptMarkers = markers,
                nowMs = { clock.get() },
                jobStartMs = JOB_START,
                boundMs = boundMs,
                onPassProgress = { handles.work = it },
                onPassEnds = { handles.endList = it; handles.ends.set(true) },
                onPassComplete = { _, processed -> handles.processed = processed },
            )
            handles.completedNormally.set(true)
        } catch (e: CancellationException) {
            handles.sawCancellation.set(true)
            throw e
        }
    }

    private fun joinWithin(job: Job) = runBlocking { withTimeout(15_000) { job.join() } }

    private fun awaitEntered(latch: CountDownLatch, what: String) =
        assertTrue("timed out waiting for $what", latch.await(10, TimeUnit.SECONDS))

    private fun committedRows(): Int = runBlocking { db.loudnessMeasurementDao().count() }

    private fun failureRowOf(id: Long) = runBlocking { db.loudnessScanFailureDao().findBySongId(id) }

    private fun assertEverythingReleased(broker: LoudnessDecodeBroker, markers: RecordingMarkers, ids: List<Long>) {
        assertTrue("every attempt marker is cleared: ${markers.live}", markers.live.isEmpty())
        for (id in ids) {
            assertTrue("claim of song $id is released (a fresh claim succeeds)", broker.tryClaimForScan(id))
            broker.releaseScanClaim(id)
        }
    }

    private fun assertNoChargeAnywhere(ids: List<Long>) {
        for (id in ids) assertNull("song $id is not charged", failureRowOf(id))
    }

    // ---- I-AM-18: cancellation reaches every in-flight decoder -----------------------------------------------------

    /**
     * Shared body of the one / two / several worker cases: [workers] workers each hold a decode that returns only once its own
     * decoder's cancel() is called; the pass's job is cancelled from the test thread once all are inside measure.
     */
    private fun cancelWhileBlocked(workers: Int, seeded: Int) {
        runBlocking { seed(seeded) }
        val entered = CountDownLatch(workers)
        val broker = LoudnessDecodeBroker()
        val markers = RecordingMarkers()
        val handles = PassHandles()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val job = startPass(
            scope, handles, workers, broker, markers,
            factory { d, _ -> entered.countDown(); d.waitForCancelThenEnd() },
        )
        awaitEntered(entered, "all $workers workers to be inside measure")
        val inFlight = created.filter { it.entered }
        assertEquals("one decoder in flight per worker", workers, inFlight.size)
        assertTrue("a claim is held while in decode", inFlight.all { !broker.tryClaimForScan(it.songId) })

        job.cancel()
        joinWithin(job)

        assertTrue("run ended in the caller's cancellation", handles.sawCancellation.get())
        assertFalse("run did not complete", handles.completedNormally.get())
        for (d in inFlight) assertTrue("cancel() reached the decoder of song ${d.songId}", d.cancelCalls.get() >= 1)
        assertEquals("nothing committed", 0, committedRows())
        assertNoChargeAnywhere((1L..seeded.toLong()).toList())
        assertEverythingReleased(broker, markers, inFlight.map { it.songId })
    }

    // TA1: the real pass, one worker, three candidates; the first decode blocks until its own cancel() is called; the pass's job
    //      is cancelled from the test thread while it is blocked; asserts cancel() was called on that decoder, run ended in a
    //      cancellation (not a normal return), no measurement row exists, no failure row exists for any song, the broker's claim
    //      was held during the decode and is free afterwards, and the persisted attempt marker is cleared.
    // TA2: when Android stops the library measurement mid-track (or a newer pass replaces it), the track stops being decoded
    //      at once instead of burning the battery to its end, the library is not told the file is unreadable, and the next
    //      pass is free to take that track again.
    // TA3: L11; I-AM-18 (one worker); Released Measure I13/I15 (claim and marker released); gate one's cancellation-safety
    //      proof (BackfillPassCancellationSafetyTest) now strengthened from "at the next suspension" to "at the next slice".
    @Test
    fun `one worker cancelled mid-decode cancels its decoder, commits nothing, charges nothing and frees claim and marker`() =
        cancelWhileBlocked(workers = 1, seeded = 3)

    // TA1: as above with two workers, each in a decode; asserts cancel() reached BOTH decoders, nothing committed or charged,
    //      both claims and both markers released.
    // TA2: when a stop lands while two tracks are being measured, neither keeps running.
    // TA3: L11; I-AM-18 ("every decoder it has in flight").
    @Test
    fun `two workers cancelled mid-decode cancel both decoders`() = cancelWhileBlocked(workers = 2, seeded = 5)

    // TA1: as above with four workers (High-Speed's width on a wide device); asserts cancel() reached all four decoders.
    // TA2: a full-width pass stops every track at once, so a successor request is not starved of cores.
    // TA3: L11; I-AM-18. (L12, the IO dispatcher, is proven by the source pin only.)
    @Test
    fun `four workers cancelled mid-decode cancel all four decoders`() = cancelWhileBlocked(workers = 4, seeded = 9)

    // TA1: one worker, three candidates; song 1 measures and commits, song 2 blocks until its cancel() is called, song 3 is
    //      never reached; the job is cancelled; asserts song 1's row survives, song 2 has no row and no failure row, song 3 has
    //      no decoder (never reached), and the claim and marker of song 2 are released.
    // TA2: a stop never costs the tracks already measured, and never half-records the one in progress.
    // TA3: L11; I-AM-18 (no commit for the cancelled decode); Released Measure I13/I15.
    @Test
    fun `a cancelled pass keeps what it had committed and records nothing for the track in decode`() {
        runBlocking { seed(3) }
        val entered = CountDownLatch(1)
        val broker = LoudnessDecodeBroker()
        val markers = RecordingMarkers()
        val handles = PassHandles()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val job = startPass(
            scope, handles, 1, broker, markers,
            factory { d, id -> if (id == 1L) measured() else { entered.countDown(); d.waitForCancelThenEnd() } },
        )
        awaitEntered(entered, "song 2 to be inside measure")
        job.cancel()
        joinWithin(job)

        assertNotNull("song 1's row survives", runBlocking { db.loudnessMeasurementDao().findBySongId(1L) })
        assertNull(runBlocking { db.loudnessMeasurementDao().findBySongId(2L) })
        assertEquals(1, committedRows())
        assertNoChargeAnywhere(listOf(1L, 2L, 3L))
        assertEquals("song 3 never had a decoder", 2, created.size)
        assertTrue(created.single { it.songId == 2L }.cancelCalls.get() >= 1)
        assertEverythingReleased(broker, markers, listOf(1L, 2L, 3L))
    }

    // TA1: one worker; the attempt marker's mark() cancels the pass's job (the cancel lands after the claim and the marker, before
    //      the decode is called); asserts measure() was never entered, nothing committed, no failure row, claim and marker released.
    // TA2: a stop that lands between choosing a track and starting it starts no decode and leaves no trace on the track.
    // TA3: L11 ("a caller already cancelled starts no decode"); I-AM-18; Released Measure I15.
    @Test
    fun `cancelled before the decode starts, measure is never entered and nothing is left behind`() {
        runBlocking { seed(3) }
        val broker = LoudnessDecodeBroker()
        val markers = RecordingMarkers()
        val handles = PassHandles()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        lateinit var job: Job
        markers.onMark = { job.cancel() }
        job = startPass(scope, handles, 1, broker, markers, factory { _, _ -> measured() })
        joinWithin(job)

        assertTrue(handles.sawCancellation.get())
        assertEquals("no measure() call was made", 0, created.count { it.entered })
        assertEquals("nothing committed", 0, committedRows())
        assertNoChargeAnywhere(listOf(1L, 2L, 3L))
        assertEverythingReleased(broker, markers, listOf(1L, 2L, 3L))
    }

    // TA1: one worker; the decoder cancels the pass's job from inside measure() and then returns a SUCCESSFUL result (the cancel
    //      lands the instant before the result is handed back); asserts cancel() was called on that decoder, the successful
    //      result was dropped (no measurement row), no failure row, claim and marker released.
    // TA2: a stop that arrives just as a track finishes does not half-commit it: the track is simply measured again by the
    //      next pass.
    // TA3: L11 ("nothing is committed ... for such a track"); I-AM-18.
    @Test
    fun `cancelled the instant the decode returns a result, the result is dropped`() {
        runBlocking { seed(2) }
        val broker = LoudnessDecodeBroker()
        val markers = RecordingMarkers()
        val handles = PassHandles()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        lateinit var job: Job
        job = startPass(scope, handles, 1, broker, markers, factory { _, _ -> job.cancel(); measured() })
        joinWithin(job)

        assertTrue(handles.sawCancellation.get())
        assertEquals(1, created.count { it.entered })
        assertTrue("cancel() reached the decoder", created.single { it.entered }.cancelCalls.get() >= 1)
        assertEquals("the returned result was not committed", 0, committedRows())
        assertNoChargeAnywhere(listOf(1L, 2L))
        assertEverythingReleased(broker, markers, listOf(1L, 2L))
    }

    // TA1: one worker; the decoder returns a SUCCESSFUL result and measure() has fully returned; the pass's job is then cancelled from
    //      the attempt marker's clear() (which runs right after measure() returns, before the commit-time reads); asserts no
    //      measurement row, no failure row for any song, claim and marker released. This stays green with the bridge removed: it
    //      proves the coroutine's own cancellation check at the next Room call drops the commit, NOT the bridge. It does not assert
    //      cancel() was called (the decode had already ended).
    // TA2: a stop that arrives just after a track finished measuring but before it is saved does not half-save it; the next pass
    //      measures it again.
    // TA3: I-AM-18's "no result of such a decode is committed" for a cancel AFTER the decode returned, held by structured concurrency
    //      and Room's cancellation check (gate one's BackfillPassCancellationSafetyTest territory); not an L11 proof.
    @Test
    fun `a cancel after the decode returned and before the commit is dropped by the coroutine check, not by the bridge`() {
        runBlocking { seed(2) }
        val broker = LoudnessDecodeBroker()
        val markers = RecordingMarkers()
        val handles = PassHandles()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val job = Job(scope.coroutineContext[Job])
        markers.onClear = { job.cancel() }
        val pass = startPass(CoroutineScope(Dispatchers.Default + job), handles, 1, broker, markers, factory { _, _ -> measured() })
        joinWithin(pass)

        assertTrue(handles.sawCancellation.get())
        assertEquals("the decode did return", 1, created.count { it.entered })
        assertEquals("nothing committed", 0, committedRows())
        assertNoChargeAnywhere(listOf(1L, 2L))
        assertEverythingReleased(broker, markers, listOf(1L, 2L))
    }

    // ---- L11's second guard: a CANCELLED end with the coroutine alive is not charged -------------------------------

    // TA1: one worker, two candidates, the pass NOT cancelled; song 1's decoder ends through the real loop with the cancel flag set
    //      (end reason CANCELLED, null result), song 2 measures; asserts song 1 has no failure row and no measurement row, song 2
    //      is committed, the pass completed normally, and the work count is exactly 1 (song 2 only).
    // TA2: a track whose decode was stopped by something other than a stop of the whole pass is never marked unreadable, and
    //      does not keep the retry chain alive on its own.
    // TA3: L11 ("the library arm's charge rule also excludes a decode that ended CANCELLED, as the queue arm's does");
    //      I-AM-18 (no failure charged for a cancelled decode).
    @Test
    fun `a CANCELLED end with the pass still running is not charged and is no pass work`() {
        runBlocking { seed(2) }
        val handles = PassHandles()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val job = startPass(
            scope, handles, 1, LoudnessDecodeBroker(), RecordingMarkers(),
            factory { d, id -> if (id == 1L) { d.cancel(); d.endThroughRealLoop() } else measured() },
        )
        joinWithin(job)

        assertTrue("the pass was not cancelled and completed", handles.completedNormally.get())
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.CANCELLED, created.single { it.songId == 1L }.endReason)
        assertNull("no failure row for the CANCELLED track", failureRowOf(1L))
        assertNull(runBlocking { db.loudnessMeasurementDao().findBySongId(1L) })
        assertNotNull(runBlocking { db.loudnessMeasurementDao().findBySongId(2L) })
        assertEquals("only song 2 is pass work", 1, handles.work)
        assertEquals(1, handles.processed)
    }

    // TA1: one worker, three candidates, the pass not cancelled: song 1 stalls (real loop, STALLED), song 2's source throws
    //      mid-loop (real loop, FAILED), song 3 returns null without setting a reason (a legacy double); asserts each song has
    //      exactly one failure row with failCount 1, none has a measurement row, and the work count is 3.
    // TA2: the new exclusion leaves the old accounting alone: a file that stalls or cannot be decoded is still struck, and
    //      still parked after its strikes, so a bad file is not decoded forever.
    // TA3: L11 ("excludes CANCELLED" and nothing more); gate one's retry ledger (INV-17); Released Measure I4 (FAILED, STALLED
    //      charged once). The REJECTED end and the absent volume are proven unchanged by BackfillPassBoundedCallsTest and
    //      BackfillPassVolumeGuardTest, which this change does not touch.
    @Test
    fun `STALLED, FAILED and a null with no reason are still charged exactly once`() {
        runBlocking { seed(3) }
        val handles = PassHandles()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val job = startPass(
            scope, handles, 1, LoudnessDecodeBroker(), RecordingMarkers(),
            factory { d, id ->
                when (id) {
                    1L -> d.endThroughRealLoop()
                    2L -> d.endThroughRealLoop(onRead = { throw RuntimeException("genuine decode failure") })
                    else -> null
                }
            },
        )
        joinWithin(job)

        assertTrue(handles.completedNormally.get())
        for (id in 1L..3L) {
            val row = failureRowOf(id)
            assertNotNull("song $id charged", row)
            assertEquals("song $id: one strike", 1, row!!.failCount)
            assertNull(runBlocking { db.loudnessMeasurementDao().findBySongId(id) })
        }
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.STALLED, created.single { it.songId == 1L }.endReason)
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.FAILED, created.single { it.songId == 2L }.endReason)
        assertEquals(3, handles.work)
    }

    // ---- I-AM-24: the bound, a halt and exhaustion cancel nothing ----------------------------------------------------

    private fun assertNoDecoderWasCancelled() {
        assertTrue("decoders were made", created.isNotEmpty())
        assertEquals("cancel() was called on no decoder", emptyList<Long>(), created.filter { it.cancelCalls.get() > 0 }.map { it.songId })
    }

    // TA1: one worker, three candidates, every decode returns at once; the list runs out; asserts three rows committed, the end
    //      is Exhausted, and cancel() was called on none of the three decoders.
    // TA2: a pass that simply finishes does not interrupt anything.
    // TA3: I-AM-24 (list exhaustion); L11 ("the bridge fires on coroutine cancellation only"); I-AM-19's counterpart at pass level.
    @Test
    fun `a pass that runs out of tracks cancels no decoder`() {
        runBlocking { seed(3) }
        val handles = PassHandles()
        val job = startPass(CoroutineScope(Dispatchers.Default + Job()), handles, 1, LoudnessDecodeBroker(), RecordingMarkers(), factory { _, _ -> measured() })
        joinWithin(job)

        assertEquals(3, committedRows())
        assertEquals(listOf<BackfillWorkerEnd>(BackfillWorkerEnd.Exhausted), handles.endList)
        assertNoDecoderWasCancelled()
    }

    // TA1: three workers, nine candidates, each worker's first decode blocks on its own gate; once all three are inside measure the
    //      clock is set past the bound (1,000 ms from a job start of 7,000 ms) and the gates open; asserts exactly three rows
    //      committed (the tracks in decode at the bound are finished, not dropped), no fourth decode, all three ends are Bound,
    //      and cancel() was called on no decoder.
    // TA2: when the five minutes run out, every track already being measured is finished and kept, none is interrupted.
    // TA3: I-AM-24 (the bound); L7; I-AM-11 (the bound never cancels a decode).
    @Test
    fun `the bound cancels no decoder and every track in decode at the bound is committed`() {
        runBlocking { seed(9) }
        val entered = CountDownLatch(3)
        val gate = CountDownLatch(1)
        val handles = PassHandles()
        val job = startPass(
            CoroutineScope(Dispatchers.Default + Job()), handles, 3, LoudnessDecodeBroker(), RecordingMarkers(),
            factory { _, _ ->
                entered.countDown()
                check(gate.await(10, TimeUnit.SECONDS)) { "gate never opened" }
                measured()
            },
        )
        awaitEntered(entered, "three workers inside measure")
        clock.set(JOB_START + 10_000L)
        gate.countDown()
        joinWithin(job)

        assertEquals("three tracks, no fourth", 3, created.count { it.entered })
        assertEquals("all three committed", 3, committedRows())
        assertEquals(listOf<BackfillWorkerEnd>(BackfillWorkerEnd.Bound, BackfillWorkerEnd.Bound, BackfillWorkerEnd.Bound), handles.endList)
        assertNoDecoderWasCancelled()
    }

    // TA1: two workers, six candidates, each in a gated decode; the governor is switched to SEVERE heat and the gates open; asserts
    //      both tracks are committed, both ends are Halted(THERMAL_CEILING), and cancel() was called on neither decoder.
    // TA2: when the phone runs hot the pass stops starting tracks but lets the ones under way finish; nothing is thrown away.
    // TA3: I-AM-24 (a halt); INV-20 (a heat halt is never lifted, nor does it interrupt); L11.
    @Test
    fun `a governor halt cancels no decoder and the tracks in decode are committed`() {
        runBlocking { seed(6) }
        val entered = CountDownLatch(2)
        val gate = CountDownLatch(1)
        val heat = AtomicBoolean(false)
        val handles = PassHandles()
        val job = startPass(
            CoroutineScope(Dispatchers.Default + Job()), handles, 2, LoudnessDecodeBroker(), RecordingMarkers(),
            factory { _, _ ->
                entered.countDown()
                check(gate.await(10, TimeUnit.SECONDS)) { "gate never opened" }
                measured()
            },
            governor = { if (heat.get()) hot() else admitted() },
        )
        awaitEntered(entered, "two workers inside measure")
        heat.set(true)
        gate.countDown()
        joinWithin(job)

        assertEquals(2, created.count { it.entered })
        assertEquals(2, committedRows())
        assertEquals(
            listOf<BackfillWorkerEnd>(
                BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.THERMAL_CEILING),
                BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.THERMAL_CEILING),
            ),
            handles.endList,
        )
        assertNoDecoderWasCancelled()
    }

    private companion object {
        const val BOUND = 1_000L
        const val JOB_START = 7_000L
    }
}
