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
import com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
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
 * [DiscogsFetchPass] — Rite of the Truthful Passage, Gate A (SEARCH-vs-RESOLVE
 * starvation) + Rite of the Unwearied Witness, Gate A (INFINITY — the ceiling
 * that test suite originally proved is now itself RETIRED). Mirrors
 * [DiscogsFetchPassTest]'s own real-Room-DAO + [MockWebServer]-backed real
 * [DiscogsApiClient] harness verbatim (Antecessor reuse).
 *
 * **What this file now proves (post Rite of the Unwearied Witness, Gate A):**
 * 1. A SEARCH-stage 429 must still not starve the sibling RESOLVE cohort in
 *    the same tick (Truthful Passage INV-TP-1/INV-TP-3, unchanged by the
 *    ceiling's removal).
 * 2. INV-1 — an operational failure (429/5xx) NEVER produces a terminal row
 *    any more, no matter how large its `attemptCount`; it records an
 *    attempt and stays retry-eligible, even while sitting behind a
 *    suspended host it must wait out first.
 * 3. INV-2 — a genuine content-negative (`NoMatch`) still terminates
 *    honestly, at its own classification site, unaffected by the ceiling's
 *    removal.
 *
 * The former "ceiling front-gate" tests (an over-ceiling row force-
 * terminates; a RateLimited outcome charges the ceiling) are deleted
 * wholesale — `hasReachedCeiling`/`recordCeilingTerminalFailure`/
 * `FAILURE_REASON_TRANSIENT_EXHAUSTED` no longer exist in production; there
 * is no ceiling left to prove.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsFetchPassCeilingTest {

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

    private fun song(
        id: Long,
        artist: String = "Boards of Canada",
        album: String = "Geogaddi",
        title: String = "Track $id",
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
        releaseYear = null,
        enrichmentWriteBackGeneration = 0L,
        albumMedia = null,
    )

    private suspend fun run(
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
    ) = DiscogsFetchPass.run(
        pendingDiscogsEnrichmentDao = pendingDiscogsEnrichmentDao,
        candidateDao = db.discogsCandidateDao(),
        songDao = db.songDao(),
        admissionCandidateDao = db.discogsAdmissionCandidateDao(),
        discogsClient = discogs(),
        discogsEgressConsentEnabled = true,
        clock = { 0L },
    )

    // =========================================================================
    // INV-TP-1 / INV-TP-3 — a SEARCH-stage 429 must not starve the sibling
    // RESOLVE cohort in the same tick.
    // =========================================================================

    @Test
    fun `INV-TP-1 slash INV-TP-3 -- a SEARCH-stage operational failure does not starve the sibling RESOLVE cohort in the same tick`() = runBlocking {
        // song 1 -- fresh, admitted this tick straight to SEARCH; its own
        // /database/search call answers 500 (operational, no host-suspend
        // side effect — RateLimited's own host-suspension is covered
        // separately below; this test isolates the "does not abort the
        // pass" property).
        db.songDao().upsert(listOf(song(1L)))
        // song 2 -- already sitting at RESOLVE, with a huge attemptCount
        // (would have been past the retired ceiling). The ONLY way this row
        // is processed THIS same tick is if run() did not abort after song
        // 1's own SEARCH-stage operational-failure outcome.
        db.songDao().upsert(listOf(song(2L, artist = "Aphex Twin", album = "Selected Ambient Works", title = "Xtal")))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 2L,
                stage = DiscogsFetchStage.RESOLVE,
                attemptCount = EnrichmentBackoff.MAX_ATTEMPTS * 50,
                lastAttemptAtMs = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        // A top candidate must exist or processResolveStage short-circuits
        // straight to DONE with ZERO network calls (its own "no candidate
        // persisted" honest-absence branch) — insert one so the RESOLVE
        // loop genuinely dispatches a real fetchRelease() attempt.
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(
                    songId = 2L,
                    discogsReleaseId = 456L,
                    title = null,
                    year = null,
                    genres = "",
                    styles = "",
                    labels = "",
                    catalogNumber = null,
                    country = null,
                    rank = 0,
                    relevance = 1.0,
                    isExactMatch = true,
                ),
            ),
        )
        server.enqueue(MockResponse(code = 500)) // song 1's own /database/search
        server.enqueue(MockResponse(code = 503)) // song 2's own /releases/{id} — a real attempt is dispatched

        run()

        assertEquals(
            "both song 1's SEARCH request AND song 2's RESOLVE request must fire this SAME tick",
            2,
            server.requestCount,
        )
        val row2 = db.pendingDiscogsEnrichmentDao().findBySongId(2L)!!
        assertEquals(
            "INV-1 — an operational failure never produces a terminal row, no matter how large attemptCount already is",
            DiscogsFetchStage.RESOLVE,
            row2.stage,
        )
        assertEquals(EnrichmentBackoff.MAX_ATTEMPTS * 50 + 1, row2.attemptCount)
        // song 1's own row must still be alive, retried later — proof the
        // SEARCH-stage RateLimited outcome itself still behaves correctly
        // (never advances, never a terminal write) alongside the
        // RESOLVE-loop starvation fix.
        val row1 = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(DiscogsFetchStage.SEARCH, row1.stage)
    }

    // =========================================================================
    // INV-1 — a formerly force-terminated row (far past the retired ceiling)
    // stays eligible and retries indefinitely; it waits out a suspended host
    // rather than being forced terminal by it.
    // =========================================================================

    @Test
    fun `INV-1 -- a row far past the retired ceiling stays non-terminal while the host is suspended, charging no attempt`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                attemptCount = EnrichmentBackoff.MAX_ATTEMPTS * 50,
                lastAttemptAtMs = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.DISCOGS, retryAfterMs = 120_000L)
        // Deliberately NO MockResponse enqueued -- a wrongly-issued network
        // call for this row fails loudly against an empty queue; the
        // isSuspended check must leave this row untouched this tick.

        var recordAttemptFailureCalled = false
        val trackingDao = object : PendingDiscogsEnrichmentDao by db.pendingDiscogsEnrichmentDao() {
            override suspend fun recordAttemptFailure(songId: Long, attemptAtMs: Long) {
                recordAttemptFailureCalled = true
                db.pendingDiscogsEnrichmentDao().recordAttemptFailure(songId, attemptAtMs)
            }
        }

        run(pendingDiscogsEnrichmentDao = trackingDao)

        assertEquals("a suspended host dispatches zero network calls this tick", 0, server.requestCount)
        assertTrue(
            "no attempt is charged while the row is simply waiting out the host suspension",
            !recordAttemptFailureCalled,
        )
        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "INV-1 — a row far past the retired ceiling must stay non-terminal, still at SEARCH",
            DiscogsFetchStage.SEARCH,
            row.stage,
        )
        assertNull(row.failureReason)
    }

    // =========================================================================
    // INV-1 — a RateLimited outcome retries indefinitely; INV-2 — a genuine
    // content-negative still terminates honestly, unaffected.
    // =========================================================================

    @Test
    fun `INV-1 -- a RateLimited outcome records attempt plus backoff only, never a terminal write, no matter attemptCount`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                attemptCount = EnrichmentBackoff.MAX_ATTEMPTS * 50,
                lastAttemptAtMs = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = 0L,
            ),
        )
        server.enqueue(MockResponse(code = 429))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "a RateLimited outcome must record attempt + backoff only — INV-1, no ceiling exists any more to convert it terminal",
            DiscogsFetchStage.SEARCH,
            row.stage,
        )
        assertNull(row.failureReason)
        assertEquals(EnrichmentBackoff.MAX_ATTEMPTS * 50 + 1, row.attemptCount)
        assertTrue(
            "the host-level suspension side-effect is unchanged",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS),
        )
    }

    @Test
    fun `INV-2 -- a genuine content-negative (NoMatch) still terminates honestly, unaffected by the ceiling's removal`() = runBlocking {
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
        server.enqueue(MockResponse(body = "{\"results\": []}"))

        run()

        val row = db.pendingDiscogsEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "a genuine Discogs no-match must still terminate at its own classification site — INV-2",
            DiscogsFetchStage.FAILED,
            row.stage,
        )
        assertEquals(DiscogsFetchPass.FAILURE_REASON_NO_MATCH, row.failureReason)
    }
}
