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
import androidx.room.withTransaction
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff
import com.voxmachinaaudio.player.data.enrichment.EnrichmentPassTiming
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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
import kotlin.random.Random

/**
 * [DiscogsFetchPass] — Rite of the Concordant Ledger, Gate 1 ("Read
 * pipeline, INERT"). `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G1, §7 CL-INV-1/CL-INV-3/
 * CL-INV-5/CL-INV-6/CL-INV-9.
 *
 * **Real in-memory Room DAOs + a [MockWebServer]-backed real [DiscogsApiClient]
 * — NEVER the real Discogs service.** Mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPassTest]'s
 * own "exercise the FULL assembled pipeline against a mock server" idiom,
 * using real Room DAOs (proven against real SQL in
 * [PendingDiscogsEnrichmentDaoTest]) rather than hand-written fakes for the
 * DB half — this pass's own admission step depends on a real SQL `LEFT JOIN`
 * predicate ([DiscogsAdmissionCandidateDao]) that a hand-fake could not
 * exercise faithfully.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsFetchPassTest {

    // Rite of the Measured Draught, Gate G1 — a zero-returning [Random]
    // double so pre-existing tests asserting an EXACT deterministic
    // `nextBackoffMs(n)`-boundary eligibility deadline keep working under
    // G1's added jitter draw (mirrors EnrichmentHostRateLimiterTest's own
    // ZeroRandom, TD-1 precedent).
    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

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
        // Rite of the Measured Draught, Gate G2 — EnrichmentFetchCache is a
        // process-wide singleton; without a reset here, a search-leg/resolve-leg
        // cache entry written by an EARLIER test method (many of which share
        // the same "Boards of Canada"/"Geogaddi"/discogsReleaseId=123 fixture)
        // would leak into a LATER test method and short-circuit its own
        // MockWebServer expectations.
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

    private fun song(
        id: Long,
        artist: String = "Boards of Canada",
        album: String = "Geogaddi",
        title: String = "Track $id",
        releaseYear: Int? = null,
        enrichmentWriteBackGeneration: Long = 0L,
        albumMedia: String? = null,
    ) = SongEntity(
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
        releaseYear = releaseYear,
        enrichmentWriteBackGeneration = enrichmentWriteBackGeneration,
        albumMedia = albumMedia,
    )

    private suspend fun run(egressConsentEnabled: Boolean = true) = DiscogsFetchPass.run(
        pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
        candidateDao = db.discogsCandidateDao(),
        songDao = db.songDao(),
        admissionCandidateDao = db.discogsAdmissionCandidateDao(),
        discogsClient = discogs(),
        discogsEgressConsentEnabled = egressConsentEnabled,
        clock = { 0L },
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

    // Gate G2 Veritas remediation [Juris P1] -- a SECOND, genuinely
    // DISTINCT release (id=999), used to prove two "<unknown>"-sentinel
    // songs do NOT silently inherit each other's candidate set.
    private val unrelatedSearchResponseBody = """
        {"results":[{"id":999,"title":"Unrelated Artist - Unrelated Album","year":"1999",
        "genre":["Jazz"],"style":["Fusion"],"label":["Some Other Label"],"catno":"SOL001",
        "country":"US","resource_url":"https://api.discogs.com/releases/999"}]}
    """.trimIndent()

    private val unrelatedReleaseResponseBody = """
        {"title":"Unrelated Album","year":1999,"genres":["Jazz"],"styles":["Fusion"],
        "labels":[{"name":"Some Other Label","catno":"SOL001"}]}
    """.trimIndent()

    // =========================================================================
    // CL-INV-3 — consent-gate-first
    // =========================================================================

    @Test
    fun `CL-INV-3 - zero admission and zero network calls when discogsEgressConsentEnabled is false`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        // Deliberately NOT enqueueing any MockResponse — a real request would
        // fail with "no response enqueued"; a wrongly-admitted pass fails
        // loudly rather than silently passing.

        val result = run(egressConsentEnabled = false)

        assertEquals(0, server.requestCount)
        assertEquals(DiscogsFetchPass.PassResult(workRemaining = false), result)
        assertTrue(
            "no pending_discogs_enrichment row may exist while consent is off",
            db.pendingDiscogsEnrichmentDao().findBySongId(1L) == null,
        )
    }

    // =========================================================================
    // Admission -> SEARCH -> RESOLVE -> DONE, full walk from empty
    // =========================================================================

    @Test
    fun `admission then SEARCH then RESOLVE resolves a song with usable tags to DONE in one pass`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        val result = run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.DONE, row.stage)
        assertFalse(result.workRemaining)
        assertEquals(2, server.requestCount)

        val candidate = db.discogsCandidateDao().findBySongId(1L).single()
        assertEquals(123L, candidate.discogsReleaseId)
        assertTrue(candidate.resolved)
        assertEquals("WARPCD177", candidate.catalogNumber)
        assertEquals("Electronic", candidate.genres)
        assertTrue(candidate.relevance in 0.0..1.0)
    }

    // =========================================================================
    // Rite of the Full Concordance, Gate 3 — the RESOLVE-stage /releases/{id}
    // fetch also wires released/identifiers/formats/extraartists end-to-end
    // into the seven new blind-write discogs_candidate columns.
    // =========================================================================

    private val fullConcordanceReleaseResponseBody = """
        {"title":"Geogaddi","year":2002,"genres":["Electronic"],"styles":["IDM"],
        "labels":[{"name":"Warp Records","catno":"WARPCD177"}],
        "released":"2002-02-04",
        "identifiers":[{"type":"Barcode","value":"5033142017529"}],
        "formats":[{"name":"CD","qty":"1","descriptions":["Album"]}],
        "extraartists":[
          {"name":"Michael Sandison","role":"Written-By","tracks":""},
          {"name":"Some Mastering Engineer","role":"Mastered By","tracks":""}
        ]}
    """.trimIndent()

    @Test
    fun `Gate 3 -- RESOLVE wires released, barcode, media, and curated credits into the new blind-write columns`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = fullConcordanceReleaseResponseBody))

        run()

        val candidate = db.discogsCandidateDao().findBySongId(1L).single()
        assertEquals("2002-02-04", candidate.releaseDate)
        assertEquals("5033142017529", candidate.barcode)
        assertEquals("CD (Album)", candidate.media)
        assertEquals("Michael Sandison", candidate.composer)
        // "Mastered By" is deliberately NOT on the curated allow-list --
        // FC-INV-4, never a blind extraartists dump.
        assertEquals(null, candidate.engineer)
    }

    @Test
    fun `Gate 3 -- a released day-00 placeholder is never fabricated into a stored releaseDate`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(
            MockResponse(
                code = 200,
                body = """{"title":"Geogaddi","year":2002,"released":"1987-07-00"}""",
            ),
        )

        run()

        val candidate = db.discogsCandidateDao().findBySongId(1L).single()
        assertEquals(null, candidate.releaseDate)
    }

    @Test
    fun `a song with a blank artist or a blank title is never admitted -- G1 matching refinement, the floor is artist AND title`() = runBlocking {
        db.songDao().upsert(listOf(song(2L, artist = "", album = "Geogaddi")))
        db.songDao().upsert(listOf(song(3L, artist = "Boards of Canada", title = "")))

        run()

        assertEquals(0, server.requestCount)
        assertTrue("blank artist must never be admitted, regardless of album/title", db.pendingDiscogsEnrichmentDao().findBySongId(2L) == null)
        assertTrue("blank title must never be admitted, regardless of album", db.pendingDiscogsEnrichmentDao().findBySongId(3L) == null)
    }

    // =========================================================================
    // Rite of the Faithful Concordance, Gate 1 ("Faithful Search") — the
    // mandatory structured artist=/release_title= primary search (FC-1),
    // with q/year/track dropped entirely. Admission floor (artist AND
    // title, album never required) is UNCHANGED — DiscogsAdmissionCandidateDao's
    // own class KDoc — but a song admitted with no album now surfaces an
    // honest local No Match (FC-5's own "album-less edge"), never a rescue
    // into another search shape.
    // =========================================================================

    @Test
    fun `a song with artist and title but NO album is admitted, then an honest No Match, never a network call -- FC-5`() = runBlocking {
        db.songDao().upsert(listOf(song(4L, artist = "Boards of Canada", album = "", title = "Roygbiv")))
        // Deliberately NO MockResponse enqueued — a wrongly-issued request
        // (release_title absent or empty) would fail loudly against an
        // empty queue.

        val result = run()

        assertEquals("a blank album must never issue a /database/search request", 0, server.requestCount)
        val row = db.pendingDiscogsEnrichmentDao().findBySongId(4L)
        assertTrue("a blank album must never block admission", row != null)
        assertEquals(DiscogsFetchStage.FAILED, row!!.stage)
        assertEquals(DiscogsFetchPass.FAILURE_REASON_NO_MATCH, row.failureReason)
        assertFalse(result.workRemaining)
    }

    @Test
    fun `the fully-tagged case sends ONLY structured artist, release_title, and type=release -- q, year, and track are never sent`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, releaseYear = 2002)))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        run()

        val request = server.takeRequest()
        assertEquals("Boards of Canada", request.url.queryParameter("artist"))
        assertEquals("Geogaddi", request.url.queryParameter("release_title"))
        assertEquals("release", request.url.queryParameter("type"))
        assertFalse("FC-1 -- q must never be sent", request.url.queryParameterNames.contains("q"))
        assertFalse("FC-1 -- year must never be sent, even when the song has a releaseYear", request.url.queryParameterNames.contains("year"))
        assertFalse("FC-1 -- track must never be sent", request.url.queryParameterNames.contains("track"))
    }

    // =========================================================================
    // Gate-close remediation [P0, Logis] — wire-level proof. The pre-existing
    // DiscogsQueryNormalizerTest coverage exercises DiscogsQueryNormalizer.normalizeAlbum
    // in isolation only; nothing proved the STRIPPED value actually reaches
    // the outbound release_title= param this fetch pass sends. Mirrors the
    // structured-param test above (`request.url.queryParameter(...)`), but
    // with an edition-suffixed album tag so the assertion is load-bearing on
    // DiscogsQueryNormalizer actually running in the real SEARCH call path,
    // not merely on DiscogsFetchPass sending the raw tag through unmodified.
    // =========================================================================

    @Test
    fun `an edition-suffixed album is normalized before it reaches the outbound release_title param -- gate-close remediation P0`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, album = "Atmosphere (Deluxe)")))
        server.enqueue(MockResponse(code = 200, body = """{"results":[]}"""))

        run()

        val request = server.takeRequest()
        assertEquals(
            "the edition suffix must be stripped before the outbound release_title= param, never sent raw",
            "Atmosphere",
            request.url.queryParameter("release_title"),
        )
    }

    @Test
    fun `a song already admitted (any stage) is never re-admitted`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.DONE,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )

        // No MockResponse enqueued — a re-admission would attempt a fresh
        // SEARCH and fail loudly against an empty queue.
        val result = run()

        assertEquals(0, server.requestCount)
        assertEquals(DiscogsFetchStage.DONE, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
        assertFalse(result.workRemaining)
    }

    // =========================================================================
    // Genuine no-match — terminal, never a retry loop
    // =========================================================================

    @Test
    fun `Discogs zero results transitions the SEARCH row directly to FAILED, never a retryable transient`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 200, body = """{"results":[]}"""))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.FAILED, row.stage)
        assertEquals(DiscogsFetchPass.FAILURE_REASON_NO_MATCH, row.failureReason)
    }

    // =========================================================================
    // CL-INV-6 — RateLimited HALT
    // =========================================================================

    @Test
    fun `a 429 response HALTS the pass and suspends Host DISCOGS — CL-INV-6`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        server.enqueue(MockResponse(code = 429))
        // No second response enqueued — proves the pass does NOT attempt
        // song 2's own SEARCH call after the 429 halts the whole pass.

        val result = run()

        assertEquals(1, server.requestCount)
        assertTrue(result.workRemaining)
        assertTrue(
            "Host.DISCOGS must be suspended after a 429",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS),
        )
        // The row that triggered the 429 stays at SEARCH (transient, retried
        // later) — never FAILED, never DONE.
        assertEquals(DiscogsFetchStage.SEARCH, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
    }

    @Test
    fun `a suspended Host DISCOGS blocks a later pass from attempting any SEARCH row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.DISCOGS, retryAfterMs = 120_000L)

        val result = run()

        assertEquals(0, server.requestCount)
        assertTrue(result.workRemaining)
    }

    // =========================================================================
    // Ceiling / backoff
    // =========================================================================

    @Test
    fun `INV-1 -- a row past the retired MAX_ATTEMPTS ceiling stays non-terminal after an HTTP 500 -- records attempt only`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                attemptCount = EnrichmentBackoff.MAX_ATTEMPTS - 1,
                lastAttemptAtMs = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        server.enqueue(MockResponse(code = 500))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.SEARCH, row.stage)
        assertNull(row.failureReason)
        assertEquals(EnrichmentBackoff.MAX_ATTEMPTS, row.attemptCount)
    }

    @Test
    fun `INV-1 cross-tick -- an operational failure retries at a genuine SECOND network dispatch once its own backoff elapses, then resolves`() = runBlocking {
        // The rite's own core claim, proven end-to-end rather than merely
        // compositionally (pass-level non-terminal + EnrichmentBackoffTest's
        // own pure-function eligibility): a row that failed operationally at
        // t0 gets a genuine SECOND network attempt at a later tick, once its
        // self-widening backoff has elapsed — not a one-shot retry, not a
        // silent drop.
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                attemptCount = 0,
                lastAttemptAtMs = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )

        // Tick 1 (t0 = 0L) — an operational failure (HTTP 500).
        server.enqueue(MockResponse(code = 500))
        DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { 0L },
        )

        val afterFirstTick = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(1, server.requestCount)
        assertEquals(
            "INV-1 — an operational failure never produces a terminal row",
            DiscogsFetchStage.SEARCH,
            afterFirstTick.stage,
        )
        assertEquals(1, afterFirstTick.attemptCount)

        // A tick BEFORE the backoff interval elapses must NOT dispatch a
        // second request — isEligibleForAttempt still gates the retry
        // cadence even though no ceiling gates the retry COUNT any more.
        val stillWithinBackoff = EnrichmentBackoff.nextBackoffMs(afterFirstTick.attemptCount) - 1
        DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { stillWithinBackoff },
        )
        assertEquals(
            "still inside the backoff window — no second dispatch yet",
            1,
            server.requestCount,
        )

        // Tick 2 — the clock now advances PAST attemptCount=1's own
        // self-widening backoff interval. This is a genuine SECOND network
        // dispatch, not a cached/replayed outcome — MockWebServer only ever
        // answers a queued response once.
        val pastBackoff = EnrichmentBackoff.nextBackoffMs(afterFirstTick.attemptCount) + 1
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))
        DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { pastBackoff },
            rng = ZeroRandom,
        )

        // DiscogsFetchPass's own SEARCH-then-RESOLVE loops both run INSIDE
        // this SAME run() call, and the RESOLVE loop's own findByStage query
        // is issued fresh AFTER the SEARCH loop completes (not a stale
        // pre-tick snapshot) — so a row the SEARCH loop just advanced to
        // RESOLVE this SAME tick is picked up and resolved immediately,
        // consuming BOTH queued responses in this one run() call (the
        // Discogs leg's own documented same-pass SEARCH->RESOLVE cascade).
        assertEquals(
            "the SEARCH-stage genuine SECOND dispatch, immediately cascading to a RESOLVE dispatch this SAME tick",
            3,
            server.requestCount,
        )
        val afterSecondTick = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "a successful response on the SECOND attempt must resolve the row all the way through — " +
                "INFINITY resolves, it does not hang forever",
            DiscogsFetchStage.DONE,
            afterSecondTick.stage,
        )
        assertNull(afterSecondTick.failureReason)
    }

    @Test
    fun `a row with a recent lastAttemptAtMs inside its own backoff window is skipped, not attempted again`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                attemptCount = 1,
                lastAttemptAtMs = 0L,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        // clock() = 0L in run() — the SAME instant as lastAttemptAtMs, well
        // inside EnrichmentBackoff.nextBackoffMs(1)'s own positive interval.

        val result = run()

        assertEquals(0, server.requestCount)
        assertTrue(result.workRemaining)
        assertEquals(DiscogsFetchStage.SEARCH, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
    }

    // =========================================================================
    // Rite of the Patient Witness, Gate 2 ("Discogs parity") — permanent-
    // direct-terminal routing, reduced readmit budget, lifetime cap, and the
    // idempotent stage-skip on re-admission (fire path + crash-stranded
    // counterexample).
    // =========================================================================

    @Test
    fun `a 400 on SEARCH routes direct-to-terminal as MALFORMED_REQUEST, never reaching the transient ceiling`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 400))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.FAILED, row.stage)
        assertEquals(DiscogsFetchPass.FAILURE_REASON_MALFORMED_REQUEST, row.failureReason)
        // Direct-terminal on the FIRST attempt — no attempt-ceiling machinery
        // was consulted at all (attemptCount would need MAX_ATTEMPTS tries to
        // reach a ceiling otherwise).
    }

    @Test
    fun `a 404 on SEARCH routes direct-to-terminal as NOT_FOUND, never reaching the transient ceiling`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 404))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.FAILED, row.stage)
        assertEquals(DiscogsFetchPass.FAILURE_REASON_NOT_FOUND, row.failureReason)
    }

    @Test
    fun `a 400 on RESOLVE routes direct-to-terminal as MALFORMED_REQUEST`() = runBlocking {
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
                DiscogsCandidateEntity(songId = 1L, discogsReleaseId = 123L, title = null, year = null, genres = "", styles = "", labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true),
            ),
        )
        server.enqueue(MockResponse(code = 400))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.FAILED, row.stage)
        assertEquals(DiscogsFetchPass.FAILURE_REASON_MALFORMED_REQUEST, row.failureReason)
    }

    @Test
    fun `a 404 on RESOLVE is an honest absence -- advances straight to DONE, never touches failureReason`() = runBlocking {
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
                DiscogsCandidateEntity(songId = 1L, discogsReleaseId = 123L, title = null, year = null, genres = "", styles = "", labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true),
            ),
        )
        server.enqueue(MockResponse(code = 404))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.DONE, row.stage)
        assertEquals(null, row.failureReason)
    }

    // Rite of the Unwearied Witness, Gate D — the readmit-budget/lifetime-cap
    // tests that used to live here (`EnrichmentReadmission.REDUCED_READMIT_
    // BUDGET`/`MAX_READMISSIONS`, `FAILURE_REASON_TRANSIENT_EXHAUSTED[_FINAL]`)
    // are deleted wholesale — that entire mechanism no longer exists.

    @Test
    fun `idempotent skip FIRES -- a re-admitted row with candidates already persisted skips SEARCH entirely, zero requests`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                readmitCount = 1,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(songId = 1L, discogsReleaseId = 123L, title = null, year = null, genres = "", styles = "", labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true),
            ),
        )
        // Deliberately NO MockResponse enqueued for a /database/search call —
        // a wrongly-fired search would fail loudly against an empty queue.
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        run()

        assertEquals("the skip must charge zero /database/search egress", 1, server.requestCount)
        assertEquals(
            "the skip advances straight to RESOLVE, which this pass then walks in the SAME invocation",
            DiscogsFetchStage.DONE,
            db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage,
        )
    }

    @Test
    fun `P0 -- U6 tag-staleness re-admission of a row with readmitCount greater than 0 clears stale candidates and genuinely re-searches, never skips`() = runBlocking {
        // Logis + Magos Juris gate-close counterexample, Rite of the Patient
        // Witness Gate 2 re-audit (2026-08-10): a row transiently re-admitted
        // ONCE earlier in its life (readmitCount = 1) reached DONE with a
        // persisted candidate set. A LATER tag edit bumps the song's own
        // enrichmentWriteBackGeneration and U6 re-admits the row to SEARCH --
        // recordReAdmission deliberately does NOT reset readmitCount (a tag
        // edit is not a chargeable re-admission). Before this fixup, the
        // Gate 2 idempotent skip (`readmitCount > 0 && candidates present`)
        // would wrongly fire on the OLD, pre-edit candidate set and never
        // re-search against the corrected tags -- a CL-INV-5 regression.
        //
        // The song's own tag-edit write-back bumped its LIVE generation to 1
        // -- findStaleTerminalRows' own generation-mismatch predicate fires
        // against the row's stale admittedAtGeneration = 0 below (Room's
        // `upsert` REPLACEs the same PK row, exactly like
        // TagWriteBackOrchestrator's own real bump would leave the song's
        // row after the fact -- no separate generation-writer DAO needed
        // here, only the resulting live value matters to this sweep).
        db.songDao().upsert(listOf(song(1L, artist = "Boards of Canada", album = "Geogaddi", title = "Roygbiv", enrichmentWriteBackGeneration = 1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.DONE,
                readmitCount = 1, // one prior TRANSIENT re-admission already landed
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L, // stale -- the song's own live generation is now 1
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(songId = 1L, discogsReleaseId = 999L, title = null, year = null, genres = "", styles = "", labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true),
            ),
        )

        // Deliberately NO MockResponse enqueued for the wrongly-skipped path
        // -- if the skip wrongly fires, requestCount stays 0 and this test's
        // own assertions below fail loudly rather than silently passing.
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        val result = run()

        assertEquals(
            "U6 tag-staleness re-admission must NEVER skip the SEARCH stage regardless of readmitCount -- a real /database/search request is required",
            2,
            server.requestCount,
        )
        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.DONE, row.stage)
        assertEquals("the tag-staleness re-admission must not itself charge the lifetime re-admit cap", 1, row.readmitCount)
        val candidate = db.discogsCandidateDao().findBySongId(1L).single()
        assertEquals(
            "the stale, pre-tag-edit candidate (999) must be REPLACED by the fresh candidate (123) matched against the corrected tags",
            123L,
            candidate.discogsReleaseId,
        )
        assertFalse(result.workRemaining)
    }

    @Test
    fun `crash-stranded counterexample -- readmitCount ZERO with candidates already persisted does NOT skip, genuinely re-searches`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                readmitCount = 0, // never genuinely re-admitted -- a crash-stranded write, not a confirmed prior cycle
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(songId = 1L, discogsReleaseId = 999L, title = null, year = null, genres = "", styles = "", labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true),
            ),
        )
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        run()

        assertEquals("readmitCount == 0 must never skip -- a genuine SEARCH call is required", 2, server.requestCount)
        val candidate = db.discogsCandidateDao().findBySongId(1L).single()
        assertEquals("the stale stranded candidate (999) must be REPLACED by the fresh genuine search result (123)", 123L, candidate.discogsReleaseId)
    }

    // =========================================================================
    // P1 gate-close fixup, Rite of the Patient Witness, Gate 2 re-audit
    // (2026-08-10, Scrutator) — reAdmitStaleTerminalRows' own delete +
    // recordReAdmission must be ATOMIC. A crash mid-sweep must roll BOTH
    // writes back, never strand the row DONE/FAILED with an empty candidate
    // set.
    // =========================================================================

    @Test
    fun `P1 -- U6 re-admission delete plus recordReAdmission are atomic -- a crash between them rolls BOTH back`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, artist = "Boards of Canada", album = "Geogaddi", title = "Roygbiv", enrichmentWriteBackGeneration = 1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.DONE,
                readmitCount = 1,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L, // stale -- the song's own live generation is now 1
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(songId = 1L, discogsReleaseId = 999L, title = null, year = null, genres = "", styles = "", labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true),
            ),
        )

        // A DiscogsCandidateDao decorator that performs the REAL delete, then
        // throws -- simulates a crash landing exactly between
        // candidateDao.deleteBySongId and pendingDiscogsEnrichmentDao.recordReAdmission
        // inside reAdmitStaleTerminalRows' own transactionRunner block. The
        // surrounding db.withTransaction (the SAME real production shape
        // DiscogsFetchWorker.doWork supplies) must roll the delete back too.
        val crashAfterDeleteCandidateDao = object : DiscogsCandidateDao by db.discogsCandidateDao() {
            override suspend fun deleteBySongId(songId: Long) {
                db.discogsCandidateDao().deleteBySongId(songId)
                throw IllegalStateException("simulated crash between delete and recordReAdmission")
            }
        }

        var threw = false
        try {
            DiscogsFetchPass.run(
                pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
                candidateDao = crashAfterDeleteCandidateDao,
                songDao = db.songDao(),
                admissionCandidateDao = db.discogsAdmissionCandidateDao(),
                discogsClient = discogs(),
                discogsEgressConsentEnabled = true,
                clock = { 0L },
                transactionRunner = { block -> db.withTransaction { block() } },
            )
        } catch (e: IllegalStateException) {
            threw = true
        }

        assertTrue("the simulated crash must propagate out of run()", threw)
        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "the row must remain at its ORIGINAL terminal stage -- recordReAdmission must have rolled back with the delete",
            DiscogsFetchStage.DONE,
            row.stage,
        )
        assertEquals(
            "admittedAtGeneration must remain STALE -- the rolled-back recordReAdmission never re-stamped it",
            0L,
            row.admittedAtGeneration,
        )
        val candidate = db.discogsCandidateDao().findBySongId(1L).single()
        assertEquals(
            "the OLD candidate must still be present -- the rolled-back delete never actually committed",
            999L,
            candidate.discogsReleaseId,
        )
    }

    // Rite of the Unwearied Witness, Gate D — the "readmit trigger wiring"
    // test that used to live here (DiscogsEnrichmentReadmission.readmitEligibleRows
    // called before DiscogsFetchPass.run) is deleted wholesale — that driver
    // no longer exists; a FAILED row is never automatically re-admitted any
    // more (no ceiling ever produces one to begin with, per INV-1/INV-2).

    // =========================================================================
    // Rite of the Faithful Concordance, Gate 1 — G1 gate-close remediation
    // (Task 3, Scrutator): no prior test proved DiscogsMatchEngine.applyResolveBoost's
    // format/track-title soft boosts actually change the PERSISTED relevance
    // after a real DB round-trip through the whole assembled pass (search ->
    // persist -> resolve -> persist again). DiscogsMatchEngineTest exercises
    // applyResolveBoost in isolation; this is the missing end-to-end proof.
    // =========================================================================

    private val boostSearchResponseBody = """
        {"results":[{"id":123,"title":"Totally Different Compilation Title","year":"2002",
        "genre":["Electronic"],"style":["IDM"],"label":["Warp Records"],"catno":"WARPCD177",
        "country":"UK","resource_url":"https://api.discogs.com/releases/123"}]}
    """.trimIndent()

    private val boostReleaseResponseBody = """
        {"title":"Geogaddi","year":2002,"genres":["Electronic"],"styles":["IDM"],
        "labels":[{"name":"Warp Records","catno":"WARPCD177"}],
        "formats":[{"name":"CD","descriptions":["Album"]}],
        "tracklist":[{"position":"3","title":"Roygbiv","artists":[{"name":"Boards of Canada"}]}]}
    """.trimIndent()

    @Test
    fun `RESOLVE-stage format and track-title soft boosts raise the persisted relevance above the pre-resolve SEARCH-stage value`() = runBlocking {
        // "Totally Different Compilation Title" deliberately does NOT
        // normalize-equal the query -- exactTitle stays false at SEARCH, so
        // the SEARCH-stage relevance lands below the 1.0 ceiling, leaving
        // genuine room for the RESOLVE-stage boosts to actually move it (an
        // already-exact-title candidate would already sit at 1.0, where a
        // boost is coerced away as a no-op -- see the year-boost KDoc note
        // this same gate-close pass added to DiscogsMatchEngine.scoreCandidates).
        db.songDao().upsert(listOf(song(1L, title = "Roygbiv", albumMedia = "CD")))
        server.enqueue(MockResponse(code = 200, body = boostSearchResponseBody))
        server.enqueue(MockResponse(code = 200, body = boostReleaseResponseBody))

        // A DiscogsCandidateDao decorator that captures the row
        // processResolveStage reads via findTopCandidate -- called ONCE,
        // immediately before the /releases/{id} fetch, so this is exactly
        // the SEARCH-stage-persisted relevance/isExactMatch pair, read back
        // through a real DB round-trip (not a value computed in-test).
        var preResolveRelevance: Double? = null
        var preResolveIsExactMatch: Boolean? = null
        val capturingCandidateDao = object : DiscogsCandidateDao by db.discogsCandidateDao() {
            override suspend fun findTopCandidate(songId: Long): DiscogsCandidateEntity? {
                val top = db.discogsCandidateDao().findTopCandidate(songId)
                if (preResolveRelevance == null) {
                    preResolveRelevance = top?.relevance
                    preResolveIsExactMatch = top?.isExactMatch
                }
                return top
            }
        }

        DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = capturingCandidateDao,
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { 0L },
        )

        val preResolve = requireNotNull(preResolveRelevance) { "the RESOLVE-stage read must have fired" }
        val persisted = db.discogsCandidateDao().findTopCandidate(1L)!!
        assertEquals(DiscogsFetchStage.DONE, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
        assertTrue(
            "the pre-resolve SEARCH-stage relevance must be below the 1.0 ceiling for this boost to be provable",
            preResolve < 1.0,
        )
        assertTrue(
            "the RESOLVE-stage format+track-title soft boosts (FORMAT_MATCH_BOOST + TRACK_TITLE_MATCH_BOOST) must raise the persisted relevance above the pre-resolve SEARCH-stage value",
            persisted.relevance > preResolve,
        )
        assertEquals("Roygbiv", persisted.matchedTrackTitle)
        assertEquals("CD (Album)", persisted.media)
        assertFalse(
            "SEARCH-stage isExactMatch must genuinely have been false (no catno/exact-title match) for this boost to be provable",
            preResolveIsExactMatch ?: true,
        )
        assertFalse(
            "a soft boost alone must never flip isExactMatch true -- only scoreCandidates' own catno hard boost may ever do that",
            persisted.isExactMatch,
        )
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate B [C] ("Inter-stage-safe time-box").
    // `memory/proposed/campaign_rite_of_the_unwearied_witness.md` §6 Gate B
    // [C], §5 INV-13, §8 R3/R4. A saturated SEARCH backlog (eligible count
    // exceeding BATCH_WALL_CLOCK_BUDGET_MS / Host.DISCOGS.minIntervalMs,
    // ~475) must never consume the WHOLE pass budget and leave RESOLVE
    // entirely unattempted -- a genuine forward-progress floor, not merely
    // `workRemaining == true` (which the naive pre-Gate-C shared-budget
    // defect would ALSO report).
    // =========================================================================

    @Test
    fun `INV-13 -- a saturated SEARCH backlog past the ~475 eligible-count threshold never starves RESOLVE of its own floor`() = runBlocking {
        db.songDao().upsert((1L..480L).map { song(it) })
        val searchDao = db.pendingDiscogsEnrichmentDao()
        // 480 eligible SEARCH rows -- past the ~475
        // (BATCH_WALL_CLOCK_BUDGET_MS / Host.DISCOGS.minIntervalMs) threshold
        // the campaign names -- every one genuinely eligible (never
        // attempted). None of these are ever actually dispatched over the
        // network THIS tick (the REAL advancing clock below crosses SEARCH's
        // own reserved-fraction sub-budget on the very first per-row check),
        // proving the backlog alone -- not real network cost -- is what a
        // pre-Gate-C single shared budget would have let starve RESOLVE.
        for (songId in 1L..480L) {
            searchDao.upsert(
                PendingDiscogsEnrichmentEntity(
                    songId = songId,
                    stage = DiscogsFetchStage.SEARCH,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                    admittedAtGeneration = 0L,
                ),
            )
        }

        // The RESOLVE-stage row this test proves still gets served.
        db.songDao().upsert(listOf(song(999L)))
        searchDao.upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 999L,
                stage = DiscogsFetchStage.RESOLVE,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(songId = 999L, discogsReleaseId = 123L, title = null, year = null, genres = "", styles = "", labels = "", catalogNumber = null, country = null, rank = 0, relevance = 1.0, isExactMatch = true),
            ),
        )
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        // A REAL advancing clock (never a frozen `clock = { 0L }`) — mirrors
        // this codebase's own established "counter-based clock" idiom (this
        // file's own INV-1 cross-tick test above; also
        // EnrichmentFetchPassCompositionTest's precedent, per that test's own
        // KDoc). batchStartMs and searchStageStartMs both read 0L (calls
        // 1-2); every call from the SEARCH loop's own FIRST per-row budget
        // check onward (call 3+) jumps to just past HALF the total budget --
        // past SEARCH's own reserved fraction (2 remaining stages: SEARCH +
        // RESOLVE), but leaving RESOLVE's own subsequently-recomputed
        // sub-budget (the wall-clock genuinely remaining) still positive.
        var callCount = 0
        val staggeredClock = {
            callCount++
            if (callCount <= 2) 0L else (EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS / 2) + 1L
        }

        val result = DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = staggeredClock,
        )

        assertEquals(
            "SEARCH's own reserved-fraction sub-budget must bail BEFORE any of the 480 saturated rows are attempted -- zero SEARCH-leg requests this tick",
            1,
            server.requestCount,
        )
        assertEquals(
            "every one of the 480 SEARCH rows must remain untouched -- the backlog was genuinely saturating, not drained",
            480,
            db.pendingDiscogsEnrichmentDao().findByStage(DiscogsFetchStage.SEARCH).size,
        )
        assertEquals(
            "INV-13 -- the RESOLVE-stage row must still be OBSERVED to advance (a genuine stage-transition, not merely workRemaining == true, which the naive pre-Gate-C defect would also report)",
            DiscogsFetchStage.DONE,
            db.pendingDiscogsEnrichmentDao().findBySongId(999L)!!.stage,
        )
        assertTrue("SEARCH's own 480-row backlog is still outstanding", result.workRemaining)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate F — admission fast-path.
    // `memory/proposed/campaign_rite_of_the_unwearied_witness.md` §6 Gate F.
    // =========================================================================

    @Test
    fun `Gate F -- admissionScanEnabled = false skips admitEligibleSongs entirely, zero row admitted`() = runBlocking {
        // Otherwise-perfectly-eligible admission candidate — artist AND
        // title both non-blank, no existing pending_discogs_enrichment row.
        // With admission disabled, this song must NOT be admitted at all.
        db.songDao().upsert(listOf(song(1L)))

        val result = DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { 0L },
            admissionScanEnabled = false,
        )

        assertEquals("admission must be skipped wholesale — zero admitted this pass", 0, result.admittedThisPass)
        assertNull(
            "no pending_discogs_enrichment row may be created while admission is disabled",
            db.pendingDiscogsEnrichmentDao().findBySongId(1L),
        )
        assertEquals("no admission means no SEARCH request either", 0, server.requestCount)
    }

    @Test
    fun `Gate F -- admissionScanEnabled = false still walks a PRE-EXISTING eligible SEARCH row (Gate A infinity is unaffected)`() = runBlocking {
        // The song's own tags are irrelevant here — its
        // pending_discogs_enrichment row already exists (as if admitted by
        // an EARLIER pass); this proves the row is walked and resolved
        // purely off that pre-existing row, never re-derived via admission
        // (admissionScanEnabled = false below means admitEligibleSongs is
        // never even called this tick).
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        val result = DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { 0L },
            admissionScanEnabled = false,
        )

        assertEquals(0, result.admittedThisPass)
        assertEquals(
            "the PRE-EXISTING row must still be fully walked to DONE — the stage walks are UNCONDITIONAL, " +
                "never gated by admissionScanEnabled (Gate A's own retry-forever guarantee depends on this)",
            DiscogsFetchStage.DONE,
            db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage,
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `Gate F -- PassResult anyStageRowsObserved is a DB-row-existence signal, true even when a row is present but backoff-ineligible`() = runBlocking {
        // Scrutator [P2] PIN, mechanized: "every stage work-list is empty"
        // must mean DB-row-existence (findByStage returns zero rows), NEVER
        // an eligibility-filtered count. This row was JUST attempted (clock
        // 0L) and is therefore NOT yet eligible for a retry at clock 0L —
        // isEligibleForAttempt's own backoff gate skips it before it ever
        // reaches processSearchStage — but it is unambiguously PRESENT in
        // the DB. anyStageRowsObserved must read true regardless.
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                attemptCount = 1,
                lastAttemptAtMs = 0L,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        // Deliberately no MockResponse enqueued — a wrongly-dispatched
        // request fails loudly rather than silently passing.

        val result = DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { 0L },
        )

        assertEquals(0, server.requestCount)
        assertTrue(
            "a backoff-parked (present-but-not-yet-eligible) row must keep anyStageRowsObserved TRUE — " +
                "this is what stops the scanner's own watermark from false-latching a parked backlog",
            result.anyStageRowsObserved,
        )
    }

    @Test
    fun `Gate F -- anyStageRowsObserved is TRUE the very tick a row's own processing hits an operational failure`() = runBlocking {
        // The exact gap this gate closes: [workRemaining] is NOT set on the
        // CONTINUE path recordOperationalFailure returns through (this
        // file's sibling DiscogsFetchPassOutageContainmentTest proves the
        // SAME shape at "records an attempt and backoff... never HALT_PASS" —
        // that test's OWN first run() call, whose result it never inspects,
        // is exactly this scenario). anyStageRowsObserved must NOT depend on
        // that branch at all — it is derived from the raw findByStage(SEARCH)
        // snapshot taken BEFORE this row was ever dispatched.
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(
            mockwebserver3.MockResponse.Builder()
                .onRequestStart(mockwebserver3.SocketEffect.CloseSocket())
                .build(),
        )

        val result = DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { 0L },
        )

        assertEquals(DiscogsFetchStage.SEARCH, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
        assertTrue(
            "anyStageRowsObserved must read true even on the SAME tick a fresh operational failure lands — " +
                "never rely on workRemaining's own narrower, eligibility-adjacent semantics",
            result.anyStageRowsObserved,
        )
    }

    @Test
    fun `Gate F -- admittedThisPass and anyStageRowsObserved are both false when truly nothing exists anywhere`() = runBlocking {
        // No songs, no pending rows — the genuine "safe to disarm" case.
        val result = DiscogsFetchPass.run(
            pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
            candidateDao = db.discogsCandidateDao(),
            songDao = db.songDao(),
            admissionCandidateDao = db.discogsAdmissionCandidateDao(),
            discogsClient = discogs(),
            discogsEgressConsentEnabled = true,
            clock = { 0L },
        )

        assertEquals(0, result.admittedThisPass)
        assertFalse(result.anyStageRowsObserved)
    }

    // =========================================================================
    // Rite of the Measured Draught, Gate G2 — Discogs BOTH-LEG request
    // coalescing. `memory/proposed/campaign_rite_of_the_measured_draught.md`
    // §3, MD-G2-1, MD-G2-2.
    // =========================================================================

    @Test
    fun `G2 search leg -- a second same-album sibling hits the search cache, zero second network call, and gets its OWN Matched outcome`() = runBlocking {
        // song(1) and song(2) share the default fixture's artist/album --
        // ONLY one search response and one release response enqueued. If
        // the search leg (or the resolve leg, since both siblings resolve
        // to the SAME discogsReleaseId=123) were NOT coalesced, this pass
        // would attempt 4 requests against a 2-deep queue and fail loudly
        // (MockWebServer has no more responses to give).
        db.songDao().upsert(listOf(song(1L), song(2L)))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        val result = run()

        assertEquals(
            "one search + one resolve for the whole album -- BOTH legs coalesced",
            2,
            server.requestCount,
        )
        assertFalse(result.workRemaining)
        val row1 = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        val row2 = db.pendingDiscogsEnrichmentDao().findBySongId(2L)!!
        assertEquals(DiscogsFetchStage.DONE, row1.stage)
        assertEquals(
            "the coalesced sibling must still get its OWN row advanced to DONE -- MD-G2-2, a cache hit never merely skips",
            DiscogsFetchStage.DONE,
            row2.stage,
        )
        // MD-G2-2 -- the sibling's own Matched outcome is genuinely
        // re-scored/re-written locally, not merely inherited by reference.
        val candidate2 = db.discogsCandidateDao().findBySongId(2L).single()
        assertEquals(123L, candidate2.discogsReleaseId)
        assertTrue(candidate2.resolved)
        assertEquals("WARPCD177", candidate2.catalogNumber)
    }

    @Test
    fun `G2 search leg -- a cached NoMatch is REPLAYED as each sibling's own terminal write, never merely skipped`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        // Only ONE zero-result response enqueued -- an uncoalesced pass
        // would issue a second /database/search for song 2 and fail
        // loudly against an empty queue.
        server.enqueue(MockResponse(code = 200, body = """{"results":[]}"""))

        run()

        assertEquals(1, server.requestCount)
        val row1 = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        val row2 = db.pendingDiscogsEnrichmentDao().findBySongId(2L)!!
        assertEquals(DiscogsFetchStage.FAILED, row1.stage)
        assertEquals(DiscogsFetchPass.FAILURE_REASON_NO_MATCH, row1.failureReason)
        assertEquals(
            "MD-G2-2 -- a cached NoMatch must REPLAY song 2's OWN terminal write, not merely skip it silently",
            DiscogsFetchStage.FAILED,
            row2.stage,
        )
        assertEquals(DiscogsFetchPass.FAILURE_REASON_NO_MATCH, row2.failureReason)
    }

    @Test
    fun `G2 search leg -- various-artists tracks (different artist, same album) do NOT collide in the cache`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, artist = "Artist A", album = "Various Album", title = "Track One"),
                song(2L, artist = "Artist B", album = "Various Album", title = "Track Two"),
            ),
        )
        // TWO responses enqueued -- a wrongly-coalesced pass would consume
        // only one and leave the second sibling's row un-terminal (never
        // reached, since it never even issues its own genuinely-distinct
        // search).
        server.enqueue(MockResponse(code = 200, body = """{"results":[]}"""))
        server.enqueue(MockResponse(code = 200, body = """{"results":[]}"""))

        run()

        assertEquals(
            "different artist per track -- FC-1's own artist= key means these are genuinely distinct searches",
            2,
            server.requestCount,
        )
        assertEquals(DiscogsFetchStage.FAILED, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
        assertEquals(DiscogsFetchStage.FAILED, db.pendingDiscogsEnrichmentDao().findBySongId(2L)!!.stage)
    }

    @Test
    fun `G2 search leg -- case-folded artist coalesces onto the SAME cache entry as the differently-cased original`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, artist = "The Beatles", album = "Abbey Road", title = "Come Together"),
                song(2L, artist = "the beatles", album = "Abbey Road", title = "Something"),
            ),
        )
        // Only ONE search + ONE resolve enqueued -- case-fold coalescing
        // (§3.1's explicit lowercase() step, since normalizeTagText alone
        // does not case-fold) is what keeps this pass from needing a
        // second pair.
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        run()

        assertEquals(
            "\"The Beatles\" and \"the beatles\" must hit the SAME cache entry",
            2,
            server.requestCount,
        )
        assertEquals(DiscogsFetchStage.DONE, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
        assertEquals(DiscogsFetchStage.DONE, db.pendingDiscogsEnrichmentDao().findBySongId(2L)!!.stage)
    }

    @Test
    fun `G2 search leg -- two unrelated songs both carrying the FS-walker sentinel do NOT coalesce -- Juris P1 remediation`() = runBlocking {
        // Both songs fall back to the FS-walker's own "<unknown>" sentinel
        // for BOTH artist and album (MediaAnnalist.kt:588, SongDao.kt:887)
        // -- genuinely unrelated files, no real shared identity. Pre-fix,
        // both would key to the SAME cache entry and song 2 would silently
        // inherit song 1's candidate set. FOUR responses enqueued (two
        // distinct search/resolve pairs) -- if the sentinel pair were wrongly
        // coalesced, only two would be consumed and the other two would sit
        // unconsumed (a silent-pass smell this assertion catches via the
        // exact request count, not merely "did not crash").
        db.songDao().upsert(
            listOf(
                song(1L, artist = "<unknown>", album = "<unknown>", title = "Track One"),
                song(2L, artist = "<unknown>", album = "<unknown>", title = "Track Two"),
            ),
        )
        // Enqueue order MUST match this pass's own execution order — the
        // SEARCH stage walks its FULL work-list (both rows) before the
        // RESOLVE stage's own separate loop begins (DiscogsFetchPass.run's
        // own two sequential stage loops), so both search responses go
        // FIRST, both release responses go SECOND.
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = unrelatedSearchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))
        server.enqueue(MockResponse(code = 200, body = unrelatedReleaseResponseBody))

        run()

        assertEquals(
            "the \"<unknown>\" sentinel pair must NEVER be cache-coalesced -- each song issues its OWN search + resolve",
            4,
            server.requestCount,
        )
        val candidate1 = db.discogsCandidateDao().findBySongId(1L).single()
        val candidate2 = db.discogsCandidateDao().findBySongId(2L).single()
        assertEquals(123L, candidate1.discogsReleaseId)
        assertEquals(
            "song 2 must resolve its OWN genuinely-distinct release, never inherit song 1's candidate set",
            999L,
            candidate2.discogsReleaseId,
        )
        assertEquals(
            "the sentinel pair must never even be WRITTEN to the search cache",
            null,
            EnrichmentFetchCache.cachedDiscogsSearch("<unknown>" to "<unknown>"),
        )
    }

    @Test
    fun `G2 search leg -- a RateLimited 429 outcome is never cached, MD-G2-1`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 429))

        run()

        assertEquals(
            "a transient RateLimited outcome must never poison the search cache -- it would permanently mask a later-fixable album",
            null,
            EnrichmentFetchCache.cachedDiscogsSearch("boards of canada" to "geogaddi"),
        )
    }

    @Test
    fun `G2 search leg -- a transient 500 Error outcome is never cached, MD-G2-1`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 500))

        run()

        assertEquals(
            null,
            EnrichmentFetchCache.cachedDiscogsSearch("boards of canada" to "geogaddi"),
        )
    }

    @Test
    fun `G2 search leg -- a raw IOException outcome is never cached, MD-G2-1`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(
            mockwebserver3.MockResponse.Builder()
                .onRequestStart(mockwebserver3.SocketEffect.CloseSocket())
                .build(),
        )

        run()

        assertEquals(
            "SC-INV-1's own per-row IOException containment must never write a poisoned cache entry",
            null,
            EnrichmentFetchCache.cachedDiscogsSearch("boards of canada" to "geogaddi"),
        )
        // The row itself is left retryable (operational failure), not FAILED.
        assertEquals(DiscogsFetchStage.SEARCH, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
    }

    @Test
    fun `G2 resolve leg -- two songs whose search resolves to the SAME discogsReleaseId share ONE releases fetch`() = runBlocking {
        // Deliberately DIFFERENT artist/album per song -- proves this is the
        // RESOLVE leg's OWN releaseId-keyed coalescing, not a search-leg
        // coalescing side effect (each song issues its OWN /database/search).
        db.songDao().upsert(
            listOf(
                song(1L, artist = "Boards of Canada", album = "Geogaddi", title = "Alpha"),
                song(2L, artist = "Boards of Canada", album = "Music Has the Right to Children", title = "Beta"),
            ),
        )
        // Both search responses point at the SAME discogsReleaseId=123 --
        // only ONE /releases/123 response enqueued. An uncoalesced resolve
        // leg would issue a second fetch and fail loudly against an empty
        // queue.
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 200, body = releaseResponseBody))

        run()

        assertEquals(
            "two searches (genuinely distinct queries) + ONE shared resolve",
            3,
            server.requestCount,
        )
        val row1 = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        val row2 = db.pendingDiscogsEnrichmentDao().findBySongId(2L)!!
        assertEquals(DiscogsFetchStage.DONE, row1.stage)
        assertEquals(
            "MD-G2-2 -- the coalesced resolve-leg sibling must still advance to DONE via its OWN row",
            DiscogsFetchStage.DONE,
            row2.stage,
        )
        val candidate2 = db.discogsCandidateDao().findBySongId(2L).single()
        assertTrue(candidate2.resolved)
        assertEquals("WARPCD177", candidate2.catalogNumber)
    }

    @Test
    fun `G2 resolve leg -- a RateLimited 429 on releases fetch is never cached, MD-G2-1`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        server.enqueue(MockResponse(code = 200, body = searchResponseBody))
        server.enqueue(MockResponse(code = 429))

        run()

        assertEquals(
            "a transient RateLimited resolve outcome must never poison the release cache",
            null,
            EnrichmentFetchCache.cachedDiscogsRelease(123L),
        )
        // Row stays at RESOLVE -- transient, retried later, never a terminal write.
        assertEquals(DiscogsFetchStage.RESOLVE, db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!.stage)
    }
}
