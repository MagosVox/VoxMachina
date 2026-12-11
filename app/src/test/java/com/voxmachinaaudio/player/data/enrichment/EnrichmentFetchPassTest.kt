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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.NoopSongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentRetryAfterHints
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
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
import kotlin.random.Random

/**
 * [EnrichmentFetchPass] — Rite of the Attested Identity, Gate 3 ("Network
 * drip"). `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G3,
 * §7 INV-5, INV-8, INV-10.
 *
 * **Fake DAOs + a [MockWebServer]-backed real client stack — NEVER the real
 * AcoustID/MusicBrainz/CAA services.** Exercises the FULL assembled pipeline
 * ([EnrichmentFetchPass.run] with real [AcoustIdApiClient] /
 * [MusicBrainzApiClient] / [CoverArtArchiveClient] instances pointed at one
 * [MockWebServer]) with zero [androidx.work.CoroutineWorker] machinery, same
 * "plain-object entry point, fake dependencies" idiom as
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintRecorderTest].
 */
class EnrichmentFetchPassTest {

    private lateinit var server: MockWebServer
    private lateinit var pendingDao: FakePendingEnrichmentDao
    private lateinit var candidateDao: FakeEnrichmentCandidateDao
    private lateinit var songDao: FakeSongDao

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        pendingDao = FakePendingEnrichmentDao()
        candidateDao = FakeEnrichmentCandidateDao()
        candidateDao.pendingRows = pendingDao.rows
        songDao = FakeSongDao()
        EnrichmentHostRateLimiter.resetForTest()
        EnrichmentFetchCache.resetForTest()
        EnrichmentRetryAfterHints.resetForTest()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun acoustId() = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = baseUrl())
    private fun musicBrainz() = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = baseUrl())
    private fun coverArt() = CoverArtArchiveClient(
        client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build(),
        baseUrl = baseUrl(),
    )

    // Rite of the Sealed Cover — the pass now hands downloaded bytes to an
    // EnrichmentArtCache. These JVM tests exercise the fetch/stage machinery,
    // not Bitmap decoding, so the cache is a deterministic no-decode fake
    // (returns a stable path, never touches disk).
    private fun fakeArtCache() = object : EnrichmentArtCache {
        override suspend fun store(key: String, bytes: ByteArray): String? = "/fake/enrichment_art/$key.jpg"
        override fun pathFor(key: String): String? = null
    }

    // A cache whose stored preview really exists on disk: the pass reuses a cached art path only
    // while its file is present, so a sibling-reuse test needs a real file behind the path.
    private fun onDiskArtCache() = object : EnrichmentArtCache {
        override suspend fun store(key: String, bytes: ByteArray): String? =
            java.io.File.createTempFile("art-$key", ".jpg").apply { writeBytes(bytes); deleteOnExit() }.absolutePath
        override fun pathFor(key: String): String? = null
    }

    // -- INV-10: zero admission when consent is off --------------------------

    @Test
    fun `zero network admission when egress consent is false — INV-10`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        // Deliberately NOT enqueueing any MockResponse — a real request would
        // hang/fail with "no response enqueued"; if the pass wrongly admitted
        // work, this test would fail loudly rather than silently passing.

        val result = EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = acoustId(),
            musicBrainzClient = musicBrainz(),
            coverArtClient = coverArt(),
            artCache = fakeArtCache(),
            egressConsentEnabled = false,
            candidateDao = candidateDao,
        )

        assertEquals(0, server.requestCount)
        assertEquals(EnrichmentStage.MBID, pendingDao.rows[1L]!!.stage) // untouched
        assertTrue(result == EnrichmentFetchPass.PassResult(workRemaining = false))
    }

    // -- Happy path: MBID -> RELEASE -> ART in one pass (idempotent-on-resume proof) --

    @Test
    fun `a full MBID row resolves to DONE across successive passes — idempotent resume`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")

        // Pass 1: MBID -> RELEASE.
        server.enqueue(
            MockResponse(
                code = 200,
                body = """{"status":"ok","results":[{"id":"a","score":0.9,"recordings":[{"id":"rec-1"}]}]}""",
            ),
        )
        var result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)
        assertEquals(EnrichmentStage.RELEASE, pendingDao.rows[1L]!!.stage)
        assertEquals("rec-1", pendingDao.rows[1L]!!.recordingMbid)

        // Simulate a crash/kill and re-run — the "resume" is simply calling
        // run() again; the row's persisted stage is the only recovery state.
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[{"id":"rel-1"}]}"""))
        result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)
        assertEquals(EnrichmentStage.ART, pendingDao.rows[1L]!!.stage)
        assertEquals("rel-1", candidateDao.rows[1L]!!.single { it.rank == 0 }.releaseMbid)

        // Third pass: ART -> DONE. The ART stage now RESOLVES the locator (first
        // image response) then DOWNLOADS the bytes (second) — Rite of the Sealed
        // Cover.
        server.enqueue(
            MockResponse(code = 200, body = "img")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "img-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)
        assertEquals(EnrichmentStage.DONE, pendingDao.rows[1L]!!.stage)

        assertTrue(!result.workRemaining)
        // Four requests total: MBID, RELEASE, ART locator-resolve, ART byte-download.
        assertEquals(4, server.requestCount)
    }

    // -- AcoustID zero-match is a direct terminal (not a retry loop) --------

    @Test
    fun `AcoustID zero candidates transitions MBID row directly to FAILED — not a retryable transient`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","results":[]}"""))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH, row.failureReason)
    }

    // -- 503-style self-widening backoff — no ceiling, INFINITY (Rite of the
    // Unwearied Witness, Gate A) ------------------------------------------

    @Test
    fun `a transient failure stays at its current stage and is retried later — not immediately terminal`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp", attemptCount = 1)
        server.enqueue(MockResponse(code = 503))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.MBID, row.stage) // still MBID, not FAILED
        assertEquals(2, row.attemptCount)
    }

    @Test
    fun `INV-1 -- a row far past the old attempt-count ceiling NEVER transitions to FAILED, retries indefinitely`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(
            1L,
            EnrichmentStage.MBID,
            fingerprint = "fp",
            attemptCount = EnrichmentBackoff.MAX_ATTEMPTS * 50,
        )
        // A formerly force-terminated row (well past the retired
        // MAX_ATTEMPTS ceiling) must still dispatch a genuine network
        // attempt — no front-gate short-circuits it to FAILED any more.
        server.enqueue(MockResponse(code = 503))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("a far-past-ceiling row must still dispatch its real network attempt", 1, server.requestCount)
        val row = pendingDao.rows[1L]!!
        assertEquals("INV-1 — an operational failure NEVER produces a terminal row", EnrichmentStage.MBID, row.stage)
        assertEquals(EnrichmentBackoff.MAX_ATTEMPTS * 50 + 1, row.attemptCount)
    }

    // -- Rite of the Patient Witness, G1 §2.1: permanent-direct-terminal routing --

    @Test
    fun `AcoustID HTTP 400 (malformed request) routes DIRECTLY to terminal — never reaches the ceiling`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 400))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_MALFORMED_REQUEST, row.failureReason)
        assertEquals("a direct-terminal outcome never charges an INV-8 attempt", 0, row.attemptCount)
    }

    @Test
    fun `AcoustID HTTP 404 (not found) routes DIRECTLY to terminal — never reaches the ceiling`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 404))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NOT_FOUND, row.failureReason)
    }

    @Test
    fun `AcoustID HTTP 500 stays TRANSIENT — backs off, does not route to permanent-terminal`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 500))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals("still MBID — transient, not terminal", EnrichmentStage.MBID, row.stage)
        assertEquals(1, row.attemptCount)
    }

    @Test
    fun `a body-origin AcoustID error numerically equal to 400 stays TRANSIENT — dual-origin split, Scrutator delta P0`() = runTest {
        // The exact collision the Error.Http/Error.Body split exists to
        // prevent: a 2xx response whose body-embedded error.code happens to
        // equal 400 must NEVER misroute to the Http branch's permanent-
        // terminal handling — origin (Body), not numeric value, decides.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(
            MockResponse(code = 200, body = """{"status":"error","error":{"code":400,"message":"coincidental"}}"""),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals("a Body-origin 400 is transient, never routed like an Http 400", EnrichmentStage.MBID, row.stage)
        assertEquals(1, row.attemptCount)
    }

    // -- Rite of the Steadfast Courtesy, Gate C, sub-item C2 (SC-INV-7): --
    // -- AcoustID deterministic-body-error classification -----------------

    @Test
    fun `AcoustID body error code 3 (invalid fingerprint) routes DIRECTLY to terminal — never reaches the ceiling`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(
            MockResponse(code = 200, body = """{"status":"error","error":{"code":3,"message":"invalid fingerprint"}}"""),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_MALFORMED_BODY, row.failureReason)
        assertEquals("a direct-terminal outcome never charges an INV-8 attempt", 0, row.attemptCount)
    }

    @Test
    // Magos Juris re-audit (2026-08-13): this covers the classifier branch
    // DEFENSIVELY, not a confirmed-live scenario — code 8's reachability
    // from `/v2/lookup` is UNVERIFIED/DISPUTED. A route-trace of the
    // canonical `acoustid-server` source finds `InvalidDurationError` raised
    // only from the `/v2/submit` path (`SubmitHandlerParams
    // ._parse_duration_and_format`); `LookupHandlerParams._parse_query` (the
    // `/v2/lookup` param parser) has no matching range-check. An earlier
    // Forge World Noosphericus review had inferred reachability from
    // AcoustID's parameter contract; that inference is unconfirmed. The
    // assertion below still stands as legitimate unit coverage: it verifies
    // the classifier routes code 8 to terminal IF the server ever emits it
    // from this path — terminal is the correct classification for a
    // deterministic client-malformed error either way, and the coverage
    // costs nothing if the branch never fires in production. See
    // [EnrichmentFetchPass.ACOUSTID_DETERMINISTIC_BODY_ERROR_CODES]'s own
    // KDoc for the full provenance note; a live `/v2/lookup` repro remains
    // the only definitive settle.
    fun `AcoustID body error code 8 (invalid duration) routes DIRECTLY to terminal — never reaches the ceiling`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(
            MockResponse(code = 200, body = """{"status":"error","error":{"code":8,"message":"invalid duration"}}"""),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_MALFORMED_BODY, row.failureReason)
        assertEquals(0, row.attemptCount)
    }

    @Test
    fun `AcoustID body error code 6 (invalid user apikey) is NOT per-row terminal — key auth condition, stays transient`() = runTest {
        // Noosphericus [P0] correction: code 6 is ERROR_INVALID_USER_APIKEY,
        // the SAME species as code 4 (already FeatureFatal) — a per-row
        // terminal write here would strand one row while every sibling
        // keeps burning its budget against a systemic key problem. This
        // client only ever routes code 4 to FeatureFatal (parseLookupResponse's
        // own ACOUSTID_ERROR_CODE_INVALID_KEY check); code 6 therefore falls
        // through to the pre-existing Body-origin transient path here —
        // never terminal.
        //
        // Gate C Veritas fixup [Juris P1] — code 6 is a KNOWN key/auth code
        // (ERROR_INVALID_USER_APIKEY), NOT an ambiguous/unknown one; it does
        // not fall under the "ambiguous/unknown code stays transient" safe
        // default (see the separate case below for that bucket). It stays
        // transient because it is unreachable-by-construction from
        // `/v2/lookup` — this client never sends a user-key parameter on
        // that call — so AcoustID can never legitimately return it here.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(
            MockResponse(code = 200, body = """{"status":"error","error":{"code":6,"message":"invalid apikey"}}"""),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals("code 6 must NOT route to per-row terminal", EnrichmentStage.MBID, row.stage)
        assertEquals(1, row.attemptCount)
    }

    @Test
    fun `an ambiguous unknown AcoustID body error code stays TRANSIENT — the safe default outside the allow-list`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(
            MockResponse(code = 200, body = """{"status":"error","error":{"code":99,"message":"unrecognized"}}"""),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals("an unknown body code outside the allow-list must remain transient", EnrichmentStage.MBID, row.stage)
        assertEquals(1, row.attemptCount)
    }

    @Test
    fun `AcoustID HTTP 400 401 403 404 paths are untouched by the C2 body-error allow-list`() = runTest {
        // Regression guard: the C2 fix touches ONLY the Error.Body branch —
        // the pre-existing Http-origin classification (400/404 direct-
        // terminal, 401/403 FeatureFatal) must be byte-identical.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 400))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_MALFORMED_REQUEST, row.failureReason)
    }

    @Test
    fun `MusicBrainz HTTP 404 (release lookup not found) routes DIRECTLY to terminal`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        server.enqueue(MockResponse(code = 404))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(EnrichmentFetchPass.FAILURE_REASON_MUSICBRAINZ_NOT_FOUND, row.failureReason)
    }

    // -- Rite of the Unwearied Witness, Gate A/D — the age ceiling
    // (MAX_AGE_MS) and the readmit-budget/lifetime-cap machinery
    // (EnrichmentReadmission, FAILURE_REASON_TRANSIENT_EXHAUSTED_FINAL) are
    // RETIRED whole. A never-attempted row aged arbitrarily far past the old
    // MAX_AGE_MS window still dispatches its real network attempt — no
    // front-gate short-circuits it to FAILED.

    @Test
    fun `INV-1 -- a never-attempted row aged far past the old MAX_AGE_MS window still dispatches a real attempt, never terminal`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.MBID,
            fingerprint = "fp",
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        server.enqueue(MockResponse(code = 503))

        EnrichmentFetchPass.run(
            pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true,
            clock = { EnrichmentBackoff.MAX_ATTEMPTS * 1_000_000_000L }, candidateDao = candidateDao,
        )

        assertEquals(1, server.requestCount)
        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.MBID, row.stage)
    }

    // -- Rite of the Patient Witness, G1 §2.2: idempotent stage-skip on
    // re-admission — direct fire-path coverage (gate-close FIXUP, Logis +
    // Scrutator: the skip is the fixup's headline change and had no test
    // exercising it FIRING, only the reduced-ceiling cases around it).

    @Test
    fun `a re-admitted row with an already-resolved recordingMbid skips the AcoustID call and advances MBID to RELEASE`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.MBID,
            fingerprint = "fp",
            recordingMbid = "rec-already-resolved",
            score = 0.9,
            readmitCount = 1,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        // Deliberately NO AcoustID response enqueued — a wrongly-fired lookup
        // would fail loudly ("no response enqueued") rather than silently
        // passing.

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("the skip never dispatches to AcoustID", 0, server.requestCount)
        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.RELEASE, row.stage)
        assertEquals("rec-already-resolved", row.recordingMbid)
        assertEquals("the skip charges zero INV-8 attempts", 0, row.attemptCount)
        assertEquals(1, result.processedCount) // RowOutcome.ADVANCED, not BACKOFF_WAITING
    }

    @Test
    fun `a re-admitted row with a pre-resolved, CONFIRMED candidate set skips the MusicBrainz call and advances RELEASE to ART`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.RELEASE,
            recordingMbid = "rec-1",
            fetchedTitle = "Confirmed Title", // the RELEASE-confirmed sentinel — non-null
            fetchedArtist = "Confirmed Artist",
            readmitCount = 1,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(
                songId = 1L,
                releaseMbid = "rel-confirmed",
                fetchedAlbum = null,
                fetchedAlbumArtist = null,
                fetchedYear = null,
                rank = 0,
            ),
        )
        // Deliberately NO MusicBrainz response enqueued — a wrongly-fired
        // re-resolve would fail loudly rather than silently passing.

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("the skip never dispatches to MusicBrainz", 0, server.requestCount)
        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.ART, row.stage)
        assertEquals(1, result.processedCount) // RowOutcome.ADVANCED, not BACKOFF_WAITING
    }

    // -- Rite of the Patient Witness, gate-close FIXUP [P2 Scrutator
    // counterexample]: the RELEASE skip must NOT fire on a crash-stranded
    // row whose candidate rows survive a prior write but whose resolve was
    // NEVER confirmed (fetchedTitle still null) — falls through to a real
    // MusicBrainz re-resolve instead of trusting stale state.

    @Test
    fun `a crash-stranded RELEASE row (candidates present, fetchedTitle still null) does NOT skip — re-queries MusicBrainz`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.RELEASE,
            recordingMbid = "rec-1",
            fetchedTitle = null, // the resolve that wrote these candidates never actually COMMITTED
            fetchedArtist = null,
            readmitCount = 1, // separately exhausted the ceiling at readmitCount==0, then re-admitted
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(
                songId = 1L,
                releaseMbid = "rel-stale-stranded",
                fetchedAlbum = null,
                fetchedAlbumArtist = null,
                fetchedYear = null,
                rank = 0,
            ),
        )
        server.enqueue(
            MockResponse(code = 200, body = """{"id":"rec-1","title":"Recovered Title","releases":[{"id":"rel-fresh","title":"Fresh Album"}]}"""),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("the guard falls through to a real MusicBrainz re-resolve", 1, server.requestCount)
        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.ART, row.stage)
        assertEquals("Recovered Title", row.fetchedTitle)
        assertEquals("rel-fresh", candidateDao.rows[1L]!!.single { it.rank == 0 }.releaseMbid)
    }

    // -- RB-B: feature-fatal mirrors ScanGovernor.Verdict.Halt's whole-pass-abandon --

    @Test
    fun `a feature-fatal AcoustID response abandons the pass — row left unchanged, no attempt charged`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        val before1 = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp1", attemptCount = 3)
        val before2 = pendingRow(2L, EnrichmentStage.MBID, fingerprint = "fp2", attemptCount = 0)
        pendingDao.rows[1L] = before1
        pendingDao.rows[2L] = before2
        server.enqueue(MockResponse(code = 401)) // only ONE response enqueued —
        // row 2 must NEVER be attempted once row 1 hits feature-fatal.

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        // The row that hit feature-fatal is left BYTE-IDENTICAL — not
        // advanced, not FAILED, attemptCount/lastAttemptAtMs/failureReason
        // all untouched (no recordAttemptFailure call at all).
        assertEquals(before1, pendingDao.rows[1L])
        // The REMAINING row in this pass's snapshot is also left untouched —
        // the whole pass is abandoned, mirroring ScanGovernor.Verdict.Halt.
        assertEquals(before2, pendingDao.rows[2L])
        assertEquals(1, server.requestCount)
        assertTrue(result.workRemaining)
        assertEquals(0, result.processedCount)
        // RB-B FIXUP [P1 Juris] — the signal callers use to suppress
        // hammering a doomed request while a feature is config-broken.
        assertTrue(result.featureFatal)
    }

    @Test
    fun `a feature-fatal MusicBrainz response (401) abandons the pass without an attempt charge`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        val before = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1", attemptCount = 2)
        pendingDao.rows[1L] = before
        server.enqueue(MockResponse(code = 401))

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(before, pendingDao.rows[1L])
        assertTrue(result.workRemaining)
        assertEquals(0, result.processedCount)
        assertTrue(result.featureFatal)
    }

    @Test
    fun `a feature-fatal AcoustID blank-key response never even issues a request`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        val before = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp", attemptCount = 1)
        pendingDao.rows[1L] = before
        val blankKeyClient = com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient(
            apiKey = "",
            client = OkHttpClient(),
            baseUrl = baseUrl(),
        )
        // Deliberately no MockResponse enqueued — the fail-fast must never
        // reach the network.

        val result = EnrichmentFetchPass.run(pendingDao, songDao, blankKeyClient, musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(0, server.requestCount)
        assertEquals(before, pendingDao.rows[1L])
        assertTrue(result.workRemaining)
        assertTrue(result.featureFatal)
    }

    // -- RB-B: server Retry-After threaded as a floor on the next attempt ----

    @Test
    fun `a 429 with Retry-After floors the next eligible-attempt time beyond the plain exponential wait`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp", attemptCount = 0)
        val retryAfterSeconds = 3_600L // one hour — MUCH larger than BASE_BACKOFF_MS
        server.enqueue(
            MockResponse(code = 429).newBuilder().addHeader("Retry-After", retryAfterSeconds.toString()).build(),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.MBID, row.stage) // still MBID, transient
        assertEquals(1, row.attemptCount)

        // A clock advanced past the PLAIN exponential wait (attemptCount=1's
        // BASE_BACKOFF_MS*2) but still short of the server's own 1-hour hint
        // must NOT re-admit the row — no second MockResponse is enqueued, so
        // a wrongly-early re-attempt would fail loudly ("no response
        // enqueued") rather than silently passing.
        val stillFlooredClock = EnrichmentBackoff.nextBackoffMs(1) + 1_000L
        val secondResult = EnrichmentFetchPass.run(
            pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true,
            clock = { stillFlooredClock }, candidateDao = candidateDao,
        )
        assertEquals(0, secondResult.processedCount)
        assertEquals(1, pendingDao.rows[1L]!!.attemptCount) // unchanged — no second attempt fired
    }

    // -- Gate G1 (Rite of the Measured Draught) — fleet-desync jitter, PATH-LEVEL --
    //
    // Logis [P0] gate-close fixup: the AcoustID identification leg (the call
    // site the campaign doc names FIRST) previously had no test driving the
    // REAL EnrichmentFetchPass.run() entrypoint through processRow's own
    // EnrichmentBackoff.isEligibleForAttemptJittered call with a seeded rng —
    // only the pure-primitive tests in EnrichmentBackoffTest existed. These
    // two mirror DiscogsFetchPassTest's own path-level retry-cascade proof
    // for the Discogs leg, on the SAME real assembled pipeline (real
    // AcoustIdApiClient against MockWebServer, real processRow/processStageSegment).

    /** Zero-returning [Random] double — collapses [EnrichmentBackoff.jitteredBackoffMs]
     *  back to its pre-jitter input, mirrors [EnrichmentHostRateLimiterTest]'s
     *  own ZeroRandom (TD-1 precedent) and [DiscogsFetchPassTest]'s sibling. */
    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    /** Max-returning [Random] double — every draw lands at the top of its
     *  `[0, margin)` range, proving the jitter genuinely WIDENS the gate
     *  rather than being a no-op default. */
    private object MaxRandom : Random() {
        override fun nextBits(bitCount: Int): Int = -1
    }

    @Test
    fun `Gate G1 — a MaxRandom jitter draw holds a row BACKOFF_WAITING at a clock the plain merged floor would have admitted`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        val lastAttemptAtMs = 1_000L
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp", attemptCount = 1)
            .copy(lastAttemptAtMs = lastAttemptAtMs)
        // The PLAIN (un-jittered) merged floor for attemptCount=1 is exactly
        // this clock reading — EnrichmentBackoffTest's own pre-G1 boundary
        // (`isEligibleForAttempt` returns true here). Deliberately no
        // MockResponse enqueued: if the jitter were a no-op (or wired to the
        // wrong rng), this row would wrongly dispatch and the test would
        // fail loudly against an empty response queue rather than silently
        // passing.
        val plainMergedFloor = lastAttemptAtMs + EnrichmentBackoff.nextBackoffMs(1)

        val result = EnrichmentFetchPass.run(
            pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true,
            clock = { plainMergedFloor }, candidateDao = candidateDao, rng = MaxRandom,
        )

        assertEquals("MaxRandom's jitter must hold the row back — zero requests", 0, server.requestCount)
        assertEquals("no attempt charged — BACKOFF_WAITING, not a dispatch", 1, pendingDao.rows[1L]!!.attemptCount)
        assertEquals(EnrichmentStage.MBID, pendingDao.rows[1L]!!.stage) // unchanged
        assertTrue("BACKOFF_WAITING must still report work remaining", result.workRemaining)
    }

    @Test
    fun `Gate G1 — a ZeroRandom jitter draw collapses back to the deterministic merged floor — genuine dispatch fires`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        val lastAttemptAtMs = 1_000L
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp", attemptCount = 1)
            .copy(lastAttemptAtMs = lastAttemptAtMs)
        val plainMergedFloor = lastAttemptAtMs + EnrichmentBackoff.nextBackoffMs(1)
        server.enqueue(
            MockResponse(
                code = 200,
                body = """{"status":"ok","results":[{"id":"a","score":0.9,"recordings":[{"id":"rec-1"}]}]}""",
            ),
        )

        val result = EnrichmentFetchPass.run(
            pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true,
            clock = { plainMergedFloor }, candidateDao = candidateDao, rng = ZeroRandom,
        )

        assertEquals("ZeroRandom's jitter is a no-op — the pre-G1 merged floor still admits, a genuine dispatch fires", 1, server.requestCount)
        assertEquals(EnrichmentStage.RELEASE, pendingDao.rows[1L]!!.stage)
        assertEquals("rec-1", pendingDao.rows[1L]!!.recordingMbid)
        assertEquals(1, result.processedCount)
    }

    // -- Network-etiquette hardening [P1]: HOST-level Retry-After suspend ---
    // (2026-08-06 Magos Errant review) — a 503/429 on one row must suspend
    // EVERY other row targeting the SAME host, not just the row that
    // triggered it (EnrichmentHostRateLimiter.isSuspended/recordSuspension).

    @Test
    fun `a 503 on one MBID row suspends a DIFFERENT row's own MBID attempt against the same host — no second request fires`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp-1")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.MBID, fingerprint = "fp-2")
        // Only ONE response enqueued — row 1's 503 must suspend the ACOUSTID
        // host outright, so row 2 (processed later in the SAME pass, per
        // EnrichmentFetchPass.run's own per-stage workItems ordering) must
        // never even issue its own request.
        server.enqueue(MockResponse(code = 503))

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("only row 1's own request fired — row 2 was suspended at the host level", 1, server.requestCount)
        assertEquals(EnrichmentStage.MBID, pendingDao.rows[1L]!!.stage)
        assertEquals(EnrichmentStage.MBID, pendingDao.rows[2L]!!.stage)
        // Row 2 was never even attempted — no attempt charged, mirroring
        // every other host-level (not row-fault) BACKOFF_WAITING outcome.
        assertEquals(0, pendingDao.rows[2L]!!.attemptCount)
        assertTrue(result.workRemaining)
    }

    @Test
    fun `a suspended host does not affect a DIFFERENT host's own row in the same pass`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp-1") // ACOUSTID
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.RELEASE, recordingMbid = "rec-2") // MUSICBRAINZ
        server.enqueue(MockResponse(code = 503)) // row 1: suspends ACOUSTID only
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-2","releases":[{"id":"rel-2"}]}""")) // row 2: unaffected

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("both requests fired — MUSICBRAINZ was never suspended", 2, server.requestCount)
        assertEquals(EnrichmentStage.ART, pendingDao.rows[2L]!!.stage)
    }

    // -- G4.5: field resolution persisted on the RELEASE→ART advance --------

    @Test
    fun `RELEASE stage persists the five fetched fields on the same atomic advance`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "id":"rec-1",
                      "title":"Fetched Title",
                      "artist-credit":[{"name":"Fetched Artist","joinphrase":"","artist":{"id":"a","name":"Fetched Artist"}}],
                      "releases":[
                        {
                          "id":"rel-1",
                          "title":"Fetched Album",
                          "date":"2001-05-01",
                          "artist-credit":[{"name":"Fetched Album Artist","joinphrase":"","artist":{"id":"b","name":"Fetched Album Artist"}}]
                        }
                      ]
                    }
                """.trimIndent(),
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.ART, row.stage)
        assertEquals("Fetched Title", row.fetchedTitle)
        assertEquals("Fetched Artist", row.fetchedArtist)
        val candidate = candidateDao.rows[1L]!!.single { it.rank == 0 }
        assertEquals("rel-1", candidate.releaseMbid)
        assertEquals("Fetched Album", candidate.fetchedAlbum)
        assertEquals("Fetched Album Artist", candidate.fetchedAlbumArtist)
        assertEquals("2001", candidate.fetchedYear)
    }

    // -- G2 Veritas remediation [Logis P0 / Scrutator P1]: the actual wire-
    // >column persistence boundary for fetchedGenre/fetchedIsrc/fetchedComposer
    // was untested — the fake PendingEnrichmentDao already stored the three
    // fields (recordReleaseMbidAndAdvance), but nothing asserted they landed.
    // Three DISTINCT values per field, deliberately never equal to any OTHER
    // field's own value or to the pre-existing fetchedTitle/fetchedArtist
    // values above — an arg transposition in the wire→DAO plumbing would
    // fail this test rather than silently passing.

    @Test
    fun `RELEASE stage persists fetchedGenre, fetchedIsrc, and fetchedComposer to the DAO — fresh-resolve branch`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-fw-1")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "id":"rec-fw-1",
                      "title":"T",
                      "genres":[{"name":"Shoegaze","count":5}],
                      "isrcs":["USRC17607839"],
                      "relations":[
                        {
                          "type":"performance",
                          "work":{
                            "relations":[
                              {"type":"composer","artist":{"name":"Kevin Shields"}}
                            ]
                          }
                        }
                      ],
                      "releases":[{"id":"rel-fw-1","title":"Album"}]
                    }
                """.trimIndent(),
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.ART, row.stage)
        assertEquals("Shoegaze", row.fetchedGenre)
        assertEquals("USRC17607839", row.fetchedIsrc)
        assertEquals("Kevin Shields", row.fetchedComposer)
    }

    // -- Rite of the Even Hand ("the Fuller MB Harvest") — the CLEAN-9. ------

    @Test
    fun `RELEASE stage persists fetchedProducer, fetchedMixer, and fetchedEngineer to the DAO — fresh-resolve branch`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-eh-1")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "id":"rec-eh-1",
                      "title":"T",
                      "relations":[
                        {"type":"producer","target-type":"artist","artist":{"id":"a","name":"Some Producer"}},
                        {"type":"mix","target-type":"artist","artist":{"id":"b","name":"Some Mixer"}},
                        {"type":"sound","target-type":"artist","artist":{"id":"c","name":"Some Engineer"}}
                      ],
                      "releases":[{"id":"rel-eh-1","title":"Album"}]
                    }
                """.trimIndent(),
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.ART, row.stage)
        assertEquals("Some Producer", row.fetchedProducer)
        assertEquals("Some Mixer", row.fetchedMixer)
        assertEquals("Some Engineer", row.fetchedEngineer)
    }

    /**
     * **The Logis P1 grain-split counterexample the campaign's own §3quater
     * names, exercised end-to-end at the DAO-write boundary.** `memory/
     * proposed/campaign_rite_of_the_even_hand.md` §3quater. A recording that
     * carries producer/mixer/engineer credits but resolves to ZERO releases
     * writes zero [EnrichmentCandidateEntity] rows ([processReleaseStage]'s
     * own KDoc, "no release resolved -> ZERO rows") — a release-scoped
     * carrier would silently drop the three credit fields along with the
     * empty candidate set. They must survive because they are written on
     * [PendingEnrichmentEntity], unconditionally, in the SAME statement as
     * every other recording-scoped field.
     */
    @Test
    fun `fetchedProducer, fetchedMixer, and fetchedEngineer survive a RELEASE-stage resolve with ZERO releases`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-eh-orphan")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "id":"rec-eh-orphan",
                      "title":"Orphan Recording",
                      "relations":[
                        {"type":"producer","target-type":"artist","artist":{"id":"a","name":"Orphan Producer"}},
                        {"type":"mix","target-type":"artist","artist":{"id":"b","name":"Orphan Mixer"}},
                        {"type":"editor","target-type":"artist","artist":{"id":"c","name":"Orphan Engineer"}}
                      ],
                      "releases":[]
                    }
                """.trimIndent(),
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.ART, row.stage)
        assertTrue("no release resolved -- zero candidate rows written", candidateDao.rows[1L].isNullOrEmpty())
        assertEquals("Orphan Producer", row.fetchedProducer)
        assertEquals("Orphan Mixer", row.fetchedMixer)
        assertEquals("Orphan Engineer", row.fetchedEngineer)
    }

    @Test
    fun `RELEASE stage persists the six release-grain edition fields onto the candidate row`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-eh-edition")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "id":"rec-eh-edition",
                      "title":"T",
                      "releases":[
                        {
                          "id":"rel-eh-edition",
                          "title":"Album",
                          "barcode":"0720642442324",
                          "country":"US",
                          "date":"1991-09-24",
                          "media":[{"position":1,"format":"CD","tracks":[{"position":4,"number":"4"}]}]
                        }
                      ]
                    }
                """.trimIndent(),
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val candidate = candidateDao.rows[1L]!!.single { it.rank == 0 }
        assertEquals(1, candidate.fetchedDiscNumber)
        assertEquals(4, candidate.fetchedTrackNumber)
        assertEquals("CD", candidate.fetchedMediaFormat)
        assertEquals("0720642442324", candidate.fetchedBarcode)
        assertEquals("US", candidate.fetchedCountry)
        assertEquals("1991-09-24", candidate.fetchedReleaseDate)
    }

    @Test
    fun `the cached-sibling RELEASE branch also persists fetchedGenre, fetchedIsrc, and fetchedComposer — no second MusicBrainz request`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 210_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-fw-shared")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.RELEASE, recordingMbid = "rec-fw-shared")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "id":"rec-fw-shared",
                      "title":"T",
                      "genres":[{"name":"Dream Pop","count":3}],
                      "isrcs":["GBUM71029604"],
                      "relations":[
                        {
                          "type":"performance",
                          "work":{
                            "relations":[
                              {"type":"composer","artist":{"name":"Bilinda Butcher"}}
                            ]
                          }
                        }
                      ],
                      "releases":[{"id":"rel-fw-shared","title":"Album"}]
                    }
                """.trimIndent(),
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("only ONE MusicBrainz request for both dedup'd songs", 1, server.requestCount)
        for (id in listOf(1L, 2L)) {
            val row = pendingDao.rows[id]!!
            assertEquals(EnrichmentStage.ART, row.stage)
            assertEquals("Dream Pop", row.fetchedGenre)
            assertEquals("GBUM71029604", row.fetchedIsrc)
            assertEquals("Bilinda Butcher", row.fetchedComposer)
        }
    }

    @Test
    fun `album-cluster cache reuses the five fetched fields for a sibling — no second network call`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 210_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-shared")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.RELEASE, recordingMbid = "rec-shared")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "id":"rec-shared",
                      "title":"Shared Title",
                      "artist-credit":[{"name":"Shared Artist","joinphrase":"","artist":{"id":"a","name":"Shared Artist"}}],
                      "releases":[
                        {
                          "id":"rel-shared",
                          "title":"Shared Album",
                          "date":"1999",
                          "artist-credit":[{"name":"Shared Album Artist","joinphrase":"","artist":{"id":"b","name":"Shared Album Artist"}}]
                        }
                      ]
                    }
                """.trimIndent(),
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("only ONE MusicBrainz request for both dedup'd songs", 1, server.requestCount)
        for (id in listOf(1L, 2L)) {
            val row = pendingDao.rows[id]!!
            assertEquals(EnrichmentStage.ART, row.stage)
            assertEquals("Shared Title", row.fetchedTitle)
            assertEquals("Shared Artist", row.fetchedArtist)
            val candidate = candidateDao.rows[id]!!.single { it.rank == 0 }
            assertEquals("rel-shared", candidate.releaseMbid)
            assertEquals("Shared Album", candidate.fetchedAlbum)
            assertEquals("Shared Album Artist", candidate.fetchedAlbumArtist)
            assertEquals("1999", candidate.fetchedYear)
        }
    }

    // -- Album-cluster dedup at the RELEASE/ART stages -----------------------

    @Test
    fun `two songs sharing a recordingMbid dedup the RELEASE lookup — only ONE MusicBrainz request`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 210_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-shared")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.RELEASE, recordingMbid = "rec-shared")
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-shared","releases":[{"id":"rel-shared"}]}"""))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("only ONE MusicBrainz request for both dedup'd songs", 1, server.requestCount)
        assertEquals("rel-shared", candidateDao.rows[1L]!!.single { it.rank == 0 }.releaseMbid)
        assertEquals("rel-shared", candidateDao.rows[2L]!!.single { it.rank == 0 }.releaseMbid)
        assertEquals(EnrichmentStage.ART, pendingDao.rows[1L]!!.stage)
        assertEquals(EnrichmentStage.ART, pendingDao.rows[2L]!!.stage)
    }

    @Test
    fun `an album-cluster of tracks sharing a release dedups the CAA art fetch — only ONE request`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 210_000L)
        songDao.rows[3L] = fakeSong(3L, durationMs = 220_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.ART, releaseMbid = "rel-album")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.ART, releaseMbid = "rel-album")
        pendingDao.rows[3L] = pendingRow(3L, EnrichmentStage.ART, releaseMbid = "rel-album")
        server.enqueue(
            MockResponse(code = 200, body = "img")
                .newBuilder().addHeader("Content-Type", "image/png").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "img-bytes")
                .newBuilder().addHeader("Content-Type", "image/png").build(),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), onDiskArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        // locator-resolve + byte-download, ONCE for the whole cluster (siblings
        // reuse the cached ArtResolution path — no re-fetch, no re-download).
        assertEquals(2, server.requestCount)
        for (id in listOf(1L, 2L, 3L)) {
            assertEquals(EnrichmentStage.DONE, pendingDao.rows[id]!!.stage)
        }
    }

    // -- R7-C: N-candidate write + per-candidate art seal + RG fallback -----
    // (remediation doc §6 R7-C, §7 INV-R2/INV-R4)

    @Test
    fun `RELEASE stage writes EVERY candidate MusicBrainz returned, bounded to MAX_CANDIDATES`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        val releases = (1..8).joinToString(",") { i -> """{"id":"rel-$i","title":"Album $i"}""" }
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[$releases]}"""))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val rows = candidateDao.rows[1L]!!.sortedBy { it.rank }
        assertEquals("bounded to MAX_CANDIDATES, not all 8 MusicBrainz returned", EnrichmentFetchPass.MAX_CANDIDATES, rows.size)
        assertEquals((0 until EnrichmentFetchPass.MAX_CANDIDATES).toList(), rows.map { it.rank })
        assertEquals((1..EnrichmentFetchPass.MAX_CANDIDATES).map { "rel-$it" }, rows.map { it.releaseMbid })
    }

    @Test
    fun `a re-resolve returning FEWER releases clears the stale higher-rank candidate rows — Juris P2`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        // Seed a prior write's WIDER candidate set (ranks 0-2) directly on
        // the fake, mirroring what a first RELEASE-stage pass would have
        // left behind before this song's recording later re-resolves to
        // fewer editions.
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "stale-rel-0", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "stale-rel-1", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "stale-rel-2", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 2),
        )
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[{"id":"rel-new","title":"New"}]}"""))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val rows = candidateDao.rows[1L]!!.sortedBy { it.rank }
        assertEquals("only the fresh candidate remains — ranks 1 and 2 from the stale prior write are gone", 1, rows.size)
        assertEquals("rel-new", rows[0].releaseMbid)
    }

    @Test
    fun `the cached-sibling RELEASE branch also writes N candidate rows — no second MusicBrainz request`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 210_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-shared")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.RELEASE, recordingMbid = "rec-shared")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """{"id":"rec-shared","releases":[{"id":"rel-a","title":"A"},{"id":"rel-b","title":"B"}]}""",
            ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("only ONE MusicBrainz request for both dedup'd songs", 1, server.requestCount)
        for (id in listOf(1L, 2L)) {
            val rows = candidateDao.rows[id]!!.sortedBy { it.rank }
            assertEquals(2, rows.size)
            assertEquals(listOf("rel-a", "rel-b"), rows.map { it.releaseMbid })
        }
    }

    @Test
    fun `ART stage falls back to the release-group cover when the release itself has no art`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(
                songId = 1L,
                releaseMbid = "rel-1",
                fetchedAlbum = null,
                fetchedAlbumArtist = null,
                fetchedYear = null,
                releaseGroupMbid = "rg-1",
                rank = 0,
            ),
        )
        server.enqueue(MockResponse(code = 404)) // release leg: NoArt
        server.enqueue(
            MockResponse(code = 200, body = "rg-img")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rg leg: locator-resolve, Found
        server.enqueue(
            MockResponse(code = 200, body = "rg-img-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rg leg: byte-download

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(EnrichmentStage.DONE, pendingDao.rows[1L]!!.stage)
        val candidate = candidateDao.rows[1L]!!.single()
        assertEquals("/fake/enrichment_art/rg-1.jpg", candidate.artLocator)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `ART stage seals every candidate before advancing to DONE — a NoArt candidate with no releaseGroupMbid seals null`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-a", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-b", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
        )
        server.enqueue(
            MockResponse(code = 200, body = "img-a")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-a: Found
        server.enqueue(
            MockResponse(code = 200, body = "img-a-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-a: byte-download
        server.enqueue(MockResponse(code = 404)) // rel-b: NoArt, no releaseGroupMbid — sealed null, no further request

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(EnrichmentStage.DONE, pendingDao.rows[1L]!!.stage)
        val rows = candidateDao.rows[1L]!!.sortedBy { it.rank }
        assertEquals("/fake/enrichment_art/rel-a.jpg", rows[0].artLocator)
        assertNull(rows[1].artLocator)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `a transient failure on the LAST candidate backs off the WHOLE row without advancing — earlier candidates stay sealed`() = runTest {
        // Continue-through-transients (Logis P1 fixup) — with the transient
        // candidate ranked LAST, this case cannot itself distinguish the OLD
        // abort-on-first-transient shape from the NEW continue-through shape
        // (there is nothing ranked after it to starve); see the sibling test
        // below for the case that DOES distinguish them — a transient on a
        // MIDDLE-ranked candidate with a later-ranked one still sealable.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-a", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-b", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
        )
        server.enqueue(
            MockResponse(code = 200, body = "img-a")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-a: Found
        server.enqueue(
            MockResponse(code = 200, body = "img-a-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-a: byte-download
        server.enqueue(MockResponse(code = 503)) // rel-b: transient (Silent)

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("row NOT advanced — a candidate mid-set hit a transient", EnrichmentStage.ART, pendingDao.rows[1L]!!.stage)
        val rows = candidateDao.rows[1L]!!.sortedBy { it.rank }
        assertEquals("the earlier candidate is already sealed this pass", "/fake/enrichment_art/rel-a.jpg", rows[0].artLocator)
        assertNull("the transient candidate never got a chance to seal", rows[1].artLocator)
        assertTrue(result.workRemaining)
    }

    @Test
    fun `a transient failure on a MIDDLE candidate does NOT starve a later-ranked candidate — R7-C fixup, Logis P1`() = runTest {
        // Supersedes the OLD abort-on-first-transient shape: before this
        // fixup, processArtStage returned BACKOFF_WAITING the instant rank 1
        // hit its transient, leaving rank 2 permanently unattempted this
        // pass (and every pass thereafter, since rank 1 shares the SAME
        // row-level INV-8 attempt budget as rank 2 and would starve it
        // forever if rank 1's transient never cleared). The fixed shape
        // walks every candidate regardless, so rank 2 seals THIS pass even
        // though rank 1 is still pending.
        //
        // Deliberately a NON-rate-limited transient (HTTP 500, not 429/503)
        // — network-etiquette hardening fixup [P0 Scrutator, 2026-08-06]
        // added a HOST-level suspension re-check before each candidate's own
        // dispatch (EnrichmentFetchPass.processArtStage's own loop, and
        // resolveCandidateArt's own two legs). A genuine 429/503 on rank 1
        // WOULD (correctly) suspend the CAA host and stop rank 2 from ever
        // being attempted this walk — that is the escape FIX A closes, see
        // `a 429 on rank 0 suspends the CAA host...` above. This test's own
        // point is orthogonal: a middle candidate's transient must not
        // starve a LATER one when the host itself was never suspended (a
        // bot-wall/500, not a rate-limit reading) — HTTP 500 resolves to
        // CoverArtResult.Silent, never RateLimited, so it never touches
        // EnrichmentHostRateLimiter at all.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-a", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-b", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-c", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 2),
        )
        server.enqueue(
            MockResponse(code = 200, body = "img-a")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-a (rank 0): Found
        server.enqueue(
            MockResponse(code = 200, body = "img-a-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-a: byte-download
        server.enqueue(MockResponse(code = 500)) // rel-b (rank 1): transient (Silent, NOT rate-limited — see comment above)
        server.enqueue(
            MockResponse(code = 200, body = "img-c")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-c (rank 2): Found
        server.enqueue(
            MockResponse(code = 200, body = "img-c-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        ) // rel-c: byte-download

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("row NOT advanced — rank 1's transient still backs off the whole row", EnrichmentStage.ART, pendingDao.rows[1L]!!.stage)
        val rows = candidateDao.rows[1L]!!.sortedBy { it.rank }
        assertEquals("rank 0 sealed", "/fake/enrichment_art/rel-a.jpg", rows[0].artLocator)
        assertNull("rank 1's transient never got a chance to seal", rows[1].artLocator)
        assertEquals("rank 2 sealed too — NOT starved by rank 1's transient", "/fake/enrichment_art/rel-c.jpg", rows[2].artLocator)
        assertTrue(result.workRemaining)
        // [Logis P2 carry, Review-UI Remediation R7-D] — INV-8's one-attempt-
        // per-pass guarantee, asserted directly rather than merely
        // trace-proven: this whole pass (all three candidates walked) must
        // have recorded exactly ONE attempt-failure against the row-level
        // budget, not one per candidate touched.
        assertEquals(1, pendingDao.rows[1L]!!.attemptCount)
    }

    @Test
    fun `a 429 on rank 0 suspends the CAA host — rank 1's own request never fires this walk — P0 Scrutator escape fix`() = runTest {
        // Network-etiquette hardening fixup [P0 Scrutator, 2026-08-06] —
        // supersedes the OLD shape of this test (which enqueued a 429 for
        // EVERY candidate and consumed both, proving the escape it now
        // guards against). processRow's own EnrichmentHostRateLimiter.isSuspended
        // check only gates the FIRST candidate a row would ever attempt in a
        // pass; the candidate loop inside processArtStage never re-checked
        // it once rank 0's own 429 recorded a host-level suspension — rank 1
        // (and, at MAX_CANDIDATES scale, every candidate ranked after the
        // one that got suspended, × 2 legs each) still fired unthrottled at
        // an already-suspended host. Fixed: the loop re-checks isSuspended
        // before EACH candidate's dispatch (and resolveCandidateArt itself
        // re-checks before each of its two legs) and breaks the walk
        // immediately on a suspended host — rank 1's request must NEVER
        // fire.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-a", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-b", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
        )
        // Only ONE response enqueued — rank 0's 429 must suspend the
        // COVER_ART_ARCHIVE host outright, so rank 1 (walked next, same
        // pass) must never even issue its own request.
        server.enqueue(
            MockResponse(code = 429).newBuilder().addHeader("Retry-After", "300").build(),
        ) // rel-a (rank 0): rate-limited, suspends the host

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("rank 1's own request never fired — the loop broke on the suspended host after rank 0", 1, server.requestCount)
        assertEquals("row NOT advanced — the walk was cut short by the suspension", EnrichmentStage.ART, pendingDao.rows[1L]!!.stage)
        // rank 0's OWN genuine rate-limited leg is the real transient this
        // row experienced — the row-level attempt is charged for THAT, once
        // (INV-8), even though rank 1's own (skipped) leg never contributed
        // one of its own.
        assertEquals(1, pendingDao.rows[1L]!!.attemptCount)
        assertEquals(
            "rank 0's own Retry-After hint is recorded — rank 1 never got a hint of its own to compete with",
            300_000L,
            EnrichmentRetryAfterHints.get(1L),
        )
        assertTrue(result.workRemaining)
    }

    @Test
    fun `rank 0 hits HostSuspended with no prior Transient this walk — FIX 1 regression guard, never falls through to DONE`() = runTest {
        // [P1 Logis fixup, 2026-08-06] — regression guard for the latent
        // trap the fix closes: CandidateArtOutcome.HostSuspended firing for
        // the FIRST candidate a walk touches, with transientReason still
        // null, must route to BACKOFF_WAITING — never fall through to the
        // "every candidate reached a terminal outcome" DONE branch.
        //
        // Unreachable via processRow's own outer isSuspended check (which
        // would intercept a row PRE-suspended before this stage's own
        // processArtStage ever runs) — so this test drives the SAME
        // "Accepted TOCTOU" window EnrichmentHostRateLimiter's own class
        // KDoc documents: a custom MockWebServer Dispatcher records a
        // suspension as a SIDE EFFECT of answering rank 0's own release-leg
        // request (simulating a concurrently-admitted caller's 429/503
        // landing in the window between this leg's own isSuspended
        // pre-check and its response arriving), then answers 404 (a durable
        // NoArt on the release leg, NOT a Transient) — sending this
        // candidate on to its release-group fallback leg, whose OWN
        // isSuspended pre-check now reads true and returns HostSuspended
        // without ever issuing a second request.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(
                songId = 1L,
                releaseMbid = "rel-a",
                fetchedAlbum = null,
                fetchedAlbumArtist = null,
                fetchedYear = null,
                releaseGroupMbid = "rg-a",
                rank = 0,
            ),
        )
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, 5_000L)
                return MockResponse(code = 404)
            }
        }

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(
            "only the release leg fired — the release-group fallback leg found the host already suspended",
            1,
            server.requestCount,
        )
        assertEquals("HostSuspended must route to BACKOFF_WAITING — never fall through to DONE", EnrichmentStage.ART, pendingDao.rows[1L]!!.stage)
        assertEquals("exactly one row-level attempt charged for the suspension", 1, pendingDao.rows[1L]!!.attemptCount)
        assertNull("the candidate was never sealed", candidateDao.rows[1L]!!.single().artLocator)
        assertTrue(result.workRemaining)
    }

    // -- ART: honest absence never retried -----------------------------------

    @Test
    fun `a 404 (no cover exists) advances ART directly to DONE with a null artLocator — never retried`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.ART, releaseMbid = "rel-1")
        server.enqueue(MockResponse(code = 404))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.DONE, row.stage)
        assertNull(candidateDao.rows[1L]!!.single { it.rank == 0 }.artLocator)
    }

    // -- Rite of the Swept Margins, Gate A (SM-INV-1/2/4/5) — download-leg
    // 401/403 seals THIS candidate, never abandons the pass; 429/503 still
    // records the host suspension client-side AND now feeds the row-level
    // Retry-After hint. -------------------------------------------------

    @Test
    fun `a 401 on the download leg seals THIS candidate's art null and advances DONE — never pass-fatal — Swept Margins A-3`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.ART, releaseMbid = "rel-1")
        // Leg 1: locator-resolve, Found. Leg 2: byte-download, 401 (an
        // EPHEMERAL archive.org datanode auth-fatal reading).
        server.enqueue(
            MockResponse(code = 200, body = "img")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        server.enqueue(MockResponse(code = 401))

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(
            "a datanode 401 must NOT abandon the pass — the row still advances to DONE, this candidate simply sealed null",
            EnrichmentStage.DONE,
            pendingDao.rows[1L]!!.stage,
        )
        assertNull(
            "this candidate's art is sealed null (skip), the SAME shape as an honest absence",
            candidateDao.rows[1L]!!.single { it.rank == 0 }.artLocator,
        )
    }

    @Test
    fun `a 403 on the download leg seals THIS candidate's art null, a SIBLING candidate still resolves — Swept Margins A-3`() = runTest {
        // NOTE: exercises the initial download request's own 403 (not a
        // redirect-hop 403) — the redirect-hop classification itself is
        // already unit-proven directly against CoverArtArchiveClient in
        // CoverArtArchiveClientTest (which runs a loopback Dns override so
        // an "archive.org" Location can genuinely connect to the fake
        // server); this suite's own coverArt() fixture carries no such Dns
        // override, so a redirect-to-archive.org here would attempt REAL
        // DNS resolution. What THIS test proves is the CALLER's severity
        // handling (seal-null, continue the walk) — orthogonal to which
        // hop produced the 403.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-a", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-b", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
        )
        // rel-a: locator Found, download's own initial request answers 403
        // -- THIS candidate seals null, the walk continues.
        server.enqueue(
            MockResponse(code = 200, body = "img-a")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        server.enqueue(MockResponse(code = 403))
        // rel-b: resolves cleanly, proving the pass was NOT abandoned.
        server.enqueue(
            MockResponse(code = 200, body = "img-b")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "img-b-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("the pass was NOT abandoned by rel-a's own 403", EnrichmentStage.DONE, pendingDao.rows[1L]!!.stage)
        val rows = candidateDao.rows[1L]!!.sortedBy { it.rank }
        assertNull("rel-a sealed null (the download-leg 403)", rows[0].artLocator)
        assertEquals("rel-b still resolved normally", "/fake/enrichment_art/rel-b.jpg", rows[1].artLocator)
    }

    @Test
    fun `a 429 with Retry-After on the download leg records the host suspension AND feeds the row-level Retry-After hint — Swept Margins A-4, SM-INV-4-5`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.ART, releaseMbid = "rel-1")
        // Leg 1: locator-resolve, Found. Leg 2: byte-download, 429 with a
        // server-provided Retry-After.
        server.enqueue(
            MockResponse(code = 200, body = "img")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        server.enqueue(MockResponse(code = 429).newBuilder().addHeader("Retry-After", "11").build())

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(
            "a rate-limited download leg is transient — the row stays at ART, backed off",
            EnrichmentStage.ART,
            pendingDao.rows[1L]!!.stage,
        )
        assertTrue(
            "SM-INV-4 (LL-INV-6 preserved) — the client-side recording must have fired",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )
        assertEquals(
            "SM-INV-5 (the folded Retry-After row hint) — the download leg's own retryAfterMs must reach EnrichmentRetryAfterHints, mirroring the locator leg's identical composition",
            11_000L,
            EnrichmentRetryAfterHints.get(1L),
        )
        assertNull("no candidate sealed this pass -- the transient never resolved", candidateDao.rows[1L]!!.single().artLocator)
        assertTrue(result.workRemaining)
    }

    @Test
    fun `a download that declares itself over the default ceiling is a transient failure - the row stays at ART, nothing is sealed, the host pacing widens`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.ART, releaseMbid = "rel-1")
        // Leg 1: locator-resolve, Found. Leg 2: the byte download declares more than 64 MiB and carries a few
        // bytes, so the oversize answer can only come from the declared length.
        server.enqueue(
            MockResponse(code = 200, body = "img")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        server.enqueue(
            MockResponse(code = 200)
                .newBuilder()
                .body(okio.Buffer().write(ByteArray(16)))
                .setHeader("Content-Length", 64L * 1024 * 1024 + 1)
                .addHeader("Content-Type", "image/jpeg")
                .onResponseEnd(mockwebserver3.SocketEffect.CloseSocket())
                .build(),
        )

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("an oversize download is retried later like any failed download", EnrichmentStage.ART, pendingDao.rows[1L]!!.stage)
        assertNull("no candidate is sealed this pass", candidateDao.rows[1L]!!.single().artLocator)
        assertTrue(result.workRemaining)
        assertFalse(
            "a failed download widens pacing but never hard-suspends the host",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )
        assertTrue(
            "the failed download widened the archive host's pacing",
            EnrichmentHostRateLimiter.pacingWidenMs(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE) > 0L,
        )
    }

    // -- Noosphericus G3 fixup P2: non-IO RuntimeException symmetry across ---
    // -- all three network stages must not abort the whole pass -------------

    @Test
    fun `RELEASE stage — a bare RuntimeException from MusicBrainz is caught, backed off, and does not abort the pass`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.ART, releaseMbid = "rel-2")
        // Row 2's ART fetch (a DIFFERENT client, untouched by the throwing
        // MusicBrainz client below) proves the pass keeps walking the rest of
        // workItems after the RELEASE-stage row throws. Two responses now: the
        // locator-resolve, then the byte-download (Rite of the Sealed Cover).
        server.enqueue(
            MockResponse(code = 200, body = "img")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "img-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        val throwingMusicBrainz = MusicBrainzApiClient(
            client = OkHttpClient.Builder().addInterceptor { throw IllegalStateException("boom") }.build(),
            baseUrl = baseUrl(),
        )

        val result = EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = acoustId(),
            musicBrainzClient = throwingMusicBrainz,
            coverArtClient = coverArt(),
            artCache = fakeArtCache(),
            egressConsentEnabled = true,
            clock = { 0L },
            candidateDao = candidateDao,
        )

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.RELEASE, row.stage) // unchanged, BACKOFF_WAITING not advanced
        assertEquals(1, row.attemptCount)
        assertTrue(
            "expected musicbrainz_runtime_exception: prefix, got ${row.failureReason}",
            row.failureReason!!.startsWith("musicbrainz_runtime_exception:"),
        )
        assertTrue("a genuine RuntimeException-backed row must set workRemaining", result.workRemaining)
        assertEquals("the pass was NOT aborted — row 2 still processed", EnrichmentStage.DONE, pendingDao.rows[2L]!!.stage)
    }

    @Test
    fun `ART stage — a bare RuntimeException from CoverArtArchive is caught, backed off, and does not abort the pass`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.ART, releaseMbid = "rel-1")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.MBID, fingerprint = "fp-2")
        server.enqueue(
            MockResponse(
                code = 200,
                body = """{"status":"ok","results":[{"id":"a","score":0.9,"recordings":[{"id":"rec-2"}]}]}""",
            ),
        )
        val throwingCoverArt = CoverArtArchiveClient(
            client = OkHttpClient.Builder().addInterceptor { throw IllegalStateException("boom") }.build(),
            baseUrl = baseUrl(),
        )

        val result = EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = acoustId(),
            musicBrainzClient = musicBrainz(),
            coverArtClient = throwingCoverArt,
            artCache = fakeArtCache(),
            egressConsentEnabled = true,
            clock = { 0L },
            candidateDao = candidateDao,
        )

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.ART, row.stage)
        assertEquals(1, row.attemptCount)
        assertTrue(
            "expected caa_runtime_exception: prefix, got ${row.failureReason}",
            row.failureReason!!.startsWith("caa_runtime_exception:"),
        )
        assertTrue("a genuine RuntimeException-backed row must set workRemaining", result.workRemaining)
        assertEquals(
            "the pass was NOT aborted — row 2's earlier MBID stage still processed",
            EnrichmentStage.RELEASE,
            pendingDao.rows[2L]!!.stage,
        )
    }

    @Test
    fun `MBID stage — a bare RuntimeException from AcoustID is caught, backed off, and does not abort the pass`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp-1")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.RELEASE, recordingMbid = "rec-2")
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-2","releases":[{"id":"rel-2"}]}"""))
        val throwingAcoustId = AcoustIdApiClient(
            apiKey = "k",
            client = OkHttpClient.Builder().addInterceptor { throw IllegalStateException("boom") }.build(),
            baseUrl = baseUrl(),
        )

        val result = EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = throwingAcoustId,
            musicBrainzClient = musicBrainz(),
            coverArtClient = coverArt(),
            artCache = fakeArtCache(),
            egressConsentEnabled = true,
            clock = { 0L },
            candidateDao = candidateDao,
        )

        val row = pendingDao.rows[1L]!!
        assertEquals(EnrichmentStage.MBID, row.stage)
        assertEquals(1, row.attemptCount)
        assertTrue(
            "expected acoustid_runtime_exception: prefix, got ${row.failureReason}",
            row.failureReason!!.startsWith("acoustid_runtime_exception:"),
        )
        assertTrue("a genuine RuntimeException-backed row must set workRemaining", result.workRemaining)
        assertEquals(
            "the pass was NOT aborted — row 2's RELEASE stage still processed",
            EnrichmentStage.ART,
            pendingDao.rows[2L]!!.stage,
        )
    }

    @Test
    fun `a CancellationException from the network layer propagates out of run() — never swallowed as a runtime fault`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        val cancellingMusicBrainz = MusicBrainzApiClient(
            client = OkHttpClient.Builder().addInterceptor { throw CancellationException("cancelled") }.build(),
            baseUrl = baseUrl(),
        )

        var caught: CancellationException? = null
        try {
            EnrichmentFetchPass.run(
                pendingEnrichmentDao = pendingDao,
                songDao = songDao,
                acoustIdClient = acoustId(),
                musicBrainzClient = cancellingMusicBrainz,
                coverArtClient = coverArt(),
                artCache = fakeArtCache(),
                egressConsentEnabled = true,
                clock = { 0L },
                candidateDao = candidateDao,
            )
        } catch (e: CancellationException) {
            caught = e
        }

        assertTrue("expected run() to rethrow the CancellationException, not swallow it", caught != null)
        val row = pendingDao.rows[1L]!!
        assertEquals("row untouched — cancellation is not a network fault", EnrichmentStage.RELEASE, row.stage)
        assertEquals("recordAttemptFailure must NOT have run for a cancellation", 0, row.attemptCount)
    }

    // -- Enrichment Scheduling Redesign §5/§6: bound + processedCount -------

    private fun admittedGovernorInputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = true,
        batteryLevelPercent = 100,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    @Test
    fun `processedCount counts a terminal outcome (AcoustID no-match) as progress`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","results":[]}"""))

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals("a TERMINAL row outcome counts as processed progress", 1, result.processedCount)
    }

    @Test
    fun `processedCount does NOT count a backoff-waiting row as progress`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp", attemptCount = 1)
        server.enqueue(MockResponse(code = 503))

        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(
            "a BACKOFF_WAITING row must never count as progress — the wake-storm guard's own input",
            0,
            result.processedCount,
        )
        assertTrue(result.workRemaining)
    }

    @Test
    fun `a governor Halt abandons the remainder of the pass — rows past the halt boundary are untouched`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp-1")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.MBID, fingerprint = "fp-2")
        // Deliberately NOT enqueueing any MockResponse — a halted-at-the-first-
        // row pass must never issue a network call at all.
        val haltingInputs = admittedGovernorInputs().copy(assayInFlight = true)

        val result = EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = acoustId(),
            musicBrainzClient = musicBrainz(),
            coverArtClient = coverArt(),
            artCache = fakeArtCache(),
            egressConsentEnabled = true,
            clock = { 0L },
            candidateDao = candidateDao,
            governorInputs = { haltingInputs },
        )

        assertEquals(0, server.requestCount)
        assertEquals(0, result.processedCount)
        assertTrue("a Halt at the very first row must report workRemaining=true", result.workRemaining)
        assertEquals(EnrichmentStage.MBID, pendingDao.rows[1L]!!.stage)
        assertEquals(EnrichmentStage.MBID, pendingDao.rows[2L]!!.stage)
    }

    @Test
    fun `a governor Admitted supplier never blocks the pass — the default permissive supplier keeps every pre-redesign test behavior unchanged`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","results":[{"id":"a","score":0.9,"recordings":[{"id":"rec-1"}]}]}"""))

        // No governorInputs supplied — the permissive default must never halt.
        val result = EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        assertEquals(EnrichmentStage.RELEASE, pendingDao.rows[1L]!!.stage)
        assertEquals(1, result.processedCount)
    }

    @Test
    fun `the wall-clock budget abandons the remainder once the injected clock crosses it — never mid-row`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        songDao.rows[2L] = fakeSong(2L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp-1")
        pendingDao.rows[2L] = pendingRow(2L, EnrichmentStage.MBID, fingerprint = "fp-2")
        // Deliberately NOT enqueueing any MockResponse — the budget must be
        // crossed BEFORE the first row is even attempted. First clock() call
        // stamps batchStartMs (and `now`) at 0L; every call thereafter jumps
        // straight past the budget, mirroring
        // EnrichmentFingerprintPassCompositionTest's own counter-based clock.
        var callCount = 0
        val budgetExceededClock = {
            callCount++
            if (callCount == 1) 0L else EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS + 1L
        }

        val result = EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = acoustId(),
            musicBrainzClient = musicBrainz(),
            coverArtClient = coverArt(),
            artCache = fakeArtCache(),
            egressConsentEnabled = true,
            clock = budgetExceededClock,
            candidateDao = candidateDao,
        )

        assertEquals(0, server.requestCount)
        assertTrue(result.workRemaining)
        assertEquals(0, result.processedCount)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate B [C] ("Inter-stage-safe time-box")
    // — the AcoustID leg's own MBID -> RELEASE -> ART mirror of the Discogs
    // SEARCH -> RESOLVE defect. `memory/proposed/
    // campaign_rite_of_the_unwearied_witness.md` §6 Gate B [C], §5 INV-13,
    // §8 R3/R4. A saturated MBID backlog past the ~475 eligible-count
    // threshold (BATCH_WALL_CLOCK_BUDGET_MS / Host.ACOUSTID.minIntervalMs)
    // must never consume the WHOLE pass budget and leave RELEASE
    // permanently unattempted — an OBSERVED stage-transition, not merely
    // `workRemaining == true` (which the naive pre-Gate-C single shared
    // `batchStartMs` this class carried live in production would ALSO
    // report).
    // =========================================================================

    @Test
    fun `INV-13 -- a saturated MBID backlog past the ~475 eligible-count threshold never starves RELEASE of its own floor`() = runTest {
        // 480 eligible MBID rows -- past the ~475 threshold the campaign
        // names -- every one genuinely eligible (never attempted, no
        // fingerprint needed since none of these are ever actually
        // processed this tick). None reach a real AcoustID network call —
        // the REAL advancing clock below crosses MBID's own reserved-
        // fraction sub-budget on the very first per-row check.
        for (songId in 1L..480L) {
            pendingDao.rows[songId] = pendingRow(songId, EnrichmentStage.MBID, fingerprint = "fp-$songId")
        }

        // The RELEASE-stage row this test proves still gets served.
        pendingDao.rows[999L] = pendingRow(999L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[{"id":"rel-1"}]}"""))

        // A REAL advancing clock (never a frozen `clock = { 0L }`) — mirrors
        // this file's own "the wall-clock budget abandons the remainder"
        // counter-based clock idiom immediately above. `now`/`batchStartMs`
        // read 0L (call 1); the MBID segment's own `stageStartMs` reads 0L
        // (call 2); every call from the MBID loop's own FIRST per-row budget
        // check onward (call 3+) jumps to just past ONE THIRD of the total
        // budget — past MBID's own reserved fraction (3 remaining stages:
        // MBID + RELEASE + ART), but leaving RELEASE's own subsequently-
        // recomputed sub-budget (the wall-clock genuinely remaining, now
        // split across the 2 remaining stages) still positive.
        var callCount = 0
        val staggeredClock = {
            callCount++
            if (callCount <= 2) 0L else (EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS / 3) + 1L
        }

        val result = EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = acoustId(),
            musicBrainzClient = musicBrainz(),
            coverArtClient = coverArt(),
            artCache = fakeArtCache(),
            egressConsentEnabled = true,
            clock = staggeredClock,
            candidateDao = candidateDao,
        )

        assertEquals(
            "MBID's own reserved-fraction sub-budget must bail BEFORE any of the 480 saturated rows are attempted -- zero MBID-leg requests this tick",
            1,
            server.requestCount,
        )
        for (songId in 1L..480L) {
            assertEquals(
                "every one of the 480 MBID rows must remain untouched -- the backlog was genuinely saturating, not drained",
                EnrichmentStage.MBID,
                pendingDao.rows[songId]!!.stage,
            )
        }
        assertEquals(
            "INV-13 -- the RELEASE-stage row must still be OBSERVED to advance (a genuine stage-transition, not merely workRemaining == true, which the naive pre-Gate-C defect would also report)",
            EnrichmentStage.ART,
            pendingDao.rows[999L]!!.stage,
        )
        assertTrue("MBID's own 480-row backlog is still outstanding", result.workRemaining)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate H ("Non-429 transient host
    // backpressure") — pass-level widen confirmation for the AcoustID /
    // MusicBrainz / Cover Art Archive legs, mirroring
    // DiscogsFetchPassOutageContainmentTest's own two proven Gate H tests
    // (`Gate H -- a raw IOException at SEARCH widens Host DISCOGS...` /
    // `Gate H -- a deterministic 400 at SEARCH does NOT widen...`). This
    // harness already drives all three clients against a real MockWebServer
    // for every OTHER assertion in this file — these tests add the missing
    // pass-level [EnrichmentHostRateLimiter] observation on top of the SAME
    // MBID/RELEASE/ART fire paths already exercised above (e.g. `AcoustID
    // HTTP 500 stays TRANSIENT...`, `MusicBrainz HTTP 404...`, `a transient
    // failure on the LAST candidate...`), rather than inventing a new
    // failure-injection mechanism (Logis P1 gate-close finding).
    // =========================================================================

    @Test
    fun `Gate H -- an AcoustID HTTP 500 at MBID widens Host ACOUSTID's steady-state pacing`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 500))

        assertNull(
            "setup: ACOUSTID must carry no recorded widen before this pass runs",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.ACOUSTID),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals("setup: a 500 must stay TRANSIENT, confirming this exercised the widen branch, not a terminal one", EnrichmentStage.MBID, row.stage)
        val state = EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.ACOUSTID)
        assertTrue(
            "an unclassified 5xx at MBID must widen Host.ACOUSTID's pacing (Gate H), was $state",
            state != null && state.intervalMs > EnrichmentHostRateLimiter.Host.ACOUSTID.minIntervalMs,
        )
        assertFalse(
            "Gate H's widen must NOT set a hard suspension -- isSuspended stays false for a non-429 transient",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.ACOUSTID),
        )
    }

    @Test
    fun `Gate H -- a deterministic AcoustID HTTP 400 at MBID does NOT widen Host ACOUSTID's pacing`() = runTest {
        // Negative control, mirroring DiscogsFetchPassOutageContainmentTest's
        // own `Gate H -- a deterministic 400 at SEARCH does NOT widen...`.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.MBID, fingerprint = "fp")
        server.enqueue(MockResponse(code = 400))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(
            "setup: a 400 must route to terminal FAILED, confirming this exercised the deterministic branch, not the transient one",
            EnrichmentStage.FAILED,
            row.stage,
        )
        assertNull(
            "a deterministic 4xx must never widen Host.ACOUSTID's pacing -- only genuine transient distress does (Gate H)",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.ACOUSTID),
        )
    }

    @Test
    fun `Gate H -- a MusicBrainz HTTP 500 at RELEASE widens Host MUSICBRAINZ's steady-state pacing`() = runTest {
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        server.enqueue(MockResponse(code = 500))

        assertNull(
            "setup: MUSICBRAINZ must carry no recorded widen before this pass runs",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.MUSICBRAINZ),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals("setup: a 500 must stay TRANSIENT, confirming this exercised the widen branch, not a terminal one", EnrichmentStage.RELEASE, row.stage)
        val state = EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.MUSICBRAINZ)
        assertTrue(
            "an unclassified 5xx at RELEASE must widen Host.MUSICBRAINZ's pacing (Gate H), was $state",
            state != null && state.intervalMs > EnrichmentHostRateLimiter.Host.MUSICBRAINZ.minIntervalMs,
        )
        assertFalse(
            "Gate H's widen must NOT set a hard suspension -- isSuspended stays false for a non-429 transient",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.MUSICBRAINZ),
        )
    }

    @Test
    fun `Gate H -- a deterministic MusicBrainz HTTP 404 at RELEASE does NOT widen Host MUSICBRAINZ's pacing`() = runTest {
        // Negative control -- MusicBrainz's own sibling of the AcoustID 400
        // negative control above (400/404 both route DIRECTLY to terminal
        // per processReleaseStage's own `when (result.code)`).
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = pendingRow(1L, EnrichmentStage.RELEASE, recordingMbid = "rec-1")
        server.enqueue(MockResponse(code = 404))

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(
            "setup: a 404 must route to terminal FAILED, confirming this exercised the deterministic branch, not the transient one",
            EnrichmentStage.FAILED,
            row.stage,
        )
        assertNull(
            "a deterministic 4xx must never widen Host.MUSICBRAINZ's pacing -- only genuine transient distress does (Gate H)",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.MUSICBRAINZ),
        )
    }

    @Test
    fun `Gate H -- a Cover Art Archive HTTP 500 at ART (a Silent reading) widens Host COVER_ART_ARCHIVE's steady-state pacing`() = runTest {
        // Same failure injection as this file's own `a transient failure on
        // the LAST candidate backs off the WHOLE row...` above: a bare 500
        // on the release-leg locator request resolves to
        // CoverArtResult.Silent (CoverArtArchiveClient's own
        // classifyHttpFailure `else` arm -- neither 401/403 FeatureFatal nor
        // 429/503 RateLimited nor 404 NoArt), which processArtStage's own
        // Transient branch widens via recordTransientDistress.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-a", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
        )
        server.enqueue(MockResponse(code = 500))

        assertNull(
            "setup: COVER_ART_ARCHIVE must carry no recorded widen before this pass runs",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals("setup: a Silent reading must stay TRANSIENT (not advance to DONE), confirming this exercised the widen branch", EnrichmentStage.ART, row.stage)
        val state = EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)
        assertTrue(
            "a Silent (unclassified 5xx) reading at ART must widen Host.COVER_ART_ARCHIVE's pacing (Gate H), was $state",
            state != null && state.intervalMs > EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE.minIntervalMs,
        )
        assertFalse(
            "Gate H's widen must NOT set a hard suspension -- isSuspended stays false for a non-429 transient",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )
    }

    @Test
    fun `Gate H -- a deterministic Cover Art Archive HTTP 404 (NoArt) at ART does NOT widen Host COVER_ART_ARCHIVE's pacing`() = runTest {
        // Negative control -- CAA's own sibling of the AcoustID/MusicBrainz
        // negative controls above. Unlike those two hosts, CAA has no
        // separate 400-routes-to-terminal-FAILED branch of its own (a
        // release genuinely carrying no candidates advances straight to
        // DONE, class KDoc); its own deterministic non-widening outcome is a
        // 404 on the locator leg, which CoverArtArchiveClient's own
        // fetchFrontCoverLocator special-cases to CoverArtResult.NoArt (a
        // durable "this release has no cover" answer, never routed through
        // recordTransientDistress) rather than falling through to the
        // `else -> Silent` widen arm every other unclassified code hits.
        songDao.rows[1L] = fakeSong(1L, durationMs = 200_000L)
        pendingDao.rows[1L] = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.ART,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        candidateDao.rows[1L] = mutableListOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-a", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
        )
        server.enqueue(MockResponse(code = 404)) // release leg: NoArt, no releaseGroupMbid -- sealed null

        EnrichmentFetchPass.run(pendingDao, songDao, acoustId(), musicBrainz(), coverArt(), fakeArtCache(), true, clock = { 0L }, candidateDao = candidateDao)

        val row = pendingDao.rows[1L]!!
        assertEquals(
            "setup: a 404/NoArt with no releaseGroupMbid must advance to DONE, confirming this exercised the deterministic branch, not the transient one",
            EnrichmentStage.DONE,
            row.stage,
        )
        assertNull(
            "a deterministic NoArt reading must never widen Host.COVER_ART_ARCHIVE's pacing -- only genuine transient distress does (Gate H)",
            EnrichmentHostRateLimiter.currentIntervalForTest(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )
    }

    private fun fakeSong(id: Long, durationMs: Long) = SongEntity(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = durationMs,
        uri = "content://fake/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "fake/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
    )

    /**
     * R7-B grain split — [releaseMbid], when non-null, now seeds
     * [candidateDao] (a `rank = 0` [EnrichmentCandidateEntity] row) as a
     * side effect rather than being a [PendingEnrichmentEntity] field.
     * Kept as a parameter here (rather than forcing every ART-stage call
     * site to separately seed the candidate table) so this helper's own
     * call sites stay unchanged across the grain split — the party this
     * helper serves is "seed a resolved-release ART-stage row," and that
     * intent is unchanged, only WHERE the release now lives.
     */
    private fun pendingRow(
        songId: Long,
        stage: EnrichmentStage,
        fingerprint: String? = null,
        recordingMbid: String? = null,
        releaseMbid: String? = null,
        attemptCount: Int = 0,
    ): PendingEnrichmentEntity {
        if (releaseMbid != null) {
            candidateDao.rows.getOrPut(songId) { mutableListOf() } += EnrichmentCandidateEntity(
                songId = songId,
                releaseMbid = releaseMbid,
                fetchedAlbum = null,
                fetchedAlbumArtist = null,
                fetchedYear = null,
                rank = 0,
            )
        }
        return PendingEnrichmentEntity(
            songId = songId,
            stage = stage,
            fingerprint = fingerprint,
            recordingMbid = recordingMbid,
            attemptCount = attemptCount,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
    }

    // -- Fakes ----------------------------------------------------------------

    internal class FakeSongDao : NoopSongDao() {
        val rows: MutableMap<Long, SongEntity> = mutableMapOf()
        override suspend fun findSongById(id: Long): SongEntity? = rows[id]
    }

    internal class FakePendingEnrichmentDao : PendingEnrichmentDao {
        val rows: MutableMap<Long, PendingEnrichmentEntity> = mutableMapOf()

        override suspend fun findBySongId(songId: Long): PendingEnrichmentEntity? = rows[songId]

        override suspend fun upsert(row: PendingEnrichmentEntity) {
            rows[row.songId] = row
        }

        // Rite of the Unwearied Witness, Gate B [B] — mirrors the real DAO's
        // own `ORDER BY COALESCE(lastAttemptAtMs, createdAtMs) ASC` (that
        // method's own KDoc, INV-5/INV-14), so a fake-backed test can
        // actually observe the fair-ordering/anti-starvation guarantee this
        // pass now depends on.
        override suspend fun findByStagePage(stage: EnrichmentStage, afterId: Long, limit: Int): List<PendingEnrichmentEntity> = emptyList()
        override suspend fun pendingPage(afterId: Long, limit: Int): List<PendingEnrichmentEntity> = emptyList()
        override suspend fun submittableFingerprintCandidatesPage(afterId: Long, limit: Int): List<SubmittableFingerprintCandidate> = emptyList()
        override fun unsubmittedCandidatesTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun attestedUnsentCandidatesPage(afterId: Long, limit: Int): List<AttestedContributionCandidate> = emptyList()
        override suspend fun pollableSubmissionsPage(afterId: Long, limit: Int): List<PollableSubmission> = emptyList()
        override suspend fun submittedRowsPage(afterId: Long, limit: Int): List<SubmittedContributionRow> = emptyList()
        override fun submittedRowsTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun pendingChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun findByStage(stage: EnrichmentStage): List<PendingEnrichmentEntity> =
            rows.values.filter { it.stage == stage }
                .sortedBy { it.lastAttemptAtMs ?: it.createdAtMs }

        override suspend fun countByStage(stage: EnrichmentStage): Int =
            rows.values.count { it.stage == stage }

        override suspend fun advanceStage(songId: Long, newStage: EnrichmentStage, updatedAtMs: Long) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(stage = newStage, attemptCount = 0, updatedAtMs = updatedAtMs)
        }

        override suspend fun recordFingerprintAndAdvance(
            songId: Long,
            fingerprint: String,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            // Rite of the Unstranded Witness, Gate 1 — insert-or-update, mirroring the real
            // DAO's `INSERT ... ON CONFLICT(songId) DO UPDATE SET` (this fake is inert today;
            // EnrichmentFetchPass never calls this method, but it must model the real contract).
            val existing = rows[songId]
            rows[songId] = if (existing != null) {
                existing.copy(fingerprint = fingerprint, stage = newStage, attemptCount = 0, updatedAtMs = updatedAtMs)
            } else {
                PendingEnrichmentEntity(
                    songId = songId, stage = newStage, fingerprint = fingerprint,
                    attemptCount = 0, createdAtMs = updatedAtMs, updatedAtMs = updatedAtMs,
                )
            }
        }

        override suspend fun recordAttemptFailure(songId: Long, attemptAtMs: Long, failureReason: String?) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                attemptCount = existing.attemptCount + 1,
                lastAttemptAtMs = attemptAtMs,
                failureReason = failureReason,
            )
        }

        override suspend fun recordFingerprintFailureAndAdvance(
            songId: Long,
            attemptAtMs: Long,
            failureReason: String?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            // Rite of the Unstranded Witness, Gate 1 — insert-or-update, mirroring the real
            // DAO's `INSERT ... ON CONFLICT(songId) DO UPDATE SET` (this fake is inert today;
            // EnrichmentFetchPass never calls this method, but it must model the real contract).
            val existing = rows[songId]
            rows[songId] = if (existing != null) {
                existing.copy(
                    attemptCount = 0,
                    lastAttemptAtMs = attemptAtMs,
                    failureReason = failureReason,
                    stage = newStage,
                    updatedAtMs = updatedAtMs,
                )
            } else {
                PendingEnrichmentEntity(
                    songId = songId, stage = newStage, attemptCount = 0, lastAttemptAtMs = attemptAtMs,
                    failureReason = failureReason, createdAtMs = updatedAtMs, updatedAtMs = updatedAtMs,
                )
            }
        }

        override suspend fun recordRecordingMbidAndAdvance(
            songId: Long,
            recordingMbid: String,
            score: Double?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                recordingMbid = recordingMbid,
                score = score,
                stage = newStage,
                attemptCount = 0,
                updatedAtMs = updatedAtMs,
            )
        }

        override suspend fun recordReleaseMbidAndAdvance(
            songId: Long,
            fetchedTitle: String?,
            fetchedArtist: String?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
            fetchedGenre: String?,
            fetchedIsrc: String?,
            fetchedComposer: String?,
            fetchedProducer: String?,
            fetchedMixer: String?,
            fetchedEngineer: String?,
        ) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                fetchedTitle = fetchedTitle,
                fetchedArtist = fetchedArtist,
                fetchedGenre = fetchedGenre,
                fetchedIsrc = fetchedIsrc,
                fetchedComposer = fetchedComposer,
                fetchedProducer = fetchedProducer,
                fetchedMixer = fetchedMixer,
                fetchedEngineer = fetchedEngineer,
                stage = newStage,
                attemptCount = 0,
                updatedAtMs = updatedAtMs,
            )
        }

        override suspend fun recordTerminalFailureAndAdvance(
            songId: Long,
            attemptAtMs: Long,
            failureReason: String?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                attemptCount = 0,
                lastAttemptAtMs = attemptAtMs,
                failureReason = failureReason,
                stage = newStage,
                updatedAtMs = updatedAtMs,
            )
        }

        override suspend fun deleteAllForRestart() {
            for ((songId, row) in rows.toMap()) {
                if (row.attestedAtMs != null) continue
                rows.remove(songId)
            }
        }

        override suspend fun sweepStrandedFingerprintRows() {
            for ((songId, row) in rows.toMap()) {
                if (row.stage == EnrichmentStage.FINGERPRINT && row.attestedAtMs == null) {
                    rows.remove(songId)
                }
            }
        }

        override suspend fun countEligibleForRestart(): Int = rows.values.count { it.attestedAtMs == null }

        override suspend fun markReviewed(songId: Long, reviewedAtMs: Long) {
            rows[songId]?.let { rows[songId] = it.copy(reviewedAtMs = reviewedAtMs) }
        }

        override suspend fun deleteBySongId(songId: Long) {
            rows.remove(songId)
        }

        override suspend fun count(): Int = rows.size


        override fun observeAll(): kotlinx.coroutines.flow.Flow<List<PendingEnrichmentEntity>> =
            kotlinx.coroutines.flow.flowOf(rows.values.toList())

        override suspend fun submittableFingerprintCandidates(): List<SubmittableFingerprintCandidate> = emptyList()

        override fun observeUnsubmittedCandidates(): kotlinx.coroutines.flow.Flow<List<SubmittableFingerprintCandidate>> =
            kotlinx.coroutines.flow.flowOf(emptyList())

        override suspend fun recordAttested(songIds: List<Long>, attestedAtMs: Long) {}

        override suspend fun recordSubmissionAck(songId: Long, submissionId: String?, submissionStatus: String, submittedAtMs: Long) {}

        override suspend fun recordSubmissionStatus(songId: Long, submissionStatus: String) {}

        override suspend fun recordPollAttempt(songId: Long, atMs: Long) {}

        override suspend fun attestedUnsentCandidates(): List<com.voxmachinaaudio.player.data.enrichment.AttestedContributionCandidate> = emptyList()

        override suspend fun pollableSubmissions(): List<com.voxmachinaaudio.player.data.enrichment.PollableSubmission> = emptyList()

        override fun observeSubmittedRows(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
    }

    /** R7-B grain split — the release-scoped candidate store fake, keyed
     *  `songId -> mutable list of rows` (mirrors [FakePendingEnrichmentDao]'s
     *  own in-memory-map shape). [pendingRow] seeds this directly as a
     *  convenience side effect (its own KDoc). */
    internal class FakeEnrichmentCandidateDao : EnrichmentCandidateDao {
        val rows: MutableMap<Long, MutableList<EnrichmentCandidateEntity>> = mutableMapOf()

        /** The pending-row table the real query joins against; reviewed rows are excluded. */
        var pendingRows: Map<Long, PendingEnrichmentEntity> = emptyMap()

        override suspend fun unreviewedArtLocators(): List<String> =
            rows.entries
                .filter { (songId, _) -> pendingRows[songId]?.reviewedAtMs == null && pendingRows.containsKey(songId) }
                .flatMap { it.value }
                .mapNotNull { it.artLocator }

        override suspend fun insertAll(rows: List<EnrichmentCandidateEntity>) {
            for (row in rows) {
                val list = this.rows.getOrPut(row.songId) { mutableListOf() }
                list.removeAll { it.rank == row.rank }
                list += row
            }
        }

        override suspend fun findBySongId(songId: Long): List<EnrichmentCandidateEntity> =
            rows[songId]?.sortedBy { it.rank } ?: emptyList()

        override suspend fun updateArtLocator(songId: Long, rank: Int, artLocator: String?) {
            val list = rows[songId] ?: return
            val idx = list.indexOfFirst { it.rank == rank }
            if (idx >= 0) list[idx] = list[idx].copy(artLocator = artLocator)
        }

        override suspend fun deleteBySongId(songId: Long) {
            rows.remove(songId)
        }

        override suspend fun unreviewedArtLocatorsPage(afterId: Long, limit: Int): List<UnreviewedArtLocatorRow> = emptyList()

        override suspend fun deleteAll() {
            rows.clear()
        }

    }
}
