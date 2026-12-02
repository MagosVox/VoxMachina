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

package com.voxmachinaaudio.player.network.plex

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [PlexHttpChokePoint] — W-B4 (Noosphericus P1 + Logis/Scrutator
 * P2 convergent cure): `Retry-After` header parsing ([PlexHttpChokePoint.parseRetryAfterMs])
 * and its threading onto [PlexApiException.OpsFailure.retryAfterMs] at
 * [PlexHttpChokePoint.executeAndReadBody] itself.
 */
class PlexHttpChokePointTest {

    // ---- parseRetryAfterMs, in isolation (no HTTP) -------------------------

    @Test
    fun `parseRetryAfterMs honors a present seconds-delta value`() {
        assertEquals(120_000L, PlexHttpChokePoint.parseRetryAfterMs("120"))
    }

    @Test
    fun `parseRetryAfterMs returns null when the header is absent`() {
        assertNull(PlexHttpChokePoint.parseRetryAfterMs(null))
    }

    @Test
    fun `parseRetryAfterMs returns null for a garbage (non-numeric, HTTP-date-shaped) value`() {
        assertNull(PlexHttpChokePoint.parseRetryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT"))
    }

    @Test
    fun `parseRetryAfterMs returns null for a zero or negative value`() {
        assertNull(PlexHttpChokePoint.parseRetryAfterMs("0"))
        assertNull(PlexHttpChokePoint.parseRetryAfterMs("-5"))
    }

    // ---- optStringOrNull, in isolation (Rite of the Trued Token) -----------
    //
    // The whole point of the helper: JSONObject.optString runs
    // JSONObject.NULL.toString() for a PRESENT JSON-null value and returns the
    // literal string "null" (non-empty), defeating a caller's null-check. This
    // fold makes absent, JSON-null, and empty indistinguishable to the caller
    // (all null), while a genuine literal "null" string survives.

    @Test
    fun `optStringOrNull returns null for a present JSON-null value (the reported bug's root)`() {
        val obj = org.json.JSONObject("""{"authToken":null}""")
        assertNull(PlexHttpChokePoint.optStringOrNull(obj, "authToken"))
    }

    @Test
    fun `optStringOrNull returns null for an absent key`() {
        val obj = org.json.JSONObject("""{}""")
        assertNull(PlexHttpChokePoint.optStringOrNull(obj, "authToken"))
    }

    @Test
    fun `optStringOrNull returns null for an empty string`() {
        val obj = org.json.JSONObject("""{"authToken":""}""")
        assertNull(PlexHttpChokePoint.optStringOrNull(obj, "authToken"))
    }

    @Test
    fun `optStringOrNull returns a real, non-empty value`() {
        val obj = org.json.JSONObject("""{"authToken":"eyJreal"}""")
        assertEquals("eyJreal", PlexHttpChokePoint.optStringOrNull(obj, "authToken"))
    }

    @Test
    fun `optStringOrNull preserves a genuine literal string that spells null, distinct from JSON-null`() {
        val obj = org.json.JSONObject("""{"authToken":"null"}""")
        assertEquals("null", PlexHttpChokePoint.optStringOrNull(obj, "authToken"))
    }

    // ---- threading through executeAndReadBody, against a real response -----

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient()
    }

    @After
    fun tearDown() {
        // W-B12's connection-refused test shuts the server down itself
        // (mid-test, to synthesize a real IOException) -- a second shutdown()
        // call here is a no-op guard against that, not a leak.
        runCatching { server.shutdown() }
    }

    private fun request(): Request = Request.Builder().url(server.url("/probe")).get().build()

