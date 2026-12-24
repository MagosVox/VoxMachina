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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Abiding Measure G1: the worker ends the real [BackfillPass.run] hands over through `onPassEnds`, and the decision
 * [BackfillWorker.doWork] composes from it.
 *
 * `doWork` is a CoroutineWorker the suite cannot construct (house precedent: BackfillHeatStopDeadEndTest), so [runPass]
 * composes exactly what doWork composes: `onPassEnds`, `onPassProgress` and `onPassComplete` recorded into locals, then
 * [BackfillRetryDecision.shouldRetry] and [BackfillReChainDecision.shouldReChainAfterPass] (isStopped = false), with
 * retryableHalt and endedOnBound derived from the captured ends exactly as doWork derives them. The governor is the real [ScanGovernor.decide] over scripted inputs; the decoder is a double that
 * commits a fixed measurement.
 *
 * ADAPTATION POINT: [runPass] is the only place that reads the onPassEnds shape.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassHaltReportTest {

    private lateinit var db: AppDatabase
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

    /** What doWork reads after a pass, and what it composes from it. */
    private data class Outcome(
        val haltReports: List<Boolean>,
        val endCalls: List<List<BackfillWorkerEnd>>,
        val events: List<String>,
        val workRemaining: Boolean,
        val processed: Int,
        val madeProgress: Boolean,
        val retries: Boolean,
        val reChains: Boolean,
    ) {
        /** What doWork derives into its retryableHalt local from the ends the pass handed over (false if none). */
        val retryableHalt: Boolean get() = haltReports.lastOrNull() ?: false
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

    private fun song(id: Long, mime: String = "audio/flac") = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = mime, fileSize = 40_000_000L,
    )

    /** Charging, healthy battery, no session, no examination: the admitted baseline each case bends one input of. */
    private fun admitted() = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    private fun measuringDecoderFactory(): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
            override fun measure(
                uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
                requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val id = uriString.substringAfterLast("/").toLong()
                attempts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet()
                return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
            }
        }
    }

    private fun decodes() = attempts.values.sumOf { it.get() }

    /** One Backfill pass composed as doWork composes it. */
    private suspend fun runPass(
        workers: Int = 1,
        fullSpeed: Boolean = false,
        acquisitionEnabled: Boolean = true,
        broker: LoudnessDecodeBroker = LoudnessDecodeBroker(),
        governor: () -> ScanGovernor.ScanGovernorInputs,
    ): Outcome {
        val events = mutableListOf<String>()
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
            broker = broker,
            decoderFactory = measuringDecoderFactory(),
            governorInputs = governor,
            fullSpeed = fullSpeed,
            acquisitionEnabled = acquisitionEnabled,
            workerCount = workers,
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
        // doWork derives these after run returns, from the captured ends, just before its decisions.
        val retryableHalt = BackfillRetryDecision.isRetryableHalt(workerEnds)
        val endedOnBound = BackfillReChainDecision.endedOnBound(workerEnds, workRemaining)
        return Outcome(
            haltReports = endCalls.map { BackfillRetryDecision.isRetryableHalt(it) },
            endCalls = endCalls,
            events = events,
            workRemaining = workRemaining,
            processed = processedOut,
            madeProgress = madeProgress,
            retries = BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, madeProgress),
            reChains = !BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, madeProgress) &&
                BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped = false),
        )
    }

    // TA1: one unmeasured candidate, one worker, governor reading SEVERE at the first check; the real pass runs; asserts
    //      onPassEnds called exactly once, its ends retryable, before onPassComplete, no decode, work remaining, no progress, and
    //      the composed decision is retry and not re-chain.
    // TA2: a device that heats up mid-night resumes measuring by itself once cool, instead of waiting out the window.
    // TA3: I-AM-1; I-AM-4 (retry and re-chain exclusive); section 4 (the halt reason is an output of the pass).
    @Test
    fun `a thermal halt at the first check with one worker reports retryable once, before completion, and retries`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val outcome = runPass { admitted().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE) }

        assertEquals("onPassEnds exactly once", listOf(true), outcome.haltReports)
        assertEquals("the ends are handed over before completion", listOf("ends", "complete"), outcome.events)
        assertEquals("no decode", 0, decodes())
        assertTrue(outcome.workRemaining)
        assertFalse(outcome.madeProgress)
        assertTrue("composed decision: retry", outcome.retries)
        assertFalse("composed decision: no re-chain", outcome.reChains)
    }

    // TA1: the same halt with workerCount 2, 3 and 4 over several candidates; asserts onPassEnds called once per pass
    //      (not once per worker) with true, and the composed decision is retry.
    // TA2: a wide pass halted by heat is retried like a narrow one, and is not retried several times over.
    // TA3: I-AM-1; section 4 fold rule (every worker ended on a halt).
    @Test
    fun `a thermal halt with several workers reports one retryable halt`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L), song(4L), song(5L)))
        for (workers in 2..4) {
            val outcome = runPass(workers = workers) { admitted().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE) }
            assertEquals("workers=$workers: one report", listOf(true), outcome.haltReports)
            assertEquals("workers=$workers: before completion", listOf("ends", "complete"), outcome.events)
            assertTrue("workers=$workers: retry", outcome.retries)
        }
        assertEquals("nothing decoded", 0, decodes())
    }

    // TA1: governor inputs with assayInFlight = true at the first check; asserts retryable and retry.
    // TA2: a pass that meets a track examination in progress waits for it to end and tries again by itself.
    // TA3: I-AM-1; L1 ("or by a track examination in progress").
    @Test
    fun `an examination in flight at the first check is retryable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val outcome = runPass { admitted().copy(assayInFlight = true) }
        assertEquals(listOf(true), outcome.haltReports)
        assertEquals(listOf("ends", "complete"), outcome.events)
        assertTrue(outcome.workRemaining)
        assertTrue(outcome.retries)
        assertFalse(outcome.reChains)
    }

    // TA1: a table of the three power halts at the first check (not charging with fullSpeed false, Battery Saver, a battery
    //      below the floor), each over one unmeasured candidate; asserts work remains, the handed-over ends are not retryable, no
    //      retry, no re-chain, and nothing decoded.
    // TA2: a phone off the charger, saving power or nearly flat is not woken by a retry timer; the charger's own
    //      constraint or the listener ends those waits.
    // TA3: L4; I-AM-2 (NOT_CHARGING, BATTERY_SAVER and LOW_BATTERY never retry and never re-arm).
    @Test
    fun `the power halts are not retryable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val cases = mapOf<String, () -> ScanGovernor.ScanGovernorInputs>(
            "not charging" to { admitted().copy(isCharging = false) },
            "battery saver" to { admitted().copy(isPowerSaveMode = true) },
            "low battery" to { admitted().copy(batteryLevelPercent = 5) },
        )
        for ((name, governor) in cases) {
            val outcome = runPass(fullSpeed = false, governor = governor)
            assertTrue("$name: work remains, so the guard is what stops a retry", outcome.workRemaining)
            assertFalse("$name: not retryable", outcome.retryableHalt)
            assertFalse("$name: no retry", outcome.retries)
            assertFalse("$name: no re-chain", outcome.reChains)
        }
        assertEquals("nothing decoded", 0, decodes())
    }

    // TA1: the governor admits, one candidate, the list is exhausted with no halt; asserts the track is measured, no
    //      work remains, the handed-over ends are not retryable, no retry.
    // TA2: a pass that finished its work does not ask to run again.
    // TA3: I-AM-1 ("every other pass returns what it returns today").
    @Test
    fun `a pass that exhausts its list with no halt reports not retryable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val outcome = runPass { admitted() }
        assertEquals(1, decodes())
        assertFalse(outcome.workRemaining)
        assertFalse(outcome.retryableHalt)
        assertFalse(outcome.retries)
    }

    // TA1: an EMPTY library with the governor reading SEVERE; asserts the composed decision (as doWork composes it,
    //      workRemaining = false from onPassComplete) is no retry whatever the ends say;
    //      and the same for a library with nothing left to do under a thermal reading.
    // TA2: a fully measured library on a warm phone does not retry over nothing, every few minutes, for as long as it stays warm.
    // TA3: I-AM-1a (Juris P1-D, Logis P1-1: the docketed design omitted "work remains").
    @Test
    fun `an empty or fully measured library under heat never retries`() = runBlocking {
        val hot = { admitted().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE) }
        run {
            val empty = runPass(governor = hot)
            assertFalse("empty library: no work remains", empty.workRemaining)
            assertFalse("empty library: no retry (the pass handed over ${empty.endCalls})", empty.retries)
        }

        // A library with nothing left to do (its only track parked by the failure ledger, as BackfillPassReChainProgressTest
        // does): the decoder double commits no low-band scalars, so a "measured" row would stay a stale-lane candidate.
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessScanFailureDao().upsert(
            com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity(songId = 1L, failCount = 3, lastFailedAtMs = 0L, parked = true),
        )
        val measured = runPass(governor = hot)
        assertFalse("nothing-left library: no work remains", measured.workRemaining)
        assertFalse("nothing-left library: no retry (the pass handed over ${measured.endCalls})", measured.retries)
        assertEquals("no decode", 0, decodes())
    }

    // TA1: the pass's only candidate is a PCM row whose scan claim another holder already has (the broker refuses the claim),
    //      governor admitting; asserts no decode, work remains, no progress, the handed-over ends are not retryable, no retry
    //      and no re-chain.
    // TA2: a track the pass skips without a halt is not a heat stop; the pass is not retried over it.
    // TA3: L1 (only a heat or examination halt is retryable; a skipped row leaves none); section 3 (workRemaining is true
    //      after a skip). Re-founded by the Rite of the Common Measure (L1, L5) on a held claim: the DSD-only skip it was
    //      first built on no longer exists.
    @Test
    fun `a skip with no halt is not retryable though work remains`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val broker = LoudnessDecodeBroker()
        assertTrue("the claim is taken before the pass", broker.tryClaimForScan(1L))
        val outcome = runPass(broker = broker) { admitted() }
        assertEquals("no decode", 0, decodes())
        assertTrue("work remains", outcome.workRemaining)
        assertFalse("no progress", outcome.madeProgress)
        assertFalse("the worker ended on exhaustion, not a halt", outcome.retryableHalt)
        assertFalse(outcome.retries)
        assertFalse(outcome.reChains)
    }

    // TA1: a DSD row as the pass's only candidate, with a playback session active and the screen on, governor admitting;
    //      asserts it is decoded once and committed, progress is made, no work remains, the ends are not retryable and
    //      there is no retry.
    // TA2: with music playing and the screen on, a library's last DSD track is measured and the pass finishes, instead of
    //      the count stopping short at "Waiting to resume".
    // TA3: Rite of the Common Measure L1 (a DSD candidate is measured on the general governor verdict alone) and L5;
    //      I-AM-1 ("every other pass returns what it returns today").
    @Test
    fun `a DSD-only pass with a session active and the screen on measures the row and finishes`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, mime = "audio/dsf")))
        val outcome = runPass { admitted().copy(sessionActive = true, isInteractive = true) }
        assertEquals("the DSD row is decoded", 1, decodes())
        assertEquals("and committed", 1, outcome.processed)
        assertTrue(outcome.madeProgress)
        assertFalse("no work remains", outcome.workRemaining)
        assertFalse(outcome.retryableHalt)
        assertFalse(outcome.retries)
    }

    // TA1: two candidates, the governor reads NONE until the first decode then SEVERE; asserts one commit, onPassEnds
    //      reports true, and the composed decision is re-chain and NOT retry.
    // TA2: a pass that measured before the heat arrived hands over by the 60-second continuation, as today; only a pass
    //      that did nothing is retried.
    // TA3: I-AM-4 (exclusive); I-AM-5 (re-chain rule unchanged).
    @Test
    fun `progress then a thermal halt re-chains and does not retry`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val outcome = runPass {
            admitted().copy(thermalStatus = if (attempts.isEmpty()) ScanGovernor.ThermalStatus.NONE else ScanGovernor.ThermalStatus.SEVERE)
        }
        assertEquals("one track measured before the halt", 1, decodes())
        assertEquals(1, outcome.processed)
        assertTrue(outcome.workRemaining)
        assertTrue(outcome.madeProgress)
        assertTrue("the pass ended on the heat, reported once", outcome.retryableHalt)
        assertEquals(listOf(true), outcome.haltReports)
        assertFalse("progress made: not a retry", outcome.retries)
        assertTrue("progress made: a continuation", outcome.reChains)
    }

    // TA1: acquisitionEnabled = false over unmeasured candidates under a thermal reading; asserts the composed decision
    //      is no retry, no re-chain, no decode, and the ends never make the pass retryable.
    // TA2: disabling measurement is a stop: a pass that starts after the listener disabled it neither runs nor retries.
    // TA3: I-AM-1 ("every other pass returns what it returns today"); the authoritative-disable cure; INV-19 preserved.
    @Test
    fun `a disabled pass reports no retryable halt and never retries`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val outcome = runPass(acquisitionEnabled = false, workers = 2) {
            admitted().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE)
        }
        assertEquals("no decode", 0, decodes())
        assertFalse("the ends never make the pass retryable", outcome.haltReports.any { it })
        assertFalse(outcome.retries)
        assertFalse(outcome.reChains)
    }

    // TA1: a device that is hot AND in Battery Saver, at the first check; asserts the pass reports the thermal halt
    //      (the ladder's order) and so retries. Pins the stated, declared behaviour so a ladder reorder is noticed.
    // TA2: declared, not cured: a hot phone in Battery Saver retries; the listener is told nothing new.
    // TA3: section 4 "Declared, not cured" (ScanGovernor.decide's precedence: thermal first).
    @Test
    fun `heat and battery saver together report the thermal halt and retry`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val outcome = runPass { admitted().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE, isPowerSaveMode = true) }
        assertEquals(listOf(true), outcome.haltReports)
        assertTrue(outcome.retries)
    }
}
