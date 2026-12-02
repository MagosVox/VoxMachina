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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [NetworkInputStream.seek] event emission via [StreamDiagnosticsPublisher].
 *
 * SNC Campaign II Gate 3 — Amendment AS. Extends the Gate 0 [NetworkInputStreamTest] coverage
 * with publisher-injection scenarios.
 *
 * Uses MockWebServer for all HTTP interactions. Publisher is a real [StreamDiagnosticsPublisher]
 * instance (no mock required — it is a simple SharedFlow wrapper).
 *
 * **Subscribe-before-emit discipline:**
 * [StreamDiagnosticsPublisher] is a MutableSharedFlow with no replay. Late subscribers (those
 * that subscribe after [NetworkInputStream.seek] has called tryEmit) will not see any events.
 * Every test here starts a collector coroutine inside [runBlocking], yields with [delay] to
 * guarantee the collector has subscribed to the SharedFlow, THEN calls [stream.seek]. The
 * collector accumulates events and cancels once the expected count is reached (or after a
 * timeout window for the no-event scenarios).
 *
 * **Scenarios under test:**
 * 1. Seek with 206 response → SeekRangeRequest only. No SeekUnsupported.
 * 2. Seek with 200 response (first time) → SeekRangeRequest + SeekUnsupported.
 * 3. Seek with 200 response twice → SeekRangeRequest + SeekUnsupported + SeekRangeRequest
 *    (monotonicity: second SeekUnsupported NOT emitted).
 * 4. seek(0L) on fresh stream → no HTTP request, no events.
 * 5. Open stream without publisher (default null) → no emissions, no crash.
 */
class NetworkInputStreamSeekEventEmissionTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ========================================================================
    // 1. Seek with 206 response → SeekRangeRequest only
    // ========================================================================

    @Test
    fun `seek with 206 response emits SeekRangeRequest only no SeekUnsupported`() {
        // Initial open
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        // Seek response — 206 Partial Content
        server.enqueue(MockResponse().setResponseCode(206).setBody("partial-body-from-512"))

        val publisher = StreamDiagnosticsPublisher()
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url, client, publisher)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // Collect events concurrently — subscribe BEFORE seeking
        val events = mutableListOf<StreamDiagnosticEvent>()
        runBlocking {
            val job = launch {
                publisher.events.collect { event ->
                    events.add(event)
                    // Stop after first event — only one expected for a 206 response
                    throw CancellationException("got expected event")
                }
            }

            // Yield to guarantee collector has subscribed to the SharedFlow
            delay(20)

            // Seek — triggers SeekRangeRequest emission, then 206 response (no SeekUnsupported)
            stream.seek(512L)

            // Give collector a window to receive the event, then cancel
            delay(100)
            job.cancel()
            job.join()
        }

        assertEquals("Only one event expected", 1, events.size)
        val event = events[0]
        assertTrue("Expected SeekRangeRequest", event is StreamDiagnosticEvent.SeekRangeRequest)
        assertEquals(512L, (event as StreamDiagnosticEvent.SeekRangeRequest).byteOffset)

        stream.close()
    }

    // ========================================================================
    // 2. Seek with 200 response (first time) → SeekRangeRequest + SeekUnsupported
    // ========================================================================

    @Test
    fun `seek with 200 response first time emits SeekRangeRequest then SeekUnsupported`() {
        // Initial open
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        // Seek response — 200 (ignores Range header). Body must cover the seek
        // offset: seek() now discards the pre-offset bytes of a 200 fallback
        // body before returning (positional-truth contract), so a body shorter
        // than the offset would be a RangeNotSatisfiableException, not a
        // successful fallback.
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(2048)))

        val publisher = StreamDiagnosticsPublisher()
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url, client, publisher)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        val events = mutableListOf<StreamDiagnosticEvent>()
        runBlocking {
            val job = launch {
                publisher.events.collect { event ->
                    events.add(event)
                    if (events.size >= 2) throw CancellationException("got both events")
                }
            }

            delay(20) // let collector subscribe

            stream.seek(1024L)

            // Wait for both events (SeekRangeRequest + SeekUnsupported)
            job.join()
        }

        assertEquals("Two events expected: SeekRangeRequest + SeekUnsupported", 2, events.size)

        val first = events[0]
        assertTrue("First event must be SeekRangeRequest", first is StreamDiagnosticEvent.SeekRangeRequest)
        assertEquals(1024L, (first as StreamDiagnosticEvent.SeekRangeRequest).byteOffset)

        val second = events[1]
        assertTrue("Second event must be SeekUnsupported", second is StreamDiagnosticEvent.SeekUnsupported)

        assertTrue("rangeUnsupported must be true after 200 response", stream.rangeUnsupported)

        stream.close()
    }

    // ========================================================================
    // 3. Seek with 200 response twice → monotonicity: SeekUnsupported emitted once
    // ========================================================================

    @Test
    fun `seek with 200 response twice emits SeekUnsupported only on first transition`() {
        // Initial open
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        // Fallback bodies must cover their seek offsets — seek() discards the
        // pre-offset bytes of a 200 fallback before returning (positional truth).
        // First seek — 200 (triggers false→true transition)
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(1024)))
        // Second seek — 200 (rangeUnsupported already true; no second SeekUnsupported)
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(4096)))

        val publisher = StreamDiagnosticsPublisher()
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url, client, publisher)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        val events = mutableListOf<StreamDiagnosticEvent>()
        runBlocking {
            val job = launch {
                publisher.events.collect { event ->
                    events.add(event)
                    if (events.size >= 3) throw CancellationException("got all three events")
                }
            }

            delay(20) // let collector subscribe

            // First seek: transitions rangeUnsupported false→true
            stream.seek(512L)
            // Second seek: rangeUnsupported already true; monotonicity must prevent second SeekUnsupported
            stream.seek(2048L)

            // Wait for all three events: SeekRangeRequest(512) + SeekUnsupported + SeekRangeRequest(2048)
            job.join()
        }

        // Total expected: SeekRangeRequest(512) + SeekUnsupported + SeekRangeRequest(2048) = 3 events
        assertEquals("Three events total: seek1-request, unsupported, seek2-request", 3, events.size)

        assertTrue(events[0] is StreamDiagnosticEvent.SeekRangeRequest)
        assertEquals(512L, (events[0] as StreamDiagnosticEvent.SeekRangeRequest).byteOffset)

        assertTrue(events[1] is StreamDiagnosticEvent.SeekUnsupported)

        assertTrue(events[2] is StreamDiagnosticEvent.SeekRangeRequest)
        assertEquals(2048L, (events[2] as StreamDiagnosticEvent.SeekRangeRequest).byteOffset)

        // Confirm no second SeekUnsupported was emitted
        val unsupportedCount = events.count { it is StreamDiagnosticEvent.SeekUnsupported }
        assertEquals("SeekUnsupported must be emitted exactly once (monotonicity)", 1, unsupportedCount)

        stream.close()
    }

    // ========================================================================
    // 4. seek(0L) on fresh stream → no HTTP request, no events
    // ========================================================================

    @Test
    fun `seek to zero on fresh stream is no-op — no HTTP request and no events`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        // No second response queued — if seek issues an HTTP request, the server has nothing
        // to return and the test would hang or get an unexpected-call error.

        val publisher = StreamDiagnosticsPublisher()
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url, client, publisher)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        val events = mutableListOf<StreamDiagnosticEvent>()
        runBlocking {
            val job = launch {
                publisher.events.collect { event ->
                    events.add(event)
                    if (events.size >= 5) throw CancellationException("capacity limit")
                }
            }

            delay(20) // let collector subscribe

            // seek(0L) on a freshly opened stream (hasSeekedSinceOpen = false) must be a no-op.
            stream.seek(0L)

            // Short window — no events should arrive
            delay(100)
            job.cancel()
            job.join()
        }

        assertEquals("No events expected for seek(0L) no-op", 0, events.size)

        // Only the initial GET should have been recorded; no Range request
        val initialRequest = server.takeRequest(1, TimeUnit.SECONDS)
        assertFalse("Initial request must not have Range header", initialRequest?.getHeader("Range") != null)
        // No second request should be pending
        val secondRequest = server.takeRequest(200, TimeUnit.MILLISECONDS)
        assertEquals("No second HTTP request must be issued for seek(0L)", null, secondRequest)

        stream.close()
    }

    // ========================================================================
    // 5. Open stream without publisher (default null) → no emissions, no crash
    // ========================================================================

    @Test
    fun `open without publisher and seek does not crash and emits nothing`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("partial"))

        val url = server.url("/track.flac").toString()
        // Use default publisher = null
        val outcome = NetworkInputStream.open(url, client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // Must not throw; no publisher, no events, no side effects
        stream.seek(512L)

        assertFalse("rangeUnsupported must remain false after 206 response", stream.rangeUnsupported)
        stream.close()
    }
}
