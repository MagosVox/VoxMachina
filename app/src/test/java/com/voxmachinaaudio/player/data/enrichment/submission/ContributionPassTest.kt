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

package com.voxmachinaaudio.player.data.enrichment.submission

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.AttestedContributionCandidate
import com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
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

/**
 * [ContributionPass] — Rite of the Retired Offering, Gate 1 ("The Durable
 * Contribution Engine"). `memory/proposed/
 * campaign_rite_of_the_retired_offering.md` §2 G1, §3 RO-INV-1/3/6/9/10.
 *
 * **Real in-memory Room + a real [AcoustIdSubmissionClient] pointed at a
 * [MockWebServer] — NEVER the real AcoustID service.** This gate's whole
 * reason for existing is completeness (`known-issues/
 * project_offered_signature_incomplete_no_drain.md`), so this suite covers
 * every listed scenario: per-chunk drain + commit, crash-resume tolerance,
 * the null-id-ack terminal case, whole-chunk poison quarantine + continue,
 * the RO-INV-1/OS-INV-4 firewall regression, per-chunk consent stop, batched
 * Phase B resolve with repeated `id=`, the [EnrichmentBackoff] poll bound,
 * and `RETRY` on a shared-host suspension.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContributionPassTest {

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
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun client(): AcoustIdSubmissionClient = AcoustIdSubmissionClient(
        appClientKey = "app-key",
        client = OkHttpClient(),
        baseUrl = server.url("/").toString().trimEnd('/'),
    )

    private fun song(id: Long) = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist $id",
        album = "Album $id",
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

    // NOT 0L by default — ContributionPass.run's default `clock` is the REAL
    // System.currentTimeMillis(), and EnrichmentBackoff.hasReachedCeiling's
    // own age check (`(nowMs - createdAtMs) >= MAX_AGE_MS`, 7 days) would
    // otherwise immediately quarantine every row in every test that does not
    // explicitly override `clock` — a createdAtMs of "now" keeps every row
    // genuinely fresh against the real clock, exactly as a real freshly-
    // attested row would be.
    private fun submittableRow(songId: Long, createdAtMs: Long = System.currentTimeMillis()) = PendingEnrichmentEntity(
        songId = songId,
        stage = EnrichmentStage.FAILED,
        fingerprint = "fp-$songId",
        failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    /** Seeds [ids] as fully-submittable, attested-and-unsent rows. */
    private suspend fun seedAttested(ids: List<Long>) {
        db.songDao().upsert(ids.map { song(it) })
        ids.forEach { db.pendingEnrichmentDao().upsert(submittableRow(it)) }
        db.pendingEnrichmentDao().recordAttested(ids, attestedAtMs = 1L)
    }

    // Default status "imported" (terminal) rather than AcoustID's real-world
    // "pending" — deliberately, for every Phase-A-focused test below that
    // does not itself pass `status`: Phase B unconditionally follows Phase A
    // within the SAME ContributionPass.run call, and a "pending" ack would
    // make Phase A's own commit immediately pollable, requiring a SECOND
    // MockResponse those tests do not enqueue (MockWebServer otherwise hangs
    // the un-served poll GET until the client's own read timeout, surfacing
    // as an unrelated SocketTimeoutException). Tests that specifically
    // exercise Phase B pass `status = "pending"` explicitly.
    private fun okAckBody(indexedIds: List<Pair<Int, String?>>, status: String = "imported"): String {
        val submissions = indexedIds.joinToString(",") { (index, id) ->
            if (id == null) {
                """{"index":$index,"status":"$status"}"""
            } else {
                """{"index":$index,"id":"$id","status":"$status"}"""
            }
        }
        return """{"status":"ok","submissions":[$submissions]}"""
    }

    // ---- Phase A — per-chunk drain + commit ----

    @Test
    fun `a single chunk drains and commits every attested row`() = runBlocking {
        seedAttested(listOf(1L, 2L))
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1", 1 to "sub-2"))))

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.COMPLETED, result.outcome)
        assertEquals(2, result.sentCount)
        assertEquals("sub-1", db.pendingEnrichmentDao().findBySongId(1L)!!.submissionId)
        assertEquals("sub-2", db.pendingEnrichmentDao().findBySongId(2L)!!.submissionId)
        assertTrue(db.pendingEnrichmentDao().attestedUnsentCandidates().isEmpty())
    }

    @Test
    fun `two chunks each commit independently, in songId order`() = runBlocking {
        seedAttested(listOf(1L, 2L, 3L, 4L))
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1", 1 to "sub-2"))))
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-3", 1 to "sub-4"))))

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
            chunkSize = 2,
        )

        assertEquals(ContributionPass.Outcome.COMPLETED, result.outcome)
        assertEquals(2, server.requestCount)
        val firstBody = server.takeRequest().body?.utf8().orEmpty()
        assertTrue("first chunk carries songs 1,2 in order", firstBody.contains("fingerprint.0=fp-1") && firstBody.contains("fingerprint.1=fp-2"))
        val secondBody = server.takeRequest().body?.utf8().orEmpty()
        assertTrue("second chunk carries songs 3,4", secondBody.contains("fingerprint.0=fp-3") && secondBody.contains("fingerprint.1=fp-4"))
        listOf(1L, 2L, 3L, 4L).forEach { assertTrue(db.pendingEnrichmentDao().findBySongId(it)!!.submittedAtMs != null) }
    }

    // ---- Resume after a simulated mid-drain kill ----

    @Test
    fun `resume after a partial commit sends only the remainder, never re-sends a committed row`() = runBlocking {
        seedAttested(listOf(1L, 2L))
        // First "worker run" — AcoustID acks ONLY song 1 (song 2's tuple
        // silently dropped inside an otherwise-"ok" batch, exactly as
        // AcoustIdSubmitResult.Ok's own KDoc allows) — simulates a run that
        // committed a partial result before being killed.
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1"))))

        ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )
        assertTrue(db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs != null)
        assertNull("song 2 is still attested-unsent after the partial run", db.pendingEnrichmentDao().findBySongId(2L)!!.submittedAtMs)

        // Second "worker run" (a fresh process/fresh run — this is exactly
        // what re-invoking ContributionPass.run models, RO-INV-1's own
        // resumability argument) — the drain query re-reads the CURRENT DB
        // state, which now excludes song 1.
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-2"))))

        val secondResult = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(1, secondResult.sentCount)
        server.takeRequest() // discard the first run's already-inspected request
        val secondRequestBody = server.takeRequest().body?.utf8().orEmpty()
        assertFalse("the committed song 1 must never be re-sent", secondRequestBody.contains("fp-1"))
        assertTrue("only the remainder (song 2) is sent", secondRequestBody.contains("fp-2"))
        assertEquals("sub-2", db.pendingEnrichmentDao().findBySongId(2L)!!.submissionId)
    }

    // ---- Null-id ack -> terminal "sent", not stuck ----

    @Test
    fun `a null-id ack marks the row terminal 'sent' — never pollable, never stuck`() = runBlocking {
        seedAttested(listOf(1L))
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to null), status = "pending")))

        ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        val row = db.pendingEnrichmentDao().findBySongId(1L)!!
        assertNull(row.submissionId)
        assertEquals(ContributionPass.STATUS_SENT, row.submissionStatus)
        assertTrue(row.submittedAtMs != null)
        // Never enters Phase B's own poll query — no submissionId to poll with.
        assertTrue(db.pendingEnrichmentDao().pollableSubmissions().isEmpty())
    }

    // ---- Whole-chunk poison Error -> quarantine + continue ----

    @Test
    fun `a whole-chunk Error quarantines that chunk's rows and CONTINUES to the next chunk`() = runBlocking {
        seedAttested(listOf(1L, 2L))
        server.enqueue(MockResponse(code = 500)) // chunk [1] — poison
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-2")))) // chunk [2] — healthy

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
            chunkSize = 1,
        )

        // G1 second-remediation FIX 1 — song 1 stays attested-and-unsent
        // (quarantined but NOT yet ceiling-exhausted, attemptCount=1 of
        // EnrichmentBackoff.MAX_ATTEMPTS), so [run]'s own end-of-pass
        // remaining-work re-check correctly finds genuine work left and
        // returns RETRY — a follow-up dispatch is exactly what should
        // happen for a not-yet-permanently-poison row, rather than a false
        // "nothing left to do" COMPLETED.
        assertEquals(ContributionPass.Outcome.RETRY, result.outcome)
        val row1 = db.pendingEnrichmentDao().findBySongId(1L)!!
        assertNull("the poisoned song is never marked submitted", row1.submittedAtMs)
        assertEquals("the poisoned song's attempt was counted (quarantine bound)", 1, row1.attemptCount)
        val row2 = db.pendingEnrichmentDao().findBySongId(2L)!!
        assertTrue(
            "the healthy chunk was NEVER head-of-line-blocked by the earlier poison chunk",
            row2.submittedAtMs != null,
        )
    }

    @Test
    fun `a permanently-poison row eventually ages out of the drain via the shared EnrichmentBackoff MAX_ATTEMPTS ceiling`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L, createdAtMs = 0L))
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 1L)
        // Simulate MAX_ATTEMPTS prior quarantine attempts already recorded.
        repeat(EnrichmentBackoff.MAX_ATTEMPTS) { db.pendingEnrichmentDao().recordPollAttempt(1L, atMs = 1L) }

        // No response enqueued — if this row were (wrongly) still drained, the
        // MockWebServer would throw for lack of a queued response. This
        // bound is ATTEMPT-COUNT ONLY (ContributionPass's own Logis P0
        // fixup, see hasReachedPollCeiling's own KDoc) — the clock value
        // below is an arbitrary large literal, never consulted for age.
        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
            clock = { 1_000_000_000_000L },
        )

        assertEquals(ContributionPass.Outcome.COMPLETED, result.outcome)
        assertEquals(0, server.requestCount)
        assertEquals(0, result.sentCount)
    }

    // ---- Logis P0 gate-close fixup — drain bounds on attemptCount, never age ----

    @Test
    fun `an 8-month-old freshly-attested (attemptCount 0) row IS drained on the first pass — age never gates Phase A`() = runBlocking {
        // The EXACT backlog cohort this rite exists to drain: a no-match
        // track whose ORIGINAL fingerprint admission (createdAtMs) happened
        // long before the listener ever attested it. The pre-fixup
        // hasReachedPollCeiling bounded on `(now - createdAtMs) >=
        // EnrichmentBackoff.MAX_AGE_MS` (7 days) as WELL as attemptCount —
        // this row is 8 MONTHS old and would have been silently, permanently
        // excluded (attemptCount never even incrementing) while the UI still
        // reported "Queued".
        val eightMonthsMs = 8L * 30 * 24 * 60 * 60 * 1000L
        val createdAtMs = System.currentTimeMillis() - eightMonthsMs
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L, createdAtMs = createdAtMs))
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = System.currentTimeMillis())
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1"))))

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.COMPLETED, result.outcome)
        assertEquals(
            "an 8-month-old but NEVER-ATTEMPTED (attemptCount=0) row must issue its first drain request",
            1,
            result.sentCount,
        )
        assertEquals(1, server.requestCount)
        assertTrue(db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs != null)
    }

    // ---- G1 second-remediation FIX 1 (test a) — batch B attested mid-run is
    // drained ACROSS DISPATCHES, not within the SAME pass ----

    @Test
    fun `a second batch attested mid-run (batch B) is NOT drained within the SAME pass — the pass returns RETRY, and the NEXT dispatch picks it up`() = runBlocking {
        // G1 second-remediation FIX 1 replaces the first remediation's
        // in-pass self-drain loop (which drained batch B within the SAME
        // ContributionPass.run call) with a single bounded pass + RETRY —
        // WorkManager, not this pass, is now what re-dispatches to pick up
        // a batch attested while a pass was already running.
        seedAttested(listOf(1L))
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1"))))

        var firstReadSeen = false
        // Spies on the REAL dao's attestedUnsentCandidates() — the moment
        // Phase A's FIRST (and, post-fixup, ONLY) read returns batch A, this
        // simulates a listener's SECOND Contribute tap landing while the
        // worker pass is still running: song 2 is attested directly against
        // the real DB, exactly as AcoustIdSubmissionViewModel.submit's own
        // recordAttested call would from a concurrent tap.
        val spyDao = object : PendingEnrichmentDao by db.pendingEnrichmentDao() {
            override suspend fun attestedUnsentCandidates(): List<AttestedContributionCandidate> {
                val rows = db.pendingEnrichmentDao().attestedUnsentCandidates()
                if (!firstReadSeen) {
                    firstReadSeen = true
                    db.songDao().upsert(listOf(song(2L)))
                    db.pendingEnrichmentDao().upsert(submittableRow(2L))
                    db.pendingEnrichmentDao().recordAttested(listOf(2L), attestedAtMs = 2L)
                }
                return rows
            }
        }

        val firstPass = ContributionPass.run(
            pendingEnrichmentDao = spyDao,
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        // THIS pass drained only batch A (song 1) — its own single
        // attestedUnsentCandidates() read happened before song 2 was
        // attested (via the spy). Song 2 (batch B) is genuine remaining
        // work at the end-of-pass re-check, so this pass reports RETRY —
        // NOT COMPLETED, and NOT a second in-pass request for song 2.
        assertEquals(ContributionPass.Outcome.RETRY, firstPass.outcome)
        assertEquals(1, firstPass.sentCount)
        assertEquals(1, server.requestCount)
        assertTrue("batch A (song 1) drained by the first pass", db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs != null)
        assertNull(
            "batch B (song 2), attested MID-RUN, is NOT drained within the SAME pass anymore",
            db.pendingEnrichmentDao().findBySongId(2L)!!.submittedAtMs,
        )

        // The NEXT dispatch (WorkManager re-invoking ContributionWorker.doWork
        // -> ContributionPass.run after the RETRY above) picks up song 2 —
        // this models that follow-up call directly.
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-2"))))
        val secondPass = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.COMPLETED, secondPass.outcome)
        assertEquals(1, secondPass.sentCount)
        assertEquals(2, server.requestCount)
        assertTrue(
            "batch B (song 2) is drained by the NEXT dispatch's own pass",
            db.pendingEnrichmentDao().findBySongId(2L)!!.submittedAtMs != null,
        )
    }

    // ---- G1 second-remediation FIX 1 (test c) — no in-pass tight loop on a
    // poison chunk ----

    @Test
    fun `Phase A does not retry a poison chunk within the SAME pass — the pass returns RETRY for a follow-up dispatch to retry it`() = runBlocking {
        // Guards the post-fixup bound: a chunk that errors stays
        // attested-and-unsent (never acked). There is no in-pass loop
        // anymore, so this is trivially true of the CURRENT sweep — but the
        // test still proves no second request is issued within this SAME
        // run() call, and that [run] correctly reports RETRY (not a false
        // COMPLETED) so a LATER dispatch is the one that retries it.
        seedAttested(listOf(1L))
        server.enqueue(MockResponse(code = 500)) // song 1 — poison, once.
        // No second response enqueued — a wrongful immediate retry within
        // this SAME run() call would surface as a MockWebServer "no
        // response queued" failure.

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.RETRY, result.outcome)
        assertEquals(1, server.requestCount)
        assertEquals(1, db.pendingEnrichmentDao().findBySongId(1L)!!.attemptCount)
        assertNull(db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs)
    }

    // ---- RO-INV-1 / OS-INV-4 firewall regression ----

    @Test
    fun `a no-match row with attestedAtMs NULL is NEVER sent by the worker`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        // Deliberately NOT attested — the exact OS-INV-4/RO-INV-1 regression
        // this test guards. No response enqueued: a wrongful send would
        // surface as a MockWebServer "no response queued" failure.

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.COMPLETED, result.outcome)
        assertEquals(0, server.requestCount)
        assertEquals(0, result.sentCount)
        assertNull(db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs)
    }

    // ---- Per-chunk consent re-check (RO-INV-6) ----

    @Test
    fun `consent flipping off mid-drain stops the run at the next chunk boundary — the already-committed chunk stays committed`() = runBlocking {
        seedAttested(listOf(1L, 2L))
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1"))))
        var callCount = 0
        val consent: suspend () -> Boolean = {
            callCount++
            // 1st call = run()'s own entry check; 2nd = chunk-1 boundary;
            // 3rd = chunk-2 boundary — flips off exactly there.
            callCount < 3
        }

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = consent,
            chunkSize = 1,
        )

        assertEquals(ContributionPass.Outcome.CONSENT_STOPPED, result.outcome)
        assertTrue("chunk 1 already committed before the stop", db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs != null)
        assertNull("chunk 2 never attempted — consent read false at its boundary", db.pendingEnrichmentDao().findBySongId(2L)!!.submittedAtMs)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `consent false at pass entry stops before any Phase A work — nothing attempted`() = runBlocking {
        seedAttested(listOf(1L))

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { false },
        )

        assertEquals(ContributionPass.Outcome.CONSENT_STOPPED, result.outcome)
        assertEquals(0, server.requestCount)
    }

    // ---- FeatureFatal — blank/missing key ----

    @Test
    fun `a blank user key stops the run before any request, FEATURE_FATAL`() = runBlocking {
        seedAttested(listOf(1L))

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.FEATURE_FATAL, result.outcome)
        assertEquals(0, server.requestCount)
    }

    // ---- Shared-host suspension -> RETRY ----

    @Test
    fun `an active shared ACOUSTID suspension resolves RETRY without attempting a request`() = runBlocking {
        seedAttested(listOf(1L))
        EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.ACOUSTID, retryAfterMs = 60_000L)

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.RETRY, result.outcome)
        assertEquals(0, server.requestCount)
    }

    // ---- Phase B — batched resolve, repeated id=, EnrichmentBackoff bound ----

    @Test
    fun `Phase B issues ONE GET per poll batch with repeated id= params and advances pending to imported`() = runBlocking {
        // Seed two ALREADY-submitted, pending rows directly (skip Phase A).
        db.songDao().upsert(listOf(song(1L), song(2L)))
        listOf(1L, 2L).forEach { db.pendingEnrichmentDao().upsert(submittableRow(it)) }
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 1L)
        db.pendingEnrichmentDao().recordSubmissionAck(2L, "sub-2", "pending", submittedAtMs = 1L)
        server.enqueue(
            MockResponse(
                code = 200,
                body = """{"status":"ok","submissions":[
                    {"id":"sub-1","status":"imported","result":{"id":"mbid-1"}},
                    {"id":"sub-2","status":"pending"}
                ]}""",
            ),
        )

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
            pollBatchSize = 10,
        )

        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertTrue(request.url.toString().contains("/v2/submission_status"))
        val ids = request.url.queryParameterValues("id")
        assertEquals(setOf("sub-1", "sub-2"), ids.toSet())

        assertEquals("imported", db.pendingEnrichmentDao().findBySongId(1L)!!.submissionStatus)
        assertEquals("pending", db.pendingEnrichmentDao().findBySongId(2L)!!.submissionStatus)
        // resolvedCount counts every id the response RESOLVED (present in the
        // map), not merely those whose status changed — sub-2's own answer
        // ("still pending") is a real resolution too, just not an advance.
        assertEquals(2, result.resolvedCount)
    }

    @Test
    fun `Phase B batches at pollBatchSize — two batches issue two separate GETs`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        listOf(1L, 2L).forEach { db.pendingEnrichmentDao().upsert(submittableRow(it)) }
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 1L)
        db.pendingEnrichmentDao().recordSubmissionAck(2L, "sub-2", "pending", submittedAtMs = 1L)
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","submissions":[{"id":"sub-1","status":"imported"}]}"""))
        server.enqueue(MockResponse(code = 200, body = """{"status":"ok","submissions":[{"id":"sub-2","status":"imported"}]}"""))

        ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
            pollBatchSize = 1,
        )

        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a row past the EnrichmentBackoff MAX_ATTEMPTS poll ceiling is excluded from Phase B — stays pending honestly, never re-polled`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 1L)
        repeat(EnrichmentBackoff.MAX_ATTEMPTS) { db.pendingEnrichmentDao().recordPollAttempt(1L, atMs = 1L) }
        // No response enqueued — a wrongful poll would fail on "no response queued".

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
        )

        assertEquals(ContributionPass.Outcome.COMPLETED, result.outcome)
        assertEquals(0, server.requestCount)
        assertEquals(0, result.resolvedCount)
        assertEquals(
            "gives up honestly — stays 'pending', never fabricates a terminal status",
            "pending",
            db.pendingEnrichmentDao().findBySongId(1L)!!.submissionStatus,
        )
    }

    // ---- G1 second-remediation FIX 1 (tests b/d) — MAX_PASS_WALL_MS budget ----

    /**
     * A fake clock that advances by [stepMs] on every call — deterministically
     * simulates wall-clock progress crossing [ContributionPass.MAX_PASS_WALL_MS]
     * after a controllable number of chunk-boundary checks, without a real
     * 5-minute sleep. `run()`'s own `deadlineMs = clock() + MAX_PASS_WALL_MS`
     * is computed against this SAME advancing clock, so the deadline and every
     * later boundary check are measured on one consistent timeline.
     */
    private fun steppingClock(stepMs: Long): () -> Long {
        var t = 0L
        return {
            val v = t
            t += stepMs
            v
        }
    }

    @Test
    fun `a pass that hits its budget with work remaining returns RETRY, not COMPLETED`() = runBlocking {
        seedAttested(listOf(1L, 2L))
        // Only chunk 1's response enqueued — a wrongful attempt at chunk 2
        // (the budget failing to cut the pass off) surfaces as a
        // MockWebServer "no response queued" failure.
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1"))))

        // Advances past MAX_PASS_WALL_MS exactly at chunk 2's own boundary
        // check (see steppingClock's own KDoc) — chunk 1 is processed
        // (within budget), chunk 2 is not (budget exhausted).
        val clock = steppingClock(stepMs = ContributionPass.MAX_PASS_WALL_MS / 2)

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
            clock = clock,
            chunkSize = 1,
        )

        assertEquals(
            "budget exhausted with song 2 still attested-and-unsent — genuine remaining work, must RETRY",
            ContributionPass.Outcome.RETRY,
            result.outcome,
        )
        assertEquals(1, server.requestCount)
        assertEquals(1, result.sentCount)
        assertTrue("chunk 1 processed within budget", db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs != null)
        assertNull("chunk 2 never attempted — budget exhausted at its own boundary check", db.pendingEnrichmentDao().findBySongId(2L)!!.submittedAtMs)
    }

    @Test
    fun `a large-N drain issues only BOUNDED requests per pass — the budget stops it well short of a full sweep`() = runBlocking {
        val songIds = listOf(1L, 2L, 3L, 4L, 5L)
        seedAttested(songIds)
        // Only TWO chunks' worth of responses enqueued — a wrongful third
        // request (the budget failing to bound this pass) surfaces as a
        // MockWebServer "no response queued" failure.
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-1"))))
        server.enqueue(MockResponse(code = 200, body = okAckBody(listOf(0 to "sub-2"))))

        // Crosses MAX_PASS_WALL_MS exactly at chunk 3's own boundary check —
        // chunks 1 and 2 process within budget, chunks 3-5 do not.
        val clock = steppingClock(stepMs = ContributionPass.MAX_PASS_WALL_MS / 5)

        val result = ContributionPass.run(
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            client = client(),
            loadUserKey = { "user-key" },
            submissionConsentEnabled = { true },
            clock = clock,
            chunkSize = 1,
        )

        assertEquals(ContributionPass.Outcome.RETRY, result.outcome)
        assertEquals("this pass issued only 2 of the 5 possible requests — bounded, not a full sweep", 2, server.requestCount)
        assertEquals(2, result.sentCount)
        assertTrue(db.pendingEnrichmentDao().findBySongId(1L)!!.submittedAtMs != null)
        assertTrue(db.pendingEnrichmentDao().findBySongId(2L)!!.submittedAtMs != null)
        listOf(3L, 4L, 5L).forEach {
            assertNull("row $it never attempted this pass — left for a follow-up dispatch", db.pendingEnrichmentDao().findBySongId(it)!!.submittedAtMs)
        }
    }
}
