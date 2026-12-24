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
 * Rite of the Abiding Measure, section 6 "JVM, first": the heat-stop dead end in the re-chain rule (a no-progress pass
 * enqueues no successor), shown without a device, and the retry that now ends it (the same passes, composed with
 * BackfillRetryDecision, ask WorkManager to run again). The dead-end assertions were written first, against the production
 * code as it stood before the cure, and still hold; the retry assertions are the cure.
 *
 * `doWork` is a CoroutineWorker the suite cannot construct (house precedent: BackfillPass is the testable object),
 * so, as BackfillPassReChainProgressTest does, the test composes exactly what doWork composes: BackfillPass.run's
 * onPassProgress / onPassComplete outputs fed to BackfillReChainDecision.madeProgress and shouldReChainAfterPass with
 * isStopped = false. The governor reads SEVERE (a halting thermal status) through the real ScanGovernor.decide.
 * The decoder is a double that commits a fixed measurement (no real audio), so a "measured" track is a real
 * committed row.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillHeatStopDeadEndTest {

    private lateinit var db: AppDatabase
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

    /** What doWork reads after a pass. */
    private data class Outcome(
        val workRemaining: Boolean, val processed: Int, val work: Int, val madeProgress: Boolean,
        val retryableHalt: Boolean = false,
        val endedOnBound: Boolean = false,
    ) {
        /** The Rite of the Abiding Measure cure: what doWork asks BackfillRetryDecision on a first run. */
        fun retries() =
            BackfillRetryDecision.shouldRetry(retryableHalt, workRemaining, madeProgress)

        fun reChains(isStopped: Boolean = false) =
            BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped)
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
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    /** Charging, healthy battery, no session: the only variable is the thermal status. */
    private fun inputs(thermal: ScanGovernor.ThermalStatus) = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = thermal, msSinceThermalRecovery = null, sessionActive = false, assayInFlight = false,
        isInteractive = false,
    )

    /** Every decode commits a clean measurement and is counted. */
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

    private val governorReads = AtomicInteger(0)

    /** One Backfill pass, returning what doWork's onPassProgress / onPassComplete record. */
    private suspend fun runPass(governor: () -> ScanGovernor.ScanGovernorInputs): Outcome {
        var passWorked = 0
        var workerEnds: List<BackfillWorkerEnd> = emptyList()
        var outcome = Outcome(workRemaining = false, processed = 0, work = 0, madeProgress = false)
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = measuringDecoderFactory(),
            governorInputs = { governorReads.incrementAndGet(); governor() },
            workerCount = 1,
            onPassEnds = { ends -> workerEnds = ends },
            onPassProgress = { workCount -> passWorked = workCount },
            onPassComplete = { remaining, processed ->
                outcome = Outcome(remaining, processed, passWorked, BackfillReChainDecision.madeProgress(processed, passWorked),
                    BackfillRetryDecision.isRetryableHalt(workerEnds), BackfillReChainDecision.endedOnBound(workerEnds, remaining))
            },
        )
        return outcome
    }

    private fun attemptsOf(id: Long) = attempts[id]?.get() ?: 0

    // TA1: one unmeasured candidate, governor reading SEVERE from the first check; the real pass runs; asserts no
    //      decode, work remains, no work and no progress reported, and shouldReChainAfterPass is false for isStopped = false.
    // TA2: (dead end, then its cure) a successor that meets the same heat at its first check enqueues nothing, so the
    //      night's measurement
    //      has no next start but the 12-hour anchor (the dead end the rite cures).
    // TA3: section 3 "the heat-stop sequence" (successor half); BackfillReChainDecision.shouldReChainAfterPass's
    //      wake-storm guard (I10, Released Measure).
    @Test
    fun `a pass halted by heat at its first check leaves work, makes no progress, and does not re-chain`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val outcome = runPass { inputs(ScanGovernor.ThermalStatus.SEVERE) }

        assertTrue("the governor was read", governorReads.get() >= 1)
        assertEquals("no decode occurred", 0, attemptsOf(1L))
        assertEquals("nothing committed", 0, outcome.processed)
        assertEquals("no work of any kind", 0, outcome.work)
        assertTrue("work remains", outcome.workRemaining)
        assertFalse("no progress", outcome.madeProgress)
        assertFalse("shouldReChainAfterPass is false: nothing is enqueued", outcome.reChains(isStopped = false))
        // The cure (Rite of the Abiding Measure G1): the same pass is answered by WorkManager's own retry.
        assertTrue("the pass reports a retryable halt", outcome.retryableHalt)
        assertTrue("so doWork returns retry", outcome.retries())
        assertTrue("the candidate is still unmeasured", db.songDao().backfillCandidates().any { it.id == 1L })
    }

    // TA1: two unmeasured candidates; the governor reads NONE until the first decode has run, then SEVERE; one
    //      worker measures track 1, meets the halt at the next boundary; asserts one commit, work remains, progress
    //      made, shouldReChainAfterPass true. Then a SECOND pass (the successor) over the same store with SEVERE from its
    //      first check; asserts it measures nothing, makes no progress, shouldReChainAfterPass false.
    // TA2: the two-step sequence "progress then halt enqueues a successor; the successor halts at its first check
    //      and the chain ends" is shown end to end on the real pass and the real decision.
    // TA3: section 3 "the heat-stop sequence" (both halves); section 6 "JVM, first".
    @Test
    fun `progress then heat re-chains, and the successor halting at its first check ends the chain`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))

        // Step 1: the pass measures a track, then the governor reads SEVERE at the next slice boundary.
        val first = runPass {
            inputs(if (attempts.isEmpty()) ScanGovernor.ThermalStatus.NONE else ScanGovernor.ThermalStatus.SEVERE)
        }
        assertEquals("exactly one track decoded before the halt", 1, attempts.values.sumOf { it.get() })
        assertEquals("one committed measure", 1, first.processed)
        assertTrue("work remains (one track unmeasured)", first.workRemaining)
        assertTrue("progress was made", first.madeProgress)
        assertTrue("so a successor is enqueued", first.reChains(isStopped = false))
        assertFalse("isStopped still wins", first.reChains(isStopped = true))

        // Step 2: the successor, 60 s later, reads the same heat at its first check.
        val decodesBefore = attempts.values.sumOf { it.get() }
        val successor = runPass { inputs(ScanGovernor.ThermalStatus.SEVERE) }
        assertEquals("the successor decodes nothing", decodesBefore, attempts.values.sumOf { it.get() })
        assertEquals(0, successor.processed)
        assertEquals(0, successor.work)
        assertTrue("work still remains", successor.workRemaining)
        assertFalse("no progress", successor.madeProgress)
        assertFalse("nothing is enqueued: the chain ends with work remaining", successor.reChains(isStopped = false))
    }
}
