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

package com.voxmachinaaudio.player.data.enrichment.discogs

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [DiscogsFetchPass] raw-`IOException` containment — Rite of the Steadfast
 * Courtesy, Gate A (merge-blocker). `memory/proposed/
 * campaign_rite_of_the_steadfast_courtesy.md` §"Gate A — Discogs
 * raw-IOException containment", A1/A2, SC-INV-1/SC-INV-2.
 *
 * **Mirrors [DiscogsFetchPassTest]'s own real-Room-DAO + [MockWebServer]-backed
 * real [DiscogsApiClient] harness verbatim** (Antecessor reuse — the SAME
 * fixture, not a new one). Injects a raw `java.io.IOException` at the OkHttp
 * transport layer via [SocketEffect.CloseSocket] on
 * [MockResponse.Builder.onRequestStart] (the server closes the TCP socket the
 * instant it accepts the connection, before ever reading the request — the
 * no-response outage case: DNS failure / connect-read timeout / connection
 * reset all manifest to the client identically, as an uncaught `IOException`
 * out of [DiscogsApiClient.search]/[DiscogsApiClient.fetchRelease], which
 * internally catch only `org.json.JSONException`, never `IOException`).
 *
 * **A2 — no separate [DiscogsFetchWorker] test.** [DiscogsFetchWorker.doWork]
 * (read in full) is a thin delegator with ZERO try/catch of its own around
 * [DiscogsFetchPass.run] — the identical shape
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.doWork]
 * has (no worker-level test exists for that sibling either; WorkManager's
 * `doWork` also resolves `AppDatabase.getInstance`/`DiscogsApiClient.shared`
 * as hard singletons with no injection seam, so a genuine `doWork()`-level
 * JVM test would require inventing new test infrastructure this codebase's
 * own AcoustID sibling never built). Once A1 makes [DiscogsFetchPass.run]
 * itself never throw for `IOException` (proved below), `doWork`'s own
 * "defined `Result`, never an uncaught throw" contract (SC-INV-2) follows
 * directly — there is nothing left at the worker layer for a separate test
 * to exercise that this suite does not already cover one layer down.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsFetchPassOutageContainmentTest {

    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        EnrichmentHostRateLimiter.resetForTest()
        // EnrichmentFetchCache is a process-wide singleton (see
        // DiscogsFetchPassTest's own setUp KDoc) — this class shares the
        // "Boards of Canada"/"Geogaddi" fixture with several sibling Discogs
        // suites; without a reset here, a search/resolve cache entry cached
        // by an EARLIER-running test class leaks in and short-circuits this
        // class's own MockWebServer expectations.
        EnrichmentFetchCache.resetForTest()
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun discogs() = DiscogsApiClient(
        consumerKey = "key",
        consumerSecret = "secret",
        client = OkHttpClient(),
        baseUrl = baseUrl(),
    )

    private fun song(id: Long, artist: String = "Boards of Canada", album: String = "Geogaddi", title: String = "Track $id") = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = album,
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
        releaseYear = null,
        enrichmentWriteBackGeneration = 0L,
        albumMedia = null,
    )

    private val closeSocketResponse = MockResponse.Builder()
        .onRequestStart(SocketEffect.CloseSocket())
        .build()

    private val searchResponseBody = """
        {"results":[{"id":123,"title":"Boards Of Canada - Geogaddi","year":"2002",
        "genre":["Electronic"],"style":["IDM"],"label":["Warp Records"],"catno":"WARPCD177",
        "country":"UK","resource_url":"https://api.discogs.com/releases/123"}]}
    """.trimIndent()

    private val releaseResponseBody = """
        {"title":"Geogaddi","year":2002,"genres":["Electronic"],"styles":["IDM"],
        "labels":[{"name":"Warp Records","catno":"WARPCD177"}]}
    """.trimIndent()

    private suspend fun run(clock: () -> Long = { 0L }) = DiscogsFetchPass.run(
        pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
        candidateDao = db.discogsCandidateDao(),
        songDao = db.songDao(),
        admissionCandidateDao = db.discogsAdmissionCandidateDao(),
        discogsClient = discogs(),
        discogsEgressConsentEnabled = true,
        clock = clock,
    )

    // =========================================================================
    // A1 / SC-INV-1 — SEARCH-stage IOException containment
    // =========================================================================

    @Test
    fun `SC-INV-1 -- a raw IOException at SEARCH records an attempt and backoff for that row, never HALT_PASS`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(closeSocketResponse)
        // Deliberately only ONE MockResponse enqueued -- if the row's own
        // isEligibleForAttempt backoff guard wrongly fires again on an
        // IMMEDIATELY-following same-clock tick below, that second attempt
        // would fail loudly against an empty queue rather than silently
        // re-attempting.

        run(clock = { 0L })

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "an IOException must stay AT SEARCH (a bounded per-row attempt+backoff), never advance and never FAILED on the first hit",
            DiscogsFetchStage.SEARCH,
            row.stage,
        )
        assertEquals("exactly one attempt must be charged for the thrown row", 1, row.attemptCount)
        assertTrue("lastAttemptAtMs must be stamped so backoff eligibility can be computed", row.lastAttemptAtMs != null)

        // The immediately-following tick, same clock instant -- the backoff
        // window recorded above must genuinely gate this row; ZERO additional
        // requests issued and attemptCount unchanged proves isEligibleForAttempt
        // skipped it rather than re-attempting.
        val requestCountBeforeSecondTick = server.requestCount
        val secondTickResult = run(clock = { 0L })
        assertEquals(requestCountBeforeSecondTick, server.requestCount)
        assertEquals(1, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.attemptCount)
        assertTrue(secondTickResult.workRemaining)
    }

    @Test
    fun `SC-INV-1 -- an IOException on one row's SEARCH does not starve a second queued row in the SAME pass`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L, artist = "Aphex Twin", album = "Selected Ambient Works")))
        server.enqueue(closeSocketResponse) // song 1's own /database/search
        server.enqueue(MockResponse(code = 200, body = searchResponseBody)) // song 2's own /database/search
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody)) // song 2's own /releases/{id}

        run()

        val row1 = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals("the thrown row stays at SEARCH, bounded attempt+backoff, never aborting the tick", DiscogsFetchStage.SEARCH, row1.stage)
        assertEquals(1, row1.attemptCount)

        val row2 = db.pendingDiscogsEnrichmentDao().findBySongId(2L)!!
        assertEquals(
            "the SIBLING row must still be fully processed in the SAME pass -- the whole tick must not have aborted",
            DiscogsFetchStage.DONE,
            row2.stage,
        )
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `SC-INV-1 -- a 429 suspends Host DISCOGS, which then skips a sibling SEARCH row via the A2 isSuspended continue gate`() = runBlocking {
        // Rite of the Truthful Passage, Gate A [Logis P1, gate-close fixup] --
        // renamed and rewritten from this test's own pre-Gate-A name/comment
        // ("the RateLimited HALT_PASS branch is UNTOUCHED... a 429 still
        // halts the whole tick"), which described DELETED behavior: Gate A
        // changed DiscogsSearchResult.RateLimited's own branch from
        // `return StepOutcome.HALT_PASS` to `return StepOutcome.CONTINUE`
        // (DiscogsFetchPass.processSearchStage's own KDoc at that branch).
        // Song 2's own SEARCH row is skipped for a DIFFERENT reason now: song
        // 1's 429 calls EnrichmentHostRateLimiter.recordSuspension(DISCOGS,
        // ...), and song 2's row -- genuinely reached by this SAME SEARCH
        // loop's next iteration, never abandoned by an early `return` -- then
        // hits the loop-top `EnrichmentHostRateLimiter.isSuspended(DISCOGS)`
        // check, which [A.2] made a per-row `continue` (skip THIS row, keep
        // walking any further siblings), not the old whole-pass `break`. The
        // OBSERVABLE result below (exactly one request, workRemaining,
        // Host.DISCOGS suspended) is therefore unchanged from the pre-Gate-A
        // reading -- only the CAUSAL mechanism producing it is.
        db.songDao().upsert(listOf(song(1L), song(2L)))
        server.enqueue(MockResponse(code = 429))
        // Deliberately no second response -- proves song 2's own SEARCH is
        // never attempted once Host.DISCOGS is suspended, mirroring the
        // pre-existing CL-INV-6 observable behavior this gate must not
        // regress (its CAUSE changed, per the KDoc above; its OUTCOME did
        // not).

        val result = run()

        assertEquals(1, server.requestCount)
        assertTrue(result.workRemaining)
        assertTrue(EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS))
    }

    // =========================================================================
    // A1 / SC-INV-1 — RESOLVE-stage IOException containment
    // =========================================================================

    @Test
    fun `SC-INV-1 -- a raw IOException at RESOLVE records an attempt and backoff for that row, never HALT_PASS`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.RESOLVE,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(
                    songId = 1L, discogsReleaseId = 123L, title = null, year = null, genres = "", styles = "",
                    labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true,
                ),
            ),
        )
        server.enqueue(closeSocketResponse)

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "an IOException must stay AT RESOLVE (a bounded per-row attempt+backoff), never DONE and never FAILED on the first hit",
            DiscogsFetchStage.RESOLVE,
            row.stage,
        )
        assertEquals(1, row.attemptCount)
        assertTrue(row.lastAttemptAtMs != null)
    }

    @Test
    fun `INV-1 -- a chronic IOException at SEARCH, far past the retired ceiling, still never terminates -- records attempt only`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                attemptCount = com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff.MAX_ATTEMPTS * 50,
                lastAttemptAtMs = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        server.enqueue(closeSocketResponse)

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "INV-1 (Rite of the Unwearied Witness, Gate A) -- an operational failure (IOException included) NEVER produces a terminal row, no matter how large attemptCount already is -- recordOperationalFailure is reused verbatim, no separate IOException taxonomy",
            DiscogsFetchStage.SEARCH,
            row.stage,
        )
        assertNull(row.failureReason)
        assertEquals(com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff.MAX_ATTEMPTS * 50 + 1, row.attemptCount)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate H ("Non-429 transient host
    // backpressure") — pass-level widen confirmation. This harness already
    // proves the row-level containment shape (SC-INV-1 above); these two
    // tests additionally assert the HOST-level side-effect Gate H adds: a
    // genuine transient (raw IOException / unclassified 5xx) widens
    // Host.DISCOGS's steady-state pacing via
    // EnrichmentHostRateLimiter.recordTransientDistress, while a
    // deterministic 4xx (already terminal, never operational) does NOT.
    // =========================================================================

    @Test
    fun `Gate H -- a raw IOException at SEARCH widens Host DISCOGS's steady-state pacing interval`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(closeSocketResponse)

        assertNull(
            "setup: DISCOGS must carry no recorded widen before this pass runs",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.DISCOGS),
        )

        run(clock = { 0L })

        val state = EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.DISCOGS)
        assertTrue(
            "a raw IOException at SEARCH must widen Host.DISCOGS's pacing (Gate H), was $state",
            state != null && state.intervalMs > EnrichmentHostRateLimiter.Host.DISCOGS.minIntervalMs,
        )
        assertFalse(
            "Gate H's widen must NOT set a hard suspension -- isSuspended stays false for a non-429 transient",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS),
        )
    }

    @Test
    fun `Gate H -- a deterministic 400 at SEARCH does NOT widen Host DISCOGS's pacing`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 400))

        run(clock = { 0L })

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "setup: a 400 must route to terminal FAILED, confirming this exercised the deterministic branch, not the transient one",
            DiscogsFetchStage.FAILED,
            row.stage,
        )
        assertNull(
            "a deterministic 4xx must never widen Host.DISCOGS's pacing -- only genuine transient distress does (Gate H)",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.DISCOGS),
        )
    }
}
