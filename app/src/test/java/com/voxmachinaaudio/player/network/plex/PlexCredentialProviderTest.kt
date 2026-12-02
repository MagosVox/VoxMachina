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

import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [PlexCredentialProvider] — Native Tongues G4 Gate B,
 * deliverable 4. Exercises the two-shape [PlexCredentialShape] state machine
 * (mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProviderTest]'s
 * own worked template) via an injectable [PlexCredentialProvider]'s own
 * `reAuthenticate` constructor parameter — no real network needed.
 */
class PlexCredentialProviderTest {

    private val identity = PlexClientIdentity("device-id", "Pixel", "14", "1.0")
    private val accountClient = PlexAccountApiClient()

    private fun provider(
        shape: PlexCredentialShape,
        promptWindowMs: Long = 60_000L,
        backoffMs: Long = 30_000L,
        clock: () -> Long = { 0L },
        tokenPersister: (String) -> Unit = {},
        reAuthenticate: (String) -> String? = { "eyJ.rotated.token" },
    ) = PlexCredentialProvider(
        accountClient = accountClient,
        identity = identity,
        initialShape = shape,
        renewalPromptRejectionWindowMs = promptWindowMs,
        transientFailureBackoffMs = backoffMs,
        clock = clock,
        tokenPersister = tokenPersister,
        reAuthenticate = reAuthenticate,
    )

    // ---- token shape discrimination ------------------------------------------

    @Test
    fun `PlexTokenShape discriminates JWT vs opaque by eyJ prefix`() {
        assertTrue(PlexTokenShape.of("eyJhbGciOiJIUzI1NiJ9.x.y") is PlexCredentialShape.Jwt)
        assertTrue(PlexTokenShape.of("abcdef0123456789ABCD") is PlexCredentialShape.Opaque)
    }

    // ---- currentHeaders -------------------------------------------------------

    @Test
    fun `currentHeaders carries X-Plex-Token and identity headers, never other credential material`() {
        val cred = provider(PlexCredentialShape.Opaque("secret-tok"))
        val headers = cred.currentHeaders()
        assertEquals("secret-tok", headers["X-Plex-Token"])
        assertEquals("device-id", headers["X-Plex-Client-Identifier"])
    }

    // ---- Opaque shape: immediate positive rejection --------------------------

    @Test
    fun `Opaque shape rejection is immediately positive, zero renewal calls`() {
        var calls = 0
        val cred = provider(PlexCredentialShape.Opaque("legacy-tok"), reAuthenticate = { calls++; "eyJ.rotated.token" })
        val outcome = cred.onAuthRejected()
        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertTrue(cred.hasPositivelyRejected())
        assertEquals(0, calls)
    }

    // ---- Jwt shape: case 2 (renewal succeeds) --------------------------------

    @Test
    fun `Jwt shape renewal success returns Refreshed and does not positively reject`() {
        val cred = provider(PlexCredentialShape.Jwt("eyJ.a.b"), reAuthenticate = { "eyJ.rotated.token" })
        val outcome = cred.onAuthRejected()
        assertEquals(RefreshOutcome.Refreshed, outcome)
        assertFalse(cred.hasPositivelyRejected())
    }

    @Test
    fun `Jwt shape renewal success reassigns shape to the NEW token and persists it before returning`() {
        val persisted = mutableListOf<String>()
        val cred = provider(
            PlexCredentialShape.Jwt("eyJ.old.token"),
            tokenPersister = { persisted.add(it) },
            reAuthenticate = { "eyJ.brand.new.token" },
        )
        val outcome = cred.onAuthRejected()
        assertEquals(RefreshOutcome.Refreshed, outcome)
        assertEquals(
            "currentHeaders' very next call must already read the rotated token",
            "eyJ.brand.new.token",
            cred.currentHeaders()["X-Plex-Token"],
        )
        assertEquals(listOf("eyJ.brand.new.token"), persisted)
    }

    // ---- Jwt shape: case 3 (renewal itself rejected) -------------------------

    @Test
    fun `Jwt shape renewal returning null is a positive rejection`() {
        val cred = provider(PlexCredentialShape.Jwt("eyJ.a.b"), reAuthenticate = { null })
        val outcome = cred.onAuthRejected()
        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertTrue(cred.hasPositivelyRejected())
    }

    // ---- Jwt shape: case 4 (transient ops failure, never a verdict) ---------

    @Test
    fun `Jwt shape renewal probe throwing is never a credential verdict`() {
        val cred = provider(PlexCredentialShape.Jwt("eyJ.a.b"), reAuthenticate = { throw PlexApiException.OpsFailure(500, "boom") })
        val outcome = cred.onAuthRejected()
        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertFalse("an ops failure must never latch a positive rejection", cred.hasPositivelyRejected())
    }

