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
import kotlinx.coroutines.test.runTest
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

/**
 * [QueueDomainScanner] tests — Rite of the Unbidden Level, Gate 2.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.3, §6.4,
 * INV-5, INV-12, INV-14, §16.
 *
 * **Scope note (declared plainly).** This suite drives [QueueDomainScanner]
 * through its `internal` test seams
 * ([QueueDomainScanner.forceAnchorForTest] / [QueueDomainScanner.currentWorkList] /
 * [QueueDomainScanner.isStillInDomainForTest] / [QueueDomainScanner.currentAnchorGeneration])
 * WITHOUT running the assembled coroutine machinery
 * ([QueueDomainScanner.ScannerController]) — fan-out drive from a committed
 * anchor, domain-membership after a re-anchor, and the cache-first /
 * single-flight-broker preconditions that gate entry to a real decode. The
 * full assembled-machinery, real-`ScannerController.start()`-through-real-
 * `LoudnessMeasurementDao.upsert` composition test lives separately in
 * [QueueDomainScannerCompositionTest] (Veritas fixup batch [P0]) — this file
 * intentionally stays at the narrower unit-seam layer so the two suites'
 * failure signals stay distinguishable (a seam-layer regression here vs. an
 * integration-layer regression there).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueDomainScannerTest {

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
        // Ordering-flake cure: @Before's Dispatchers.setMain() was never
        // undone here (unlike every sibling Robolectric suite in this
        // package — QueueDomainScannerCompositionTest and the
        // PlaybackViewModel*Test family all pair setMain with resetMain).
        // A leaked UnconfinedTestDispatcher as the global Dispatchers.Main
        // delegate survives into whichever test class the JVM happens to
        // run next — order-dependent, since it only manifests when this
        // class runs before a suite that reads Dispatchers.Main without
        // first installing its own test dispatcher.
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

    private fun emptyPublisher(): QueueOrderPublisher {
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = null))
        return QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Unconfined))
    }

    private fun makeScanner(
        broker: LoudnessDecodeBroker = LoudnessDecodeBroker(),
        governorInputs: () -> ScanGovernor.ScanGovernorInputs = ::admittedInputs,
        workerCount: () -> Int = { 2 },
    ) = QueueDomainScanner(
        queueOrderPublisher = emptyPublisher(),
        songDao = db.songDao(),
        loudnessDao = db.loudnessMeasurementDao(),
        decoderFactory = { LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) },
        broker = broker,
        governorInputs = governorInputs,
        workerCount = workerCount,
    )

    private fun orderSnapshot(songIds: List<Long>, currentDisplayIndex: Int, generation: Long = 1L) =
        QueueOrderSnapshot(playOrderSongIds = songIds, generation = generation, currentDisplayIndex = currentDisplayIndex)

    // =========================================================================
    // Fan-out drive from a committed anchor (INV-5: current track last)
    // =========================================================================

    @Test
    fun `no anchor committed yet (dormant default) — currentWorkList is empty`() {
        val scanner = makeScanner()
        assertEquals(emptyList<QueueFanOut.Position>(), scanner.currentWorkList())
    }

    @Test
    fun `after forcing an anchor, currentWorkList fans out N+1, N-1, outward with current last`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(orderSnapshot(songIds = listOf(10L, 20L, 30L, 40L, 50L), currentDisplayIndex = 2))

        val order = scanner.currentWorkList()
        assertEquals(listOf(3, 1, 4, 0, 2), order.map { it.displayIndex })
        assertEquals(QueueFanOut.Direction.CURRENT, order.last().direction)
    }

    @Test
    fun `re-anchoring bumps the generation exactly once per commit`() {
        val scanner = makeScanner()
        val before = scanner.currentAnchorGeneration()
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L), 0))
        assertEquals(before + 1, scanner.currentAnchorGeneration())
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L, 3L), 0))
        assertEquals(before + 2, scanner.currentAnchorGeneration())
    }

    // =========================================================================
    // Domain membership after re-anchor (feeds ProgressGate.shouldAbandon)
    // =========================================================================

    @Test
    fun `a songId present in the live play order is in-domain`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L, 3L), 1))
        assertTrue(scanner.isStillInDomainForTest(2L))
    }

    @Test
    fun `a songId absent from the live play order is NOT in-domain`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L, 3L), 1))
        assertFalse(scanner.isStillInDomainForTest(999L))
    }

    @Test
    fun `a re-anchor to a NEW queue that drops a songId removes it from the domain`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L, 3L), 0))
        assertTrue(scanner.isStillInDomainForTest(3L))

        // Queue mutated — track 3 removed (e.g. user deleted it from the queue).
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L), 0))
        assertFalse(scanner.isStillInDomainForTest(3L))
    }

    @Test
    fun `domain membership check combined with ProgressGate — below threshold abandons after domain-exit`() {
        val scanner = makeScanner()
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L, 3L), 0))
        scanner.forceAnchorForTest(orderSnapshot(listOf(1L, 2L), 0)) // 3L exits domain

        assertTrue(
            ProgressGate.shouldAbandon(
                stillInDomain = scanner.isStillInDomainForTest(3L),
                progressFraction = 0.2f,
            ),
        )
        assertFalse(
            ProgressGate.shouldAbandon(
                stillInDomain = scanner.isStillInDomainForTest(3L),
                progressFraction = 0.8f,
            ),
        )
    }

    // =========================================================================
    // Cache-first + single-flight-broker preconditions (gate entry to the
    // real decode, which this suite does not invoke — see class KDoc)
    // =========================================================================

    @Test
    fun `a songId already in the store is found by the same cache-first lookup measureOne performs`() = runTest {
        val s = song(1L)
        db.songDao().upsert(listOf(s))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L,
                fingerprint = "x|y|0",
                bitDepth = 16,
                sampleRate = 44100,
                mimeType = "audio/flac",
                fileSize = 1L,
                integratedLufs = -20.0,
                truePeakDbtp = -2.0,
                // At the Rite of the True Boundary cutoff, so the row is a
                // post-cure true-peak row (carriesSamplePeak is strictly
                // `<`) — a 0L row would now be STALE and measureOne would
                // re-measure it rather than skip it (see the stale-lane
                // tests in QueueDomainScannerCompositionTest).
                measuredAtMs = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        // Same DAO instance the scanner is constructed with — asserting the
        // exact cache-first precondition measureOne's early `return` relies
        // on (§6.3: "a songId lookup precedes any decode"), which since the
        // Rite of the True Boundary G1 holds only for a row that does NOT
        // carry a sample peak.
        val row = db.loudnessMeasurementDao().findBySongId(1L)
        assertEquals(LoudnessProvenance.SCANNED, row?.provenance)
        assertFalse("a cutoff-dated row must not be in the stale lane", row!!.carriesSamplePeak())
    }

    @Test
    fun `an unclaimed songId is claimable — the broker precondition measureOne's decode path requires`() {
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(5L))
        broker.releaseScanClaim(5L)
    }

    @Test
    fun `a songId already claimed by a sibling worker is not claimable — INV-12 precondition`() {
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(5L))
        assertFalse(broker.tryClaimForScan(5L))
    }

    @Test
    fun `a songId under assay is not claimable by the scanner — §6_4 assay-supersedes-speculation precondition`() {
        val broker = LoudnessDecodeBroker()
        broker.assayStarted(5L)
        assertFalse(broker.tryClaimForScan(5L))
    }

    // =========================================================================
    // ScannerController lifecycle (dormancy contract, INV-19)
    // =========================================================================

    @Test
    fun `constructing a QueueDomainScanner starts nothing — ScannerController_start is required`() {
        val scanner = makeScanner()
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Unconfined + scanJobs))
        assertFalse(controller.isRunning)
    }

    @Test
    fun `ScannerController_stop before start is a safe no-op`() {
        val scanner = makeScanner()
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Unconfined + scanJobs))
        controller.stop() // must not throw
        assertFalse(controller.isRunning)
    }

    // =========================================================================
    // nudge() — Remediation Wave 2 [P2] cure. LoudnessAcquisitionController's
    // thermal listener previously did nothing but log; it now calls
    // QueueDomainScanner.nudge() to interrupt a halted worker's
    // GOVERNOR_POLL_MS wait early. Proven here against the REAL
    // ScannerController.start() on a real (non-Unconfined) dispatcher — a
    // halted worker must observe an ADMITTED governor verdict and drain its
    // fan-out well within GOVERNOR_POLL_MS after nudge() fires, never
    // waiting for the full poll interval.
    //
    // This test exercises the DELIVERED case only (nudge() KDoc, corrected
    // Wave-2 Veritas [P0-comment]): the 300ms pre-nudge delay below gives the
    // worker time to genuinely be suspended inside haltWakeSignal.first()
    // before nudge() fires, which is exactly the case a SharedFlow's
    // zero-collectors fast path does NOT drop. The complementary dropped-
    // nudge case (no active collector at emission time) degrades to the
    // ordinary GOVERNOR_POLL_MS poll — never worse than pre-cure behavior —
    // and is not separately pinned here (proving an absence of delivery
    // within a bounded window is indistinguishable from a slow CI machine).
    // =========================================================================

    @Test
    fun `nudge wakes a halted worker well before GOVERNOR_POLL_MS elapses`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(id = 1L)))
        var halted = true
        val broker = LoudnessDecodeBroker()
        // Slow scripted decoder (mirrors QueueDomainScannerCompositionTest's
        // own scriptedDecoderFactory shape) so the decode-in-progress window
        // is wide and reliably observable — a real LoudnessMeasurementDecoder
        // against a nonexistent content:// URI fails near-instantly, making
        // a poll-based "is it claimed right now" check a race against a
        // claim/release cycle the poll interval could easily straddle.
        val decodeStartCount = java.util.concurrent.atomic.AtomicInteger(0)
        val decoderFactory = {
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
                    decodeStartCount.incrementAndGet()
                    repeat(50) {
                        if (cancelledFlag.get()) return null
                        Thread.sleep(20L)
                    }
                    return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
                }
            }
        }
        val scanner = QueueDomainScanner(
            queueOrderPublisher = emptyPublisher(),
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            decoderFactory = decoderFactory,
            broker = broker,
            governorInputs = {
                if (halted) {
                    admittedInputs().copy(isPowerSaveMode = true) // any halting condition
                } else {
                    admittedInputs()
                }
            },
            workerCount = { 1 },
        )
        scanner.forceAnchorForTest(orderSnapshot(songIds = listOf(1L), currentDisplayIndex = 0))

        // Real dispatcher (not Unconfined/test-scheduler) so GOVERNOR_POLL_MS's
        // 5-second delay is a genuine wall-clock wait the nudge must beat.
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            // Give the worker a moment to reach its halted branch and start
            // waiting on the nudge signal.
            kotlinx.coroutines.delay(300)
            assertEquals("no decode should start while halted", 0, decodeStartCount.get())

            halted = false
            scanner.nudge()

            // Generous budget (well under GOVERNOR_POLL_MS's 5s, but not so
            // tight it races ordinary CI scheduling jitter under full-suite
            // load) — the decode-start counter is incremented synchronously
            // at the top of the fake's measure() call, so any poll interval
            // reliably observes it once the worker resumes.
            var started = false
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                if (decodeStartCount.get() > 0) {
                    started = true
                    break
                }
                kotlinx.coroutines.delay(20)
            }
            assertTrue(
                "nudge() must wake the halted worker well within GOVERNOR_POLL_MS (5s) — " +
                    "no decode start observed within the 3s test budget",
                started,
            )
        } finally {
            controller.stop()
        }
    }
}
