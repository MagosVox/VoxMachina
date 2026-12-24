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

import androidx.room.Room
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Composition integration test — Rite of the Unbidden Level, Gate 2 Veritas
 * fixup batch ([P0], Logis + Scrutator convergent). `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.1-§6.4, §13 G2, INV-5, INV-12,
 * INV-14, INV-16, §16.
 *
 * **Exercises the REAL entrypoint end to end:**
 * `QueueDomainScanner.ScannerController.start()` -> governor admission
 * ([ScanGovernor.decide]) -> `workerLoop` workers draining the fan-out via
 * the shared `WorkListCursor` -> cache-first miss
 * ([com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.findBySongId])
 * -> broker claim ([LoudnessDecodeBroker.tryClaimForScan]) -> decode (a
 * controllable fake, see [scriptedDecoderFactory]) -> commit-time anchor
 * revalidation -> a REAL in-memory-Room
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.upsert]
 * with [LoudnessProvenance.SCANNED] asserted as the boundary effect.
 *
 * **The only substituted piece is [LoudnessMeasurementDecoder]'s decode
 * BODY** (via the `open fun measure`/`open fun cancel` seam added for
 * exactly this purpose — see that class's KDoc). Every other link in the
 * chain — `QueueDomainScanner`, `LoudnessDecodeBroker`, `ScanGovernor`,
 * `QueueOrderPublisher`, `SongDao`, `LoudnessMeasurementDao` — is the real
 * production class, wired exactly as a future G5 activation site would wire
 * it. This is what closes the P0: the assembled machinery has genuinely RUN,
 * not merely been unit-tested piece-by-piece.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
// A sandbox of its own (the extra instrumented package): in a sandbox shared with legacy-mode SQLite classes this
// native-mode class has failed whole, its connections still bound to the legacy shadow.
@Config(sdk = [33], instrumentedPackages = ["com.voxmachinaaudio.player.data.loudness.scan"])
// Rite of the Unstranded Witness, Gate 1 — this suite's Path-B tap-level
// exclusion test exercises the REAL EnrichmentFingerprintTapWiring ->
// EnrichmentFingerprintRecorder.recordOutcome -> PendingEnrichmentDao chain
// against a real in-memory Room database, hitting
// recordFingerprintAndAdvance/recordFingerprintFailureAndAdvance's own
// INSERT...ON CONFLICT DO UPDATE statements — Robolectric's default LEGACY
// SQLite shadow cannot parse those (see
// EnrichmentFingerprintPassCompositionTest's own comment for the full
// rationale).
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class QueueDomainScannerCompositionTest {

    private lateinit var db: AppDatabase
    private val scanJobs = kotlinx.coroutines.Job()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        cancelAndJoinScanJobs(scanJobs)
        if (::db.isInitialized) db.close()
        // Ordering-flake cure (pairs with the identical fix in the sibling
        // QueueDomainScannerTest): @Before's Dispatchers.setMain() must be
        // undone here, or the leaked UnconfinedTestDispatcher survives as
        // the global Dispatchers.Main delegate into whichever test class the
        // JVM happens to run next — order-dependent, since it only manifests
        // when this class runs before a suite that reads Dispatchers.Main
        // without first installing its own test dispatcher.
        Dispatchers.resetMain()
    }

    private fun song(id: Long, title: String = "Title $id"): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
    )

    private fun admittedInputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = false,
        batteryLevelPercent = 80,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    private fun queueSnapshot(songIds: List<Long>, currentDisplayIndex: Int, generation: Long = 1L): QueueSnapshot {
        val entries = songIds.mapIndexed { i, id ->
            QueueDisplayEntry(i, i, id, OneFilePlaybackRequest(id = id, uriString = "content://stub/$id", displayName = "T$id"))
        }
        return QueueSnapshot(
            currentIndex = currentDisplayIndex,
            queueSize = songIds.size,
            currentTrack = entries.getOrNull(currentDisplayIndex)?.request,
            nextTrack = null,
            previousTrack = null,
            repeatMode = RepeatMode.OFF,
            shuffleMode = ShuffleMode.OFF,
            transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT,
            prewarmState = "Idle",
            transitionFeasibility = null,
            lastCommitPath = null,
            currentGeneration = generation,
            displayOrder = entries,
            currentDisplayIndex = currentDisplayIndex,
        )
    }

    private data class DecodeScript(
        val totalSteps: Int = 4,
        val stepMs: Long = 5L,
        val resultLufs: Double = -18.0,
        val resultTruePeak: Double = -1.0,
    )

    /**
     * Returns a `decoderFactory: () -> LoudnessMeasurementDecoder` — the
     * exact constructor parameter shape [QueueDomainScanner] wires — that
     * produces a [LoudnessMeasurementDecoder] test double overriding both
     * `measure` and `cancel` together (mandatory per that class's KDoc; a
     * fake overriding only one would never be reachable through
     * [QueueDomainScanner]'s real `decoder.cancel()` call sites). Per-songId
     * behavior is controllable via [scriptFor]:
     *  - Each `measure()` call loops for [DecodeScript.totalSteps], sleeping
     *    [DecodeScript.stepMs] and invoking the real `onProgress` callback
     *    with an increasing fraction, checking its own cancellation flag
     *    between steps — mirroring the real decoder's per-slice
     *    cancellation-observation cadence exactly.
     *  - A cancelled decode returns null (matches
     *    [LoudnessMeasurementDecoder.measure]'s real whole-file-only
     *    contract — INV-13: no partial result is ever returned).
     *
     * [QueueDomainScanner]'s real `decoderFactory` is a zero-arg factory (in
     * production, `measureOne` calls it fresh per attempt and only THEN
     * calls `.measure(uriString = song.uri, ...)` — the factory itself
     * never sees which songId it is being used for). To keep the fake's
     * per-songId script addressable without changing that production
     * signature, the songId is recovered from `measure()`'s own `uriString`
     * argument (this suite's fixtures uniformly use the
     * `content://stub/$id` convention, so parsing the trailing segment back
     * to a `Long` is exact, not a heuristic).
     */
    private fun scriptedDecoderFactory(
        scriptFor: (Long) -> DecodeScript,
        onStepObserved: ((songId: Long, step: Int) -> Unit)? = null,
    ): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
            private val cancelledFlag = java.util.concurrent.atomic.AtomicBoolean(false)

            override fun cancel() {
                cancelledFlag.set(true)
            }

            override fun measure(
                uriString: String,
                displayName: String,
                requestMimeType: String?,
                producerPriority: Int,
                requestCompressionType: String?,
                durationMs: Long,
                onProgress: (Float) -> Unit,
                fingerprintTap: com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap?,
                tempoTap: com.voxmachinaaudio.player.data.loudness.TempoDecodeTap?,
            ): Result? {
                val songId = uriString.substringAfterLast("/").toLong()
                val script = scriptFor(songId)
                for (step in 1..script.totalSteps) {
                    if (cancelledFlag.get()) return null
                    Thread.sleep(script.stepMs)
                    if (cancelledFlag.get()) return null
                    val fraction = (step.toFloat() / script.totalSteps.toFloat()).coerceIn(0f, 0.99f)
                    onStepObserved?.invoke(songId, step)
                    onProgress(fraction)
                }
                if (cancelledFlag.get()) return null
                return Result(integratedLufs = script.resultLufs, truePeakDbtp = script.resultTruePeak, lowBand = FAKE_LOW_BAND)
            }
        }
    }

    private fun makeScanner(
        songIds: List<Long>,
        currentDisplayIndex: Int,
        broker: LoudnessDecodeBroker = LoudnessDecodeBroker(),
        scriptFor: (Long) -> DecodeScript = { DecodeScript() },
        onStepObserved: ((songId: Long, step: Int) -> Unit)? = null,
        workerCount: Int = 2,
        consultFailureLedger: Boolean = false,
        // Rite of the Elected Ground, G1 P0 remediation test seam — real DAOs
        // when requested, wired exactly like [LoudnessAcquisitionController]'s
        // own production construction, so the tap-level folder-exclusion gate
        // is exercised through the REAL Path B entrypoint end to end.
        wireEnrichment: Boolean = false,
    ): QueueDomainScanner {
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = queueSnapshot(songIds, currentDisplayIndex)))
        val publisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Default))
        return QueueDomainScanner(
            queueOrderPublisher = publisher,
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            decoderFactory = scriptedDecoderFactory(scriptFor, onStepObserved),
            broker = broker,
            governorInputs = ::admittedInputs,
            workerCount = { workerCount },
            // Remediation Wave 2 [P2] cure (item 9) test seam — real DAO
            // when requested, so `parked` rows are genuinely consulted
            // through the same in-memory Room instance every other
            // assertion in this suite reads/writes.
            failureDao = if (consultFailureLedger) db.loudnessScanFailureDao() else null,
            pendingEnrichmentDao = if (wireEnrichment) db.pendingEnrichmentDao() else null,
            enrichmentEnabledProvider = if (wireEnrichment) ({ true }) else ({ false }),
            excludedFingerprintFolderDao = if (wireEnrichment) db.excludedFingerprintFolderDao() else null,
            // Rite of the Released Measure G3b (I19): the re-anchor debounce reads an injected monotonic clock whose
            // production default is android.os.SystemClock.elapsedRealtime. Under Robolectric that clock is frozen, so
            // the debounce would never elapse against this suite's real-time workers; a real monotonic clock is injected.
            elapsedRealtime = { System.nanoTime() / 1_000_000L },
        )
    }

    /** Waits (polling) up to [timeoutMs] for [predicate] to become true —
     *  used instead of a fixed sleep so this suite's assertions are robust
     *  to real thread-scheduling variance across CI machines. `suspend`
     *  (not a plain blocking loop) so [predicate] may call the real
     *  `suspend fun` DAO methods directly — this suite deliberately uses
     *  [kotlinx.coroutines.runBlocking], not `runTest`'s virtual-time
     *  dispatcher, because the scanner's workers run on a REAL
     *  [Dispatchers.Default] pool with REAL `Thread.sleep` inside the fake
     *  decoder — a virtual-time test dispatcher has no meaningful
     *  relationship to that real concurrency and would not "run" the
     *  composition under test at all. */
    private suspend fun awaitUntil(timeoutMs: Long = 5_000L, intervalMs: Long = 20L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            kotlinx.coroutines.delay(intervalMs)
        }
        assertTrue("condition not met within ${timeoutMs}ms", predicate())
    }

    // =========================================================================
    // (a) two workers converge on the fan-out order with work-stealing, no
    // double-serve, no skip — REAL upsert as the boundary effect.
    // =========================================================================

    @Test
    fun `ScannerController_start drives two real workers through the full chain to a real store write per track`() = kotlinx.coroutines.runBlocking {
        val songIds = (1L..8L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val scanner = makeScanner(songIds = songIds, currentDisplayIndex = 4, scriptFor = { DecodeScript(totalSteps = 2, stepMs = 2L) }, workerCount = 2)
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

        controller.start()
        try {
            awaitUntil(timeoutMs = 10_000L) {
                songIds.all { db.loudnessMeasurementDao().findBySongId(it) != null }
            }
        } finally {
            controller.stop()
        }

        for (id in songIds) {
            val row = db.loudnessMeasurementDao().findBySongId(id)
            assertTrue("songId=$id must have a stored row", row != null)
            assertEquals(LoudnessProvenance.SCANNED, row!!.provenance)
            assertEquals(-18.0, row.integratedLufs, 0.0)
            // The queue scan's writer carries every low-band scan scalar the pass measured (schema v41).
            assertEquals(FAKE_LOW_BAND.lowPeakDbtp, row.lowPeakDbtp!!, 0.0)
            assertEquals(FAKE_LOW_BAND.sourceEnvelopePeakDbtp!!, row.sourceEnvelopePeakDbtp!!, 0.0)
            assertEquals(FAKE_LOW_BAND.shelfLowCross!!, row.shelfLowCross!!, 0.0)
            assertEquals(FAKE_LOW_BAND.shelfLowPower!!, row.shelfLowPower!!, 0.0)
            assertEquals(FAKE_LOW_BAND.shelfLoudnessCross!!, row.shelfLoudnessCross!!, 0.0)
            assertEquals(FAKE_LOW_BAND.shelfLoudnessPower!!, row.shelfLoudnessPower!!, 0.0)
        assertEquals(FAKE_LOW_BAND.emptyBand40Db!!, row.emptyBand40Db!!, 0.0)
        assertEquals(FAKE_LOW_BAND.synthBand40Db!!, row.synthBand40Db!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingPeakDbtp, row.shapingPeakDbtp!!, 0.0)
        assertEquals(FAKE_LOW_BAND.bandReferenceDb!!, row.bandReferenceDb!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingLoudnessCross!!, row.shapingLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingShelfLoudnessCross!!, row.shapingShelfLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingLoudnessPower!!, row.shapingLoudnessPower!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperPeakDbtp!!, row.upperPeakDbtp!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperLoudnessCross!!, row.upperLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperShelfLoudnessCross!!, row.upperShelfLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperShapingLoudnessCross!!, row.upperShapingLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperLoudnessPower!!, row.upperLoudnessPower!!, 0.0)
        }
    }

    // =========================================================================
    // (a′) stale-measurement bypass — Rite of the True Boundary, G1: the
    // scanner's cache-first lookup (measureOne) skips a row only when it
    // does NOT carry a sample peak; a pre-cutoff row is re-measured through
    // the same real chain and overwritten in place. Mirrors
    // BackfillWorkerCompositionTest's stale-lane pair for the queue domain.
    // =========================================================================

    private fun measurement(
        songId: Long,
        measuredAtMs: Long,
        truePeakDbtp: Double,
        lowBand: com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars? = STORED_LOW_BAND,
    ) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = "x|y|0",
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        integratedLufs = -20.0,
        truePeakDbtp = truePeakDbtp,
        measuredAtMs = measuredAtMs,
        provenance = LoudnessProvenance.SCANNED,
        // A current row carries the Tempered Foundation's low-band scan scalars (schema v41); without them it is
        // stale (LoudnessMeasurementEntity.lacksLowBandScalars) and re-measured once.
        lowBandLevelDb = lowBand?.lowBandLevelDb,
        lowCornerHz = lowBand?.cornerHz,
        lowPeakDbtp = lowBand?.lowPeakDbtp,
        sourceEnvelopePeakDbtp = lowBand?.sourceEnvelopePeakDbtp,
        scanSampleRateHz = lowBand?.scanSampleRateHz,
        shelfLowCross = lowBand?.shelfLowCross,
        shelfLowPower = lowBand?.shelfLowPower,
        shelfLoudnessCross = lowBand?.shelfLoudnessCross,
        shelfLoudnessPower = lowBand?.shelfLoudnessPower,
        emptyBand40Db = lowBand?.emptyBand40Db,
        emptyBand50Db = lowBand?.emptyBand50Db,
        emptyBand63Db = lowBand?.emptyBand63Db,
        emptyBand80Db = lowBand?.emptyBand80Db,
        synthBand40Db = lowBand?.synthBand40Db,
        synthBand50Db = lowBand?.synthBand50Db,
        synthBand63Db = lowBand?.synthBand63Db,
        synthBand80Db = lowBand?.synthBand80Db,
        shapingPeakDbtp = lowBand?.shapingPeakDbtp,
        bandReferenceDb = lowBand?.bandReferenceDb,
        shapingLoudnessCross = lowBand?.shapingLoudnessCross,
        shapingShelfLoudnessCross = lowBand?.shapingShelfLoudnessCross,
        shapingLoudnessPower = lowBand?.shapingLoudnessPower,
        upperPeakDbtp = lowBand?.upperPeakDbtp,
        upperLoudnessCross = lowBand?.upperLoudnessCross,
        upperShelfLoudnessCross = lowBand?.upperShelfLoudnessCross,
        upperShapingLoudnessCross = lowBand?.upperShapingLoudnessCross,
        upperLoudnessPower = lowBand?.upperLoudnessPower,
    )

    /**
     * TA1 (what tested): Inserts one queued song with a measurement row
     *   dated 0L (pre-cutoff, truePeakDbtp −3.01) and runs the REAL
     *   ScannerController.start() -> workerLoop -> measureOne chain with a
     *   fake decoder scripted to return −18 LUFS / +0.08 dBTP; asserts the
     *   song was decoded exactly once, and the row afterwards exists under
     *   the same primary key with truePeakDbtp +0.08, integratedLufs −18,
     *   measuredAtMs ≥ TRUE_PEAK_CUTOFF_MS, provenance SCANNED, and
     *   carriesSamplePeak() false — overwritten in place.
     * TA2 (user-observable): A track in the listening queue that was
     *   measured before the cure gets its true peak corrected while the
     *   queue is being scanned, without waiting for the library-wide
     *   backfill; its normalization figure is never blank in the meantime
     *   because the old row stands until the new one replaces it.
     * TA3 (semantics): Preserves §6 G1 (Rite of the True Boundary): every
     *   cache-first writer, QueueDomainScanner included, bypasses the
     *   cache for a row that carries a sample peak and overwrites it IN
     *   PLACE, never delete-then-measure; the re-measured row leaves the
     *   stale lane (standing predicate).
     */
    @Test
    fun `a stale sample-peak row in the queue is re-measured and overwritten in place`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessMeasurementDao().upsert(measurement(songId = 1L, measuredAtMs = 0L, truePeakDbtp = -3.01))
        assertTrue(db.loudnessMeasurementDao().findBySongId(1L)!!.carriesSamplePeak())

        val decodeStarts = ConcurrentHashMap<Long, AtomicInteger>()
        val scanner = makeScanner(
            songIds = listOf(1L),
            currentDisplayIndex = 0,
            scriptFor = { DecodeScript(totalSteps = 2, stepMs = 2L, resultLufs = -18.0, resultTruePeak = 0.08) },
            onStepObserved = { songId, step -> if (step == 1) decodeStarts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            workerCount = 1,
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

        controller.start()
        try {
            awaitUntil(timeoutMs = 10_000L) {
                db.loudnessMeasurementDao().findBySongId(1L)?.let { it.measuredAtMs >= LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS } == true
            }
        } finally {
            controller.stop()
        }

        assertEquals("the stale row must be decoded exactly once", 1, decodeStarts[1L]?.get() ?: 0)
        val row = db.loudnessMeasurementDao().findBySongId(1L)
        assertTrue("the row must still exist after the re-measure", row != null)
        assertEquals(0.08, row!!.truePeakDbtp, 0.0)
        assertEquals(-18.0, row.integratedLufs, 0.0)
        assertEquals(LoudnessProvenance.SCANNED, row.provenance)
        assertFalse("re-measured row must leave the stale lane", row.carriesSamplePeak())
    }

    /**
     * TA1 (what tested): Inserts two queued songs — song 1 at display index
     *   0 with a measurement row dated AT TRUE_PEAK_CUTOFF_MS (a post-cure
     *   row, truePeakDbtp −2.0) and song 2 at display index 1 as the CURRENT
     *   track, with NO row (the liveness sentinel). QueueFanOut.computeOrder
     *   queues the current track LAST (INV-5), so the single worker's
     *   fan-out order is [song 1 (BACKWARD), song 2 (CURRENT)]; the test
     *   asserts that exact order via currentWorkList() BEFORE starting,
     *   then runs the REAL ScannerController.start() -> workerLoop ->
     *   measureOne chain with one worker and waits until the sentinel's row
     *   exists. Because the sentinel is the LAST position in the order, its
     *   row proves the worker was alive, admitted by the governor, and had
     *   already visited song 1; THEN the test asserts song 1 was decoded
     *   zero times and its row is unchanged field for field. Had the
     *   sentinel sat first in the order, its row would prove nothing about
     *   song 1 (stop() could cancel the worker before reaching it) and the
     *   zero-decode assertion could pass vacuously.
     * TA2 (user-observable): A queued track whose true peak is already the
     *   Annex 2 figure costs nothing to scan again — no decode runs, no
     *   battery is spent, and its stored figure is left exactly as it was,
     *   while the unmeasured track beside it is measured as usual.
     * TA3 (semantics): Preserves §6.3 cache-first (Rite of the Unbidden
     *   Level) as narrowed by §6 G1 (Rite of the True Boundary): a row that
     *   does not carry a sample peak is skipped before any decode; the
     *   stale lane is the ONLY exception to cache-first.
     */
    @Test
    fun `a fresh row in the queue is skipped by the cache-first lookup`() = kotlinx.coroutines.runBlocking {
        val freshId = 1L
        val sentinelId = 2L
        db.songDao().upsert(listOf(song(freshId), song(sentinelId)))
        val fresh = measurement(songId = freshId, measuredAtMs = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS, truePeakDbtp = -2.0)
        db.loudnessMeasurementDao().upsert(fresh)
        assertFalse(fresh.carriesSamplePeak())
        assertTrue(db.loudnessMeasurementDao().findBySongId(sentinelId) == null)

        // The sentinel is the CURRENT track (display index 1); the fresh row
        // sits on its backward side (display index 0). INV-5 queues the
        // current track LAST, so the fan-out order is [fresh, sentinel].
        val songIds = listOf(freshId, sentinelId)
        val sentinelDisplayIndex = 1
        val decodeStarts = ConcurrentHashMap<Long, AtomicInteger>()
        val scanner = makeScanner(
            songIds = songIds,
            currentDisplayIndex = sentinelDisplayIndex,
            scriptFor = { DecodeScript(totalSteps = 2, stepMs = 2L) },
            onStepObserved = { songId, step -> if (step == 1) decodeStarts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            workerCount = 1,
        )
        // Commit the same snapshot the publisher will deliver and assert the
        // computed order explicitly (sibling idiom: forceAnchorForTest +
        // currentWorkList) — the sentinel-as-liveness-proof below rests on
        // the sentinel being visited LAST.
        scanner.forceAnchorForTest(
            QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = sentinelDisplayIndex),
        )
        assertEquals(
            "fan-out order must visit the fresh row first and the sentinel (current track) last — INV-5",
            listOf(
                QueueFanOut.Position(0, QueueFanOut.Direction.BACKWARD),
                QueueFanOut.Position(sentinelDisplayIndex, QueueFanOut.Direction.CURRENT),
            ),
            scanner.currentWorkList(),
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

        controller.start()
        try {
            // Liveness sentinel — the single worker drains the fan-out in
            // the order asserted above (song 1 BACKWARD first, song 2
            // CURRENT last, INV-5), so a stored row for song 2 proves the
            // worker ran AND had already visited song 1 — the cache-first
            // skip had to happen before the sentinel was even claimed. A
            // bare delay would pass vacuously if the scanner never started,
            // and a sentinel visited FIRST would prove nothing about song 1.
            awaitUntil(timeoutMs = 10_000L) {
                db.loudnessMeasurementDao().findBySongId(sentinelId) != null
            }
        } finally {
            controller.stop()
        }

        assertEquals("the sentinel must be decoded exactly once", 1, decodeStarts[sentinelId]?.get() ?: 0)
        assertEquals("a fresh row must never reach the decoder", 0, decodeStarts[freshId]?.get() ?: 0)
        assertEquals(fresh, db.loudnessMeasurementDao().findBySongId(freshId))
    }

    @Test
    fun `two workers never both write the same songId twice — no duplicate decode of one file`() = kotlinx.coroutines.runBlocking {
        val songIds = (1L..12L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val decodesPerSong = ConcurrentHashMap<Long, AtomicInteger>()
        val scanner = makeScanner(
            songIds = songIds,
            currentDisplayIndex = 6,
            scriptFor = { DecodeScript(totalSteps = 2, stepMs = 2L) },
            onStepObserved = { songId, step ->
                if (step == 1) decodesPerSong.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet()
            },
            workerCount = 2,
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

        controller.start()
        try {
            awaitUntil(timeoutMs = 10_000L) {
                songIds.all { db.loudnessMeasurementDao().findBySongId(it) != null }
            }
        } finally {
            controller.stop()
        }

        for (id in songIds) {
            assertEquals("songId=$id must be decoded exactly once (INV-12)", 1, decodesPerSong[id]?.get() ?: 0)
        }
    }

    // =========================================================================
    // Remediation Wave 2 [P2] cure (item 9) — a PARKED songId (INV-17,
    // LoudnessScanFailureDao.parked = true) must never be re-decoded by the
    // queue-domain scanner, mirroring BACKFILL's own parked exclusion.
    // =========================================================================

    @Test
    fun `a parked songId is never decoded by the scanner — INV-17 parity with BACKFILL`() = kotlinx.coroutines.runBlocking {
        val songIds = listOf(1L, 2L, 3L)
        for (id in songIds) db.songDao().upsert(listOf(song(id)))
        // Park songId=2 exactly as BackfillWorker's own retry-parking call
        // site would after FAILURE_PARK_THRESHOLD failures.
        db.loudnessScanFailureDao().upsert(
            com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity(
                songId = 2L,
                failCount = com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD,
                lastFailedAtMs = 0L,
                parked = true,
            ),
        )

        val decodesPerSong = ConcurrentHashMap<Long, AtomicInteger>()
        val scanner = makeScanner(
            songIds = songIds,
            currentDisplayIndex = 0,
            scriptFor = { DecodeScript(totalSteps = 1, stepMs = 1L) },
            onStepObserved = { songId, _ -> decodesPerSong.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            workerCount = 2,
            consultFailureLedger = true,
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

        controller.start()
        try {
            // Non-parked songIds converge normally; wait on those two only.
            awaitUntil(timeoutMs = 10_000L) {
                db.loudnessMeasurementDao().findBySongId(1L) != null &&
                    db.loudnessMeasurementDao().findBySongId(3L) != null
            }
            // Grace window — if the parked songId WERE going to be
            // (wrongly) decoded, it would have started well within this
            // window given the other two already converged.
            kotlinx.coroutines.delay(200)
        } finally {
            controller.stop()
        }

        assertTrue(
            "the parked songId=2 must NEVER be decoded — INV-17's parking discipline " +
                "now extends to the scanner, not just BACKFILL",
            (decodesPerSong[2L]?.get() ?: 0) == 0,
        )
        assertTrue(
            "the parked songId=2 must never gain a loudness_measurements row either",
            db.loudnessMeasurementDao().findBySongId(2L) == null,
        )
    }

    // =========================================================================
    // Rite of the Elected Ground, G1 P0 remediation (Scrutator) — Path B
    // never consulted FingerprintCandidateDao's own SQL folder-exclusion
    // filter (that filter guards only EnrichmentFingerprintWorker's own
    // work-list query, unreachable from this scanner's decode-tap ride-along).
    // Proves the tap-level admission gate closes it: an excluded-folder
    // songId still gets its FREE loudness measurement (the scan itself is
    // completely unaffected — fault isolation), but never gains a
    // pending_enrichment row, exactly as if enrichment were off for that one
    // song.
    // =========================================================================

    @Test
    fun `an excluded-folder songId is loudness-measured but never fingerprinted — Path B tap-level gate closes the P0`() =
        kotlinx.coroutines.runBlocking {
            val excludedId = 1L
            val inScopeId = 2L
            db.songDao().upsert(
                listOf(
                    song(excludedId).copy(canonicalLocation = "/storage/x/Private/track1"),
                    song(inScopeId).copy(canonicalLocation = "/storage/x/Music/track2"),
                ),
            )
            db.excludedFingerprintFolderDao().exclude(
                com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity(
                    folderPath = "/storage/x/Private",
                ),
            )

            val scanner = makeScanner(
                songIds = listOf(excludedId, inScopeId),
                currentDisplayIndex = 0,
                scriptFor = { DecodeScript(totalSteps = 1, stepMs = 1L) },
                workerCount = 2,
                wireEnrichment = true,
            )
            val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

            controller.start()
            try {
                awaitUntil(timeoutMs = 10_000L) {
                    db.loudnessMeasurementDao().findBySongId(excludedId) != null &&
                        db.loudnessMeasurementDao().findBySongId(inScopeId) != null &&
                        // the fingerprint row is written after the loudness row
                        db.pendingEnrichmentDao().findBySongId(inScopeId) != null
                }
            } finally {
                controller.stop()
            }

            assertTrue(
                "the excluded-folder song must still get its ordinary loudness measurement — " +
                    "the folder exclusion governs fingerprinting ONLY, never the loudness scan itself",
                db.loudnessMeasurementDao().findBySongId(excludedId) != null,
            )
            assertTrue(
                "songId=$excludedId sits under the excluded folder — it must NEVER gain a " +
                    "pending_enrichment row via this scanner's tap ride-along (the P0 this gate closes)",
                db.pendingEnrichmentDao().findBySongId(excludedId) == null,
            )
            assertTrue(
                "songId=$inScopeId is outside the excluded folder and enrichment is admitted — " +
                    "it MUST be fingerprinted, proving the gate is scoped, not a blanket denial",
                db.pendingEnrichmentDao().findBySongId(inScopeId) != null,
            )
        }

    // =========================================================================
    // (b) re-anchor mid-run abandons a low-progress in-flight decode and lets
    // a high-progress one finish — ProgressGate honored through real wiring.
    // =========================================================================

    @Test
    fun `re-anchor mid-run abandons a low-progress in-flight decode — no store write for it`() = kotlinx.coroutines.runBlocking {
        // Track 99 is deliberately made SLOW (many steps) so it is still
        // early-progress when the re-anchor lands; everything else is fast.
        val songIds = listOf(1L, 99L, 2L)
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val scanner = makeScanner(
            songIds = songIds,
            currentDisplayIndex = 0,
            scriptFor = { id -> if (id == 99L) DecodeScript(totalSteps = 100, stepMs = 20L) else DecodeScript(totalSteps = 1, stepMs = 1L) },
            workerCount = 2,
        )
        // Use a debounce short enough for the test to complete quickly.
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        // Force the anchor directly (bypassing the real debounce timing) so
        // the domain includes 99L to begin with.
        scanner.forceAnchorForTest(QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = 0))

        controller.start()
        try {
            // Give the slow decode a moment to start and accumulate a LITTLE
            // progress (well under the 0.5 threshold: 1-2 steps of 100).
            Thread.sleep(80L)

            // Re-anchor to a queue that no longer contains 99L — domain-exit
            // below the progress threshold must abandon it.
            scanner.forceAnchorForTest(
                QueueOrderSnapshot(playOrderSongIds = listOf(1L, 2L), generation = 2L, currentDisplayIndex = 0),
            )

            awaitUntil(timeoutMs = 10_000L) {
                db.loudnessMeasurementDao().findBySongId(1L) != null &&
                    db.loudnessMeasurementDao().findBySongId(2L) != null
            }
            // Give the abandoned decode a moment to actually observe
            // cancellation and return (it checks every stepMs=20ms).
            Thread.sleep(200L)
        } finally {
            controller.stop()
        }

        assertTrue(
            "the low-progress, domain-exited track must NOT have a store row (abandoned, not completed)",
            db.loudnessMeasurementDao().findBySongId(99L) == null,
        )
    }

    @Test
    fun `re-anchor mid-run lets a high-progress in-flight decode finish and write normally`() = kotlinx.coroutines.runBlocking {
        val songIds = listOf(1L, 99L, 2L)
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        // 99L is slow enough to still be in-flight at re-anchor time, but
        // this test lets it run PAST the 50% threshold before re-anchoring.
        val scanner = makeScanner(
            songIds = songIds,
            currentDisplayIndex = 0,
            scriptFor = { id -> if (id == 99L) DecodeScript(totalSteps = 10, stepMs = 20L) else DecodeScript(totalSteps = 1, stepMs = 1L) },
            workerCount = 2,
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        scanner.forceAnchorForTest(QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = 0))

        controller.start()
        try {
            // 10 steps * 20ms = 200ms total; wait ~140ms (>50%, i.e. past
            // step 7 of 10) before re-anchoring 99L out of the domain.
            Thread.sleep(140L)

            scanner.forceAnchorForTest(
                QueueOrderSnapshot(playOrderSongIds = listOf(1L, 2L), generation = 2L, currentDisplayIndex = 0),
            )

            awaitUntil(timeoutMs = 10_000L) {
                db.loudnessMeasurementDao().findBySongId(99L) != null
            }
        } finally {
            controller.stop()
        }

        val row = db.loudnessMeasurementDao().findBySongId(99L)
        assertTrue("a decode past the progress threshold at domain-exit must run to completion and commit", row != null)
        assertEquals(LoudnessProvenance.SCANNED, row!!.provenance)
    }

    // =========================================================================
    // (c) generation-stale positions are discarded before acting.
    // =========================================================================

    @Test
    fun `a position claimed under a stale generation is discarded before any decode starts for it`() = kotlinx.coroutines.runBlocking {
        val songIds = (1L..6L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        val scanner = makeScanner(
            songIds = songIds,
            currentDisplayIndex = 3,
            scriptFor = { DecodeScript(totalSteps = 1, stepMs = 1L) },
            onStepObserved = { songId, _ -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            workerCount = 1,
        )
        val genBefore = scanner.currentAnchorGeneration()
        scanner.forceAnchorForTest(QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = 3))
        assertTrue(scanner.currentAnchorGeneration() > genBefore)

        // Immediately re-anchor again BEFORE starting the controller — the
        // work list a worker computes at loop-entry must reflect the LATEST
        // generation, never a captured-then-stale one (workerLoop's own
        // generation re-check after cursor.next()).
        scanner.forceAnchorForTest(QueueOrderSnapshot(playOrderSongIds = listOf(1L, 2L), generation = 2L, currentDisplayIndex = 0))

        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            awaitUntil(timeoutMs = 5_000L) {
                db.loudnessMeasurementDao().findBySongId(1L) != null && db.loudnessMeasurementDao().findBySongId(2L) != null
            }
            // Give any stale-generation stragglers a moment to (not) fire.
            Thread.sleep(150L)
        } finally {
            controller.stop()
        }

        // Only the LATEST generation's domain (1L, 2L) should ever be
        // measured — tracks 3L..6L (only ever present in the discarded
        // first generation) must never be decoded.
        for (staleOnlyId in listOf(3L, 4L, 5L, 6L)) {
            assertTrue(
                "songId=$staleOnlyId belonged only to a superseded generation and must never be decoded",
                db.loudnessMeasurementDao().findBySongId(staleOnlyId) == null,
            )
        }
    }

    // =========================================================================
    // (d) stop() tears down all launched children; isRunning reflects it.
    // =========================================================================

    @Test
    fun `stop tears down the observer and all worker coroutines — isRunning reflects it`() = kotlinx.coroutines.runBlocking {
        val songIds = (1L..4L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        // Deliberately slow so at least one worker is still mid-decode when stop() fires.
        val scanner = makeScanner(
            songIds = songIds,
            currentDisplayIndex = 2,
            scriptFor = { DecodeScript(totalSteps = 200, stepMs = 20L) },
            workerCount = 2,
        )
        val scope = CoroutineScope(Dispatchers.Default + scanJobs)
        val controller = scanner.ScannerController(scope)

        controller.start()
        assertTrue(controller.isRunning)
        Thread.sleep(100L) // let workers actually start decoding

        controller.stop()

        assertFalse("isRunning must reflect teardown", controller.isRunning)
        // The underlying job (and everything launched under it — the
        // observer + every worker) must be cancelled: awaiting a short grace
        // window, no NEW store writes should land after stop() (a still-running
        // worker would eventually write once its slow decode finished, since
        // the fake decoder ignores cooperative cancellation only via the
        // cancelledFlag check between steps — stop() cancels the coroutine
        // job, which is the actual teardown contract under test here, not
        // the decoder's own cancel()).
        val countAtStop = songIds.count { db.loudnessMeasurementDao().findBySongId(it) != null }
        Thread.sleep(500L)
        val countAfterGrace = songIds.count { db.loudnessMeasurementDao().findBySongId(it) != null }
        assertEquals(
            "no further store writes may land after stop() tears down the worker coroutines",
            countAtStop,
            countAfterGrace,
        )
    }

    @Test
    fun `a second start after stop re-derives cleanly (INV-14) — no leftover state from the prior run`() = kotlinx.coroutines.runBlocking {
        val songIds = listOf(1L, 2L)
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val scanner = makeScanner(songIds = songIds, currentDisplayIndex = 0, scriptFor = { DecodeScript(totalSteps = 1, stepMs = 1L) }, workerCount = 1)
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

        controller.start()
        awaitUntil(timeoutMs = 10_000L) { songIds.all { db.loudnessMeasurementDao().findBySongId(it) != null } }
        controller.stop()
        assertFalse(controller.isRunning)

        // Start again — must not throw, must not double-fire, must simply
        // find everything already cached (cache-first) and idle.
        controller.start()
        assertTrue(controller.isRunning)
        Thread.sleep(100L)
        controller.stop()
        assertFalse(controller.isRunning)
    }

    // =========================================================================
    // (f) Remediation Wave 1 [P0] — worker loops (and the blocking decode
    // inside them) must not run on Dispatchers.Main. The production scope is
    // viewModelScope (Main.immediate); this test installs a controllable Main
    // test dispatcher and asserts the fake decoder observes a DIFFERENT
    // thread than the one Main.immediate would have used — proving
    // ScannerController.start()'s Dispatchers.IO hop actually takes effect,
    // not merely that it compiles.
    // =========================================================================

    @Test
    fun `ScannerController_start hops worker loops off Dispatchers Main — the decode never runs on the Main thread`() = kotlinx.coroutines.runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val songIds = listOf(1L, 2L)
            for (id in songIds) db.songDao().upsert(listOf(song(id)))

            val observedThreads = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()
            val scanner = makeScanner(
                songIds = songIds,
                currentDisplayIndex = 0,
                scriptFor = { DecodeScript(totalSteps = 1, stepMs = 1L) },
                onStepObserved = { _, _ -> observedThreads.add(Thread.currentThread()) },
                workerCount = 1,
            )

            // The production shape: a scope whose context IS Main.immediate,
            // exactly as viewModelScope resolves (PlaybackViewModel.kt) — if
            // ScannerController.start() did NOT hop dispatchers, the worker
            // loop (and this decode) would run inline on the calling
            // (test/Main) thread under an unconfined/immediate dispatcher.
            val mainThread = Thread.currentThread()
            val controller = scanner.ScannerController(
                CoroutineScope(Dispatchers.Main.immediate + scanJobs),
            )

            controller.start()
            try {
                awaitUntil(timeoutMs = 10_000L) {
                    songIds.all { db.loudnessMeasurementDao().findBySongId(it) != null }
                }
            } finally {
                controller.stop()
            }

            assertTrue("the decode must have run on at least one thread", observedThreads.isNotEmpty())
            assertTrue(
                "the blocking decode must NEVER run on the calling/Main thread " +
                    "(observed=$observedThreads, main=$mainThread) — a bare " +
                    "scope.launch with no dispatcher argument would have run it " +
                    "inline here, reproducing the main-thread-decode P0",
                observedThreads.none { it === mainThread },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * TA1 (what tested): Inserts one queued DSD song (mime audio/dsf) with a measurement row dated TRUE_PEAK_CUTOFF_MS (after the true-peak cure, before the DSD cutoff) and runs the REAL ScannerController.start() ->
     *   workerLoop -> measureOne chain with a fake decoder scripted to return -18 LUFS / +0.08 dBTP; asserts the song was decoded exactly once (the cache-first lookup asked the SONG whether it is DSD and did not skip it)
     *   and the row was overwritten in place (+0.08 dBTP, -18 LUFS, stamp advanced).
     * TA2 (user-observable): A DSD track in the listening queue whose stored loudness came from the old decimator is re-measured while the queue is scanned, without waiting for the library-wide backfill.
     * TA3 (semantics): F-UD-M (Rite of the Unfolded Descent G2-A: both cache-first sites learn which songs are DSD; QueueDomainScanner:418); the stale lane re-measures in place.
     */
    @Test
    fun `a stale DSD row in the queue is re-measured and overwritten in place`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L).copy(mimeType = "audio/dsf")))
        db.loudnessMeasurementDao().upsert(measurement(songId = 1L, measuredAtMs = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS, truePeakDbtp = -2.0))

        val decodeStarts = ConcurrentHashMap<Long, AtomicInteger>()
        val scanner = makeScanner(
            songIds = listOf(1L),
            currentDisplayIndex = 0,
            scriptFor = { DecodeScript(totalSteps = 2, stepMs = 2L, resultLufs = -18.0, resultTruePeak = 0.08) },
            onStepObserved = { songId, step -> if (step == 1) decodeStarts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            workerCount = 1,
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))

        controller.start()
        try {
            awaitUntil(timeoutMs = 10_000L) {
                db.loudnessMeasurementDao().findBySongId(1L)?.let { it.measuredAtMs > LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS } == true
            }
        } finally {
            controller.stop()
        }

        assertEquals("the stale DSD row must be decoded exactly once", 1, decodeStarts[1L]?.get() ?: 0)
        val row = db.loudnessMeasurementDao().findBySongId(1L)!!
        assertEquals(0.08, row.truePeakDbtp, 0.0)
        assertEquals(-18.0, row.integratedLufs, 0.0)
    }

    private companion object LowBand {
        /** What the fake decoder reports, distinct from what a stored current row carries. */
        val FAKE_LOW_BAND = com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars(lowBandLevelDb = -4.5, cornerHz = 50.0, lowPeakDbtp = -7.25, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100, shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25, emptyBand40Db = -9.0, emptyBand50Db = -2.0, emptyBand63Db = 1.0, emptyBand80Db = 0.5, synthBand40Db = -15.0, shapingPeakDbtp = 2.5, bandReferenceDb = -21.0, shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005, upperPeakDbtp = -12.0, upperLoudnessCross = 0.25, upperShelfLoudnessCross = -0.0625, upperShapingLoudnessCross = -0.03125, upperLoudnessPower = 0.25)
        val STORED_LOW_BAND = com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars(lowBandLevelDb = -6.0, cornerHz = 50.0, lowPeakDbtp = -9.0, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100, shelfLowCross = 0.5, shelfLowPower = 0.4375, shelfLoudnessCross = 0.125, shelfLoudnessPower = 0.0625, emptyBand40Db = -12.0, emptyBand50Db = -3.0, emptyBand63Db = 0.0, emptyBand80Db = 0.25, synthBand40Db = -14.0, shapingPeakDbtp = 1.5, bandReferenceDb = -23.0, shapingLoudnessCross = 0.01, shapingShelfLoudnessCross = 0.005, shapingLoudnessPower = 0.0025, upperPeakDbtp = -13.0, upperLoudnessCross = 0.125, upperShelfLoudnessCross = -0.03125, upperShapingLoudnessCross = -0.015625, upperLoudnessPower = 0.125)
    }
}
