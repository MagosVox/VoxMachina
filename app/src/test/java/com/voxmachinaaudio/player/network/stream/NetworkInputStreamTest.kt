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

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit tests for [NetworkInputStream] and [StreamOpenOutcome].
 *
 * All tests use [MockWebServer] from the OkHttp test support library. The
 * [client] is configured with short timeouts appropriate for unit tests
 * (1-second read timeout except for the teardown-contract test which uses
 * a 2-second assertion window).
 *
 * **Invariants under test:**
 * 1. `open()` never throws; all outcomes are typed [StreamOpenOutcome] variants.
 * 2. 2xx → [StreamOpenOutcome.Success]; [NetworkInputStream.observedContentType]
 *    captures the `Content-Type` header at open time.
 * 3. 401 → [StreamOpenOutcome.AuthRequired] with realm or null.
 * 4. 4xx/5xx (non-401) → [StreamOpenOutcome.Failed] with exact HTTP code.
 * 5. Transport failure → [StreamOpenOutcome.NetworkError].
 * 6. [NetworkInputStream.read] delivers body bytes; returns -1 on EOF.
 * 7. [NetworkInputStream.seek] with 206 response keeps [NetworkInputStream.rangeUnsupported] false.
 * 8. [NetworkInputStream.seek] with 200 response sets [NetworkInputStream.rangeUnsupported] true.
 * 9. [NetworkInputStream.rangeUnsupported] is instance-persistent: true once set, never resets.
 * 10. [NetworkInputStream.close] unblocks a blocked [NetworkInputStream.read] within a bounded time
 *     (`charter.D3` / `charter.F2` teardown contract).
 * 11. [NetworkInputStream.close] is idempotent — multiple calls do not throw.
 * 12. [NetworkInputStream.read] after [NetworkInputStream.close] returns -1 or throws [IOException].
 * 13. [NetworkInputStream.seek] after [NetworkInputStream.close] throws [IOException] immediately
 *     without issuing a second HTTP request (I6 — pre-HTTP closed guard).
 * 14. [NetworkInputStream.swapBodyUnderLock] closes the newly acquired body and throws
 *     [IOException] when [NetworkInputStream.close] wins the race against a seek that has
 *     completed its HTTP request but not yet entered the monitor (I7 — close-wins-race path).
 */
class NetworkInputStreamTest {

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

    // ---------------------------------------------------------------------------
    // open() outcome mapping
    // ---------------------------------------------------------------------------

