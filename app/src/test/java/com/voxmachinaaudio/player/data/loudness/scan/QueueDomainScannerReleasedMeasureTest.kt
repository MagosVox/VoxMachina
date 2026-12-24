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
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Released Measure, G1 — the queue arm's failure accounting
 * (`memory/proposed/campaign_rite_of_the_released_measure.md` §4.3; invariants I4, I5; rulings F2(a)).
 *
 * Path test: the REAL `ScannerController.start()` -> `workerLoop` -> `measureOne` chain, a real in-memory Room store
 * and failure ledger, and a decoder test double whose `measure` drives the REAL
 * [LoudnessMeasurementDecoder.runAccumulationLoop] with an injected clock, so the end reason the arm reads is the one
 * production code sets (STALLED from the fuse, CANCELLED from the cancel flag, FAILED from a throwing source) and
 * not a value the test writes. Two doubles return null / throw without touching the loop: they are the "eight
 * legacy doubles" case (a null whose reason was never set is charged as FAILED).
 *
 * Nothing here reads the real clock for a stall: the fake clock jumps a second per read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueDomainScannerReleasedMeasureTest {

    private enum class Mode { STALL, CANCEL, ABANDON, LOOP_FAIL, NULL_UNSET, MEASURED, THROW, THROW_CANCELLATION }

    private lateinit var db: AppDatabase
    private val scanJobs = kotlinx.coroutines.Job()
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

    /** Fired from inside the ABANDON source at read 2: the test re-anchors the queue so the track leaves the domain. */
    @Volatile private var leaveDomain: () -> Unit = {}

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

    private fun song(id: Long): SongEntity = SongEntity(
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

    private class FakeClock {
        var ns = 0L
        val reader: () -> Long = { ns }
    }

    /** One zero-frame read per fake second, never exhausted; a valve cancels after 3000 reads so a broken fuse
     *  fails an assertion (CANCELLED, not STALLED) instead of hanging the suite. */
    private class StarvingSource(
        private val clock: FakeClock,
        private val onRead: (Int) -> Unit = {},
        override val sampleRateHz: Int = 8_000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 16,
    ) : PcmFloatSource {
        var reads = 0
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            clock.ns += 1_000_000_000L
            onRead(reads)
            reads++
            return 0
        }
        override fun close() {}
    }

    /** 640 frames of signal per read (80 ms at 8 kHz), so the loop reports a small progress fraction on every slice
     *  (the song's duration is 200 s: far below the 0.5 abandon threshold). Ends cleanly after [totalReads]; if the
     *  domain-exit abandon fails to cancel the decode, the loop MEASURES and the test sees a stored row. */
    private class SignalSource(
        private val totalReads: Int,
        private val onRead: (Int) -> Unit,
        override val sampleRateHz: Int = 8_000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 16,
    ) : PcmFloatSource {
        private var reads = 0
        override val isExhausted: Boolean get() = reads >= totalReads
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            onRead(reads)
            if (reads >= totalReads) return 0
            reads++
            val frames = minOf(640, requestedFrames)
            for (i in 0 until frames * channelCount) target[i] = 0.2f * kotlin.math.sin(i * 0.05f)
            return frames
        }
        override fun close() {}
    }

    private fun decoderFactory(modeFor: (Long) -> Mode): () -> LoudnessMeasurementDecoder = {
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
                val self = this
                fun loop(source: PcmFloatSource) = runAccumulationLoop(
                    source = source,
                    displayName = displayName,
                    durationMs = durationMs,
                    onProgress = onProgress,
                    fingerprintTap = fingerprintTap,
                    onCancelledQuiesce = {},
                )
                return when (modeFor(songId)) {
                    Mode.STALL -> loop(StarvingSource(clock, onRead = { if (it >= 3_000) self.cancel() }))
                    Mode.CANCEL -> {
                        cancel()
                        loop(StarvingSource(clock))
                    }
                    Mode.ABANDON -> loop(SignalSource(totalReads = 60, onRead = { if (it == 2) leaveDomain() }))
                    Mode.LOOP_FAIL -> loop(StarvingSource(clock, onRead = { throw RuntimeException("genuine decode failure") }))
                    Mode.NULL_UNSET -> null
                    Mode.MEASURED -> Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
                    Mode.THROW -> throw IllegalStateException("decoder blew up")
                    Mode.THROW_CANCELLATION -> throw CancellationException("cooperative cancellation")
                }
            }
        }
    }

    private fun makeScanner(
        broker: LoudnessDecodeBroker = LoudnessDecodeBroker(),
        failureDao: com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao = db.loudnessScanFailureDao(),
        modeFor: (Long) -> Mode,
    ): QueueDomainScanner {
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = null))
        return QueueDomainScanner(
            queueOrderPublisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Unconfined)),
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            decoderFactory = decoderFactory(modeFor),
            broker = broker,
            governorInputs = ::admittedInputs,
            workerCount = { 1 },
            failureDao = failureDao,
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

    /** One scanner pass over [songIds] (the current track is index 0, so every other id is visited first and the
     *  current track last). Waits for [done], then a grace window in which any double charge would land. */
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

    private fun attemptsOf(id: Long) = attempts[id]?.get() ?: 0

    private suspend fun ledgerOf(id: Long) = db.loudnessScanFailureDao().findBySongId(id)

    // TA1: the real scanner chain over one queued song whose decode ends through the real loop's stall fuse
    //      (endReason STALLED); asserts exactly one decode attempt, exactly one ledger row with failCount 1, not
    //      parked, and no loudness row.
    // TA2: a track whose decode yields nothing is no longer retried forever on every re-anchor: it costs one strike,
    //      backs off, and the scanner moves on.
    // TA3: I4 (STALLED => exactly one charge) and ruling F2(a) (a stall charges like FAILED); campaign section 4.3.
    @Test
    fun `a STALLED decode is charged exactly once`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner { Mode.STALL }

        runPass(scanner, listOf(1L)) { ledgerOf(1L) != null }

        assertEquals(1, attemptsOf(1L))
        val row = ledgerOf(1L)
        assertNotNull(row)
        assertEquals("one stall is one strike", 1, row!!.failCount)
        assertFalse(row.parked)
        assertNull("a stalled decode never writes a measurement", db.loudnessMeasurementDao().findBySongId(1L))
    }

    // TA1: two decodes that end CANCELLED through the real loop (cancel() before the loop; the source starves),
    //      the same flag the real ProgressGate and the broker's onSuperseded callback set; asserts no ledger row.
    // TA2: a track the listener skipped past, or the queue dropped, is never counted against the file.
    // TA3: I4 (CANCELLED => no charge) and L2.
    @Test
    fun `a CANCELLED decode is not charged`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val scanner = makeScanner { Mode.CANCEL }

        runPass(scanner, listOf(2L, 1L)) { attemptsOf(1L) >= 1 && attemptsOf(2L) >= 1 }

        assertNull(ledgerOf(1L))
        assertNull(ledgerOf(2L))
        assertNull(db.loudnessMeasurementDao().findBySongId(1L))
    }

    // TA1: the real domain-exit abandon: a decode in flight at a low progress fraction when a re-anchor drops its
    //      song from the queue; the real ProgressGate cancels the decoder from the real onProgress callback and the
    //      real loop ends CANCELLED. Asserts no ledger row and no measurement row.
    // TA2: a track the listener removes from the queue mid-scan is not marked unreadable, and is not parked.
    // TA3: I3/I4 and L2 — "domain abandonment" is never charged (the case the retired `?: return` silently covered,
    //      now carried by the end reason); campaign section 4.3 / INV-16 (progress-gated cancellation).
    @Test
    fun `a domain-exit abandon is not charged`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val scanner = makeScanner { id -> if (id == 1L) Mode.ABANDON else Mode.MEASURED }
        leaveDomain = {
            // Song 1 leaves the live play order; the sentinel (song 2, the current track) stays.
            scanner.forceAnchorForTest(QueueOrderSnapshot(playOrderSongIds = listOf(2L), generation = 2L, currentDisplayIndex = 0))
        }

        runPass(scanner, listOf(2L, 1L)) { attemptsOf(1L) >= 1 }

        assertNull("an abandoned decode is never charged", ledgerOf(1L))
        assertNull("an abandoned decode never commits a measurement", db.loudnessMeasurementDao().findBySongId(1L))
    }

    // TA1: a decode whose source throws mid-loop with no cancel (the real loop sets FAILED); asserts one ledger row.
    // TA2: a file that genuinely cannot be decoded is charged, then parked, not retried forever.
    // TA3: I4 (FAILED => exactly one charge).
    @Test
    fun `a FAILED decode is charged exactly once`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner { Mode.LOOP_FAIL }

        runPass(scanner, listOf(1L)) { ledgerOf(1L) != null }

        assertEquals(1, attemptsOf(1L))
        assertEquals(1, ledgerOf(1L)!!.failCount)
    }

    // TA1: a double whose measure returns null and never touches endReason (the legacy test doubles: the reason is
    //      still its MEASURED default); asserts the arm charges one failure.
    // TA2: a decoder that reports nothing and returns nothing is a failed track, never a silent retry.
    // TA3: campaign section 4.2/4.3 — "a null whose reason is unset or MEASURED is treated as FAILED". This is the
    //      case every older double that returns null now falls into.
    @Test
    fun `a null result with an unset reason is charged as FAILED`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner { Mode.NULL_UNSET }

        runPass(scanner, listOf(1L)) { ledgerOf(1L) != null }

        assertEquals(1, ledgerOf(1L)!!.failCount)
    }

    // TA1: a MEASURED decode for a song that already holds one failure (backoff long elapsed); asserts the
    //      measurement row is written and the failure row is gone.
    // TA2: a file that was flaky once and then read cleanly is not left carrying a strike toward a park.
    // TA3: I4 (MEASURED => cleared) and the partial-recovery semantics of LoudnessScanFailureDao.clearOnSuccess.
    @Test
    fun `a MEASURED decode clears the failure row`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 1L, failCount = 1, lastFailedAtMs = 0L, parked = false))
        val scanner = makeScanner { Mode.MEASURED }

        runPass(scanner, listOf(1L)) { db.loudnessMeasurementDao().findBySongId(1L) != null }

        assertNull("a success clears the strike", ledgerOf(1L))
    }

    // TA1: three scanner passes over a song whose decode always stalls, the backoff window backdated between passes
    //      (as BackfillWorkerCompositionTest does, backoff timing being LoudnessRetryBackoffTest's concern); asserts
    //      failCount 1, 2, 3 after the passes and parked only after the third; then a fourth pass makes no decode
    //      attempt.
    // TA3: I5 (the third charge parks under the existing threshold) and ruling F2(a); the existing parked-row skip.
    // TA2: a track that never yields is tried a bounded number of times and then left alone: the scanner stops
    //      paying for it on every re-anchor.
    @Test
    fun `the third STALLED strike parks the track and a parked track is not decoded again`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner { Mode.STALL }
        val threshold = LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD
        assertEquals("the campaign's third strike", 3, threshold)

        for (pass in 1..threshold) {
            ledgerOf(1L)?.let { db.loudnessScanFailureDao().upsert(it.copy(lastFailedAtMs = 0L)) }
            runPass(scanner, listOf(1L)) { ledgerOf(1L)?.failCount == pass }
            val row = ledgerOf(1L)!!
            assertEquals(pass, row.failCount)
            assertEquals("parked only at the threshold (pass $pass)", pass == threshold, row.parked)
        }
        assertEquals(threshold, attemptsOf(1L))

        // A parked track is skipped by the arm; a second song proves the worker was alive.
        db.songDao().upsert(listOf(song(2L)))
        val scanner2 = makeScanner { id -> if (id == 2L) Mode.MEASURED else Mode.STALL }
        runPass(scanner2, listOf(2L, 1L)) { db.loudnessMeasurementDao().findBySongId(2L) != null }
        assertEquals("a parked track is never decoded again", threshold, attemptsOf(1L))
    }

    // TA1: song 1 holds a fresh failure row (backoff not elapsed), song 2 is the current track and is visited last
    //      as the liveness sentinel; asserts song 2 is decoded, song 1 is never decoded and its ledger row is
    //      untouched.
    // TA2: a track that just failed is left alone until its backoff has run, so a flapping file cannot burn the
    //      battery every pass.
    // TA3: I5 (the queue arm skips a non-retry-eligible track, as Backfill does); LoudnessRetryBackoff.
    @Test
    fun `a track inside its backoff window is skipped and left untouched`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val fresh = LoudnessScanFailureEntity(songId = 1L, failCount = 1, lastFailedAtMs = System.currentTimeMillis(), parked = false)
        db.loudnessScanFailureDao().upsert(fresh)
        val scanner = makeScanner { id -> if (id == 2L) Mode.MEASURED else Mode.STALL }

        runPass(scanner, listOf(2L, 1L)) { db.loudnessMeasurementDao().findBySongId(2L) != null }

        assertEquals("the sentinel was decoded", 1, attemptsOf(2L))
        assertEquals("a non-eligible track must never reach the decoder", 0, attemptsOf(1L))
        assertEquals("its ledger row is untouched", fresh, ledgerOf(1L))
    }

    // TA1: a double whose measure throws a non-cancellation exception; asserts exactly one failure row. A second
    //      double throws CancellationException; asserts no row.
    // TA2: a decoder that crashes on a file counts as a failed file (and parks it); a cooperative cancellation never
    //      does.
    // TA3: campaign section 4.3 — "a measure that throws a non-cancellation exception charges one failure, as
    //      Backfill already does"; cancellation is never charged (L2).
    @Test
    fun `a thrown measure charges once and a thrown cancellation charges nothing`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner { Mode.THROW }
        runPass(scanner, listOf(1L)) { ledgerOf(1L) != null }
        assertEquals(1, attemptsOf(1L))
        assertEquals("a thrown measure is one strike", 1, ledgerOf(1L)!!.failCount)

        db.songDao().upsert(listOf(song(2L)))
        val cancelling = makeScanner { Mode.THROW_CANCELLATION }
        runPass(cancelling, listOf(2L)) { attemptsOf(2L) >= 1 }
        assertNull("a thrown CancellationException is never a failure", ledgerOf(2L))
    }

    // TA1: song 1 is parked, song 2 holds a fresh failure (backoff not elapsed), song 3 is the current track
    //      (visited last, the liveness sentinel). The failure ledger is wrapped so that at the instant the arm reads
    //      it, the test probes whether the broker claim is held (the arm reads the ledger AFTER the claim, deviation
    //      4). Asserts: for songs 1 and 2 the claim was held at the read; afterwards the claim is free (taken and
    //      released); neither song was decoded; both ledger rows are untouched; the sentinel was decoded.
    // TA2: a parked or just-failed track never costs a decode, and never leaves a claim behind that would block an
    //      assay or a later scan of the same file.
    // TA3: campaign section 4.3 and the Fabricator's deviation 4 (the parked / backoff check sits after the claim,
    //      inside the try/finally that releases it); I5.
    @Test
    fun `a parked or backoff-ineligible track takes and releases the claim with no decode and no charge`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val parked = LoudnessScanFailureEntity(songId = 1L, failCount = 3, lastFailedAtMs = 0L, parked = true)
        val fresh = LoudnessScanFailureEntity(songId = 2L, failCount = 1, lastFailedAtMs = System.currentTimeMillis(), parked = false)
        db.loudnessScanFailureDao().upsert(parked)
        db.loudnessScanFailureDao().upsert(fresh)

        val broker = LoudnessDecodeBroker()
        val real = db.loudnessScanFailureDao()
        val claimHeldAtRead = ConcurrentHashMap<Long, Boolean>()
        val probing = object : com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao by real {
            override suspend fun findBySongId(songId: Long): LoudnessScanFailureEntity? {
                // tryClaimForScan fails iff the arm already holds the claim; if it succeeded, release at once.
                val free = broker.tryClaimForScan(songId)
                if (free) broker.releaseScanClaim(songId)
                claimHeldAtRead[songId] = !free
                return real.findBySongId(songId)
            }
        }
        val scanner = makeScanner(broker = broker, failureDao = probing) { id -> if (id == 3L) Mode.MEASURED else Mode.STALL }

        runPass(scanner, listOf(3L, 1L, 2L)) { db.loudnessMeasurementDao().findBySongId(3L) != null }

        assertEquals("the sentinel was decoded", 1, attemptsOf(3L))
        assertEquals(0, attemptsOf(1L))
        assertEquals(0, attemptsOf(2L))
        assertEquals("parked: claim held when the ledger was read", true, claimHeldAtRead[1L])
        assertEquals("backoff-ineligible: claim held when the ledger was read", true, claimHeldAtRead[2L])
        for (id in listOf(1L, 2L, 3L)) {
            assertTrue("claim for $id is free afterwards", broker.tryClaimForScan(id))
            broker.releaseScanClaim(id)
        }
        assertEquals("no charge for a parked track", parked, ledgerOf(1L))
        assertEquals("no charge for an ineligible track", fresh, ledgerOf(2L))
    }
}
