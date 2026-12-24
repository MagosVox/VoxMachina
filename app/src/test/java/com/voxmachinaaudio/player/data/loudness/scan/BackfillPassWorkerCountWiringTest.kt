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
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Proof artifact for a Veritas [P0] (Logis + Juris convergent) defect — Rite
 * of the Unwatched Forge, go-wide arm was correct in [ScanGovernor] but
 * **wired to nothing**: `BackfillPass.run`'s `workerCount` default resolved
 * via the bare [ScanGovernor.backfillWorkerCeiling] table, never through
 * [ScanGovernor.decide], so neither the go-wide widen nor the session-
 * demotion shed arm was ever consumed in production. Every pre-existing
 * [BackfillWorkerCompositionTest] case overrides `workerCount` explicitly,
 * which is exactly why the defect went unproven — this suite is the first to
 * let the DEFAULT resolve, the whole point of the fix.
 *
 * **What this proves.** [BackfillPass.run] called WITHOUT a `workerCount`
 * argument, given a governor-inputs snapshot that satisfies [ScanGovernor
 * .decide]'s go-wide safe-state predicate exactly (8-core, not-low-RAM,
 * charging, screen-off, no live session, thermal NONE) and `fullSpeed =
 * true`, must actually spin
 * [ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING] (6) concurrent
 * decode workers — not the ordinary table's
 * [ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING] (4). The contrast case
 * (same snapshot, `fullSpeed = false`) proves gentle mode is unaffected and
 * still resolves to the table value.
 *
 * **Concurrency-witness shape** mirrors
 * [BackfillPassCancellationSafetyTest]'s blocking-decoder-double idiom (a
 * plain, non-`suspend` [LoudnessMeasurementDecoder.measure] override that
 * blocks on a real synchronization primitive — decode is genuinely a
 * blocking call on this codebase's own decoder contract, so the fake must
 * block the same way to force real overlap). Rather than a
 * [java.util.concurrent.CountDownLatch] rendezvous with one singled-out
 * track, this suite uses an [AtomicInteger] "peak concurrency" high-water
 * mark plus a [CyclicBarrier] sized to the widen target, so every worker
 * that reaches `measure()` waits at the barrier until enough siblings have
 * also arrived to prove the intended peak was reached — a bug that under-
 * spins workers will time out waiting at the barrier rather than silently
 * reporting a lower peak, so the assertion fails fast on the actual
 * regression shape (too few workers), not just on a flaky race.
 *
 * **Both `@Test` bodies run under a dedicated fixed thread pool
 * ([Executors.newFixedThreadPool] + [asCoroutineDispatcher]), not the bare
 * single-threaded `runBlocking` every other composition test in this package
 * uses, and NOT [kotlinx.coroutines.Dispatchers.Default].** [BackfillPass.run]'s
 * worker fan-out (`coroutineScope { repeat(workerCount) { launch
 * { workerLoop(...) } } }`) inherits whatever dispatcher its caller is
 * running under — [BackfillWorker.doWork] runs under WorkManager's own
 * multi-threaded coroutine dispatcher in production, so the launched workers
 * genuinely run on separate threads there. This suite's fake decoder blocks
 * a REAL thread at a [CyclicBarrier] specifically to prove concurrency,
 * which requires GUARANTEED thread headroom strictly greater than the
 * barrier's own party count — every worker that reaches `measure()` must be
 * able to occupy its own thread simultaneously, or the barrier can never
 * trip. The bare single-threaded `runBlocking` default (fine for every OTHER
 * composition test here, which only proves "every candidate decoded exactly
 * once," never simultaneity) fails this outright — one thread, one worker at
 * a time.
 *
 * [kotlinx.coroutines.Dispatchers.Default] is ALSO wrong here, subtly: its
 * parallelism is `max(2, Runtime.availableProcessors())` of the machine
 * running the test, not a number this suite controls. On an 8+-core
 * developer workstation there happen to be enough threads for all 6 workers
 * to reach the barrier — but on a narrower CI agent (say, 4 cores),
 * `Dispatchers.Default` supplies only 4 threads: 4 workers block at the
 * barrier and occupy every available thread, the remaining 2 workers can
 * never even be DISPATCHED to reach `measure()`, the barrier never trips,
 * `await(5, SECONDS)` times out, and the observed peak sticks at 4 — the
 * go-wide test would then fail SPURIOUSLY, indistinguishable from the actual
 * P0 regression this suite exists to catch. A P0 guard's correctness must
 * not depend on the host's CPU count. A dedicated fixed pool sized to
 * `expectedConcurrency + slack` (headroom strictly above the barrier's party
 * count) decouples the concurrency proof from host `nproc` entirely — the
 * barrier trips deterministically whether the test runs on a 1-core CI
 * agent or a 32-core workstation. Each pool is closed in a `finally` so no
 * thread pool leaks across test runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassWorkerCountWiringTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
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
        if (::db.isInitialized) db.close()
    }

    private fun song(id: Long): SongEntity = SongEntity(
        id = id,
        title = "Title $id",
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
        compressionType = null,
    )

    /** The exact go-wide safe-state snapshot [ScanGovernor.decide]'s widen
     *  arm requires: 8-core, not-low-RAM, charging, screen-off, no live
     *  session, thermal at NONE (well within the `isAtOrBelowLight` bound). */
    private fun goWideEligibleInputs(): ScanGovernor.ScanGovernorInputs = ScanGovernor.ScanGovernorInputs(
        isCharging = true,
        batteryLevelPercent = 90,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    /**
     * A [LoudnessMeasurementDecoder] test double that records live
     * concurrency (increment on entry, decrement on exit, high-water mark
     * tracked in [peakConcurrency]) and forces genuine overlap by blocking
     * every `measure()` call at a [CyclicBarrier] sized to
     * [expectedConcurrency] — mirrors [BackfillPassCancellationSafetyTest
     * .blockingDecoderFactory]'s real-thread-blocking shape (decode is a
     * plain, non-`suspend` call; only a real block forces real overlap).
     * A barrier timeout surfaces as [TimeoutException] wrapped into a
     * test-visible failure rather than a silent under-count, so a
     * regression that under-spins workers times out fast instead of just
     * reporting a lower peak that could be mistaken for a race.
     */
    private fun peakConcurrencyDecoderFactory(
        expectedConcurrency: Int,
        currentActive: AtomicInteger,
        peakConcurrency: AtomicInteger,
        barrier: CyclicBarrier,
    ): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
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
                val active = currentActive.incrementAndGet()
                peakConcurrency.updateAndGet { prior -> maxOf(prior, active) }
                try {
                    // Rendezvous — every worker that reaches measure() waits
                    // here until expectedConcurrency siblings have also
                    // arrived, proving the intended peak was genuinely
                    // reached rather than just plausible from a snapshot
                    // read. A short bounded wait: if fewer workers ever spin
                    // up than expected, this times out fast rather than
                    // hanging the suite.
                    barrier.await(5, TimeUnit.SECONDS)
                } catch (_: java.util.concurrent.BrokenBarrierException) {
                    // A sibling's own await timed out and broke the barrier
                    // for everyone still waiting — let this call proceed
                    // rather than compounding the failure with a second
                    // exception; the peak-concurrency assertion below is
                    // the test's real verdict either way.
                } catch (_: TimeoutException) {
                    // Same rationale — surface via the assertion, not a
                    // crash from this decode call.
                }
                currentActive.decrementAndGet()
                return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
            }
        }
    }

    /** Fixed slack ABOVE the largest barrier party count this suite ever
     *  uses — both tests size their dedicated pool generously (not tightly
     *  to their own `expectedConcurrency`) so pool sizing itself is never a
     *  second host-dependent variable to reason about; the pool only needs
     *  to guarantee MORE threads than whichever barrier is in play. */
    private val dedicatedPoolSize = ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING + 2

    @Test
    fun `go-wide default reaches production BackfillPass_run — 8-core high-speed safe-state peaks at 6 workers`() {
        val executor = Executors.newFixedThreadPool(dedicatedPoolSize)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            runBlocking(dispatcher) {
                val songIds = (1L..12L).toList()
                for (id in songIds) db.songDao().upsert(listOf(song(id)))

                val currentActive = AtomicInteger(0)
                val peakConcurrency = AtomicInteger(0)
                val expectedConcurrency = ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING
                val barrier = CyclicBarrier(expectedConcurrency)

                BackfillPass.run(
                    songDao = db.songDao(),
                    loudnessDao = db.loudnessMeasurementDao(),
                    failureDao = db.loudnessScanFailureDao(),
                    broker = LoudnessDecodeBroker(),
                    decoderFactory = peakConcurrencyDecoderFactory(
                        expectedConcurrency = expectedConcurrency,
                        currentActive = currentActive,
                        peakConcurrency = peakConcurrency,
                        barrier = barrier,
                    ),
                    governorInputs = ::goWideEligibleInputs,
                    fullSpeed = true,
                    // workerCount DELIBERATELY OMITTED — the whole point: let the
                    // production default resolve through ScanGovernor.decide. Every
                    // pre-existing BackfillWorkerCompositionTest case overrides this
                    // parameter, which is exactly why the wiring defect went
                    // unproven until now.
                )

                assertEquals(
                    "the go-wide default must actually spin BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING " +
                        "(6) concurrent workers in production BackfillPass.run — if only the ordinary " +
                        "table value (4) spins, the go-wide arm is correct but inert (the P0 this test guards)",
                    ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING,
                    peakConcurrency.get(),
                )
                assertEquals(6, peakConcurrency.get())
            }
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun `contrast — the same go-wide-eligible snapshot with fullSpeed=false (gentle) peaks at the ordinary table value of 4, never widened`() {
        val executor = Executors.newFixedThreadPool(dedicatedPoolSize)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            runBlocking(dispatcher) {
                val songIds = (1L..12L).toList()
                for (id in songIds) db.songDao().upsert(listOf(song(id)))

                val currentActive = AtomicInteger(0)
                val peakConcurrency = AtomicInteger(0)
                val expectedConcurrency = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING
                val barrier = CyclicBarrier(expectedConcurrency)

                BackfillPass.run(
                    songDao = db.songDao(),
                    loudnessDao = db.loudnessMeasurementDao(),
                    failureDao = db.loudnessScanFailureDao(),
                    broker = LoudnessDecodeBroker(),
                    decoderFactory = peakConcurrencyDecoderFactory(
                        expectedConcurrency = expectedConcurrency,
                        currentActive = currentActive,
                        peakConcurrency = peakConcurrency,
                        barrier = barrier,
                    ),
                    governorInputs = ::goWideEligibleInputs,
                    fullSpeed = false,
                    // workerCount again omitted — gentle mode must resolve to the
                    // ordinary table value on its own, proving the widen is gated on
                    // High-Speed (fullSpeed) and gentle callers are unaffected by
                    // this fix.
                )

                assertEquals(
                    "gentle mode (fullSpeed=false) must never widen even under an otherwise " +
                        "go-wide-eligible snapshot — the ordinary BACKFILL_HIGH_CORE_WORKER_CEILING " +
                        "(4) table value must be the observed peak",
                    ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING,
                    peakConcurrency.get(),
                )
                assertEquals(4, peakConcurrency.get())
                assertTrue(
                    "the contrast peak must be strictly less than the go-wide target — proves gentle " +
                        "genuinely does not reach the widened ceiling, not merely a coincidental equal peak",
                    peakConcurrency.get() < ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING,
                )
            }
        } finally {
            dispatcher.close()
        }
    }
}
