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

package com.voxmachinaaudio.player.network.stream

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Path-level proof artifact for the G7 quiet-supersede gates (Logis re-verify
 * P0, 2026-08-27).
 *
 * ## Scope and the honest boundary
 *
 * The three gate CONSUMPTION sites live in `QueueEventBridge.executeQueueStartTrack`
 * (header-probe, DSD-build ladder, orchestrator-probe ladder), which requires
 * Android [android.content.Context] and cannot be constructed in JVM unit tests
 * (documented precedent: [DsdFailureDispatchTest]'s own header). Per the
 * established gate-decision-in-isolation idiom (the retired WL-15 tests in
 * [HttpDsdHeaderParseTest] used the same pattern), this artifact pins the
 * DECISION CONTRACT the gates rely on, end-to-end through the REAL wire:
 *
 * 1. A supersede's `guard.cancel()` against a genuinely in-flight blocking open
 *    produces exactly the state pair the gates key on: a typed
 *    [StreamOpenOutcome.NetworkError] AND `isCancelled == true` — so the
 *    quiet-abort predicate is true precisely when the failure ladder must be
 *    suppressed.
 * 2. A REAL network failure (server returns 500) with an UNCANCELLED guard
 *    yields `isCancelled == false` — the gates cannot swallow a genuine fault.
 * 3. `isCancelled` has exactly one setter ([NetworkOpenGuard.cancel]) — pinned
 *    behaviorally: no open outcome, success or failure, latches it.
 *
 * The full on-lane arc (skip-spam against a slow server → no error bubble,
 * no rejection-ladder drift, no stale terminal) is a DEVICE-PROOF ledger item
 * (campaign doc §11) — this artifact is the JVM-side half of that proof.
 */
class NetworkOpenGuardQuietSupersedeTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `supersede mid-open yields NetworkError WITH isCancelled true -- the quiet-abort pair`() {
        val releaseServer = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                releaseServer.await(30, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200)
            }
        }
        val slowClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        val guard = NetworkOpenGuard()
        val outcomeRef = AtomicReference<StreamOpenOutcome?>(null)
        val opened = CountDownLatch(1)
        Thread {
            outcomeRef.set(
                NetworkInputStream.open(
                    server.url("/track.flac").toString(),
                    slowClient,
                    openGuard = guard,
                ),
            )
            opened.countDown()
        }.apply { isDaemon = true; start() }

        Thread.sleep(300)
        guard.cancel() // the supersede

        try {
            assertTrue("open must unblock promptly on supersede", opened.await(3, TimeUnit.SECONDS))
            val outcome = outcomeRef.get()
            assertTrue(
                "supersede surfaces as typed NetworkError (the channel the G2 CE " +
                    "tripwire cannot see), got $outcome",
                outcome is StreamOpenOutcome.NetworkError,
            )
            assertTrue(
                "isCancelled must be true at consumption time — the quiet-abort " +
                    "predicate fires exactly when the ladder must be suppressed",
                guard.isCancelled,
            )
        } finally {
            releaseServer.countDown()
        }
    }

    @Test
    fun `real server fault with uncancelled guard yields isCancelled false -- gates cannot swallow genuine failures`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val guard = NetworkOpenGuard()

        val outcome = NetworkInputStream.open(
            server.url("/track.flac").toString(),
            OkHttpClient(),
            openGuard = guard,
        )

        assertTrue("HTTP 500 must surface as Failed, got $outcome", outcome is StreamOpenOutcome.Failed)
        assertFalse(
            "a genuine server fault must NOT read as a supersede — the failure " +
                "ladder (error inbox, rejection counter) must still fire for it",
            guard.isCancelled,
        )
    }

    @Test
    fun `no open outcome latches isCancelled -- cancel is the sole setter`() {
        // Success arm
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("x".repeat(64)),
        )
        val successGuard = NetworkOpenGuard()
        val success = NetworkInputStream.open(
            server.url("/ok.flac").toString(), OkHttpClient(), openGuard = successGuard,
        )
        assertTrue(success is StreamOpenOutcome.Success)
        assertFalse("Success must not latch isCancelled", successGuard.isCancelled)
        (success as StreamOpenOutcome.Success).stream.close()

        // Transport-failure arm (server gone)
        val deadPort = server.port
        server.shutdown()
        val failGuard = NetworkOpenGuard()
        val failed = NetworkInputStream.open(
            "http://127.0.0.1:$deadPort/gone.flac", OkHttpClient(), openGuard = failGuard,
        )
        assertTrue(failed is StreamOpenOutcome.NetworkError)
        assertFalse(
            "a transport failure must not latch isCancelled — only cancel() does",
            failGuard.isCancelled,
        )
        // Restart so tearDown's shutdown is idempotent-safe.
        server = MockWebServer().also { it.start() }
    }
}
