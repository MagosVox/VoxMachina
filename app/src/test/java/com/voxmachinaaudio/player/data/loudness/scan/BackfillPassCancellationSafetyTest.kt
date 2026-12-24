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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Proof artifact for a Veritas [P0] (Logis) load-bearing correctness claim
 * that was previously only reasoned about — Rite of the Unbidden Level, Gate
 * 4/5 carried obligation. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * INV-12 (single-flight claim), INV-14 (derive-don't-latch).
 *
 * **What this closes.** When a WorkManager REPLACE lands on an in-flight
 * BACKFILL pass (a kick vs. in-flight continuation collision), the pass's
 * coroutine [Job] is cancelled out from under [BackfillPass.run]. This suite
 * proves the CONSEQUENCE of that cancellation at the [BackfillPass.run]
 * composition layer, WorkManager-free:
 *
 *  1. Measurements already committed before the cancellation survive it.
 *  2. The in-flight track's decode is discarded without a permanently-stuck
 *     [LoudnessDecodeBroker] claim — the `finally { broker.releaseScanClaim(songId) }`
 *     in [BackfillPass]'s private `measureOneBackfillTrack` genuinely runs
 *     under structured-concurrency cancellation.
 *  3. No exception other than the expected [kotlinx.coroutines.CancellationException]
 *     (caught explicitly at the pass's own launch site, never allowed to
 *     escape as a test failure) surfaces.
 *
 * The WorkManager REPLACE-delivery mechanism itself — the actual collision
 * between a scheduled kick and an in-flight continuation — is on-device
 * territory and stays a real-device witness obligation; this suite only
 * proves what happens to [BackfillPass.run]'s own state once a [Job]
 * cancellation reaches it, which is the WorkManager-independent half of the
 * claim.
 *
 * **What changed at gate three of the Rite of the Abiding Measure, and what this
 * suite's double deliberately does not do.** [LoudnessMeasurementDecoder.measure]
 * is still a plain (non-`suspend`) blocking call, but the library arm now runs it
 * inside the seam's cancel bridge (`cancelDecoderOnCancellation = true`): a
 * cancelled [Job] calls `decoder.cancel()` at once, and a real decoder returns
 * at its next slice. The bridge itself is proven by [BackfillPassCancelBridgeTest].
 * This suite's fake decoder overrides `measure()` ONLY, never `cancel()`, so the
 * `cancel()` the bridge issues is inert here and the double stays blocked on its
 * plain [CountDownLatch] until the test opens it. That is deliberate: it proves
 * the claim release independently of the interrupt. The test issues `job.cancel()`
 * WHILE the decode is blocked (the "REPLACE arrives mid-decode" scenario), THEN
 * opens the latch so `measure()` returns, THEN joins; the already-requested
 * cancellation lands at the bridge's resume (or the next Room suspension) and
 * `finally { releaseScanClaim }` runs during the unwind. A decoder stuck in a
 * native read is still not interrupted on a device (docketed); this suite does
 * not claim otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassCancellationSafetyTest {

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

    private fun admittedInputs(): ScanGovernor.ScanGovernorInputs = ScanGovernor.ScanGovernorInputs(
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
     * A [LoudnessMeasurementDecoder] test double, keyed by songId (recovered
     * from `measure()`'s own `uriString`, this suite's `content://stub/$id`
     * convention — mirrors [BackfillWorkerCompositionTest.scriptedDecoderFactory]
     * exactly).
     *
     * @param blockOnSongId The one songId whose `measure()` call blocks on a
     *   real [CountDownLatch] — signaling [onBlocked] the instant it is
     *   entered (so the test can deterministically wait for "claimed and
     *   in-flight" before cancelling), then awaiting [releaseLatch] before
     *   returning a normal successful [LoudnessMeasurementDecoder.Result].
     *   Every other songId measures immediately, successfully.
     */
    private fun blockingDecoderFactory(
        blockOnSongId: Long,
        onBlocked: () -> Unit,
        releaseLatch: CountDownLatch,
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
                val songId = uriString.substringAfterLast("/").toLong()
                if (songId == blockOnSongId) {
                    onBlocked()
                    // Real thread block, not a suspension point — mirrors
                    // QueueDomainScannerCompositionTest's own Thread.sleep-step
                    // shape (class KDoc "load-bearing nuance" section): the
                    // decoder call itself is not preemptible by Job
                    // cancellation, only by returning. The test's own
                    // countDown() is the intended unblock signal, sequenced
                    // AFTER job.cancel() but BEFORE job.join() specifically so
                    // this await is reached and released well inside its
                    // timeout; the 2s bound here is a defensive backstop
                    // only — short deliberately, so a future regression that
                    // breaks the test's own ordering (and leaves this await
                    // as the ONLY thing that unblocks measure()) fails FAST
                    // rather than silently passing after a long hang.
                    releaseLatch.await(2, TimeUnit.SECONDS)
                }
                return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
            }
        }
    }

    @Test
    fun `cancelling the pass Job mid-decode releases the in-flight claim and preserves already-committed measurements`() = runBlocking {
        // 6 candidates: songIds 1..3 measure immediately (K already-measured
        // tracks); songId 4 is the one that will be caught mid-decode when
        // the cancellation lands; songIds 5..6 exist purely to prove the
        // work list has more behind the blocked track (single worker, so
        // they are never reached — the cursor never advances past a blocked
        // in-flight claim).
        val songIds = (1L..6L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val blockedSongId = 4L
        val blockedEnteredLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val broker = LoudnessDecodeBroker()

        val decoderFactory = blockingDecoderFactory(
            blockOnSongId = blockedSongId,
            onBlocked = { blockedEnteredLatch.countDown() },
            releaseLatch = releaseLatch,
        )

        val job = Job()
        val scope = CoroutineScope(Dispatchers.Default + job)
        val passFailure = AtomicBoolean(false)

        scope.launch {
            try {
                BackfillPass.run(
                    songDao = db.songDao(),
                    loudnessDao = db.loudnessMeasurementDao(),
                    failureDao = db.loudnessScanFailureDao(),
                    broker = broker,
                    decoderFactory = decoderFactory,
                    governorInputs = ::admittedInputs,
                    // Single worker — deterministic: songId 4 is claimed
                    // and blocks before songIds 5/6 are ever reached.
                    workerCount = 1,
                )
            } catch (e: Exception) {
                // Anything other than CancellationException here is the
                // "no spurious exception escapes" claim failing — record it
                // rather than letting a bare coroutine-exception-handler
                // crash obscure which claim broke.
                if (e !is kotlinx.coroutines.CancellationException) {
                    passFailure.set(true)
                }
            }
        }

        // Wait until songId=4 is genuinely claimed and mid-decode (blocked)
        // before cancelling — this is the exact "cancelled while holding the
        // claim, mid-decode" scenario a WorkManager REPLACE collision
        // produces.
        assertTrue(
            "the blocked track must actually enter measure() within the timeout",
            blockedEnteredLatch.await(10, TimeUnit.SECONDS),
        )

        // songId=4's claim must be genuinely held while blocked — the single-
        // flight guarantee this whole test exists to probe.
        assertTrue(
            "songId=4 must be claimed while its decode is blocked in-flight",
            !broker.tryClaimForScan(blockedSongId),
        )

        // Simulate the WorkManager REPLACE-driven cancellation — REQUESTED
        // (non-blocking) while the decode is still genuinely blocked. This is
        // the real field scenario: a REPLACE arrives mid-decode. `cancel()`
        // alone does not wait for anything, so it cannot deadlock against the
        // still-blocked measure() call below.
        job.cancel()

        // The blocked decoder call itself is not preemptible (class KDoc) —
        // release it now so measure() returns and the coroutine can advance
        // to its next suspension point (the first Room `suspend` DAO call
        // after the decode), where the already-requested cancellation is
        // actually observed and `finally { broker.releaseScanClaim(songId) }`
        // runs during the unwind.
        releaseLatch.countDown()

        // NOW join — only safe to block on completion after the latch that
        // lets the coroutine actually finish has been released. Calling
        // cancelAndJoin() before releasing the latch would deadlock this
        // test thread forever on join() (the coroutine cannot reach a
        // cancellable suspension point while its decode is still blocked on
        // this same latch) — the fake decoder's own defensive await(...)
        // timeout would eventually paper over that ordering bug, but this
        // ordering never relies on it.
        job.join()

        // Poll for the claim release — releaseScanClaim runs asynchronously
        // to this thread once the cancelled coroutine unwinds through its
        // finally.
        val claimReleasedDeadline = System.currentTimeMillis() + 10_000L
        var claimReleased = false
        while (System.currentTimeMillis() < claimReleasedDeadline) {
            if (broker.tryClaimForScan(blockedSongId)) {
                claimReleased = true
                broker.releaseScanClaim(blockedSongId)
                break
            }
            kotlinx.coroutines.delay(20)
        }

        assertTrue(
            "(b) the blocked track's claim must be RELEASED despite mid-decode " +
                "cancellation — tryClaimForScan(songId=4) must succeed again, proving " +
                "the finally { broker.releaseScanClaim(songId) } in measureOneBackfillTrack " +
                "actually ran under structured-concurrency cancellation, not left stuck",
            claimReleased,
        )

        assertTrue(
            "(c) no exception other than CancellationException may escape the cancelled pass",
            !passFailure.get(),
        )

        // (a) already-committed measurements survive the cancellation.
        for (id in listOf(1L, 2L, 3L)) {
            assertNotNull(
                "songId=$id must have been measured and committed before the cancellation landed",
                db.loudnessMeasurementDao().findBySongId(id),
            )
        }

        // The cancelled in-flight track itself must NOT have a committed
        // measurement — INV-13 (whole-file only, no partial result) combined
        // with the cancellation landing before the post-decode commit path.
        assertNull(
            "the cancelled in-flight track must not have a committed measurement",
            db.loudnessMeasurementDao().findBySongId(blockedSongId),
        )

        // Tracks past the blocked one were never reached by this single
        // worker — the cursor never advances past an in-flight claim to a
        // sibling track concurrently under workerCount=1.
        for (id in listOf(5L, 6L)) {
            assertNull(
                "songId=$id must never have been reached — the single worker was " +
                    "still blocked on songId=4 when cancellation landed",
                db.loudnessMeasurementDao().findBySongId(id),
            )
        }
    }
}
