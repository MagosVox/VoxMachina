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

package com.voxmachinaaudio.player.data.enrichment.scan

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentRetryAfterHints
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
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

/**
 * [EnrichmentScanner] — "Build the REAL fix" campaign. Proves the loop
 * mirrors [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner]'s
 * own poll-loop contract: a governor/local-admission Halt RIDES THROUGH (the
 * loop's own coroutine never completes), an Admitted+locally-admitted
 * iteration actually RUNS the bounded pass (observed via the SAME real,
 * in-memory-Room boundary effect [EnrichmentFingerprintPassCompositionTest]/
 * [EnrichmentFetchPassTest] already assert against), the admission gates are
 * REUSED (never re-derived — a governor Admitted verdict alone is not
 * enough), and [EnrichmentPassSingleFlight] genuinely serializes concurrent
 * callers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
// Rite of the Unstranded Witness, Gate 1 — see
// EnrichmentFingerprintPassCompositionTest's own comment: NATIVE mode is
// required because this suite's real-Room fingerprintLoop drain exercises
// EnrichmentFingerprintRecorder.recordOutcome's INSERT...ON CONFLICT DO
// UPDATE statements, which Robolectric's default LEGACY SQLite shadow
// cannot parse.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EnrichmentScannerTest {

    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        EnrichmentPassSingleFlight.resetForTest()
        EnrichmentHostRateLimiter.resetForTest()
        EnrichmentFetchCache.resetForTest()
        EnrichmentRetryAfterHints.resetForTest()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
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

    private fun haltedInputs(): ScanGovernor.ScanGovernorInputs = admittedInputs().copy(
        thermalStatus = ScanGovernor.ThermalStatus.SEVERE,
    )

    private fun workingDecoderFactory(): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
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
                fingerprintTap?.onStart(44_100, 2)
                fingerprintTap?.onEnd()
                return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
            }
        }
    }

    private fun fakeArtCache() = object : EnrichmentArtCache {
        override suspend fun store(key: String, bytes: ByteArray): String? = "/fake/$key.jpg"
        override fun pathFor(key: String): String? = null
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')
    private fun acoustId() = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = baseUrl())
    private fun musicBrainz() = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = baseUrl())
    private fun coverArt() = CoverArtArchiveClient(
        client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build(),
        baseUrl = baseUrl(),
    )

    private fun makeScanner(
        governorInputs: () -> ScanGovernor.ScanGovernorInputs,
        enrichmentEnabledProvider: suspend () -> Boolean = { true },
        egressConsentProvider: suspend () -> Boolean = { true },
        decoderFactory: () -> LoudnessMeasurementDecoder = workingDecoderFactory(),
        pollMs: Long = 60L,
        fingerprintCandidateDao: FingerprintCandidateDao = db.fingerprintCandidateDao(),
    ): EnrichmentScanner = EnrichmentScanner(
        pendingEnrichmentDao = db.pendingEnrichmentDao(),
        fingerprintCandidateDao = fingerprintCandidateDao,
        loudnessDao = db.loudnessMeasurementDao(),
        songDao = db.songDao(),
        candidateDao = db.enrichmentCandidateDao(),
        broker = LoudnessDecodeBroker(),
        decoderFactory = decoderFactory,
        acoustIdClient = acoustId(),
        musicBrainzClient = musicBrainz(),
        coverArtClient = coverArt(),
        artCache = fakeArtCache(),
        governorInputs = governorInputs,
        enrichmentEnabledProvider = enrichmentEnabledProvider,
        egressConsentProvider = egressConsentProvider,
        loudnessAcquisitionEnabledProvider = { false },
        governorPollMs = pollMs,
    )

    /**
     * **Rite of the Unwearied Witness, Gate F test seam.** Counts every call
     * to [fingerprintCandidates] — the non-sargable `LOWER(mimeType)`/
     * `TRIM(compressionType)` full-`songs`-table scan Gate F's own watermark
     * exists to stop re-running every tick once nothing remains to
     * fingerprint. Delegates to the REAL Room-backed DAO for the actual
     * query (Kotlin interface delegation), so behavior is unchanged — only
     * observed.
     */
    private class CountingFingerprintCandidateDao(
        private val delegate: FingerprintCandidateDao,
    ) : FingerprintCandidateDao by delegate {
        @Volatile var callCount: Int = 0
            private set

        override suspend fun fingerprintCandidates(limit: Int): List<SongEntity> {
            callCount++
            return delegate.fingerprintCandidates(limit)
        }
    }

    // =========================================================================
    // shouldRun — pure decision extraction.
    // =========================================================================

    @Test
    fun `shouldRun is false when locally not admitted, even under an Admitted verdict`() {
        assertFalse(shouldRun(locallyAdmitted = false, verdict = ScanGovernor.Verdict.Admitted(workerCeiling = 2)))
    }

    @Test
    fun `shouldRun is false on a Halt verdict, even when locally admitted`() {
        assertFalse(
            shouldRun(
                locallyAdmitted = true,
                verdict = ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING),
            ),
        )
    }

    @Test
    fun `shouldRun is true only when both locally admitted AND Admitted`() {
        assertTrue(shouldRun(locallyAdmitted = true, verdict = ScanGovernor.Verdict.Admitted(workerCeiling = 1)))
    }

    // =========================================================================
    // fingerprintLoop — governor Halt rides through; Admitted runs the drain;
    // the local INV-14 gate is consulted independent of the governor verdict.
    // =========================================================================

    @Test
    fun `fingerprintLoop rides through a governor Halt — the loop coroutine never terminates and never runs the pass`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner(governorInputs = ::haltedInputs, pollMs = 40L)

        val job = launch(Dispatchers.Default) { scanner.fingerprintLoop() }
        delay(200L) // several poll cycles at pollMs=40

        assertTrue("a Halt must never terminate the loop's own coroutine", job.isActive)
        assertTrue(
            "a halted governor must never let the pass run — no pending_enrichment row may appear",
            db.pendingEnrichmentDao().findBySongId(1L) == null,
        )
        job.cancel()
    }

    @Test
    fun `fingerprintLoop rides through INV-14 reading false even when the governor is Admitted`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner(governorInputs = ::admittedInputs, enrichmentEnabledProvider = { false }, pollMs = 40L)

        val job = launch(Dispatchers.Default) { scanner.fingerprintLoop() }
        delay(200L)

        assertTrue("the loop must ride through a false local gate, never terminate", job.isActive)
        assertTrue(
            "INV-14 off must gate the pass even though the governor itself is Admitted — " +
                "the admission gate is CONSULTED, not bypassed by the governor alone",
            db.pendingEnrichmentDao().findBySongId(1L) == null,
        )
        job.cancel()
    }

    @Test
    fun `fingerprintLoop runs the bounded drain on Admitted plus INV-14 true`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner(governorInputs = ::admittedInputs, pollMs = 40L)

        val job = launch(Dispatchers.Default) { scanner.fingerprintLoop() }
        try {
            var row: PendingEnrichmentEntity? = null
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && row == null) {
                delay(20L)
                row = db.pendingEnrichmentDao().findBySongId(1L)
            }
            assertTrue("an Admitted+INV-14-on iteration must actually run EnrichmentFingerprintPass.run", row != null)
        } finally {
            job.cancel()
        }
    }

    // =========================================================================
    // fetchLoop — same three-way proof, driven against a real MockWebServer.
    // =========================================================================

    @Test
    fun `fetchLoop rides through INV-10 reading false — zero network egress even though the governor is Admitted`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.MBID,
                fingerprint = "fp",
                // Realistic wall-clock timestamps — EnrichmentScanner drives
                // EnrichmentFetchPass.run with its real System::currentTimeMillis
                // clock default (unlike EnrichmentFetchPassTest's own clock = {
                // 0L } override), so an epoch-0 createdAtMs would read as
                // decades past EnrichmentBackoff's own max-age ceiling and force
                // an immediate terminal FAILED transition instead of the MBID
                // lookup this test means to observe.
                createdAtMs = System.currentTimeMillis(),
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
        val scanner = makeScanner(governorInputs = ::admittedInputs, egressConsentProvider = { false }, pollMs = 40L)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        delay(200L)

        assertTrue("the loop must ride through INV-10 reading false, never terminate", job.isActive)
        assertEquals("INV-10 off must gate ALL network egress, regardless of the governor's own verdict", 0, server.requestCount)
        job.cancel()
    }

    @Test
    fun `fetchLoop runs the bounded drain on Admitted plus INV-10 true — a real MBID lookup advances the row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.MBID,
                fingerprint = "fp",
                // Realistic wall-clock timestamps — EnrichmentScanner drives
                // EnrichmentFetchPass.run with its real System::currentTimeMillis
                // clock default (unlike EnrichmentFetchPassTest's own clock = {
                // 0L } override), so an epoch-0 createdAtMs would read as
                // decades past EnrichmentBackoff's own max-age ceiling and force
                // an immediate terminal FAILED transition instead of the MBID
                // lookup this test means to observe.
                createdAtMs = System.currentTimeMillis(),
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
        server.enqueue(
            MockResponse(
                code = 200,
                body = """{"status":"ok","results":[{"id":"a","score":0.9,"recordings":[{"id":"rec-1"}]}]}""",
            ),
        )
        val scanner = makeScanner(governorInputs = ::admittedInputs, pollMs = 40L)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        try {
            var advanced = false
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && !advanced) {
                delay(20L)
                advanced = db.pendingEnrichmentDao().findBySongId(1L)?.stage == EnrichmentStage.RELEASE
            }
            assertTrue("an Admitted+INV-10-on iteration must actually run EnrichmentFetchPass.run", advanced)
        } finally {
            job.cancel()
        }
    }

    // Rite of the Unwearied Witness, Gate D (2026-08-16) — the fetchLoop
    // readmitEligibleRows(...) -> run(...) composition test that used to
    // live here is deleted wholesale: EnrichmentReadmission (and the
    // ceiling that fed it FAILURE_REASON_TRANSIENT_EXHAUSTED rows to
    // re-admit) is retired whole; fetchLoop no longer calls any re-admit
    // driver.

    // =========================================================================
    // EnrichmentPassSingleFlight — the loop-vs-WorkManager-backstop guard.
    // =========================================================================

    @Test
    fun `runFetchExclusive admits only one concurrent caller — the second is skipped, never queued`() = runBlocking {
        val ran = java.util.concurrent.atomic.AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val firstJob = launch(Dispatchers.Default) {
            EnrichmentPassSingleFlight.runFetchExclusive {
                ran.incrementAndGet()
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
        }
        firstStarted.await()

        val secondResult = EnrichmentPassSingleFlight.runFetchExclusive {
            ran.incrementAndGet()
        }

        releaseFirst.complete(Unit)
        firstJob.join()

        assertEquals("only the first caller's block may run while the slot is held", 1, ran.get())
        assertEquals("a caller arriving while the slot is held gets null, never runs its block", null, secondResult)
    }

    @Test
    fun `runFetchExclusive and runFingerprintExclusive guard INDEPENDENT slots`() = runBlocking {
        val fetchRan = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        val fetchJob = launch(Dispatchers.Default) {
            EnrichmentPassSingleFlight.runFetchExclusive {
                fetchRan.complete(Unit)
                releaseFetch.await()
            }
        }
        fetchRan.await()

        // A concurrent fingerprint-slot caller must NOT be blocked by the
        // fetch slot being held — the two work classes are independent.
        val fingerprintResult = EnrichmentPassSingleFlight.runFingerprintExclusive { 42 }

        releaseFetch.complete(Unit)
        fetchJob.join()

        assertEquals(42, fingerprintResult)
    }

    @Test
    fun `a caller can re-enter runFetchExclusive after the slot is released`() = runBlocking {
        val first = EnrichmentPassSingleFlight.runFetchExclusive { 1 }
        val second = EnrichmentPassSingleFlight.runFetchExclusive { 2 }
        assertEquals(1, first)
        assertEquals(2, second)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate F — admission fast-path watermark.
    // `memory/proposed/campaign_rite_of_the_unwearied_witness.md` §6 Gate F.
    // fingerprintLoop ONLY — fetchLoop carries no watermark of its own (see
    // fingerprintAdmissionWatermarkArmed's own class KDoc for why).
    // =========================================================================

    @Test
    fun `Gate F -- cold start runs a real fingerprint-candidate scan on the very first tick`() = runBlocking {
        val countingDao = CountingFingerprintCandidateDao(db.fingerprintCandidateDao())
        val scanner = makeScanner(governorInputs = ::admittedInputs, fingerprintCandidateDao = countingDao, pollMs = 30L)

        val job = launch(Dispatchers.Default) { scanner.fingerprintLoop() }
        try {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && countingDao.callCount == 0) {
                delay(10L)
            }
            assertTrue(
                "the watermark must start ARMED — the very first iteration must run a real fingerprint-candidate scan",
                countingDao.callCount >= 1,
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `Gate F -- the watermark disarms once fingerprintCandidates() is genuinely empty, stopping further scans`() = runBlocking {
        // A WAV song is EXCLUDED by FingerprintCandidateDao's own
        // fenced-format predicate — the query returns empty every single
        // tick, deterministically driving the watermark to disarm.
        db.songDao().upsert(listOf(song(1L).copy(mimeType = "audio/wav")))
        val countingDao = CountingFingerprintCandidateDao(db.fingerprintCandidateDao())
        val scanner = makeScanner(governorInputs = ::admittedInputs, fingerprintCandidateDao = countingDao, pollMs = 25L)

        val job = launch(Dispatchers.Default) { scanner.fingerprintLoop() }
        try {
            delay(400L)
            val settledCount = countingDao.callCount
            assertTrue("at least one real scan must have run before disarming", settledCount >= 1)

            delay(400L)
            assertEquals(
                "once disarmed, the loop must skip EnrichmentFingerprintPass.run entirely on every " +
                    "subsequent tick — no further growth in the fingerprint-candidate scan call count",
                settledCount,
                countingDao.callCount,
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `Gate F -- nudge (and nudgeFingerprint) re-arms a disarmed watermark and the next tick re-runs the scan`() = runBlocking {
        db.songDao().upsert(listOf(song(1L).copy(mimeType = "audio/wav")))
        val countingDao = CountingFingerprintCandidateDao(db.fingerprintCandidateDao())
        val scanner = makeScanner(governorInputs = ::admittedInputs, fingerprintCandidateDao = countingDao, pollMs = 25L)

        val job = launch(Dispatchers.Default) { scanner.fingerprintLoop() }
        try {
            delay(400L)
            val settledCount = countingDao.callCount
            delay(200L)
            assertEquals("confirm settled (disarmed) before nudging", settledCount, countingDao.callCount)

            scanner.nudge()

            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && countingDao.callCount <= settledCount) {
                delay(10L)
            }
            assertTrue(
                "a nudge must re-arm the watermark — the NEXT tick must run a real scan again",
                countingDao.callCount > settledCount,
            )
        } finally {
            job.cancel()
        }
    }

    /**
     * **Nudge-generation guard (Logis [P2], promoted to a fix) — closes the
     * lost-wake race on the admission-ENABLED post-pass write.** Mirrors
     * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScannerTest]'s
     * own equivalent test. A `nudgeFingerprint()` landing WHILE a
     * [EnrichmentScanner.fingerprintLoop] pass is in flight — after that
     * pass's own [FingerprintCandidateDao.fingerprintCandidates] snapshot,
     * before the loop's own post-pass watermark write — used to be silently
     * clobbered: the pass found nothing, so the post-pass write did an
     * unconditional `set(false)`, disarming the exact re-arm the nudge had
     * just announced.
     *
     * [RacingFingerprintCandidateDao] fires the scanner's own
     * `nudgeFingerprint()` from WITHIN
     * [FingerprintCandidateDao.fingerprintCandidates] — the precise race
     * window `fingerprintRearmGeneration`'s own KDoc names. The fixture's WAV
     * song is excluded by the fenced-format predicate every tick, so absent
     * the fix the racing nudge would still get clobbered and the scan call
     * count would settle (stop growing), exactly like the sibling "watermark
     * disarms" test above. With the fix, the call count must keep growing
     * indefinitely.
     */
    private class RacingFingerprintCandidateDao(
        private val delegate: FingerprintCandidateDao,
        private val nudge: () -> Unit,
    ) : FingerprintCandidateDao by delegate {
        @Volatile var callCount: Int = 0
            private set

        override suspend fun fingerprintCandidates(limit: Int): List<SongEntity> {
            callCount++
            // Fire the race INSIDE the DB call, before the loop's own
            // post-pass write — the exact window the generation guard exists
            // to close.
            nudge()
            return delegate.fingerprintCandidates(limit)
        }
    }

    @Test
    fun `Gate F fix -- a nudge racing a nothing-found tick leaves the watermark ARMED, never permanently disarming`() = runBlocking {
        db.songDao().upsert(listOf(song(1L).copy(mimeType = "audio/wav")))
        lateinit var scanner: EnrichmentScanner
        val racingDao = RacingFingerprintCandidateDao(db.fingerprintCandidateDao()) { scanner.nudgeFingerprint() }
        scanner = makeScanner(governorInputs = ::admittedInputs, fingerprintCandidateDao = racingDao, pollMs = 25L)

        val job = launch(Dispatchers.Default) { scanner.fingerprintLoop() }
        try {
            // Let several early ticks settle — WITHOUT the fix, the very
            // first racing nudge would already be clobbered and the call
            // count would stop growing here.
            delay(300L)
            val earlyCount = racingDao.callCount
            assertTrue("at least one real scan must have run", earlyCount >= 1)

            // Several MORE ticks — WITH the fix, each tick's own in-pass
            // nudge keeps the watermark armed, so the scan must keep running
            // (and the DAO keeps getting called) rather than settling.
            delay(400L)
            assertTrue(
                "a nudge racing every nothing-found tick must keep re-arming the watermark — the " +
                    "fingerprint-candidate scan call count must keep growing, never permanently settle/stop",
                racingDao.callCount > earlyCount,
            )
        } finally {
            job.cancel()
        }
    }
}
