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

package com.voxmachinaaudio.player.network.jellyfin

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
 * [JellyfinCredentialProvider] — Native Tongues G2 Gate B, §2.4's two
 * credential-shape branch of [JellyfinCredentialProvider.onAuthRejected].
 * Uses a real [JellyfinApiClient] against [MockWebServer] (rather than a
 * fake) so the single-flight/stampede test exercises the actual blocking
 * HTTP call [onAuthRejected] issues, not a test double that could hide a
 * race the real synchronous path has.
 *
 * **Gate B cure (Juris + Noosphericus convergent redesign — this class's own
 * KDoc "Two-shape onAuthRejected branch").** The Password-shape cohort below
 * replaces the ORIGINAL one-shot-latch tests (any second call was
 * unconditionally positive) with the redesigned state machine's five
 * classification cases — a mutable [fakeNowMs] clock is injected so the
 * renewal-prompt-rejection window and the transient-failure backoff can be
 * driven deterministically rather than sleeping real wall time.
 */
class JellyfinCredentialProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: JellyfinApiClient

    private val identity = JellyfinDeviceIdentity(
        deviceModel = "Pixel 8",
        deviceId = "device-1",
        versionName = "2.1.0",
    )

    /** Mutable test clock — advanced explicitly per test, never real wall time. */
    private var fakeNowMs = 0L
    private val clock: () -> Long = { fakeNowMs }

    private companion object {
        private const val PROMPT_WINDOW_MS = 60_000L
        private const val TRANSIENT_BACKOFF_MS = 30_000L
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        apiClient = JellyfinApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
        fakeNowMs = 0L
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun passwordProvider(
        initialToken: String = "stale-tok",
        username: String = "archmagos",
        password: String = "secret",
    ): JellyfinCredentialProvider = JellyfinCredentialProvider(
        apiClient,
        identity,
        JellyfinCredentialShape.Password(username, password),
        initialToken = initialToken,
        renewalPromptRejectionWindowMs = PROMPT_WINDOW_MS,
        transientFailureBackoffMs = TRANSIENT_BACKOFF_MS,
        clock = clock,
    )

    // ---- Password shape (§2.4 shape (a), Gate B cure) -------------------------

    @Test
    fun `password shape first rejection silently re-authenticates and returns Refreshed`() {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"new-tok","User":{"Id":"u"}}"""))
        val provider = passwordProvider()

        val outcome = provider.onAuthRejected()

        assertEquals(RefreshOutcome.Refreshed, outcome)
        assertEquals(1, server.requestCount)
        assertFalse(provider.hasPositivelyRejected())
        assertTrue(provider.currentHeaders()["Authorization"]!!.contains("Token=\"new-tok\""))
    }

    @Test
    fun `weekly-TTL-twice — both routine 401s renew silently, no positive rejection`() {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"week1-tok","User":{"Id":"u"}}"""))
        server.enqueue(MockResponse().setBody("""{"AccessToken":"week2-tok","User":{"Id":"u"}}"""))
        val provider = passwordProvider()

        val first = provider.onAuthRejected()
        // Advance well past both the prompt-rejection window and any backoff —
        // this is a genuinely independent, later, routine weekly rejection.
        fakeNowMs += PROMPT_WINDOW_MS * 10
        val second = provider.onAuthRejected()

        assertEquals(RefreshOutcome.Refreshed, first)
        assertEquals(RefreshOutcome.Refreshed, second)
        assertEquals(2, server.requestCount)
        assertFalse(provider.hasPositivelyRejected())
        assertTrue(provider.currentHeaders()["Authorization"]!!.contains("Token=\"week2-tok\""))
    }

    @Test
    fun `LRU-race (NT-I10) — a prompt 401 after renewal earns ONE more retry, not an immediate latch`() {
        // A shared-account LRU token-eviction race: the renewed token is
        // evicted within seconds, producing a prompt 401 against a VALID
        // credential. Bounded-cycle verification (case 5 micro-cure) must
        // NOT latch on this first prompt-401 — it earns a second attempt.
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-1","User":{"Id":"u"}}""")) // initial renewal
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-2","User":{"Id":"u"}}""")) // LRU-race retry
        val provider = passwordProvider()

        val first = provider.onAuthRejected()
        // Well inside the prompt-rejection window — the freshly rotated
        // token was evicted (LRU cap) almost immediately.
        fakeNowMs += PROMPT_WINDOW_MS / 4
        val second = provider.onAuthRejected()

        assertEquals(RefreshOutcome.Refreshed, first)
        assertEquals(RefreshOutcome.Refreshed, second)
        assertFalse("a single prompt-401 cycle must not latch — the LRU race gets its retry", provider.hasPositivelyRejected())
        assertEquals(2, server.requestCount)
        assertTrue(provider.currentHeaders()["Authorization"]!!.contains("Token=\"tok-2\""))
    }

    @Test
    fun `LRU-race recovery — a later 401 outside the window resets the consecutive-cycle count`() {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-1","User":{"Id":"u"}}""")) // initial renewal
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-2","User":{"Id":"u"}}""")) // LRU-race retry (cycle 1)
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-3","User":{"Id":"u"}}""")) // routine, outside window (resets)
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-4","User":{"Id":"u"}}""")) // another prompt 401 — must be cycle 1, not 2
        val provider = passwordProvider()

        provider.onAuthRejected() // cycle N/A (first ever)
        fakeNowMs += PROMPT_WINDOW_MS / 4
        provider.onAuthRejected() // cycle 1 — retried, not latched

        // A LONG time later, outside the prompt window entirely — routine
        // TTL cadence resuming, evidence the credential is fine.
        fakeNowMs += PROMPT_WINDOW_MS * 10
        val routine = provider.onAuthRejected() // outside window — resets the cycle counter to 0

        // Immediately followed by another prompt 401. If the counter had
        // NOT been reset, this would be cycle 2 and would latch. Since it
        // WAS reset, this is cycle 1 again — still retried, not latched.
        fakeNowMs += PROMPT_WINDOW_MS / 4
        val afterReset = provider.onAuthRejected()

        assertEquals(RefreshOutcome.Refreshed, routine)
        assertEquals(RefreshOutcome.Refreshed, afterReset)
        assertFalse(
            "the cycle counter must have reset on the routine outside-window 401 — " +
                "otherwise this prompt-401 would be cycle 2 and would have latched",
            provider.hasPositivelyRejected(),
        )
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `genuine reject-loop — renew-success then prompt-401 TWICE latches positive after exactly 2 renewal calls`() {
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-1","User":{"Id":"u"}}""")) // initial renewal
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-2","User":{"Id":"u"}}""")) // cycle 1 retry — server STILL rejects moments later
        val provider = passwordProvider()

        val first = provider.onAuthRejected() // renew-success
        fakeNowMs += PROMPT_WINDOW_MS / 4
        val second = provider.onAuthRejected() // prompt 401 — cycle 1, retried, renews again
        fakeNowMs += PROMPT_WINDOW_MS / 4
        val third = provider.onAuthRejected() // prompt 401 AGAIN — cycle 2, LATCH, zero further network

        assertEquals(RefreshOutcome.Refreshed, first)
        assertEquals(RefreshOutcome.Refreshed, second)
        assertEquals(RefreshOutcome.NotRefreshable, third)
        assertTrue(provider.hasPositivelyRejected())
        assertEquals("exactly 2 renewal calls in the loop — the latching call issues none", 2, server.requestCount)

        // Already terminal — a further call issues no additional network call.
        val fourth = provider.onAuthRejected()
        assertEquals(RefreshOutcome.NotRefreshable, fourth)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `DECLARED RESIDUAL (Senioris-accepted, Gate B) — two independent NT-I10 races latch identically to a genuine reject-loop`() {
        // This is NOT a bug repro. Two INDEPENDENT LRU-eviction races (each
        // renewal genuinely succeeds; each is independently evicted before
        // the next prompt-401 lands) present the IDENTICAL observable wire
        // sequence a genuine renew-succeeds-but-still-rejected loop does:
        // renew-success -> prompt-401 -> renew-success -> prompt-401. This
        // seam cannot tell the two apart — see class KDoc case 5's "Declared
        // residual" paragraph. The ruling is to accept this false latch
        // rather than reset the cycle counter on success (which would make
        // the GENUINE loop never latch at all, violating R-NT-3(c)). This
        // test pins the accepted behavior so a future reader does not
        // mistake it for an unaddressed defect.
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-1","User":{"Id":"u"}}""")) // race #1's renewal
        server.enqueue(MockResponse().setBody("""{"AccessToken":"tok-2","User":{"Id":"u"}}""")) // race #2's renewal — independent eviction
        val provider = passwordProvider()

        val first = provider.onAuthRejected() // renew-success (race #1)
        fakeNowMs += PROMPT_WINDOW_MS / 4
        val second = provider.onAuthRejected() // prompt-401 (race #1's token evicted) — cycle 1, retried
        fakeNowMs += PROMPT_WINDOW_MS / 4
        val third = provider.onAuthRejected() // prompt-401 (race #2's token ALSO independently evicted) — cycle 2, LATCH

        assertEquals(RefreshOutcome.Refreshed, first)
        assertEquals(RefreshOutcome.Refreshed, second)
        assertEquals(RefreshOutcome.NotRefreshable, third)
        assertTrue(
            "declared residual: two independent eviction races within the prompt window " +
                "latch exactly as a genuine reject-loop would — accepted, not a defect",
            provider.hasPositivelyRejected(),
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `renewal-call-401 — the AuthenticateByName attempt itself is rejected is a positive verdict`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
        val provider = passwordProvider()

        val outcome = provider.onAuthRejected()

        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertTrue(provider.hasPositivelyRejected())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `renewal-call-401 latches terminal — a later 401 issues no further network call`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
        val provider = passwordProvider()
        provider.onAuthRejected()
        assertEquals(1, server.requestCount)

        fakeNowMs += PROMPT_WINDOW_MS * 10 + TRANSIENT_BACKOFF_MS * 10
        val second = provider.onAuthRejected()

        assertEquals(RefreshOutcome.NotRefreshable, second)
        assertTrue(provider.hasPositivelyRejected())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `transient-failure-then-later-401 retries and succeeds — an ops failure never latches positive`() {
        // First attempt: transient ops failure (a 500, not a 401).
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        server.enqueue(MockResponse().setBody("""{"AccessToken":"recovered-tok","User":{"Id":"u"}}"""))
        val provider = passwordProvider()

        val first = provider.onAuthRejected()
        assertEquals(RefreshOutcome.NotRefreshable, first)
        assertFalse(provider.hasPositivelyRejected())
        assertEquals(1, server.requestCount)

        // A 401 arriving during the transient backoff window issues no attempt.
        fakeNowMs += TRANSIENT_BACKOFF_MS / 2
        val duringBackoff = provider.onAuthRejected()
        assertEquals(RefreshOutcome.NotRefreshable, duringBackoff)
        assertFalse(provider.hasPositivelyRejected())
        assertEquals(1, server.requestCount)

        // Once the backoff elapses, the NEXT 401 tries again and succeeds.
        fakeNowMs += TRANSIENT_BACKOFF_MS
        val afterBackoff = provider.onAuthRejected()
        assertEquals(RefreshOutcome.Refreshed, afterBackoff)
        assertFalse(provider.hasPositivelyRejected())
        assertEquals(2, server.requestCount)
        assertTrue(provider.currentHeaders()["Authorization"]!!.contains("Token=\"recovered-tok\""))
    }

    @Test
    fun `a malformed-envelope renewal failure is also treated as transient, never positive`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        val provider = passwordProvider()

        val outcome = provider.onAuthRejected()

        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertFalse(provider.hasPositivelyRejected())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `password shape concurrent onAuthRejected calls never issue TWO SIMULTANEOUS AuthenticateByName calls`() {
        // Two responses: the lock still serializes both threads (never a
        // CONCURRENT double call), but case 5's bounded-cycle verification
        // means the second (serialized-in-after) thread — landing in the
        // prompt-rejection window against the first thread's just-completed
        // renewal — now earns its OWN sequential retry rather than an
        // immediate positive verdict (the NT-I10 LRU-race fix applies here
        // too: a genuine storm racing this same code path must not be
        // mistaken for a bad credential on its second call).
        server.enqueue(MockResponse().setBody("""{"AccessToken":"new-tok-1","User":{"Id":"u"}}"""))
        server.enqueue(MockResponse().setBody("""{"AccessToken":"new-tok-2","User":{"Id":"u"}}"""))
        val provider = passwordProvider()
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val results = Collections.synchronizedList(mutableListOf<RefreshOutcome>())

        val futures = listOf(
            pool.submit {
                barrier.await()
                results.add(provider.onAuthRejected())
            },
            pool.submit {
                barrier.await()
                results.add(provider.onAuthRejected())
            },
        )
        futures.forEach { it.get(5, TimeUnit.SECONDS) }
        pool.shutdown()

        // Both attempts serialized (never concurrent) and both succeeded —
        // bounded to exactly 2 calls (the storm's own cycle cap), never an
        // unbounded stampede, and NOT latched (cycle count 1 < MAX 2).
        assertEquals(2, server.requestCount)
        assertEquals(2, results.size)
        assertTrue(results.all { it == RefreshOutcome.Refreshed })
        assertFalse(provider.hasPositivelyRejected())
    }

    // ---- TokenOnly shape (§2.4 shape (b)) -------------------------------------

    @Test
    fun `token-only shape onAuthRejected is immediate positive rejection with zero network calls`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.TokenOnly, initialToken = "qc-token",
        )

        val outcome = provider.onAuthRejected()

        assertEquals(RefreshOutcome.NotRefreshable, outcome)
        assertTrue(provider.hasPositivelyRejected())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `token-only shape repeated rejections issue zero network calls throughout`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.TokenOnly, initialToken = "qc-token",
        )

        repeat(3) { provider.onAuthRejected() }

        assertEquals(0, server.requestCount)
    }

    // ---- currentHeaders -------------------------------------------------------

    @Test
    fun `currentHeaders carries the currently-held token`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.TokenOnly, initialToken = "held-token",
        )

        val headers = provider.currentHeaders()

        assertTrue(headers["Authorization"]!!.contains("Token=\"held-token\""))
    }

    @Test
    fun `decorateUrl stays at the interface default (identity) — Jellyfin auth is header-only`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.TokenOnly, initialToken = "held-token",
        )

        assertEquals("https://nas.local/Audio/1/stream", provider.decorateUrl("https://nas.local/Audio/1/stream"))
    }

    // ---- NT-I2 ------------------------------------------------------------

    @Test
    fun `provider toString never surfaces the held token or password`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.Password("archmagos", "s3cr3tpw"), initialToken = "s3cr3ttok",
        )

        val rendered = provider.toString()

        assertFalse(rendered.contains("s3cr3ttok"))
        assertFalse(rendered.contains("s3cr3tpw"))
    }

    @Test
    fun `JellyfinCredentialShape Password toString never surfaces the password`() {
        val shape = JellyfinCredentialShape.Password("archmagos", "s3cr3tpw")

        assertFalse(shape.toString().contains("s3cr3tpw"))
        assertTrue(shape.toString().contains("archmagos"))
    }
}
