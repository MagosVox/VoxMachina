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

package com.voxmachinaaudio.player.audio.scrobble.listenbrainz

import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Tests for the typed exception mechanism in [ListenBrainzApiClient.executeSubmit]
 * introduced in Gate 2 (G2.5) of the Rite of the Voiced Attestation.
 *
 * Covers acceptance criterion A12.
 *
 * Uses an OkHttp [Interceptor] to return canned HTTP status codes — no network,
 * no MockWebServer dependency. Matches existing [ListenBrainzApiClientTest] pattern.
 *
 * Rite of the Voiced Attestation — Gate 2 (G2.5, A12).
 */
class ListenBrainzApiClientAuthTest {

    // ---- helpers -------------------------------------------------------

    private class StatusInterceptor(
        private val statusCode: Int,
        private val statusMessage: String = "Status $statusCode",
        private val responseBody: String = "{}",
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response =
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(statusCode)
                .message(statusMessage)
                .body(responseBody.toResponseBody("application/json".toMediaType()))
                .build()
    }

    private fun clientWithStatus(
        statusCode: Int,
        message: String = "Status $statusCode",
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(StatusInterceptor(statusCode, message))
        .build()

    private val singleEntry = listOf(
        PendingScrobbleEntity(
            id = 1L,
            serviceId = "listenbrainz",
            artist = "Artist",
            trackTitle = "Track",
            album = null,
            albumArtist = null,
            durationMs = 120_000L,
            trackNumber = null,
            mbid = null,
            timestampMs = System.currentTimeMillis(),
        )
    )

    // ---- A12: HTTP 401 → ListenBrainzAuthException ----------------------

    /**
     * **TA1 — What this tests:**
     * [ListenBrainzApiClient.executeSubmit] receives HTTP 401 and throws
     * [ListenBrainzAuthException]. The exception propagates through [submitBatch]
     * to the caller. Worker catches `ListenBrainzAuthException` and returns
     * `Result.failure()` to halt indefinite retries.
     *
     * **TA2 — User-observable behavior protected:**
     * "Expired ListenBrainz token does not waste battery in infinite retry; it halts
     * cleanly." The previous `e.message?.contains("401")` string-match was unreachable
     * because [executeSubmit] returned the response without throwing — this test verifies
     * the defect is fixed and the typed exception is now thrown.
     *
     * **TA3 — Preserved semantics:**
     * Mirror of Last.fm error 9 protocol-failure-halt pattern at
     * `ScrobbleSubmissionWorker.kt` — auth failures halt WorkManager retries rather than
     * cycling indefinitely. The exception class extends [IOException] so the Now Playing
     * path's `catch (e: Exception)` in [ListenBrainzTarget.nowPlaying] absorbs it safely
     * without a new catch site there.
     */
    @Test
    fun `A12 — executeSubmit HTTP 401 throws ListenBrainzAuthException`() {
        val client = ListenBrainzApiClient(clientWithStatus(401, "Unauthorized"))

        val thrown = runCatching<Unit> {
            runBlocking { client.submitBatch(singleEntry, "expired-token") }
        }

        assertTrue(
            "submitBatch must propagate ListenBrainzAuthException on HTTP 401",
            thrown.exceptionOrNull() is ListenBrainzAuthException,
        )
    }

    /**
     * **TA1:** [ListenBrainzAuthException] extends [IOException] — the Now Playing
     * path's `catch (e: Exception)` in [ListenBrainzTarget.nowPlaying] is sufficient
     * to absorb it. This test verifies the inheritance relationship explicitly.
     *
     * **TA2:** "The Now Playing path does not need a new catch site for 401 — the
     * existing target-level try/catch is sufficient." (Noosphericus rev2 [P1] was
     * rejected on this evidence during campaign preflight.)
     *
     * **TA3:** [ListenBrainzAuthException] extends [IOException] which extends
     * [Exception] — catches at any of these levels are safe.
     */
    @Test
    fun `A12 — ListenBrainzAuthException is an IOException and an Exception`() {
        val ex = ListenBrainzAuthException("test 401")

        assertTrue("Must be IOException", ex is IOException)
        assertTrue("Must be Exception", ex is Exception)
    }

    /**
     * **TA1:** [ListenBrainzApiClient.executeSubmit] receives HTTP 429 and throws
     * [ListenBrainzRateLimitException] propagated through [submitBatch].
     *
     * **TA2:** "Rate-limiting does not cause an untyped exception that the worker
     * cannot distinguish from 5xx; the worker can back off via WorkManager EXPONENTIAL
     * policy rather than falling through to generic retry."
     *
     * **TA3:** [ListenBrainzRateLimitException] extends [IOException] — same
     * Now Playing path safety as [ListenBrainzAuthException].
     */
    @Test
    fun `A12 polish — executeSubmit HTTP 429 throws ListenBrainzRateLimitException`() {
        val client = ListenBrainzApiClient(clientWithStatus(429, "Too Many Requests"))

        val thrown = runCatching<Unit> {
            runBlocking { client.submitBatch(singleEntry, "valid-token") }
        }

        assertTrue(
            "submitBatch must propagate ListenBrainzRateLimitException on HTTP 429",
            thrown.exceptionOrNull() is ListenBrainzRateLimitException,
        )
    }

    /**
     * **TA1:** HTTP 200 does not throw — the normal path is unaffected by the new
     * exception guards. [submitBatch] returns a [SubmitResult] with accepted = true.
     *
     * **TA2:** "Normal scrobble submission still works after the 401/429 exception
     * guards were added."
     *
     * **TA3:** The exception guards are conditional `when` branches — only HTTP 401
     * and 429 trigger them. All other codes return the response as before.
     */
    @Test
    fun `A12 regression — HTTP 200 does not throw, returns SubmitResult`() {
        val client = ListenBrainzApiClient(
            clientWithStatus(200, "OK")
        )

        val result = runCatching {
            runBlocking { client.submitBatch(singleEntry, "valid-token") }
        }

        assertTrue("HTTP 200 must not throw", result.isSuccess)
    }

    /**
     * **TA1:** [ListenBrainzRateLimitException] extends [IOException] — same
     * inheritance guarantee as [ListenBrainzAuthException].
     *
     * **TA2/TA3:** Same rationale as the auth exception test above.
     */
    @Test
    fun `ListenBrainzRateLimitException is an IOException and an Exception`() {
        val ex = ListenBrainzRateLimitException("test 429")

        assertTrue("Must be IOException", ex is IOException)
        assertTrue("Must be Exception", ex is Exception)
    }

    /**
     * **TA1 — A12 Now Playing path:** [submitNowPlaying] routes through [executeSubmit]
     * just like [submitBatch]. When the server returns 401, [ListenBrainzAuthException]
     * is thrown and propagates out of [submitNowPlaying]. The caller — [ListenBrainzTarget]
     * — wraps this in `catch (e: Exception)`, so the exception does not escape into the
     * orchestrator scope.
     *
     * **TA2:** "A 401 response on the Now Playing path does not crash the orchestrator
     * or cancel its coroutine scope."
     *
     * **TA3:** [ListenBrainzAuthException] is a subtype of [Exception]; the target's
     * existing catch boundary is sufficient.
     */
    @Test
    fun `A12 now-playing path — submitNowPlaying propagates ListenBrainzAuthException on 401`() {
        val client = ListenBrainzApiClient(clientWithStatus(401, "Unauthorized"))
        val meta = com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata(
            artist = "A", trackTitle = "T", album = null,
            albumArtist = null, durationMs = 120_000L, trackNumber = null,
        )

        val thrown = runCatching<Unit> {
            runBlocking { client.submitNowPlaying(meta, "expired-token") }
        }

        assertTrue(
            "submitNowPlaying must propagate ListenBrainzAuthException on HTTP 401",
            thrown.exceptionOrNull() is ListenBrainzAuthException,
        )
        // Verify it IS an Exception so ListenBrainzTarget.nowPlaying catch(e: Exception) absorbs it.
        assertFalse("Should have thrown", thrown.isSuccess)
    }
}