    @Test
    fun `executeAndReadBody threads a present Retry-After header onto OpsFailure retryAfterMs`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7"))
        val thrown = runCatching { PlexHttpChokePoint.executeAndReadBody(client, request()) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.OpsFailure)
        assertEquals(7_000L, (thrown as PlexApiException.OpsFailure).retryAfterMs)
    }

    @Test
    fun `executeAndReadBody yields null retryAfterMs when Retry-After is absent`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        val thrown = runCatching { PlexHttpChokePoint.executeAndReadBody(client, request()) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.OpsFailure)
        assertNull((thrown as PlexApiException.OpsFailure).retryAfterMs)
    }

    @Test
    fun `executeAndReadBody yields null retryAfterMs when Retry-After is a garbage value`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "not-a-number"))
        val thrown = runCatching { PlexHttpChokePoint.executeAndReadBody(client, request()) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.OpsFailure)
        assertNull((thrown as PlexApiException.OpsFailure).retryAfterMs)
    }

    // ---- W-B12 P2: an IOException-wrapped OpsFailure never echoes a raw
    // deviceJWT query-param value into its own message (NT-I2, the choke
    // point being the one place both Plex clients' failure paths converge).

    @Test
    fun `a connection-refused IOException wraps into OpsFailure without echoing the request URL's deviceJWT`() = runBlocking {
        val deviceJwt = "eyJhbGciOiJFZERTQSJ9.secret-claims.secret-signature"
        server.shutdown() // now-closed port -- a real IOException (connection refused), no live socket
        val refusedRequest = Request.Builder()
            .url(server.url("/api/v2/pins/42?deviceJWT=$deviceJwt"))
            .get()
            .build()

        val thrown = runCatching { PlexHttpChokePoint.executeAndReadBody(client, refusedRequest) }.exceptionOrNull()

        assertTrue(thrown is PlexApiException.OpsFailure)
        assertEquals(0, (thrown as PlexApiException.OpsFailure).httpCode)
        assertTrue(
            "an IOException's own message must never carry the request URL's deviceJWT value",
            thrown.message?.contains(deviceJwt) != true,
        )
    }

    // ---- D-NT-PM-1 (Rite of the Cleared Dockets III): executeAndReadBody is
    // cancellation-aware for the CONNECT + RESPONSE-HEADER-READ phase -- a
    // coroutine cancel promptly cancels the in-flight OkHttp Call (via
    // Call.executeCancellable) rather than stranding that phase to the client's
    // read timeout. ALL Plex suspend funs funnel through this one function, so
    // this single site carries the whole lane's header-phase cancellation.
    //
    // SCOPE (Gate C Noosphericus P1, accepted as D-CD-40): the fixture below
    // uses SocketPolicy.NO_RESPONSE -- the server accepts the connection but
    // never sends even a status line, so execute() is blocked in the HEADER
    // read exactly when the cancel lands. This is the covered window; it proves
    // the HUNG-CONNECT case (a stalled server that accepts but never answers).
    // The PIN poll is NOT this shape -- it is a fast 200 with a small body on a
    // cancellable poll cadence (see PlexHttpChokePoint's own scope-boundary
    // KDoc, post-seal-Errant retrue). The body-read phase
    // (response.use { it.body.string() }) has no suspension point and is NOT
    // cancellable -- deliberately not asserted here (a NEW mechanism, D-CD-40),
    // not a gap this test silently papers over.

    @Test
    fun `a coroutine cancel promptly ends a header-phase call, not stranded to the read timeout`() = runBlocking {
        // The server accepts the connection but never answers -- a bare blocking
        // execute() would sit here until the client's read timeout elapses.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        // A read timeout far longer than this test's own patience: the ONLY
        // thing that can end the call within the withTimeout bound below is the
        // cancellation reaching Call.cancel() through executeCancellable. Absent
        // the bridge, the call blocks ~30s and the withTimeout(5s) join itself
        // throws -- the first-run failure that would convict a regression.
        val patientClient = OkHttpClient.Builder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        val started = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            started.complete(Unit)
            PlexHttpChokePoint.executeAndReadBody(patientClient, request())
        }
        started.await()
        // Prove the call is genuinely in flight on the socket before cancelling.
        assertNotNull(
            "the request must reach the server before the cancel, so the cancel races a live socket read",
            server.takeRequest(5, TimeUnit.SECONDS),
        )

        job.cancel()
        // With the cancellation bridge this join returns well inside the bound;
        // without it, it would block on the 30s read timeout and this
        // withTimeout would throw TimeoutCancellationException instead.
        withTimeout(5_000) { job.join() }
        assertTrue("the cancelled fetch's job must finish cancelled, not completed", job.isCancelled)
    }
}