    @Test
    fun `Jwt shape re-arms after transient backoff elapses`() {
        var now = 0L
        var calls = 0
        val cred = provider(
            PlexCredentialShape.Jwt("eyJ.a.b"),
            backoffMs = 1_000L,
            clock = { now },
            reAuthenticate = { calls++; if (calls == 1) throw PlexApiException.OpsFailure(500, "boom") else "eyJ.rotated.token" },
        )
        cred.onAuthRejected() // transient failure #1, arms backoff
        assertEquals(1, calls)
        now = 500L
        val stillBackedOff = cred.onAuthRejected()
        assertEquals(RefreshOutcome.NotRefreshable, stillBackedOff)
        assertEquals("must not re-attempt inside the backoff window", 1, calls)
        now = 1_500L
        val afterBackoff = cred.onAuthRejected()
        assertEquals(RefreshOutcome.Refreshed, afterBackoff)
        assertEquals(2, calls)
    }

    // ---- Jwt shape: case 5 (bounded-cycle verification) ----------------------

    @Test
    fun `Jwt shape prompt re-rejection within the window earns one retry before latching`() {
        var now = 0L
        var calls = 0
        val cred = provider(
            PlexCredentialShape.Jwt("eyJ.a.b"),
            promptWindowMs = 60_000L,
            clock = { now },
            reAuthenticate = { calls++; "eyJ.rotated.token" },
        )
        // cycle 1: renewal succeeds
        assertEquals(RefreshOutcome.Refreshed, cred.onAuthRejected())
        assertFalse(cred.hasPositivelyRejected())

        // prompt re-rejection inside the window -- earns ONE more retry, still not terminal
        now = 5_000L
        assertEquals(RefreshOutcome.Refreshed, cred.onAuthRejected())
        assertFalse("first prompt re-rejection cycle must not latch yet", cred.hasPositivelyRejected())

        // a SECOND consecutive prompt re-rejection -- now terminal
        now = 10_000L
        assertEquals(RefreshOutcome.NotRefreshable, cred.onAuthRejected())
        assertTrue("second consecutive prompt-window cycle must latch", cred.hasPositivelyRejected())
        // The terminal cycle latches WITHOUT a third reAuthenticate attempt —
        // mirrors JellyfinCredentialProvider's own case-5 shape: reaching
        // MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES short-circuits to a
        // positive verdict before ever calling the renewal primitive again.
        assertEquals(2, calls)
    }

    @Test
    fun `Jwt shape prompt cycle count resets outside the window`() {
        var now = 0L
        val cred = provider(PlexCredentialShape.Jwt("eyJ.a.b"), promptWindowMs = 60_000L, clock = { now }, reAuthenticate = { "eyJ.rotated.token" })
        assertEquals(RefreshOutcome.Refreshed, cred.onAuthRejected())
        now = 5_000L
        assertEquals(RefreshOutcome.Refreshed, cred.onAuthRejected()) // cycle 1, inside window
        now = 200_000L // well outside window -- routine cadence resuming
        assertEquals(RefreshOutcome.Refreshed, cred.onAuthRejected())
        assertFalse("routine cadence outside the window must never latch", cred.hasPositivelyRejected())
    }

    // ---- NT-I2 --------------------------------------------------------------

    @Test
    fun `toString never surfaces the held token`() {
        val cred = provider(PlexCredentialShape.Opaque("super-secret"))
        assertFalse(cred.toString().contains("super-secret"))
    }

    // ---- W-B9(a): concurrent onAuthRejected stampede -------------------------
    //
    // Mirrors JellyfinCredentialProviderTest's own single-flight/stampede
    // idiom EXACTLY: a real HTTP-backed provider (the production
    // defaultReAuthenticate probe against a real PlexAccountApiClient, not an
    // injected fake) so this test exercises the ACTUAL blocking call
    // onAuthRejected's synchronized(stateLock) section guards, not a test
    // double that could hide a race the real synchronous path has.

    private lateinit var server: MockWebServer

    @Before
    fun setUpStampedeServer() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDownStampedeServer() {
        server.shutdown()
    }

