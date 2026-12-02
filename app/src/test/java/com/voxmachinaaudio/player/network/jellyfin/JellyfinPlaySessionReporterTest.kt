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

import com.voxmachinaaudio.player.audio.report.PlaySessionContext
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [JellyfinPlaySessionReporter] — Native Tongues G2 Gate B,
 * Wave 2b (R-G2-4, `memory/proposed/campaign_rite_of_the_second_tongue.md`
 * §2.5, §4, invariant G2-C). Real [JellyfinApiClient] against [MockWebServer]
 * (mirrors [JellyfinCredentialProviderTest]'s own "real client, not a fake"
 * rationale for the 401 tests) — [scope] is a genuine background
 * [CoroutineScope], and [MockWebServer.takeRequest] (blocking, with a bounded
 * timeout for negative assertions) is the synchronization primitive between
 * a fire-and-forget call and the request it produces (or doesn't). Uses
 * [RobolectricTestRunner] + `ShadowLog` (mirrors
 * [com.voxmachinaaudio.player.service.PlaybackServiceUninitializedRequestSinkGuardTest]'s
 * own idiom) so the NT-I2 log-hygiene test can inspect actual captured log
 * output rather than relying on `isReturnDefaultValues` no-op behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JellyfinPlaySessionReporterTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: JellyfinApiClient
    private lateinit var scope: CoroutineScope
    private val serverId = "jellyfin-server-under-test"
    private val identity = JellyfinDeviceIdentity(deviceModel = "Pixel", deviceId = "device-1", versionName = "1.0")

    /** Mutable test clock — advanced explicitly per test, never real wall time. */
    private var fakeNowMs = 0L
    private val clock: () -> Long = { fakeNowMs }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        apiClient = JellyfinApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fakeNowMs = 0L
        ShadowLog.reset()
    }

    @After
    fun tearDown() {
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
        ShadowLog.reset()
    }

    private fun registerTokenOnly(token: String = "tok-1") {
        CredentialProviderRegistry.register(
            serverId,
            JellyfinCredentialProvider(apiClient, identity, JellyfinCredentialShape.TokenOnly, initialToken = token),
        )
    }

    private fun reporter(cadenceMs: Long = DEFAULT_TEST_CADENCE_MS): JellyfinPlaySessionReporter =
        JellyfinPlaySessionReporter(
            client = apiClient,
            serverId = serverId,
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            clock = clock,
            progressCadenceMs = cadenceMs,
        )

    private fun ctx(positionMs: Long?, nativeSongId: String = "item-1") =
        PlaySessionContext(nativeSongId = nativeSongId, sourceServerId = serverId, positionMs = positionMs)

    /** Blocks until the next request lands, or returns `null` after [timeoutMs] —
     *  the negative-assertion half of [MockWebServer.takeRequest]. */
    private fun MockWebServer.takeRequestOrNull(timeoutMs: Long = 400): RecordedRequest? =
        takeRequest(timeoutMs, TimeUnit.MILLISECONDS)

    private fun playSessionIdOf(request: RecordedRequest): String =
        JSONObject(request.body.readUtf8()).getString("PlaySessionId")

    // ---- PlaySessionId minting ------------------------------------------------

    @Test
    fun `PlaySessionId is minted once and identical across playing, progress, and stopped`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // Progress
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped
        val r = reporter()

        r.playing(ctx(0L))
        val playingId = playSessionIdOf(server.takeRequest(5, TimeUnit.SECONDS)!!)

        fakeNowMs += DEFAULT_TEST_CADENCE_MS
        r.progress(ctx(5_000L))
        val progressId = playSessionIdOf(server.takeRequest(5, TimeUnit.SECONDS)!!)

        r.stopped(ctx(9_000L))
        val stoppedId = playSessionIdOf(server.takeRequest(5, TimeUnit.SECONDS)!!)

        assertEquals(playingId, progressId)
        assertEquals(playingId, stoppedId)
    }

    @Test
    fun `a fresh playing call mints a new PlaySessionId, discarding any prior session`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(204))
        val r = reporter()

        r.playing(ctx(0L))
        val firstId = playSessionIdOf(server.takeRequest(5, TimeUnit.SECONDS)!!)

        // A second playing() with no intervening stopped() — the campaign's own
        // "repeated playing() without stopped() = new session" rule.
        r.playing(ctx(0L))
        val secondId = playSessionIdOf(server.takeRequest(5, TimeUnit.SECONDS)!!)

        assertNotEquals(firstId, secondId)
    }

    // ---- last-known position (stopped fallback) --------------------------------

    @Test
    fun `stopped with a known caller position sends exactly that position`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped
        val r = reporter()

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)

        r.stopped(ctx(42_000L))
        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())

        assertEquals(420_000_000L, body.getLong("PositionTicks"))
    }

    @Test
    fun `stopped with a null position falls back to the last position observed from progress`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // Progress
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped
        val r = reporter()

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)

        fakeNowMs += DEFAULT_TEST_CADENCE_MS
        r.progress(ctx(77_000L))
        server.takeRequest(5, TimeUnit.SECONDS)

        // Error-teardown path: caller could not read back a final position.
        r.stopped(ctx(null))
        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())

        assertEquals(770_000_000L, body.getLong("PositionTicks"))
    }

    @Test
    fun `stopped with a null position and no position ever observed sends 0 (never-observed edge)`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped
        val r = reporter()

        // playing() itself never observed a position either.
        r.playing(ctx(null))
        server.takeRequest(5, TimeUnit.SECONDS)

        r.stopped(ctx(null))
        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())

        assertEquals(0L, body.getLong("PositionTicks"))
    }

    // ---- cadence bound ------------------------------------------------------

    @Test
    fun `progress calls arriving faster than the cadence are dropped, not queued`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // the one Progress that lands
        val r = reporter(cadenceMs = 10_000L)

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)

        // Five rapid progress ticks with no clock advance — all but conceptually
        // "the first" are within-cadence and must be dropped.
        repeat(5) { r.progress(ctx(1_000L * it)) }
        assertNull("a progress tick inside the cadence window must not reach the wire", server.takeRequestOrNull())

        // Advance past the cadence — the NEXT tick is sent.
        fakeNowMs += 10_000L
        r.progress(ctx(9_999L))
        assertEquals(9_999L * 10_000L, JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).getLong("PositionTicks"))
    }

    @Test
    fun `a dropped progress tick still updates the internally tracked last-known position`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped
        val r = reporter(cadenceMs = 10_000L)

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)

        // Dropped by cadence (no clock advance) but must still update lastKnownPositionMs.
        r.progress(ctx(55_000L))
        assertNull(server.takeRequestOrNull())

        // stopped() with a null position must fall back to the DROPPED tick's position,
        // not the stale playing()-time position.
        r.stopped(ctx(null))
        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals(550_000_000L, body.getLong("PositionTicks"))
    }

    // ---- idempotence / post-stop no-op -----------------------------------------

    @Test
    fun `stopped is idempotent — a second call sends no additional request`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped (first)
        val r = reporter()

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)

        r.stopped(ctx(10_000L))
        server.takeRequest(5, TimeUnit.SECONDS)

        r.stopped(ctx(20_000L))
        assertNull("a second stopped() call must be a silent no-op", server.takeRequestOrNull())
    }

    @Test
    fun `progress after stopped is a silent no-op`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped
        val r = reporter()

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)
        r.stopped(ctx(10_000L))
        server.takeRequest(5, TimeUnit.SECONDS)

        fakeNowMs += DEFAULT_TEST_CADENCE_MS
        r.progress(ctx(15_000L))
        assertNull("progress() with no active session must not reach the wire", server.takeRequestOrNull())
    }

    @Test
    fun `stopped with no session ever started is a silent no-op`() {
        registerTokenOnly()
        val r = reporter()

        r.stopped(ctx(1_000L))

        assertNull(server.takeRequestOrNull())
    }

    // ---- 401 handling --------------------------------------------------------

    @Test
    fun `password-shape 401 consults onAuthRejected once — this call is not retried, the NEXT one rotates`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.Password("archmagos", "secret"), initialToken = "stale-tok",
        )
        CredentialProviderRegistry.register(serverId, provider)
        server.enqueue(MockResponse().setResponseCode(401)) // Playing — rejected
        server.enqueue(MockResponse().setBody("""{"AccessToken":"fresh-tok","User":{"Id":"u"}}""")) // silent re-auth
        server.enqueue(MockResponse().setResponseCode(204)) // Progress — should carry the fresh token
        val r = reporter()

        r.playing(ctx(0L))
        val playingRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        val reauthRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

        assertTrue(playingRequest.path!!.startsWith("/Sessions/Playing"))
        assertTrue(reauthRequest.path!!.startsWith("/Users/AuthenticateByName"))
        // No second attempt at the ORIGINAL Playing call — this call gives up silently.
        assertNull(server.takeRequestOrNull())

        // The current-session state IS retained across the rejected playing() call
        // (session minting happens before the network attempt) — the next report
        // call for the same session picks up the rotated token.
        fakeNowMs += DEFAULT_TEST_CADENCE_MS
        r.progress(ctx(1_000L))
        val progressRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(progressRequest.getHeader("Authorization")!!.contains("Token=\"fresh-tok\""))
    }

    @Test
    fun `token-only 401 consults onAuthRejected — immediate silent, zero additional network calls`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(401))
        val r = reporter()

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)

        // Token-only shape's onAuthRejected() issues no network call of its own —
        // exactly one request (the rejected Playing call) total.
        assertNull(server.takeRequestOrNull())
    }

    @Test
    fun `no registered credential for serverId is a silent no-op — zero network calls`() {
        val r = reporter() // no CredentialProviderRegistry.register call at all

        r.playing(ctx(0L))

        assertNull(server.takeRequestOrNull())
    }

    // Rite of the Walked Seam, Gate 4, P1-11 (NT-I13): a registry miss on an
    // enrolled server is diagnosable, not wholly silent — mirrors
    // com.voxmachinaaudio.player.network.plex.PlexTimelineReporter's own twin cure.
    @Test
    fun `no registered credential logs a diagnostic warning naming the server and item`() {
        val r = reporter() // no CredentialProviderRegistry.register call at all

        r.playing(ctx(0L, nativeSongId = "item-42"))
        server.takeRequestOrNull()
        Thread.sleep(200)

        val warned = ShadowLog.getLogs().any { entry ->
            entry.tag == "JellyfinPlaySessionReporter" &&
                entry.msg?.contains(serverId) == true &&
                entry.msg?.contains("item-42") == true
        }
        assertTrue("a registry-miss must log a diagnostic warning naming the server and item", warned)
    }

    // ---- non-blocking dispatch (dispatcher control) ----------------------------

    @Test
    fun `playing hands off to its scope and returns without blocking the caller thread`() {
        registerTokenOnly()
        // A single-thread dispatcher whose only thread we occupy BEFORE calling
        // playing() — the launched coroutine structurally cannot start running
        // until we release it, so a fast return from playing() proves the call
        // did not itself perform (or wait for) any I/O.
        val executor = Executors.newSingleThreadExecutor()
        val gatedDispatcher = executor.asCoroutineDispatcher()
        val gatedScope = CoroutineScope(SupervisorJob() + gatedDispatcher)
        val threadOccupied = CountDownLatch(1)
        val releaseThread = CountDownLatch(1)
        executor.submit {
            threadOccupied.countDown()
            releaseThread.await(5, TimeUnit.SECONDS)
        }
        assertTrue(threadOccupied.await(5, TimeUnit.SECONDS))

        server.enqueue(MockResponse().setResponseCode(204))
        val r = JellyfinPlaySessionReporter(
            client = apiClient,
            serverId = serverId,
            scope = gatedScope,
            ioDispatcher = gatedDispatcher,
        )

        val startedAtNs = System.nanoTime()
        r.playing(ctx(0L))
        val elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000

        assertTrue("playing() took ${elapsedMs}ms with its only worker thread occupied — it blocked", elapsedMs < 500)
        assertEquals(0, server.requestCount)

        releaseThread.countDown()
        val recorded = server.takeRequest(5, TimeUnit.SECONDS)
        assertTrue(recorded != null && recorded.path!!.startsWith("/Sessions/Playing"))

        gatedScope.cancel()
        executor.shutdown()
    }

    // ---- session-identity race (Gate B cure — Logis P1) -----------------------

    /**
     * Dispatcher wrapper that, when ARMED via [armHoldNext], holds the VERY
     * NEXT coroutine dispatched to it until the returned latch counts down —
     * every dispatch while disarmed (the default state) runs immediately on
     * [delegate]. Used below to deterministically force `playing(B)`'s
     * coroutine to run to completion BEFORE `stopped(A)`'s coroutine, even
     * though `stopped(A)` is called (and its coroutine launched) first — the
     * literal "coroutine execution deliberately reordered" scenario the
     * cure names.
     */
    private class HoldNextDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        private val armLock = Any()
        private var pendingLatch: CountDownLatch? = null

        /** Arms the dispatcher to hold its NEXT dispatch; returns the latch
         *  the caller must count down to release it. */
        fun armHoldNext(): CountDownLatch {
            val latch = CountDownLatch(1)
            synchronized(armLock) { pendingLatch = latch }
            return latch
        }

        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            val latch = synchronized(armLock) {
                val l = pendingLatch
                pendingLatch = null
                l
            }
            delegate.dispatch(context) {
                latch?.await(5, TimeUnit.SECONDS)
                block.run()
            }
        }
    }

    @Test
    fun `stopped(A) then playing(B), B's coroutine completing first — A's stop reports A, B's session survives`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(204)) // Playing A
        server.enqueue(MockResponse().setResponseCode(204)) // Playing B (runs first, per the reordering below)
        server.enqueue(MockResponse().setResponseCode(204)) // Stopped A (held, runs second)
        server.enqueue(MockResponse().setResponseCode(204)) // Progress B — proves B's session survived

        val holdNext = HoldNextDispatcher(Dispatchers.IO)
        val r = JellyfinPlaySessionReporter(
            client = apiClient,
            serverId = serverId,
            scope = scope,
            ioDispatcher = holdNext,
            clock = clock,
            progressCadenceMs = DEFAULT_TEST_CADENCE_MS,
        )

        // Establish session A as the current session — dispatcher disarmed,
        // this dispatch runs immediately.
        r.playing(ctx(0L, nativeSongId = "item-A"))
        val playingA = server.takeRequest(5, TimeUnit.SECONDS)!!
        val sessionA = playSessionIdOf(playingA)

        // Arm the dispatcher — stopped(A) is called FIRST, and its coroutine
        // is the next dispatch, so it is HELD before it can touch shared state.
        val stoppedLatch = holdNext.armHoldNext()
        r.stopped(ctx(9_000L, nativeSongId = "item-A"))

        // playing(B) is called SECOND, but the dispatcher is now disarmed
        // again (armHoldNext consumes itself on the NEXT dispatch, which was
        // stopped(A)'s) — playing(B)'s coroutine runs to completion (network
        // round trip included) before A's held coroutine is ever released.
        r.playing(ctx(0L, nativeSongId = "item-B"))
        val playingB = server.takeRequest(5, TimeUnit.SECONDS)!!
        val sessionB = playSessionIdOf(playingB)
        assertNotEquals(sessionA, sessionB)

        // Only now release stopped(A)'s coroutine.
        stoppedLatch.countDown()
        val stoppedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(stoppedRequest.path!!.startsWith("/Sessions/Playing/Stopped"))
        val stoppedBody = JSONObject(stoppedRequest.body.readUtf8())
        // A's stop report carries A's own sessionId/position — untouched by B.
        assertEquals(sessionA, stoppedBody.getString("PlaySessionId"))
        assertEquals(90_000_000L, stoppedBody.getLong("PositionTicks"))

        // B's session survived stopped(A)'s identity-guarded clear — a
        // subsequent progress() for B still reaches the wire.
        fakeNowMs += DEFAULT_TEST_CADENCE_MS
        r.progress(ctx(5_000L, nativeSongId = "item-B"))
        val progressRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(sessionB, playSessionIdOf(progressRequest))
    }

    // ---- NT-I2 -------------------------------------------------------------

    @Test
    fun `a report failure log line never contains the held token or password`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.Password("archmagos", "s3cr3tpassword"), initialToken = "s3cr3ttoken",
        )
        CredentialProviderRegistry.register(serverId, provider)
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val r = reporter()

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)
        // Give the failure-handling continuation (post-network) a moment to log.
        Thread.sleep(200)

        val leaked = ShadowLog.getLogs().any { entry ->
            entry.msg?.contains("s3cr3ttoken") == true || entry.msg?.contains("s3cr3tpassword") == true
        }
        assertFalse("a play-session report failure log line embedded credential material", leaked)
    }

    // ---- R-NT-3(c) parity — Gate C wave 2 (positive-rejection wire) -----------

    @Test
    fun `token-only 401 fires onPositiveCredentialRejection immediately (single-rung terminal shape)`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(401))
        val notified = mutableListOf<String>()
        val r = JellyfinPlaySessionReporter(
            client = apiClient,
            serverId = serverId,
            scope = scope,
            clock = clock,
            onPositiveCredentialRejection = { id -> notified.add(id) },
        )

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)
        // Give the failure-handling continuation (post-network) a moment to run —
        // onPositiveCredentialRejection fires inside the same onFailure block,
        // synchronously after credential.onAuthRejected() returns, no further
        // network call to wait on.
        Thread.sleep(200)

        assertEquals(listOf(serverId), notified)
    }

    @Test
    fun `password-shape 401 whose silent renewal SUCCEEDS never fires onPositiveCredentialRejection (not yet terminal)`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.Password("archmagos", "secret"), initialToken = "stale-tok",
        )
        CredentialProviderRegistry.register(serverId, provider)
        server.enqueue(MockResponse().setResponseCode(401)) // Playing — rejected
        server.enqueue(MockResponse().setBody("""{"AccessToken":"fresh-tok","User":{"Id":"u"}}""")) // silent re-auth succeeds
        val notified = mutableListOf<String>()
        val r = JellyfinPlaySessionReporter(
            client = apiClient,
            serverId = serverId,
            scope = scope,
            clock = clock,
            onPositiveCredentialRejection = { id -> notified.add(id) },
        )

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS) // Playing
        server.takeRequest(5, TimeUnit.SECONDS) // AuthenticateByName re-auth
        Thread.sleep(200)

        assertTrue("a renewal that SUCCEEDED must never be classified as a positive rejection", notified.isEmpty())
    }

    @Test
    fun `password-shape 401 whose renewal call itself is rejected (case 3, genuinely bad credential) fires onPositiveCredentialRejection`() {
        val provider = JellyfinCredentialProvider(
            apiClient, identity, JellyfinCredentialShape.Password("archmagos", "wrong-secret"), initialToken = "stale-tok",
        )
        CredentialProviderRegistry.register(serverId, provider)
        server.enqueue(MockResponse().setResponseCode(401)) // Playing — rejected
        server.enqueue(MockResponse().setResponseCode(401)) // AuthenticateByName re-auth — ALSO rejected (case 3)
        val notified = mutableListOf<String>()
        val r = JellyfinPlaySessionReporter(
            client = apiClient,
            serverId = serverId,
            scope = scope,
            clock = clock,
            onPositiveCredentialRejection = { id -> notified.add(id) },
        )

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS) // Playing
        server.takeRequest(5, TimeUnit.SECONDS) // AuthenticateByName re-auth
        Thread.sleep(200)

        assertEquals(listOf(serverId), notified)
    }

    @Test
    fun `an ops-failure (5xx, not AuthRejected) never fires onPositiveCredentialRejection (R-NT-3(d))`() {
        registerTokenOnly()
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val notified = mutableListOf<String>()
        val r = JellyfinPlaySessionReporter(
            client = apiClient,
            serverId = serverId,
            scope = scope,
            clock = clock,
            onPositiveCredentialRejection = { id -> notified.add(id) },
        )

        r.playing(ctx(0L))
        server.takeRequest(5, TimeUnit.SECONDS)
        Thread.sleep(200)

        assertTrue("an ops failure must never be classified as a credential verdict", notified.isEmpty())
    }

    // ---- isInterested ---------------------------------------------------------

    @Test
    fun `isInterested default matches on sourceServerId`() {
        val r = reporter()
        assertTrue(r.isInterested(ctx(0L)))
        assertFalse(r.isInterested(ctx(0L, nativeSongId = "item-1").copy(sourceServerId = "some-other-server")))
    }

    private companion object {
        private const val DEFAULT_TEST_CADENCE_MS = 10_000L
    }
}
