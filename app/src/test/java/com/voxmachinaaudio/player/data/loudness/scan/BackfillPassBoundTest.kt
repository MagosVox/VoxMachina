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
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Abiding Measure G2 (L7 to L10; I-AM-10 to I-AM-16): the time bound the real [BackfillPass.run] puts on a
 * pass, and the decisions [BackfillWorker.doWork] composes from how the pass ended.
 *
 * `doWork` is a CoroutineWorker the suite cannot construct (house precedent: BackfillPassHaltReportTest), so [runPass]
 * composes exactly what doWork composes: `onPassEnds`, `onPassProgress` and `onPassComplete` recorded into locals, then
 * `retryableHalt` and `endedOnBound` derived from the captured ends, then the retry decision, then (only if no retry)
 * [BackfillReChainDecision.shouldReChainAfterPass] and, inside the re-chain branch alone, the gap from
 * [BackfillReChainDecision.reChainDelaySeconds] (bound end, progress, and no halted worker). The governor is the real [ScanGovernor.decide] over
 * scripted inputs. The clock is injected (`nowMs`, `jobStartMs`, `boundMs` are always passed explicitly, never left to
 * their defaults: under the JVM `SystemClock.elapsedRealtime()` reads 0) and is a counter advanced inside the decoder
 * double, as BackfillPassReChainProgressTest advances its own. Every case that needs an exact decode count runs ONE
 * worker, so no sibling can legally pass its check before the clock crosses.
 *
 * Figures are hand-written: a bound of 1,000 ms, a step of 500 ms, a job start of 7,000 ms (so a bound measured from
 * zero rather than from the job's start fails at once), a gap of 60 s after a halt and none after a bound end.
 *
 * ADAPTATION POINT: [runPass] is the only place that reads the onPassEnds / onPassComplete shapes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassBoundTest {

    private lateinit var db: AppDatabase

    /** Ids in the order their decode began, and the clock reading each began under. */
    private val decodedIds: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    private val entryClocks: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    private val clock = AtomicLong(JOB_START)

    /** What doWork reads after a pass, and what it composes from it. */
    private data class Outcome(
        val haltReports: List<Boolean>,
        val boundEnds: List<Boolean>,
        /** The worker ends the pass handed over, one list per onPassEnds call. */
        val endCalls: List<List<BackfillWorkerEnd>>,
        val events: List<String>,
        val workRemaining: Boolean,
        val processed: Int,
        val madeProgress: Boolean,
        val retries: Boolean,
        val reChains: Boolean,
        /** The gap doWork would pass to scheduleContinuation; null when doWork does not re-chain. */
        val gapSeconds: Long?,
    )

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

    private fun song(id: Long, mime: String = "audio/flac") = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = mime, fileSize = 40_000_000L,
    )

    private suspend fun seed(count: Int) = db.songDao().upsert((1L..count).map { song(it) })

    /** Charging, healthy battery, no session, no examination: the admitted baseline each case bends one input of. */
    private fun admitted() = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    private fun hot() = admitted().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE)
    private fun offCharger() = admitted().copy(isCharging = false)

    /** A decoder double that records each decode's start, runs [onDecode] (which may advance the clock or block), commits. */
    private fun decoderFactory(onDecode: (Long) -> Unit = {}): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
            override fun measure(
                uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
                requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val id = uriString.substringAfterLast("/").toLong()
                entryClocks += clock.get()
                decodedIds += id
                onDecode(id)
                return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
            }
        }
    }

    /** One Backfill pass composed as doWork composes it. */
    private suspend fun runPass(
        workers: Int = 1,
        boundMs: Long = BOUND,
        jobStartMs: Long = JOB_START,
        acquisitionEnabled: Boolean = true,
        onDecode: (Long) -> Unit = {},
        isStopped: Boolean = false,
        governor: () -> ScanGovernor.ScanGovernorInputs = { admitted() },
    ): Outcome {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val endCalls = mutableListOf<List<BackfillWorkerEnd>>()
        var workerEnds: List<BackfillWorkerEnd> = emptyList()
        var workRemaining = false
        var madeProgress = false
        var processedOut = 0
        var passWorked = 0
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = decoderFactory(onDecode),
            governorInputs = governor,
            acquisitionEnabled = acquisitionEnabled,
            workerCount = workers,
            nowMs = { clock.get() },
            jobStartMs = jobStartMs,
            boundMs = boundMs,
            onPassEnds = { ends ->
                events += "ends"
                endCalls += ends
                workerEnds = ends
            },
            onPassProgress = { worked -> passWorked = worked },
            onPassComplete = { remaining, processed ->
                events += "complete"
                workRemaining = remaining
                processedOut = processed
                madeProgress = BackfillReChainDecision.madeProgress(processed, passWorked)
            },
        )
        // Every path: the ends are handed over once, before completion (the contract doWork's composition relies on).
        assertEquals("callbacks: ends, then complete, once each", listOf("ends", "complete"), events.toList())
        // doWork derives these two as vals after run returns, immediately before its decisions.
        val retryableHalt = BackfillRetryDecision.isRetryableHalt(workerEnds)
        val endedOnBound = BackfillReChainDecision.endedOnBound(workerEnds, workRemaining)
        val anyHalted = workerEnds.any { it is BackfillWorkerEnd.Halted }
        val retries = BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, madeProgress)
        val reChains = !retries && BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)
        return Outcome(
            haltReports = endCalls.map { BackfillRetryDecision.isRetryableHalt(it) },
            boundEnds = endCalls.map { BackfillReChainDecision.endedOnBound(it, workRemaining) },
            endCalls = endCalls,
            events = events.toList(),
            workRemaining = workRemaining,
            processed = processedOut,
            madeProgress = madeProgress,
            retries = retries,
            reChains = reChains,
            gapSeconds = if (reChains) BackfillReChainDecision.reChainDelaySeconds(endedOnBound, madeProgress, anyHalted) else null,
        )
    }

    private suspend fun committedRows(): Int = db.loudnessMeasurementDao().count()

    /** Runs [block] on a dedicated pool with thread headroom (BackfillPassWorkerCountWiringTest explains why not Dispatchers.Default). */
    private fun <T> onPool(block: suspend CoroutineScope.() -> T): T {
        val dispatcher = Executors.newFixedThreadPool(8).asCoroutineDispatcher()
        try {
            return runBlocking(dispatcher) { block() }
        } finally {
            dispatcher.close()
        }
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            assertTrue("timed out waiting for $what", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    // TA1: five candidates, one worker, a 1,000 ms bound measured from a job start of 7,000 ms, a clock that advances 500 ms
    //      inside each decode; asserts exactly two decodes (the second ends exactly at the bound, so the check is at-or-past),
    //      each begun before the bound, two rows committed, work remaining, progress, a bound end once, and the
    //      composed decision: no retry, a re-chain, with no gap.
    // TA2: a pass that has run its five minutes stops starting new tracks and hands the rest to a fresh request at once, so the
    //      system never logs a ten-minute job and the library keeps measuring.
    // TA3: L7, L8; I-AM-10, I-AM-12, I-AM-13, I-AM-15 (a zero gap only after a bound end that made progress); I-AM-16 (the bound
    //      is measured on the injected clock, from the job's own start stamp, not from zero).
    @Test
    fun `workers stop claiming once the bound has passed and the pass re-chains with no gap`() = runBlocking {
        seed(5)
        val outcome = runPass(onDecode = { clock.addAndGet(500L) })

        assertEquals("exactly the tracks begun before the bound were measured", 2, decodedIds.size)
        assertTrue("every decode began before the bound", entryClocks.all { it < JOB_START + BOUND })
        assertEquals("their rows are committed", 2, committedRows())
        assertEquals(2, outcome.processed)
        assertTrue("work remains", outcome.workRemaining)
        assertTrue("progress made", outcome.madeProgress)
        assertEquals("one bound-end report, true", listOf(true), outcome.boundEnds)
        assertEquals("not a halt", listOf(false), outcome.haltReports)
        assertFalse("a bound end never retries", outcome.retries)
        assertTrue("it re-chains", outcome.reChains)
        assertEquals("with no gap", 0L, outcome.gapSeconds)
    }

    // TA1: three candidates, one worker; the first decode itself carries the clock far past the bound before it returns;
    //      asserts that track is finished and COMMITTED (its row exists, processed 1), no second track begins, and the pass
    //      reports a bound end.
    // TA2: a track that is half-measured when the five minutes run out is not thrown away: its level lands in the library
    //      and the listener does not pay for it twice.
    // TA3: L7 ("lets the tracks in decode finish"); I-AM-11 (the bound never cancels a decode).
    @Test
    fun `a track in decode when the bound falls is finished and committed`() = runBlocking {
        seed(3)
        val outcome = runPass(onDecode = { clock.set(JOB_START + 10_000L) })

        assertEquals("one decode began", 1, decodedIds.size)
        assertNotNull("its measurement row exists", db.loudnessMeasurementDao().findBySongId(decodedIds.single()))
        assertEquals(1, committedRows())
        assertEquals(1, outcome.processed)
        assertEquals(listOf(true), outcome.boundEnds)
        assertTrue(outcome.workRemaining)
        assertTrue("the in-decode track was progress", outcome.reChains)
        assertEquals(0L, outcome.gapSeconds)
    }

    // TA1: two candidates, one worker, the bound already passed at the first check AND the governor reads SEVERE; asserts
    //      the ends retryable, not a bound end, no decode, and the composed decision is retry, not re-chain.
    // TA2: a hot phone that also happens to be past its five minutes is still retried by itself once cool, instead of
    //      the heat stop being mistaken for a clean bound end and dropped.
    // TA3: I-AM-14 (a halted worker reports the halt whatever the clock reads); I-AM-13; gate one's I-AM-1 intact.
    @Test
    fun `the governor is checked before the bound - heat with the bound passed and no progress retries`() = runBlocking {
        seed(2)
        clock.set(JOB_START + 10_000L)
        val outcome = runPass { hot() }

        assertEquals("the halt is reported", listOf(true), outcome.haltReports)
        assertEquals("not a bound end", listOf(false), outcome.boundEnds)
        assertEquals("no decode", 0, decodedIds.size)
        assertTrue(outcome.workRemaining)
        assertFalse(outcome.madeProgress)
        assertTrue("composed decision: retry", outcome.retries)
        assertFalse("composed decision: no re-chain", outcome.reChains)
        assertNull("no gap is computed", outcome.gapSeconds)
    }

    // TA1: two candidates, one worker; the first decode carries the clock past the bound; the governor reads NONE until that
    //      decode and SEVERE after; asserts the ends retryable, not a bound end, one commit, and the composed decision is
    //      re-chain with a gap of 60 seconds (not retry, not zero).
    // TA2: a phone that measured for five minutes and then ran hot waits its minute before the next pass, rather than
    //      resuming at once into the heat.
    // TA3: I-AM-14; I-AM-15 (the gap is zero only for a bound end); L8 ("any worker ended on a governor halt keeps the
    //      existing 60-second gap").
    @Test
    fun `heat after progress with the bound also passed re-chains after sixty seconds`() = runBlocking {
        seed(2)
        val outcome = runPass(onDecode = { clock.set(JOB_START + 10_000L) }) {
            if (decodedIds.isEmpty()) admitted() else hot()
        }

        assertEquals(1, decodedIds.size)
        assertEquals(listOf(true), outcome.haltReports)
        assertEquals("the halt wins, so this is not a bound end", listOf(false), outcome.boundEnds)
        assertTrue(outcome.madeProgress)
        assertFalse("progress made: not a retry", outcome.retries)
        assertTrue(outcome.reChains)
        assertEquals("the gap after a halt", 60L, outcome.gapSeconds)
    }

    // TA1: two candidates, one worker, the bound already passed and the phone off the charger (a power halt) at the first check;
    //      asserts the ends not retryable, not a bound end, no decode, no retry, no re-chain.
    // TA2: a phone pulled off the charger is not woken by a retry or a successor request, bound or no bound; the charger's own
    //      constraint brings measurement back.
    // TA3: I-AM-14; I-AM-13 (a power halt is never retried); gate one's I-AM-2.
    @Test
    fun `a power halt with the bound passed is not retryable and not a bound end`() = runBlocking {
        seed(2)
        clock.set(JOB_START + 10_000L)
        val outcome = runPass { offCharger() }

        assertEquals(listOf(false), outcome.haltReports)
        assertEquals(listOf(false), outcome.boundEnds)
        assertEquals(0, decodedIds.size)
        assertTrue(outcome.workRemaining)
        assertFalse("no retry", outcome.retries)
        assertFalse("no re-chain", outcome.reChains)
    }

    // TA1: as the heat-after-progress case but the governor reads NOT_CHARGING after the first decode; asserts one commit,
    //      not a bound end, and the composed decision is re-chain with a gap of 60 seconds.
    // TA2: a phone unplugged just as its five minutes end does not start a zero-gap successor into the unplugged state.
    // TA3: I-AM-14; I-AM-15; L8.
    @Test
    fun `a power halt after progress with the bound also passed re-chains after sixty seconds`() = runBlocking {
        seed(2)
        val outcome = runPass(onDecode = { clock.set(JOB_START + 10_000L) }) {
            if (decodedIds.isEmpty()) admitted() else offCharger()
        }

        assertEquals(1, decodedIds.size)
        assertEquals(listOf(false), outcome.haltReports)
        assertEquals(listOf(false), outcome.boundEnds)
        assertFalse(outcome.retries)
        assertTrue(outcome.reChains)
        assertEquals(60L, outcome.gapSeconds)
    }

    // TA1: the job's start stamp is a million milliseconds before the clock (the preamble and list assembly used up the
    //      bound before any claim), for one, two and three workers; asserts nothing is decoded, a bound end, work remains, no
    //      progress, and the composed decision is no retry and a re-chain after sixty seconds (not zero).
    // TA2: a phone whose pass slept through its whole five minutes before measuring anything (screen off, on battery) is not
    //      left with a dead chain: a successor starts a minute later, and it cannot loop faster than that, since a bound end
    //      needs five minutes to have passed.
    // TA3: L8 as amended ("after the existing 60 seconds if it made none"); I-AM-12 as amended; I-AM-15 as amended; L10
    //      (the struck bullet); section 5 ("the preamble and the work-list assembly are inside the bound").
    @Test
    fun `a bound passed before any claim decodes nothing and leaves a successor after sixty seconds`() = runBlocking {
        seed(4)
        for (workers in 1..3) {
            val outcome = runPass(workers = workers, jobStartMs = -1_000_000L)
            assertEquals("workers=$workers: nothing decoded", 0, decodedIds.size)
            assertEquals("workers=$workers: one bound-end report, true", listOf(true), outcome.boundEnds)
            assertTrue("workers=$workers: work remains", outcome.workRemaining)
            assertFalse("workers=$workers: no progress", outcome.madeProgress)
            assertFalse("workers=$workers: no retry", outcome.retries)
            assertTrue("workers=$workers: a successor", outcome.reChains)
            assertEquals("workers=$workers: after the sixty-second gap", 60L, outcome.gapSeconds)
        }
    }

    // TA1: the two bound-end cases (a bound end with progress and work remaining; a bound passed before any claim) with
    //      isStopped = true; asserts neither re-chains and neither computes a gap.
    // TA2: a request that WorkManager or the listener has already replaced or cancelled is not overwritten by a successor, even
    //      when it ran its five minutes: disabling measurement or a newer request wins.
    // TA3: I-AM-12 as amended ("not stopped"); I-AM-5 (isStopped still wins).
    @Test
    fun `a stopped pass never re-chains, whether or not it ended on the bound`() = runBlocking {
        seed(5)
        val withProgress = runPass(isStopped = true, onDecode = { clock.addAndGet(500L) })
        assertEquals("two tracks measured", 2, decodedIds.size)
        assertEquals(listOf(true), withProgress.boundEnds)
        assertTrue(withProgress.workRemaining)
        assertFalse("stopped: no re-chain with progress", withProgress.reChains)
        assertNull(withProgress.gapSeconds)

        val asleep = runPass(isStopped = true, jobStartMs = -1_000_000L)
        assertEquals(listOf(true), asleep.boundEnds)
        assertFalse("stopped: no re-chain without progress", asleep.reChains)
        assertNull(asleep.gapSeconds)
    }

    // TA1: three candidates, one worker, a clock that advances only 10 ms per decode against a 1,000 ms bound; asserts all three
    //      measured, no work remaining, not a bound end, no re-chain.
    // TA2: a pass that finishes the library inside its five minutes ends as a finished pass, not as a bound end that asks to
    //      run again.
    // TA3: I-AM-12 (the zero gap needs work remaining); the bound-end definition (some worker ended on the bound).
    @Test
    fun `a pass that exhausts its list inside the bound is not a bound end`() = runBlocking {
        seed(3)
        val outcome = runPass(onDecode = { clock.addAndGet(10L) })

        assertEquals(3, decodedIds.size)
        assertFalse(outcome.workRemaining)
        assertEquals(listOf(false), outcome.boundEnds)
        assertFalse(outcome.reChains)
        assertNull(outcome.gapSeconds)
    }

    // TA1: three candidates, one worker; the LAST track's decode carries the clock past the bound; asserts all three measured, no
    //      work remaining, that the worker did end on the bound (the check precedes the claim), yet the pass is NOT a bound end
    //      (endedOnBound with nothing remaining is false), and no retry, no re-chain, no gap.
    // TA2: a library whose final track finishes as the five minutes run out is a finished library: no empty request is left
    //      behind, at zero gap or at sixty seconds.
    // TA3: I-AM-17 (a bound end is reported only when work remains); I-AM-12 as amended (a re-chain needs work remaining).
    @Test
    fun `the bound falling during the last track is not a bound end and leaves no successor`() = runBlocking {
        seed(3)
        val outcome = runPass(onDecode = { if (decodedIds.size == 3) clock.set(JOB_START + 10_000L) })

        assertEquals(3, decodedIds.size)
        assertEquals(3, committedRows())
        assertFalse("nothing remains", outcome.workRemaining)
        assertEquals("the worker itself did end on the bound", listOf(BackfillWorkerEnd.Bound), outcome.endCalls.single())
        assertEquals("but the pass is not a bound end", listOf(false), outcome.boundEnds)
        assertFalse("no retry", outcome.retries)
        assertFalse("no re-chain", outcome.reChains)
        assertNull(outcome.gapSeconds)
    }

    // TA1: acquisitionEnabled = false over unmeasured candidates with the bound already passed; asserts nothing is decoded,
    //      the ends not retryable, not a bound end and the order ends, complete (runPass asserts it on every path),
    //      and no retry, no re-chain.
    // TA2: disabling measurement is a stop: a pass that starts after the listener disabled it neither runs nor asks to run again,
    //      and is never read as a pass that ran out its five minutes.
    // TA3: the authoritative-disable cure; INV-19; I-AM-12 (nothing on the disabled path calls a re-chain).
    @Test
    fun `the disabled early return reports no bound end and the callbacks keep their order`() = runBlocking {
        seed(2)
        clock.set(JOB_START + 10_000L)
        val outcome = runPass(acquisitionEnabled = false, workers = 2)

        assertEquals(listOf("ends", "complete"), outcome.events)
        assertEquals("the disabled path hands over an empty list", listOf(emptyList<BackfillWorkerEnd>()), outcome.endCalls)
        assertEquals(listOf(false), outcome.haltReports)
        assertEquals(listOf(false), outcome.boundEnds)
        assertEquals(0, decodedIds.size)
        assertFalse(outcome.retries)
        assertFalse(outcome.reChains)
    }

    // TA1: a bound of zero, never-advancing clock, three candidates; asserts the first check trips (nothing decoded,
    //      a bound end); then the same clock against a 1,000 ms bound, which never trips: all three measured,
    //      not a bound end.
    // TA2: the bound is a real time limit and nothing else: a clock that does not move cannot end a pass early, and a limit of
    //      nothing ends it before it begins.
    // TA3: I-AM-10; I-AM-16 (the bound is a function of the injected clock alone).
    @Test
    fun `a zero bound trips at the first check and a clock that never advances never trips`() = runBlocking {
        seed(3)
        val zero = runPass(boundMs = 0L)
        assertEquals("zero bound: nothing decoded", 0, decodedIds.size)
        assertEquals("zero bound: a bound end", listOf(true), zero.boundEnds)

        val still = runPass(boundMs = BOUND)
        assertEquals("a still clock: every track measured", 3, decodedIds.size)
        assertEquals("a still clock: no bound end", listOf(false), still.boundEnds)
        assertFalse(still.workRemaining)
    }

    // TA1: three workers on a real fixed-thread pool, nine candidates; each worker's first decode blocks on its own gate; once all
    //      three are mid-decode the clock is set past the bound, two gates open (those workers finish, commit and loop) and
    //      only then the third; asserts exactly three decodes, three committed rows, no claim after the bound (any later
    //      decode would add a fourth), work remaining, ONE a bound end, and a re-chain with no gap.
    // TA2: when the five minutes fall while several tracks are being measured at once, every one of them lands and none starts
    //      afterwards; the successor request begins at once.
    // TA3: I-AM-10, I-AM-11, I-AM-12, I-AM-15 across workers; the pass reports once, not once per worker.
    @Test
    fun `several workers on a real thread pool stop together and every track in decode is committed`() {
        onPool {
            seed(9)
            val entered = CountDownLatch(3)
            val gates = Array(3) { CountDownLatch(1) }
            val ticket = AtomicInteger(0)
            val governorCalls = AtomicInteger(0)
            val pass = async {
                runPass(
                    workers = 3,
                    onDecode = {
                        val n = ticket.incrementAndGet()
                        if (n <= 3) {
                            entered.countDown()
                            check(gates[n - 1].await(20, TimeUnit.SECONDS)) { "gate $n never opened" }
                        }
                    },
                    governor = { governorCalls.incrementAndGet(); admitted() },
                )
            }
            assertTrue("all three workers reached a decode", entered.await(20, TimeUnit.SECONDS))
            clock.set(JOB_START + 10_000L)
            val callsBefore = governorCalls.get()
            gates[0].countDown()
            gates[1].countDown()
            awaitUntil("the two released workers to return to their governor check") { governorCalls.get() >= callsBefore + 2 }
            gates[2].countDown()
            val outcome = pass.await()

            assertEquals("no claim after the bound", 3, decodedIds.size)
            assertEquals("the in-decode tracks are all committed", 3, committedRows())
            assertEquals(3, outcome.processed)
            assertTrue(outcome.workRemaining)
            assertEquals("one report for the pass, not one per worker", listOf(true), outcome.boundEnds)
            assertTrue(outcome.reChains)
            assertEquals(0L, outcome.gapSeconds)
        }
    }

    /**
     * Two workers on a real pool, each in a gated decode; the clock is set past the bound; the first released worker meets
     * [haltInputs] at its governor check (so it ends on a halt) and the second meets an admitted governor (so it ends on the bound).
     */
    private fun mixedHaltAndBound(haltInputs: ScanGovernor.ScanGovernorInputs): Outcome = onPool {
        seed(6)
        val entered = CountDownLatch(2)
        val gates = Array(2) { CountDownLatch(1) }
        val ticket = AtomicInteger(0)
        val halting = AtomicBoolean(false)
        val governorCalls = AtomicInteger(0)
        val pass = async {
            runPass(
                workers = 2,
                onDecode = {
                    val n = ticket.incrementAndGet()
                    if (n <= 2) {
                        entered.countDown()
                        check(gates[n - 1].await(20, TimeUnit.SECONDS)) { "gate $n never opened" }
                    }
                },
                governor = {
                    val inputs = if (halting.get()) haltInputs else admitted()
                    governorCalls.incrementAndGet()
                    inputs
                },
            )
        }
        assertTrue("both workers reached a decode", entered.await(20, TimeUnit.SECONDS))
        clock.set(JOB_START + 10_000L)
        halting.set(true)
        val callsBefore = governorCalls.get()
        gates[0].countDown()
        awaitUntil("the first worker's governor check") { governorCalls.get() >= callsBefore + 1 }
        halting.set(false)
        gates[1].countDown()
        pass.await()
    }

    // TA1: two workers on a real pool, one ends on a thermal halt and the other on the bound (the bound also passed for the first), two
    //      tracks committed; asserts the pass is not retryable (the second worker did not halt), IS a bound end (a halted worker
    //      does not exclude it), and the composed decision is a re-chain with a gap of 60 seconds (not zero: a worker halted).
    // TA2: a phone that ran hot on one core while the five minutes ran out waits its minute before measuring again, and is not
    //      also retried.
    // TA3: the Regent's ruling "So ruled"; I-AM-13 (a pass with a bound-ended worker never retries); I-AM-14; I-AM-15 as amended
    //      (zero gap only with no worker halted); L8 as amended.
    @Test
    fun `one worker halted by heat and one ended on the bound re-chains after sixty seconds`() {
        val outcome = mixedHaltAndBound(hot())
        assertEquals("two tracks measured", 2, decodedIds.size)
        assertEquals("the pass is not an all-halt pass", listOf(false), outcome.haltReports)
        assertEquals("a bound worker makes it a bound end, halted worker or not", listOf(true), outcome.boundEnds)
        assertFalse("never retries", outcome.retries)
        assertTrue(outcome.reChains)
        assertEquals(60L, outcome.gapSeconds)
    }

    // TA1: as above with a power halt (NOT_CHARGING) on the first worker; asserts the same: no retry, a bound end, re-chain with a
    //      gap of 60 seconds.
    // TA2: a phone unplugged while several tracks were measuring is not handed a zero-gap successor.
    // TA3: the Regent's ruling "So ruled"; I-AM-13; I-AM-14; I-AM-15 as amended; L8 as amended.
    @Test
    fun `one worker halted by power and one ended on the bound re-chains after sixty seconds`() {
        val outcome = mixedHaltAndBound(offCharger())
        assertEquals(2, decodedIds.size)
        assertEquals(listOf(false), outcome.haltReports)
        assertEquals(listOf(true), outcome.boundEnds)
        assertFalse(outcome.retries)
        assertTrue(outcome.reChains)
        assertEquals(60L, outcome.gapSeconds)
    }

    /**
     * Two workers on a real pool, six candidates, the job start long past, NOTHING measured. Both workers rendezvous inside their
     * one governor check (a latch of two, so they are on different threads); the first to arrive meets [haltInputs] and ends on
     * a halt, the second meets an admitted governor and, the bound having passed, ends on the bound. Which worker is which is
     * irrelevant; that the ends are one Halted and one Bound is forced by the rendezvous plus the arrival ticket.
     */
    private fun mixedNoProgress(haltInputs: ScanGovernor.ScanGovernorInputs): Outcome = onPool {
        seed(6)
        val arrived = CountDownLatch(2)
        val ticket = AtomicInteger(0)
        runPass(
            workers = 2,
            jobStartMs = -1_000_000L,
            governor = {
                val n = ticket.incrementAndGet()
                arrived.countDown()
                check(arrived.await(10, TimeUnit.SECONDS)) { "the second worker never reached its governor check" }
                if (n == 1) haltInputs else admitted()
            },
        )
    }

    // TA1: two workers on a real pool, nothing measured, the job start long past; the first to arrive at its governor check meets a
    //      thermal halt and the other meets none and ends on the bound; asserts the ends are exactly one Halted(THERMAL_CEILING)
    //      and one Bound, nothing decoded, no progress, the pass NOT retryable, a bound end, no retry, and a re-chain after sixty
    //      seconds.
    // TA2: a phone that was hot on one core and slept through its five minutes on the other is not left with a dead chain, and is
    //      not retried into the heat: a successor starts a minute later.
    // TA3: the Regent's ruling "So ruled" (a pass ending on its bound with work remaining always leaves a successor); I-AM-12 as
    //      amended; I-AM-13; I-AM-15 as amended. Forced, not faked: see mixedNoProgress.
    @Test
    fun `a heat-halted worker beside a bound-ended worker with nothing measured leaves a successor after sixty seconds`() {
        val outcome = mixedNoProgress(hot())
        assertEquals("nothing decoded", 0, decodedIds.size)
        assertEquals(
            "one halted on heat, one on the bound",
            setOf<BackfillWorkerEnd>(BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.THERMAL_CEILING), BackfillWorkerEnd.Bound),
            outcome.endCalls.single().toSet(),
        )
        assertEquals(2, outcome.endCalls.single().size)
        assertFalse("no progress", outcome.madeProgress)
        assertEquals("not an all-halt pass", listOf(false), outcome.haltReports)
        assertEquals(listOf(true), outcome.boundEnds)
        assertFalse("no retry", outcome.retries)
        assertTrue("a successor", outcome.reChains)
        assertEquals(60L, outcome.gapSeconds)
    }

    // TA1: as above with an examination in flight (the other retry-eligible reason) on the halted worker; asserts the same.
    // TA2: a phone that met a track examination on one core and slept through its five minutes on the other is retried by nobody
    //      and is not abandoned: a successor starts a minute later.
    // TA3: as above; I-AM-1 (an examination halt is retry-eligible only when every worker halted).
    @Test
    fun `an examination-halted worker beside a bound-ended worker with nothing measured leaves a successor after sixty seconds`() {
        val outcome = mixedNoProgress(admitted().copy(assayInFlight = true))
        assertEquals("nothing decoded", 0, decodedIds.size)
        assertEquals(
            setOf<BackfillWorkerEnd>(BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT), BackfillWorkerEnd.Bound),
            outcome.endCalls.single().toSet(),
        )
        assertFalse(outcome.madeProgress)
        assertEquals(listOf(false), outcome.haltReports)
        assertEquals(listOf(true), outcome.boundEnds)
        assertFalse("no retry", outcome.retries)
        assertTrue("a successor", outcome.reChains)
        assertEquals(60L, outcome.gapSeconds)
    }

    // TA1: as above with a power halt (NOT_CHARGING) on the halted worker; asserts the same.
    // TA2: a phone unplugged on one core and asleep through its five minutes on the other still leaves a successor after a minute
    //      (the charger constraint holds it until the phone is plugged in again).
    // TA3: as above; L8 as amended.
    @Test
    fun `a power-halted worker beside a bound-ended worker with nothing measured leaves a successor after sixty seconds`() {
        val outcome = mixedNoProgress(offCharger())
        assertEquals("nothing decoded", 0, decodedIds.size)
        assertEquals(
            setOf<BackfillWorkerEnd>(BackfillWorkerEnd.Halted(ScanGovernor.HaltReason.NOT_CHARGING), BackfillWorkerEnd.Bound),
            outcome.endCalls.single().toSet(),
        )
        assertFalse(outcome.madeProgress)
        assertEquals(listOf(false), outcome.haltReports)
        assertEquals(listOf(true), outcome.boundEnds)
        assertFalse("no retry", outcome.retries)
        assertTrue("a successor", outcome.reChains)
        assertEquals(60L, outcome.gapSeconds)
    }

    private companion object {
        const val BOUND = 1_000L
        const val JOB_START = 7_000L
    }
}