    @Test
    fun `two concurrent onAuthRejected calls serialize through synchronized(stateLock), never race`() {
        // Two full rotation round-trips (nonce+token each) -- one per thread,
        // per the same "serializes, does NOT deduplicate" reasoning below.
        // Response key W-B11-cured: "auth_token" (MyPlexJWTLogin._exchangePlexJWT
        // ~:2245-2250), not the invented "token".
        server.enqueue(MockResponse().setBody("""{"nonce":"nonce-1"}"""))
        server.enqueue(MockResponse().setBody("""{"auth_token":"eyJ.rotated.one"}"""))
        server.enqueue(MockResponse().setBody("""{"nonce":"nonce-2"}"""))
        server.enqueue(MockResponse().setBody("""{"auth_token":"eyJ.rotated.two"}"""))
        val redirectingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val redirected = original.url.newBuilder()
                    .scheme("http")
                    .host(server.hostName)
                    .port(server.port)
                    .build()
                chain.proceed(original.newBuilder().url(redirected).build())
            }
            .build()
        val stampedeAccountClient = PlexAccountApiClient(redirectingClient)
        val stampedeKeyPair = PlexEd25519.generate()
        val cred = PlexCredentialProvider(
            accountClient = stampedeAccountClient,
            identity = identity,
            initialShape = PlexCredentialShape.Jwt("eyJ.a.b"),
            keyPairProvider = { stampedeKeyPair },
        )

        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val results = Collections.synchronizedList(mutableListOf<RefreshOutcome>())
        val futures = listOf(
            pool.submit { barrier.await(); results.add(cred.onAuthRejected()) },
            pool.submit { barrier.await(); results.add(cred.onAuthRejected()) },
        )
        futures.forEach { it.get(5, TimeUnit.SECONDS) }
        pool.shutdown()

        // synchronized(stateLock) serializes the two threads (never a data
        // race on lastSuccessfulRenewalAtMs/consecutivePromptRejectionCycles)
        // but does NOT deduplicate the underlying rotation -- each thread
        // still runs its own reAuthenticate (nonce+token, 2 requests each)
        // call in turn, so all FOUR network calls land (mirrors
        // JellyfinCredentialProviderTest's own identical two-request
        // assertion for its structurally identical state machine, scaled by
        // this lane's own two-leg rotation). The second thread's own
        // prompt-rejection-window check sees the first thread's now-recorded
        // lastSuccessfulRenewalAtMs and increments
        // consecutivePromptRejectionCycles to 1 -- still below
        // MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES (2), so it is NOT yet
        // terminal; both calls resolve Refreshed.
        assertEquals(4, server.requestCount)
        assertEquals(2, results.size)
        assertTrue(results.all { it == RefreshOutcome.Refreshed })
        assertFalse(cred.hasPositivelyRejected())
    }

    // ---- GT-D4 item 5: rotation-rejected / nonce-fetch ops-failure ----------

    @Test
    fun `rotation positively rejected (401 on auth-token) is a positive rejection`() {
        server.enqueue(MockResponse().setBody("""{"nonce":"nonce-1"}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        val redirectingClient = redirectingClientFor(server)
        val cred = PlexCredentialProvider(
            accountClient = PlexAccountApiClient(redirectingClient),
            identity = identity,
            initialShape = PlexCredentialShape.Jwt("eyJ.a.b"),
            keyPairProvider = { PlexEd25519.generate() },
        )

        val outcome = cred.onAuthRejected()

        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertTrue("a 401 on auth/token proves the device registration was rejected", cred.hasPositivelyRejected())
    }

    @Test
    fun `nonce-fetch ops-failure is transient, never a credential verdict`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val redirectingClient = redirectingClientFor(server)
        val cred = PlexCredentialProvider(
            accountClient = PlexAccountApiClient(redirectingClient),
            identity = identity,
            initialShape = PlexCredentialShape.Jwt("eyJ.a.b"),
            keyPairProvider = { PlexEd25519.generate() },
        )

        val outcome = cred.onAuthRejected()

        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertFalse("a nonce-fetch ops failure must never latch a positive rejection", cred.hasPositivelyRejected())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a null keyPairProvider result (Gate C wiring not installed) is treated as transient, not a verdict`() {
        val cred = PlexCredentialProvider(
            accountClient = accountClient,
            identity = identity,
            initialShape = PlexCredentialShape.Jwt("eyJ.a.b"),
            // keyPairProvider defaults to { null } -- the production shape
            // until Gate C wires a real PlexDeviceKeyStore.load binding.
        )

        val outcome = cred.onAuthRejected()

        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertFalse(
            "an unwired keyPairProvider is a plumbing gap, never a credential verdict",
            cred.hasPositivelyRejected(),
        )
    }

    private fun redirectingClientFor(target: MockWebServer): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val redirected = original.url.newBuilder()
                    .scheme("http")
                    .host(target.hostName)
                    .port(target.port)
                    .build()
                chain.proceed(original.newBuilder().url(redirected).build())
            }
            .build()
}
