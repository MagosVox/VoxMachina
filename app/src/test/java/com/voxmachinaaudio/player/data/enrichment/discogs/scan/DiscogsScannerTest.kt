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

package com.voxmachinaaudio.player.data.enrichment.discogs.scan

import androidx.room.Room
import androidx.room.withTransaction
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAdmissionCandidateDao
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentPassSingleFlight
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [DiscogsScanner] — Rite of the Wakeful Witness, Gate 1. `memory/proposed/
 * campaign_rite_of_the_wakeful_witness.md`. Path-level proof artifact (Gate 1
 * Veritas: Logis [P0] / Scrutator [P1] — the sibling
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScannerTest]
 * carries the equivalent, this closes the parity gap).
 *
 * **Real in-memory Room DAOs + a [MockWebServer]-backed real [DiscogsApiClient]
 * — NEVER the real Discogs service.** Proves the single-loop mirror upholds the
 * same poll-loop contract the AcoustID `fetchLoop` does: a governor Halt RIDES
 * THROUGH (the loop's own coroutine never completes), a CL-INV-3 consent-false
 * reading RIDES THROUGH with ZERO network egress, an Admitted+consent-true
 * iteration actually RUNS `DiscogsFetchPass.run` (observed via the SAME real
 * in-memory-Room boundary effect [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchPassTest]
 * asserts against — a row reaching [DiscogsFetchStage.DONE]), and
 * [EnrichmentPassSingleFlight.runDiscogsFetchExclusive] genuinely serializes
 * the loop against the WorkManager periodic backstop (WW-INV-2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsScannerTest {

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
        // This class drives DiscogsFetchPass.run to completion against the
        // shared "Boards of Canada"/"Geogaddi" fixture -- a genuine Matched/
        // Resolved search+release pair lands in EnrichmentFetchCache (a
        // process-wide singleton) and, without a reset here, leaks forward
        // into sibling suites sharing the SAME fixture (DiscogsFetchPassTest,
        // DiscogsFetchPassCeilingTest, DiscogsFetchPassOutageContainmentTest)
        // that run later in the same JVM.
        EnrichmentFetchCache.resetForTest()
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
        title = "Track $id",
        artist = "Boards of Canada",
        album = "Geogaddi",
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

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')
    private fun discogs() = DiscogsApiClient(
        consumerKey = "key",
        consumerSecret = "secret",
        client = OkHttpClient(),
        baseUrl = baseUrl(),
    )

    private val searchResponseBody = """
        {"results":[{"id":123,"title":"Boards Of Canada - Geogaddi","year":"2002",
        "genre":["Electronic"],"style":["IDM"],"label":["Warp Records"],"catno":"WARPCD177",
        "country":"UK","resource_url":"https://api.discogs.com/releases/123"}]}
    """.trimIndent()

    private val releaseResponseBody = """
        {"title":"Geogaddi","year":2002,"genres":["Electronic"],"styles":["IDM"],
        "labels":[{"name":"Warp Records","catno":"WARPCD177"}]}
    """.trimIndent()

    private fun makeScanner(
        governorInputs: () -> ScanGovernor.ScanGovernorInputs,
        egressConsentProvider: suspend () -> Boolean = { true },
        pollMs: Long = 40L,
        admissionCandidateDao: DiscogsAdmissionCandidateDao = db.discogsAdmissionCandidateDao(),
    ): DiscogsScanner = DiscogsScanner(
        pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
        discogsCandidateDao = db.discogsCandidateDao(),
        discogsAdmissionCandidateDao = admissionCandidateDao,
        songDao = db.songDao(),
        discogsClient = discogs(),
        governorInputs = governorInputs,
        discogsEgressConsentProvider = egressConsentProvider,
        transactionRunner = { block -> db.withTransaction { block() } },
        governorPollMs = pollMs,
    )

    /**
     * **Rite of the Unwearied Witness, Gate F test seam.** Counts every call
     * to [discogsAdmissionCandidates] — the non-sargable `TRIM(artist)`/
     * `TRIM(title)` full-`songs`-table scan Gate F's own watermark exists to
     * stop re-running every tick once nothing remains to admit. Delegates to
     * the REAL Room-backed DAO for the actual query (Kotlin interface
     * delegation), so behavior is unchanged — only observed.
     */
    private class CountingAdmissionDao(
        private val delegate: DiscogsAdmissionCandidateDao,
    ) : DiscogsAdmissionCandidateDao by delegate {
        @Volatile var callCount: Int = 0
            private set

        override suspend fun discogsAdmissionCandidates(limit: Int): List<SongEntity> {
            callCount++
            return delegate.discogsAdmissionCandidates(limit)
        }
    }

    // =========================================================================
    // fetchLoop — governor Halt rides through; CL-INV-3 consent-false rides
    // through with zero egress; Admitted+consent-true actually RUNS the pass.
    // =========================================================================

    @Test
    fun `fetchLoop rides through a governor Halt — the loop coroutine never terminates and never runs the pass`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner(governorInputs = ::haltedInputs)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        delay(200L) // several poll cycles at pollMs=40

        assertTrue("a Halt must never terminate the loop's own coroutine", job.isActive)
        assertEquals("a halted governor must never let the pass reach the network", 0, server.requestCount)
        assertNull(
            "a halted governor must never let the pass admit a pending_discogs_enrichment row",
            db.pendingDiscogsEnrichmentDao().findBySongId(1L),
        )
        job.cancel()
    }

    @Test
    fun `fetchLoop rides through CL-INV-3 consent-false — zero network egress even though the governor is Admitted`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val scanner = makeScanner(governorInputs = ::admittedInputs, egressConsentProvider = { false })

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        delay(200L)

        assertTrue("the loop must ride through CL-INV-3 reading false, never terminate", job.isActive)
        assertEquals(
            "CL-INV-3 off must gate ALL network egress, regardless of the governor's own verdict",
            0,
            server.requestCount,
        )
        assertNull(
            "no pending_discogs_enrichment row may be admitted while consent is off",
            db.pendingDiscogsEnrichmentDao().findBySongId(1L),
        )
        job.cancel()
    }

    @Test
    fun `fetchLoop runs the bounded pass on Admitted plus consent-true — a real Discogs lookup resolves the row to DONE`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))
        val scanner = makeScanner(governorInputs = ::admittedInputs)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        try {
            var resolved = false
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && !resolved) {
                delay(20L)
                resolved = db.pendingDiscogsEnrichmentDao().findBySongId(1L)?.stage == DiscogsFetchStage.DONE
            }
            assertTrue(
                "an Admitted+consent-true iteration must actually run DiscogsFetchPass.run — admit the song, " +
                    "search, resolve, and reach DONE, driven entirely by the loop with no other driver",
                resolved,
            )
        } finally {
            job.cancel()
        }
    }

    // =========================================================================
    // EnrichmentPassSingleFlight — the loop-vs-WorkManager-backstop guard (WW-INV-2).
    // =========================================================================

    @Test
    fun `runDiscogsFetchExclusive admits only one concurrent caller — the second is skipped, never queued`() = runBlocking {
        val ran = java.util.concurrent.atomic.AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val firstJob = launch(Dispatchers.Default) {
            EnrichmentPassSingleFlight.runDiscogsFetchExclusive {
                ran.incrementAndGet()
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
        }
        firstStarted.await()

        val secondResult = EnrichmentPassSingleFlight.runDiscogsFetchExclusive {
            ran.incrementAndGet()
        }

        releaseFirst.complete(Unit)
        firstJob.join()

        assertEquals("only the first caller's block may run while the Discogs slot is held", 1, ran.get())
        assertNull("a caller arriving while the slot is held gets null, never runs its block", secondResult)
    }

    @Test
    fun `a caller can re-enter runDiscogsFetchExclusive after the slot is released`() = runBlocking {
        val first = EnrichmentPassSingleFlight.runDiscogsFetchExclusive { 1 }
        val second = EnrichmentPassSingleFlight.runDiscogsFetchExclusive { 2 }
        assertEquals(1, first)
        assertEquals(2, second)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate F — admission fast-path watermark.
    // `memory/proposed/campaign_rite_of_the_unwearied_witness.md` §6 Gate F.
    // =========================================================================

    @Test
    fun `Gate F -- cold start runs a real admission scan on the very first tick`() = runBlocking {
        val countingDao = CountingAdmissionDao(db.discogsAdmissionCandidateDao())
        val scanner = makeScanner(governorInputs = ::admittedInputs, admissionCandidateDao = countingDao, pollMs = 30L)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        try {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && countingDao.callCount == 0) {
                delay(10L)
            }
            assertTrue(
                "the watermark must start ARMED — the very first iteration must run a real admission scan",
                countingDao.callCount >= 1,
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `Gate F -- the watermark disarms once nothing to admit and no stage rows exist, stopping further admission scans`() = runBlocking {
        // A blank-artist song can NEVER be admitted (DiscogsAdmissionCandidateDao's
        // own TRIM(artist) != '' predicate) — the query returns empty every
        // single tick, deterministically driving the watermark to disarm.
        db.songDao().upsert(listOf(song(1L).copy(artist = "  ")))
        val countingDao = CountingAdmissionDao(db.discogsAdmissionCandidateDao())
        val scanner = makeScanner(governorInputs = ::admittedInputs, admissionCandidateDao = countingDao, pollMs = 25L)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        try {
            // Several poll cycles — enough for the watermark to disarm and
            // settle.
            delay(400L)
            val settledCount = countingDao.callCount
            assertTrue("at least one real scan must have run before disarming", settledCount >= 1)

            // Several MORE poll cycles — a disarmed watermark must produce
            // ZERO further admission scans.
            delay(400L)
            assertEquals(
                "once disarmed, the loop must skip admitEligibleSongs entirely on every subsequent tick " +
                    "— no further growth in the admission-scan call count",
                settledCount,
                countingDao.callCount,
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `Gate F -- nudge re-arms a disarmed watermark and the next tick re-runs the admission scan`() = runBlocking {
        db.songDao().upsert(listOf(song(1L).copy(artist = "  ")))
        val countingDao = CountingAdmissionDao(db.discogsAdmissionCandidateDao())
        val scanner = makeScanner(governorInputs = ::admittedInputs, admissionCandidateDao = countingDao, pollMs = 25L)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
        try {
            // Let the watermark disarm and settle.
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
                "a nudge must re-arm the watermark — the NEXT tick must run a real admission scan again",
                countingDao.callCount > settledCount,
            )
        } finally {
            job.cancel()
        }
    }

    /**
     * **Nudge-generation guard (Logis [P2], promoted to a fix) — closes the
     * lost-wake race on the admission-ENABLED post-pass write.** A `nudge()`
     * landing WHILE an admission-enabled [DiscogsScanner.fetchLoop] pass is
     * in flight — after that pass's own [DiscogsAdmissionCandidateDao]
     * snapshot, before the loop's own post-pass watermark write — used to be
     * silently clobbered: the pass found nothing, so the post-pass write did
     * an unconditional `set(false)`, disarming the exact re-arm the nudge had
     * just announced.
     *
     * [RacingAdmissionDao] below fires the scanner's own `nudge()` from
     * WITHIN [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates] — the
     * precise race window `admissionRearmGeneration`'s own KDoc names (after
     * the tick's `rearmGenAtTickStart` snapshot, before the post-pass write).
     * Every song in this fixture has a blank artist, so
     * [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates] genuinely
     * finds nothing to admit every tick — absent the fix, the FIRST such
     * racing nudge would still get clobbered back to disarmed and the scan
     * call count would settle (stop growing), exactly like the sibling
     * "watermark disarms" test above. With the fix, the generation guard
     * detects the in-flight nudge and refuses to disarm, so the call count
     * must keep growing tick after tick, indefinitely.
     */
    private class RacingAdmissionDao(
        private val delegate: DiscogsAdmissionCandidateDao,
        private val nudge: () -> Unit,
    ) : DiscogsAdmissionCandidateDao by delegate {
        @Volatile var callCount: Int = 0
            private set

        override suspend fun discogsAdmissionCandidates(limit: Int): List<SongEntity> {
            callCount++
            // Fire the race INSIDE the DB call, before the loop's own
            // post-pass write — the exact window the generation guard exists
            // to close.
            nudge()
            return delegate.discogsAdmissionCandidates(limit)
        }
    }

    @Test
    fun `Gate F fix -- a nudge racing a nothing-found admission-enabled tick leaves the watermark ARMED, never permanently disarming`() = runBlocking {
        db.songDao().upsert(listOf(song(1L).copy(artist = "  ")))
        lateinit var scanner: DiscogsScanner
        val racingDao = RacingAdmissionDao(db.discogsAdmissionCandidateDao()) { scanner.nudge() }
        scanner = makeScanner(governorInputs = ::admittedInputs, admissionCandidateDao = racingDao, pollMs = 25L)

        val job = launch(Dispatchers.Default) { scanner.fetchLoop() }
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
                    "admission scan call count must keep growing, never permanently settle/stop",
                racingDao.callCount > earlyCount,
            )
        } finally {
            job.cancel()
        }
    }
}
