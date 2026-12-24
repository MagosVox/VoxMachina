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
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * Rite of the Released Measure, G1.1 (campaign section 6b): the re-chain decision sees charged and
 * backoff-deferred work, so a bad track that is Backfill's only work parks within minutes, not a 12 h window.
 *
 * `doWork` is a CoroutineWorker the suite cannot construct (house precedent: BackfillPass is the testable object),
 * so the test composes exactly what doWork composes: BackfillPass.run's onPassComplete outputs fed to
 * BackfillReChainDecision.shouldReChainAfterPass(workRemaining, madeProgress, endedOnBound, isStopped). The pass's decode is a stalling
 * double running the REAL loop with an injected clock. Time between re-chained passes is simulated on a fake clock
 * by shifting every ledger row's lastFailedAtMs back by the 60 s re-chain delay (the retry backoff reads wall-clock
 * time; shifting the stored stamp is equivalent to the wall clock advancing, with no real waiting).
 *
 * ADAPTATION POINT: [runPass] is the only place that reads the onPassComplete shape.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassReChainProgressTest {

    private lateinit var db: AppDatabase

    private companion object {
        /** A quarter of the pass bound per clock read. */
        const val CLOCK_STEP_MS = 75_000L
    }
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

    /** What doWork reads after a pass. */
    private data class Outcome(
        val workRemaining: Boolean,
        val processed: Int,
        val work: Int,
        val madeProgress: Boolean,
        /** Derived from the ends the pass handed over (Rite of the Abiding Measure G2); doWork reads it for the re-chain rule and the gap. */
        val endedOnBound: Boolean = false,
    ) {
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

    private fun song(id: Long, mimeType: String = "audio/flac") = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = mimeType, fileSize = 40_000_000L,
    )

    private fun inputs(halt: Boolean = false, sessionActive: Boolean = false) = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = if (halt) ScanGovernor.ThermalStatus.CRITICAL else ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null, sessionActive = sessionActive, assayInFlight = false, isInteractive = false,
    )

    private class FakeClock { var ns = 0L; val reader: () -> Long = { ns } }

    private class StarvingSource(private val clock: FakeClock, private val decoder: LoudnessMeasurementDecoder) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        private var reads = 0
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            clock.ns += 1_000_000_000L
            if (++reads >= 3_000) decoder.cancel() // valve: a missing fuse reads CANCELLED, not a hang
            return 0
        }
        override fun close() {}
    }

    /** Every song stalls through the real loop's fuse. */
    private fun decoderFactory(measuring: Set<Long>): () -> LoudnessMeasurementDecoder = {
        val clock = FakeClock()
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader) {
            override fun measure(
                uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
                requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val id = uriString.substringAfterLast("/").toLong()
                attempts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet()
                if (id in measuring) return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
                return runAccumulationLoop(
                    source = StarvingSource(clock, this), displayName = displayName, durationMs = durationMs,
                    onProgress = onProgress, fingerprintTap = fingerprintTap, onCancelledQuiesce = {},
                )
            }
        }
    }

    /** ADAPTATION POINT: one Backfill pass, returning what doWork's onPassComplete callback records. */
    private suspend fun runPass(
        measuring: Set<Long> = emptySet(),
        governor: () -> ScanGovernor.ScanGovernorInputs = { inputs() },
        broker: LoudnessDecodeBroker = LoudnessDecodeBroker(),
    ): Outcome {
        var passWorked = 0
        var outcome = Outcome(workRemaining = false, processed = 0, work = 0, madeProgress = false)
        var workerEnds: List<BackfillWorkerEnd> = emptyList()
        val clock = java.util.concurrent.atomic.AtomicLong(0L)
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = broker,
            decoderFactory = decoderFactory(measuring),
            governorInputs = governor,
            workerCount = 1,
            // An ADVANCING clock that stays under the bound: every read costs a quarter of the bound, so the reads are 0, 75, 150 and
            // 225 s (four reads stay under the bound; the fifth, 300 s, would trip it). These passes end on list exhaustion after two
            // reads at most, so the bound really could have ended them and did not (the stalls run on the decoder's own fuse clock, not this one).
            nowMs = { clock.getAndAdd(CLOCK_STEP_MS) },
            jobStartMs = 0L,
            onPassEnds = { ends -> workerEnds = ends },
            onPassProgress = { workCount -> passWorked = workCount },
            onPassComplete = { remaining, processed ->
                // doWork calls the same shared function (pinned by the source test below)
                outcome = Outcome(
                    remaining, processed, passWorked, BackfillReChainDecision.madeProgress(processed, passWorked),
                    BackfillReChainDecision.endedOnBound(workerEnds, remaining),
                )
            },
        )
        clockAfter = clock.get()
        return outcome
    }

    /** The injected clock after the last pass: proves the bound check read it (and that it stayed under the bound). */
    private var clockAfter = 0L

    private fun attemptsOf(id: Long) = attempts[id]?.get() ?: 0

    /** The fake clock: advance simulated time by [ms] by aging every stored failure stamp. */
    private suspend fun advanceClock(ms: Long) {
        val dao = db.loudnessScanFailureDao()
        for (id in 1L..10L) dao.findBySongId(id)?.let { dao.upsert(it.copy(lastFailedAtMs = it.lastFailedAtMs - ms)) }
    }

    // TA1: one pass over a single track whose decode stalls (charged, nothing committed); asserts processedCount is
    //      still 0 (coverage unchanged), the failure row exists, and the re-chain decision is YES.
    // TA2: a night's pass that spent its time charging a bad track still schedules the next pass, instead of waiting
    //      twelve hours.
    // TA3: I8 (a charging pass re-chains); processedCount unchanged (section 6b cure part 1). Gate two: run on an advancing clock under the bound, the pass ends on list exhaustion (not a bound end), so its re-chain keeps the 60 s gap (L8).
    @Test
    fun `a pass that charged a failure re-chains and leaves processedCount alone`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val outcome = runPass()
        assertEquals(1, attemptsOf(1L))
        assertEquals("a stall is charged", 1, db.loudnessScanFailureDao().findBySongId(1L)?.failCount)
        assertEquals("processedCount counts committed measures only", 0, outcome.processed)
        assertTrue(outcome.workRemaining)
        assertTrue("a charging pass is progress", outcome.reChains())
        assertFalse("isStopped still wins", outcome.reChains(isStopped = true))
        assertFalse("a charging pass ends on list exhaustion, not the bound: it keeps the 60 s gap", outcome.endedOnBound)
        assertTrue("the bound check read the advancing clock", clockAfter > 0L)
        assertTrue("and the clock stayed under the bound ($clockAfter ms)", clockAfter < BackfillReChainDecision.PASS_BOUND_MS)
    }

    // TA1: the only candidate holds a fresh failure (backoff not elapsed); one pass; asserts no decode, no new
    //      charge, and the re-chain decision is YES; and (gate two) the pass, run on an advancing clock that stays under
    //      the bound, is not a bound end (the clock was read and stayed under 300 s), so the gap doWork passes is the 60 s one.
    // TA2: a bad track waiting out its backoff keeps the chain alive, so the next strike lands minutes later.
    // TA3: I9 (a pass whose only work is backoff-deferred re-chains; section 6b cure part 2).
    @Test
    fun `a pass whose only work is backoff-deferred re-chains`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(songId = 1L, failCount = 1, lastFailedAtMs = System.currentTimeMillis(), parked = false),
        )
        val outcome = runPass()
        assertEquals("deferred, not decoded", 0, attemptsOf(1L))
        assertEquals("no extra charge", 1, db.loudnessScanFailureDao().findBySongId(1L)?.failCount)
        assertEquals(0, outcome.processed)
        assertTrue(outcome.workRemaining)
        assertTrue(outcome.reChains())
        // Rite of the Abiding Measure G2 (L8, section 7): this pass ends on list exhaustion, never on the bound, so it keeps the
        // 60-second gap that lets the 60 s and 120 s retry backoffs elapse between passes (a zero gap would spin through them).
        assertFalse("a deferral-only pass is not a bound end", outcome.endedOnBound)
        assertTrue("the bound check read the advancing clock", clockAfter > 0L)
        assertTrue("and the clock stayed under the bound ($clockAfter ms)", clockAfter < BackfillReChainDecision.PASS_BOUND_MS)
        assertEquals(60L, BackfillReChainDecision.reChainDelaySeconds(outcome.endedOnBound, outcome.madeProgress, anyHalted = false))
    }

    // TA1: (a) a governor-halted pass over a candidate; (b) a pass whose only candidate's scan claim another holder already
    //      has (the broker refuses it); asserts neither committed, charged nor backoff-deferred anything, work remains in
    //      both, and neither re-chains.
    // TA2: a device that is hot, or whose only work is held by another measurer, is not woken every minute all night by a
    //      continuation. (Rite of the Abiding Measure: a thermal halt with no progress is now answered by WorkManager's
    //      own capped retry, BackfillRetryDecision, not by a re-chain; BackfillPassHaltReportTest proves that half.)
    // TA3: I10 (the wake-storm guard intact, amended by name by I-AM-5): only commits, charges and backoff deferrals are
    //      progress; no progress never re-chains. Half (b) re-founded by the Rite of the Common Measure (L1, L5) on a held
    //      claim: the DSD-only deferral it was first built on no longer exists.
    @Test
    fun `a governor-halted pass and a pass that loses its only claim do not re-chain`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val halted = runPass(governor = { inputs(halt = true) })
        assertEquals(0, attemptsOf(1L))
        assertTrue("work remains", halted.workRemaining)
        assertFalse("the guard stops a pass with no progress", halted.reChains())

        val broker = LoudnessDecodeBroker()
        assertTrue("the claim is taken before the pass", broker.tryClaimForScan(1L))
        val skipped = runPass(broker = broker)
        assertEquals("a held claim is not decoded", 0, attemptsOf(1L))
        assertEquals("nothing committed", 0, skipped.processed)
        assertEquals("no work counted", 0, skipped.work)
        assertTrue("work remains", skipped.workRemaining)
        assertFalse("a row skipped on a held claim is not progress", skipped.reChains())
    }

    // TA1: a DSD row as the pass's only candidate (the PCM row ahead of it parked), with a playback session active;
    //      asserts it is decoded once and committed, the commit counts as work (madeProgress), and no work remains, so
    //      the pass neither re-chains nor needs to.
    // TA2: with music playing, a library whose last unmeasured track is DSD finishes measuring it in the pass, instead
    //      of the count stopping short at "Waiting to resume" with no continuation.
    // TA3: Rite of the Common Measure L1 (a DSD candidate is measured on the general governor verdict alone) and L5;
    //      section 6b (a committed measure is work).
    @Test
    fun `a DSD-only pass with a session active measures the row and counts it as progress`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L, "audio/dsf")))
        // Song 1 is parked so the DSD row is the pass's only candidate.
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 3, lastFailedAtMs = 0L, parked = true))
        val outcome = runPass(measuring = setOf(2L), governor = { inputs(sessionActive = true) })
        assertEquals("the DSD row is decoded with a session active", 1, attemptsOf(2L))
        assertEquals("and committed", 1, outcome.processed)
        assertTrue("a committed DSD measure is progress", outcome.madeProgress)
        assertFalse("no work remains", outcome.workRemaining)
        assertFalse("nothing left to chain to", outcome.reChains())
    }

    // TA1: a single bad track, Backfill's only work, run through successive passes on the fake clock: after each
    //      re-chained pass the clock advances the 60 s re-chain delay, the loop continues only while the decision
    //      says re-chain. Asserts the track is charged 1 (t=0), 2 (t=60 s), deferred (t=120 s: 60 s elapsed of a
    //      120 s backoff), charged 3 and parked (t=180 s), and the chain then stops; total simulated time at most
    //      five minutes, never the 12 h window.
    // TA2: an unreadable file is gone from the nightly work within minutes of the first strike, not after days.
    // TA3: I11 with I8 and I9 together; LoudnessRetryBackoff (60 s, 120 s) against ReChainDecision's 60 s cadence.
    @Test
    fun `a bad track that is the only work parks within minutes of re-chained passes`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val delayMs = BackfillReChainDecision.RECHAIN_DELAY_SECONDS * 1_000L
        var simulatedMs = 0L
        var passes = 0
        val counts = mutableListOf<Int>()
        while (passes < 10) {
            val outcome = runPass()
            passes++
            counts += db.loudnessScanFailureDao().findBySongId(1L)?.failCount ?: 0
            if (!outcome.reChains()) break
            advanceClock(delayMs)
            simulatedMs += delayMs
        }
        val row = db.loudnessScanFailureDao().findBySongId(1L)
        assertNotNull(row)
        assertTrue("parked", row!!.parked)
        assertEquals(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD, row.failCount)
        assertEquals(
            "charged, charged, deferred, charged-and-parked (a final empty pass may follow and ends the chain)",
            listOf(1, 2, 2, 3), counts.take(4),
        )
        assertTrue("the chain ends once the track is parked", passes <= 5)
        assertEquals("exactly three decodes in total", 3, attemptsOf(1L))
        assertTrue("parked within five simulated minutes (was ${simulatedMs / 1000} s)", simulatedMs <= 5 * 60_000L)
        assertTrue("the parked track is out of the work list", db.songDao().backfillCandidates().none { it.id == 1L })
    }

    // TA1: a single track that measures cleanly; asserts one commit (processedCount 1), a work count of at least 1
    //      from onPassProgress, and madeProgress true through the shared function.
    // TA2: a pass that measures tracks keeps the night's chain going exactly as before.
    // TA3: section 6b: workCount counts committed measures, charged failures and backoff deferrals; P2 pin.
    @Test
    fun `a committed measure counts as work`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val outcome = runPass(measuring = setOf(1L))
        assertEquals(1, outcome.processed)
        assertTrue("a committed measure is work (was ${outcome.work})", outcome.work >= 1)
        assertTrue(outcome.madeProgress)
    }

    // TA1: the only candidate carries a failure stamp one hour in the FUTURE (the wall clock was rolled back);
    //      one pass; asserts the track is eligible: it is decoded, charged once more (count 2, stamp re-set to now),
    //      and the charge is work, so the pass re-chains.
    // TA2: a clock set backwards cannot hold a bad track out for the backoff plus the whole rollback; the pass treats
    //      it as an ordinary retry.
    // TA3: G2 I18 (LoudnessRetryBackoff.isRetryEligible, a future stamp is eligible). Supersedes the G1.1 "future stamp
    //      is a plain skip" expectation (section 6b cure (b)); the wake-storm bound now holds because the charge
    //      re-stamps the row at the real clock, so the next deferral is a real backoff window.
    @Test
    fun `a future-dated failure stamp is eligible and is retried`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val before = System.currentTimeMillis()
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(
                songId = 1L, failCount = 1, lastFailedAtMs = before + 3_600_000L, parked = false,
            ),
        )
        val outcome = runPass()
        assertEquals("a future stamp is eligible: decoded", 1, attemptsOf(1L))
        val row = db.loudnessScanFailureDao().findBySongId(1L)
        assertEquals("charged once more", 2, row?.failCount)
        assertTrue("the stamp is re-set to the real clock", row!!.lastFailedAtMs <= System.currentTimeMillis())
        assertTrue("a charged retry is work", outcome.work >= 1)
        assertTrue(outcome.reChains())
    }

    // TA1: STRUCTURAL: reads BackfillWorker.kt (comments blanked); asserts doWork assigns madeProgress from
    //      BackfillReChainDecision.madeProgress(...) and that no local `processed > 0 ||` expression remains. A
    //      planted-source control proves the regex accepts the shared call and rejects a local expression. The
    //      behaviour of the function is exercised by every test above, which call it.
    // TA2: the wake-storm guard and the bad-track cure cannot drift apart between the tested decision and the one the
    //      worker really uses.
    // TA3: section 6b; the I7 source-grep idiom (DsdDecimatorConstructionCensusSourceGrepTest).
    @Test
    fun `doWork derives madeProgress from the shared decision function`() {
        val shared = Regex("""madeProgress\s*=\s*BackfillReChainDecision\.madeProgress\(""")
        assertTrue(shared.containsMatchIn("madeProgress = BackfillReChainDecision.madeProgress(processed, passWorked)"))
        assertFalse(shared.containsMatchIn("madeProgress = processed > 0 || passWorked > 0"))

        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        val code = java.io.File(root, "com/voxmachinaaudio/player/data/loudness/scan/BackfillWorker.kt").readLines()
            .filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("\n")
        assertTrue("doWork uses the shared function", shared.containsMatchIn(code))
        assertFalse("no local copy of the expression", Regex("""processed\s*>\s*0\s*\|\|""").containsMatchIn(code))
    }
}