    @Test
    fun `open_with_2xx_returns_Success_and_captures_ContentType`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("FLAC-body-bytes"),
        )

        val outcome = NetworkInputStream.open(server.url("/stream.flac").toString(), client)

        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        assertEquals("audio/flac", stream.observedContentType)
        stream.close()
    }

    @Test
    fun `open_with_2xx_without_ContentType_leaves_observedContentType_null`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                // No Content-Type header
                .setBody("raw-bytes"),
        )

        val outcome = NetworkInputStream.open(server.url("/stream").toString(), client)

        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        assertNull(
            "observedContentType should be null when server omits Content-Type",
            stream.observedContentType,
        )
        stream.close()
    }

    @Test
    fun `open_with_401_returns_AuthRequired`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("WWW-Authenticate", """Basic realm="NAS Audio""""),
        )

        val outcome = NetworkInputStream.open(server.url("/stream.flac").toString(), client)

        assertTrue("Expected AuthRequired but got $outcome", outcome is StreamOpenOutcome.AuthRequired)
        val ar = outcome as StreamOpenOutcome.AuthRequired
        assertEquals("NAS Audio", ar.realm)
    }

    @Test
    fun `open_with_403_returns_Failed_with_code_403`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("Forbidden"),
        )

        val outcome = NetworkInputStream.open(server.url("/stream.flac").toString(), client)

        assertTrue("Expected Failed but got $outcome", outcome is StreamOpenOutcome.Failed)
        assertEquals(403, (outcome as StreamOpenOutcome.Failed).httpCode)
    }

    @Test
    fun `open_with_500_returns_Failed_with_code_500`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("Internal Server Error"),
        )

        val outcome = NetworkInputStream.open(server.url("/stream.flac").toString(), client)

        assertTrue("Expected Failed but got $outcome", outcome is StreamOpenOutcome.Failed)
        assertEquals(500, (outcome as StreamOpenOutcome.Failed).httpCode)
    }

    @Test
    fun `open_with_network_failure_returns_NetworkError`() {
        // Shut down the server before connecting — guarantees a connection refusal.
        server.shutdown()

        val outcome = NetworkInputStream.open("http://127.0.0.1:1/nonexistent.flac", client)

        assertTrue("Expected NetworkError but got $outcome", outcome is StreamOpenOutcome.NetworkError)
        assertNotNull((outcome as StreamOpenOutcome.NetworkError).cause)
    }

    // NOTE: open_with_2xx_null_body_returns_Failed is not testable via MockWebServer
    // on OkHttp 5.x — Response.body is @NonNull in OkHttp 5 so the null guard in
    // open() is a forward-compat defensive barrier only. The guard is retained in
    // production code with @Suppress("SENSELESS_COMPARISON") to document intent.

    // ---------------------------------------------------------------------------
    // WL-24: Accept-Encoding: identity header
    // ---------------------------------------------------------------------------

    /**
     * Proves WL-24: every request from [NetworkInputStream.open] carries an
     * `Accept-Encoding: identity` header. This suppresses OkHttp's transparent gzip
     * decompression on misconfigured proxies that would otherwise inject
     * `Content-Encoding: gzip` on lossless audio bodies and corrupt the byte stream.
     */
    @Test
    fun `open_sends_Accept_Encoding_identity_header`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("FLAC-bytes"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        (outcome as StreamOpenOutcome.Success).stream.close()

        val recordedRequest = server.takeRequest()
        assertEquals(
            "Accept-Encoding header must be 'identity' on every open() request (WL-24)",
            "identity",
            recordedRequest.getHeader("Accept-Encoding"),
        )
    }

    /**
     * Proves WL-24 (seek path): every Range request issued by [NetworkInputStream.seek]
     * also carries an `Accept-Encoding: identity` header. This is the P1-L2 fix — prior
     * to the fix, only the initial `open()` GET carried the header. Range responses from
     * misconfigured proxies that inject `Content-Encoding: gzip` would otherwise decompress
     * the byte stream and break the byte-identical contract (WL-21) on the seek path.
     */
    @Test
    fun `seek_sends_Accept_Encoding_identity_header_on_Range_request`() {
        // Initial open response
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("ABCDEFGHIJKLMNOPQRST"),
        )
        // Seek response: 206 Partial Content
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-19/20")
                .setBody("FGHIJKLMNOPQRST"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.seek(5L)
        stream.close()

        // First recorded request is the open() GET — skip it.
        val openRequest = server.takeRequest()
        assertEquals(
            "Accept-Encoding must be 'identity' on the initial open() GET (WL-24)",
            "identity",
            openRequest.getHeader("Accept-Encoding"),
        )

        // Second recorded request is the seek() Range GET.
        val seekRequest = server.takeRequest()
        assertEquals(
            "Accept-Encoding must be 'identity' on seek() Range requests (WL-24, P1-L2)",
            "identity",
            seekRequest.getHeader("Accept-Encoding"),
        )
        assertTrue(
            "Range request must carry 'Range' header starting with 'bytes=5'",
            seekRequest.getHeader("Range")?.startsWith("bytes=5") == true,
        )
    }

    // ---------------------------------------------------------------------------
    // read() semantics
    // ---------------------------------------------------------------------------

    @Test
    fun `read_delivers_body_bytes_until_EOF_returns_minus_one`() {
        val expectedBody = "Hello from the network stream"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/wav")
                .setBody(expectedBody),
        )

        val outcome = NetworkInputStream.open(server.url("/track.wav").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        val bytes = stream.readBytes()
        stream.close()

        assertEquals(expectedBody, bytes.toString(Charsets.UTF_8))
    }

    // ---------------------------------------------------------------------------
    // seek() + rangeUnsupported
    // ---------------------------------------------------------------------------

    @Test
    fun `seek_with_206_response_keeps_rangeUnsupported_false`() {
        // Initial open
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("ABCDEFGHIJ"),
        )
        // Seek response: 206 Partial Content
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-9/10")
                .setBody("FGHIJ"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.seek(5L)

        assertFalse("rangeUnsupported should remain false after 206", stream.rangeUnsupported)
        stream.close()
    }

    @Test
    fun `seek_with_200_response_sets_rangeUnsupported_true`() {
        // Initial open
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("ABCDEFGHIJ"),
        )
        // Seek response: 200 (server ignores Range header)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("ABCDEFGHIJ"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.seek(5L)

        assertTrue("rangeUnsupported should be true after 200 on seek", stream.rangeUnsupported)
        stream.close()
    }

    @Test
    fun `seek_zero_on_fresh_stream_is_noop_no_http_request`() {
        // Only one MockResponse enqueued — the initial open. If seek(0) issues a
        // second request, the server would have nothing queued and the call would fail.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("ABCDEFGHIJ"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // seek(0) on a fresh stream must not issue an HTTP request.
        stream.seek(0L)

        // Only the initial open request should have been received.
        assertEquals(
            "seek(0) on a fresh stream must not issue an HTTP request",
            1,
            server.requestCount,
        )
        stream.close()
    }

    /**
     * Rite of the Lesser Voices G1 (lock §3 arm 7, "Both paths"): the zero-offset no-op holds only
     * while the stream is still at byte 0. After N > 0 bytes are read with no prior seek, seek(0)
     * must issue `Range: bytes=0-` and the next read must deliver byte 0 (before the cure it
     * returned without a request and the next read delivered byte N while reporting byte 0).
     */
    @Test
    fun `seek_zero_after_reading_issues_range_request_and_next_read_is_byte_zero`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/x-musepack")
                .setBody("ABCDEFGHIJ"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-9/10")
                .setBody("ABCDEFGHIJ"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.mpc").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        try {
            val head = ByteArray(4)
            var got = 0
            while (got < head.size) {
                val n = stream.read(head, got, head.size - got)
                assertTrue("body ended early", n > 0)
                got += n
            }
            assertEquals("ABCD", String(head, Charsets.US_ASCII))

            stream.seek(0L)

            assertEquals("seek(0) after a read must issue a request", 2, server.requestCount)
            server.takeRequest(1, TimeUnit.SECONDS) // the open
            val rewind = server.takeRequest(1, TimeUnit.SECONDS)
            assertNotNull(rewind)
            assertEquals("bytes=0-", rewind!!.getHeader("Range"))
            assertEquals("the next read delivers byte 0", 'A'.code, stream.read())
        } finally {
            stream.close()
        }
    }

    /**
     * The no-op that remains: seek(0) at byte 0 with no prior seek issues no request, and the next
     * read still delivers byte 0 from the open's own body.
     */
    @Test
    fun `seek_zero_at_byte_zero_with_no_prior_seek_issues_no_request_and_reads_byte_zero`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/x-musepack")
                .setBody("ABCDEFGHIJ"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.mpc").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        try {
            stream.seek(0L)
            assertEquals("seek(0) at byte 0 must not issue a request", 1, server.requestCount)
            assertEquals("the next read delivers byte 0", 'A'.code, stream.read())
            assertEquals(1, server.requestCount)
        } finally {
            stream.close()
        }
    }

    @Test
    fun `seek_twice_first_200_second_206_keeps_rangeUnsupported_true`() {
        // Initial open
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("ABCDEFGHIJKLMNOPQRST"),
        )
        // First seek: 200 — sets rangeUnsupported = true
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("ABCDEFGHIJKLMNOPQRST"),
        )
        // Second seek: 206 — must NOT reset rangeUnsupported
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-19/20")
                .setBody("KLMNOPQRST"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.seek(5L)
        assertTrue("rangeUnsupported should be true after first 200 seek", stream.rangeUnsupported)

        stream.seek(10L)
        assertTrue(
            "rangeUnsupported should remain true after subsequent 206 seek (instance persistence)",
            stream.rangeUnsupported,
        )
        stream.close()
    }

    // ---------------------------------------------------------------------------
    // openGuard contract (Scrutator race-hunt cure, 2026-08-26)
    // ---------------------------------------------------------------------------

    @Test
    fun `openGuard cancel unblocks a header-stalled open within a bounded window`() {
        // Blocking inside dispatch() prevents the server from ever sending headers —
        // open() itself blocks in Call.execute() (same primitive as the close-contract
        // test's rationale comment below). This is exactly the skip-spam arc the guard
        // cures: a supersede must unblock the open WITHOUT waiting out the timeout.
        val releaseServer = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                releaseServer.await(30, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200)
            }
        }
        // Long-timeout client so a timeout cannot masquerade as the guard's work.
        val slowClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        val guard = NetworkOpenGuard()
        val outcomeRef = AtomicReference<StreamOpenOutcome?>(null)
        val opened = CountDownLatch(1)
        val opener = Thread {
            outcomeRef.set(
                NetworkInputStream.open(
                    server.url("/held.flac").toString(),
                    slowClient,
                    openGuard = guard,
                ),
            )
            opened.countDown()
        }
        opener.isDaemon = true
        opener.start()

        // Give the opener time to reach the blocking execute(), then supersede.
        Thread.sleep(300)
        guard.cancel()

        try {
            assertTrue(
                "guard.cancel() must unblock the header-stalled open well before the " +
                    "20s client timeout (Scrutator P0: skip-spam must not stack waits)",
                opened.await(3, TimeUnit.SECONDS),
            )
            val outcome = outcomeRef.get()
            assertTrue(
                "cancelled open must surface as typed NetworkError, got $outcome",
                outcome is StreamOpenOutcome.NetworkError,
            )
        } finally {
            releaseServer.countDown()
        }
    }

    // ---------------------------------------------------------------------------
    // close() contract
    // ---------------------------------------------------------------------------

    @Test
    fun `close_while_blocked_read_unblocks_read_within_reasonable_time`() {
        // Custom dispatcher: sends headers and 1 KB of body content throttled at
        // 1 byte / 10 minutes. The reader's read() call blocks waiting for the next
        // throttled byte. A CountDownLatch-based park is intentionally avoided here
        // because blocking inside dispatch() prevents the server from ever sending
        // headers — making open() itself block rather than read(). throttleBody()
        // is the correct MockWebServer 5.x primitive: headers are sent immediately,
        // body delivery is rate-limited to ensure read() parks before close() is called.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Chunked body (no Content-Length) throttled to 1 byte per 10 minutes.
                // Chunked transfer avoids OkHttp's drain-on-close behaviour that fires
                // an IllegalStateException (AsyncTimeout unbalanced enter/exit) when
                // close() is called from a thread while a concurrent read() is in flight
                // on a fixed-length body. The chunked codec closes cleanly on socket
                // teardown without attempting to drain the remaining bytes first.
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "audio/flac")
                    .setChunkedBody("x".repeat(1024 * 1024), 1)
                    .throttleBody(1L, 10L, TimeUnit.MINUTES)
            }
        }

        val outcome = NetworkInputStream.open(server.url("/stalled.flac").toString(), client)
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        val readUnblocked = AtomicBoolean(false)
        val readError = AtomicReference<Throwable?>(null)
        val readStarted = CountDownLatch(1)

        val readerThread = Thread {
            readStarted.countDown()
            try {
                // Drain in a loop: throttleBody delivers 1 byte / 10 min. After the
                // first byte the reader parks waiting for the next throttled byte.
                // close() closes the socket; the blocked read surfaces as IOException.
                val buf = ByteArray(1024)
                while (true) {
                    val result = stream.read(buf, 0, buf.size)
                    if (result == -1) {
                        readUnblocked.set(true)
                        break
                    }
                }
            } catch (e: IOException) {
                // IOException from close() interrupting the throttled read — expected path.
                readUnblocked.set(true)
            } catch (e: Exception) {
                readError.set(e)
            }
        }
        readerThread.isDaemon = true
        readerThread.start()

        // Wait until the reader thread has started (it will quickly block in read)
        assertTrue("Reader thread did not start within 1s", readStarted.await(1, TimeUnit.SECONDS))

        // Give the read() call a moment to actually block
        Thread.sleep(100)

        // Close from this thread — must unblock the reader
        stream.close()

        readerThread.join(500)

        assertNull("Reader thread threw unexpected exception: ${readError.get()}", readError.get())
        assertTrue(
            "blocked read() was not unblocked within 500 ms after close()",
            readUnblocked.get(),
        )
    }

    @Test
    fun `close_is_idempotent`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("data"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // Should not throw on any of these calls
        stream.close()
        stream.close()
        stream.close()
    }

    @Test
    fun `read_after_close_returns_minus_one_or_throws_IOException`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("some-audio-data"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.close()

        var exceptionThrown = false
        var returnedMinusOne = false
        try {
            val buf = ByteArray(16)
            val result = stream.read(buf, 0, buf.size)
            if (result == -1) returnedMinusOne = true
        } catch (_: IOException) {
            exceptionThrown = true
        }

        assertTrue(
            "read() after close() must return -1 or throw IOException",
            returnedMinusOne || exceptionThrown,
        )
    }

    // ---------------------------------------------------------------------------
    // I6 — seek() pre-HTTP closed guard
    // ---------------------------------------------------------------------------

    /**
     * Proves invariant I6: [NetworkInputStream.seek] checks the [closed] flag before
     * issuing any HTTP request. After [NetworkInputStream.close] is called, a subsequent
     * seek must throw [IOException] immediately — exactly one HTTP request should have
     * been issued (the initial open), with no second request for the seek.
     */
    @Test
    fun `seek_on_closed_stream_throws_IOException`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("ABCDEFGHIJ"),
        )

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.close()

        var caughtIoException = false
        try {
            // Any non-zero offset so the zero-offset no-op path is not taken.
            stream.seek(1L)
        } catch (e: IOException) {
            caughtIoException = true
        }

        assertTrue("seek() on a closed stream must throw IOException", caughtIoException)
        assertEquals(
            "seek() on a closed stream must not issue a second HTTP request",
            1,
            server.requestCount,
        )
    }

    // ---------------------------------------------------------------------------
    // I7 — swapBodyUnderLock close-wins-race path
    // ---------------------------------------------------------------------------

    /**
     * Proves invariant I7: when [NetworkInputStream.close] is called while a [seek]'s
     * HTTP request is in-flight, the seek fails with a typed [IOException] and no
     * response body is leaked.
     *
     * **Two lawful close-wins outcomes (reconnect-hardening wave):** close() now
     * also cancels the `pendingCall` published BEFORE `execute()` — so a close
     * landing during the request phase surfaces as the cancelled call's
     * "network error" wrapping out of `execute()` itself (no body is ever
     * acquired: the leak window is gone, which is strictly stronger than the
     * original guarantee). The `swapBodyUnderLock` closed-check remains the
     * backstop for a close landing in the narrower window between `execute()`
     * returning and the body swap — that path throws
     * "closed concurrently during seek" after closing the acquired body.
     * The assertion accepts either message; both mean close won and nothing leaked.
     *
     * **Race strategy (deterministic close-wins):**
     * A custom [Dispatcher] parks the seek's HTTP response behind a [CountDownLatch].
     * The main thread calls [NetworkInputStream.close] while the seek thread is blocked
     * in `newCall.execute()`; `closed == true` is set (and the pending call cancelled)
     * before the latch releases the response, so close always wins.
     */
    @Test
    fun `close_during_swap_race_no_body_leak`() {
        // Initial open: one regular response that the open() call consumes.
        val openResponse = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "audio/flac")
            .setBody("ABCDEFGHIJKLMNOPQRST")

        // Latch that gates the seek response. The main thread holds it until after close().
        val releaseLatch = CountDownLatch(1)

        // Dispatcher: first request → open response; second request (seek) → block until latch.
        server.dispatcher = object : Dispatcher() {
            private var requestIndex = 0

            override fun dispatch(request: RecordedRequest): MockResponse {
                val index = synchronized(this) { requestIndex++ }
                return if (index == 0) {
                    openResponse
                } else {
                    // Park here until the main thread releases — this holds the seek's
                    // execute() call blocked inside the OkHttp call stack.
                    releaseLatch.await(5, TimeUnit.SECONDS)
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 5-19/20")
                        .setBody("FGHIJKLMNOPQRST")
                }
            }
        }

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // Latch to know the seek thread has started and dispatched its HTTP request.
        val seekRequestDispatched = CountDownLatch(1)
        val seekException = AtomicReference<Exception?>(null)

        val seekThread = Thread {
            // Signal that we are about to issue the seek (the dispatcher will park).
            seekRequestDispatched.countDown()
            try {
                stream.seek(5L)
                // If seek() returns without throwing, record a sentinel so the assertion
                // can distinguish "no exception" from "wrong exception".
                seekException.set(null)
            } catch (e: IOException) {
                seekException.set(e)
            } catch (e: Exception) {
                seekException.set(e)
            }
        }
        seekThread.isDaemon = true
        seekThread.start()

        // Wait until the seek thread has signalled it is about to call execute().
        assertTrue(
            "Seek thread did not start within 2 s",
            seekRequestDispatched.await(2, TimeUnit.SECONDS),
        )

        // Give the seek thread a moment to enter execute() and block inside the dispatcher.
        // This sleep is intentionally short — we just need the thread to be parked on
        // releaseLatch.await() inside dispatch() before we call close().
        Thread.sleep(150)

        // DETERMINISTIC CLOSE-WINS: close() runs while the seek thread is still blocked
        // inside execute() (blocked in the dispatcher's releaseLatch.await()).
        // closed == true is set before the latch is released.
        stream.close()

        // Now release the latch so the server delivers the 206 response. The seek thread
        // unparks from execute(), obtains the new ResponseBody, then enters
        // swapBodyUnderLock and finds closed == true.
        releaseLatch.countDown()

        seekThread.join(3000)
        assertFalse("Seek thread did not complete within 3 s", seekThread.isAlive)

        val thrown = seekException.get()
        assertNotNull("seek() should have thrown an IOException (close-wins-race path)", thrown)
        assertTrue(
            "Expected IOException but got ${thrown?.javaClass?.simpleName}: ${thrown?.message}",
            thrown is IOException,
        )
        val message = thrown?.message.orEmpty()
        assertTrue(
            "IOException should be one of the two close-wins paths (pendingCall " +
                "cancel during the request phase, or the swapBodyUnderLock backstop) " +
                "but was: '$message'",
            message.contains("closed concurrently during seek") ||
                message.contains("network error"),
        )
    }
}
