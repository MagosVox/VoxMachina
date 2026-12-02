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
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Risen Wire Gate 6, stall-visibility wave — bounded mid-stream reconnect
 * ([NetworkInputStream.reconnectAndRead] via the buffered `read` overload).
 *
 * Shape per the wired-disconnect bounded-reconnect precedent: N attempts
 * ([NetworkInputStream.MID_STREAM_RECONNECT_ATTEMPTS] = 4), growing backoff
 * (attempt × base), then the typed error path; every wait close-responsive —
 * including the HTTP request phase itself via the `pendingCall` cancel hook
 * (reconnect-hardening wave).
 *
 * **Invariants under test:**
 * 1. A mid-body transport break (server truncates a fixed-length body) is
 *    healed transparently: the stream re-opens with `Range: bytes=<pos>-` at
 *    the exact byte where delivery stopped, and the caller assembles the
 *    byte-identical full body (WL-21 continuity) — the failure never reaches
 *    the caller. When the open response carried NO validators, the heal
 *    proceeds unverified (honest residual).
 * 2. The reconnect request carries the correct positional offset (delivered
 *    bytes, honoring any prior seek).
 * 3. Exhaustion: when every reconnect attempt fails, [IOException] propagates
 *    to the caller (the AVIO `EIO` path), after exactly
 *    MID_STREAM_RECONNECT_ATTEMPTS extra HTTP requests — the MOST RECENT
 *    failure, with the ORIGINAL read failure attached as suppressed.
 * 4. [NetworkInputStream.close] suppresses reconnection entirely — teardown
 *    stays teardown, no ghost HTTP requests after close — and a close RACING
 *    a reconnect attempt's request phase unblocks the reader promptly
 *    (pendingCall cancel; the old behavior stranded the thread until the
 *    transport timeout).
 * 5. Latched range-unsupported skip: a server that ignored a Range request
 *    gets NO reconnect attempts — the original failure surfaces immediately
 *    (known-quirk economics; a "resume" would re-send from byte 0).
 * 6. Content validators: reconnect responses whose `ETag`/`Last-Modified`
 *    diverge from the open-time values abort the reconnect outright — no
 *    bytes from a changed resource are spliced. Matching validators heal.
 *    User seeks are NOT validator-gated (scope-bound this pass).
 *
 * Tests pass a short test-only backoff through [NetworkInputStream.open]'s
 * `midStreamReconnectBackoffMs` seam; production keeps the 1s base.
 */
class NetworkInputStreamReconnectTest {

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

    private fun openOrFail(path: String): NetworkInputStream {
        val outcome = NetworkInputStream.open(
            url = server.url(path).toString(),
            client = client,
            midStreamReconnectBackoffMs = 50L,
        )
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        return (outcome as StreamOpenOutcome.Success).stream
    }

    /** Reads until EOF or failure, returning everything delivered. */
    private fun readAll(stream: NetworkInputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(7) // deliberately odd chunk size — crosses the break point
        while (true) {
            val n = stream.read(buf, 0, buf.size)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun `mid-body break heals transparently -- Range re-open at the delivered offset, byte-identical body`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV" // 32 bytes; truncation delivers 16
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    // Fixed-length body, socket cut halfway — the client's next
                    // read of the truncated remainder throws IOException
                    // ("unexpected end of stream").
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    // Reconnect: honor the Range header from the recorded offset.
                    // Carries an ETag the OPEN response never supplied — the
                    // validator gate must stay disarmed (nothing captured at
                    // open to compare against) and the heal must proceed.
                    val range = request.getHeader("Range")
                    val offset = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("ETag", "\"late-arriving\"")
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val delivered = readAll(stream)
        stream.close()

        assertEquals("byte-identical continuity across the break (WL-21)", body, String(delivered))
        // First request (initial GET) + exactly one successful reconnect.
        assertEquals(2, server.requestCount)
        server.takeRequest() // initial GET
        val reconnect = server.takeRequest()
        assertEquals(
            "reconnect must re-open at the delivered-byte offset",
            "bytes=16-",
            reconnect.getHeader("Range"),
        )
    }

    @Test
    fun `exhausted reconnect attempts propagate IOException after exactly N extra requests`() {
        val body = "0123456789ABCDEF" // 16 bytes; truncation delivers 8
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    // Every reconnect attempt is refused.
                    MockResponse().setResponseCode(500)
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        try {
            readAll(stream)
            fail("Expected IOException after reconnect exhaustion")
        } catch (expected: IOException) {
            // The MOST RECENT attempt's failure propagates (still IOException —
            // the AVIO bridge maps it to EIO exactly as before), and the
            // ORIGINAL read failure rides along as a suppressed exception so
            // the log trail keeps both truths.
            val suppressed = expected.suppressed
            assertTrue(
                "exhaustion must attach the original failure as suppressed",
                suppressed.isNotEmpty() && suppressed[0] is IOException,
            )
            assertTrue(
                "suppressed original must be distinct from the propagated failure",
                suppressed[0] !== expected,
            )
        } finally {
            stream.close()
        }

        assertEquals(
            "initial GET + exactly MID_STREAM_RECONNECT_ATTEMPTS reconnect attempts",
            1 + NetworkInputStream.MID_STREAM_RECONNECT_ATTEMPTS,
            server.requestCount,
        )
    }

    @Test
    fun `close suppresses reconnection -- no ghost requests after teardown`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("0123456789ABCDEF")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val stream = openOrFail("/stream.flac")
        // Drain what arrives, then close BEFORE the truncated remainder is read.
        val buf = ByteArray(8)
        var n = stream.read(buf, 0, buf.size)
        while (n > 0 && n < 8) n += stream.read(buf, n, buf.size - n)
        stream.close()

        try {
            // Post-close read on the cancelled call: must throw (or EOF) WITHOUT
            // attempting any reconnect HTTP request.
            val r = stream.read(buf, 0, buf.size)
            assertTrue("post-close read must not deliver data", r <= 0)
        } catch (_: IOException) {
            // Equally lawful per the InputStream close contract.
        }

        assertEquals("teardown must not spawn reconnect requests", 1, server.requestCount)
    }

    @Test
    fun `reconnect honors a prior seek offset -- position tracks seeks, not just delivered bytes`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV" // 32 bytes
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                val idx = calls.getAndIncrement()
                val range = request.getHeader("Range")
                return when {
                    idx == 0 -> MockResponse().setResponseCode(200).setBody(body)
                    idx == 1 -> {
                        // The caller's seek: honor it, then cut mid-body.
                        val offset = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
                        MockResponse()
                            .setResponseCode(206)
                            .setBody(body.substring(offset))
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    }
                    else -> {
                        val offset = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
                        MockResponse().setResponseCode(206).setBody(body.substring(offset))
                    }
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        stream.seek(16L) // post-seek body is body[16..31] (16 bytes); cut delivers 8
        val delivered = readAll(stream)
        stream.close()

        assertEquals(
            "post-seek continuity: the reconnect must resume inside the seeked region",
            body.substring(16),
            String(delivered),
        )
        server.takeRequest() // initial GET
        server.takeRequest() // the seek's Range GET (bytes=16-)
        val reconnect = server.takeRequest()
        assertEquals(
            "reconnect offset = seek offset + bytes delivered since the seek",
            "bytes=24-",
            reconnect.getHeader("Range"),
        )
    }

    // -----------------------------------------------------------------------
    // Reconnect-hardening wave
    // -----------------------------------------------------------------------

    /**
     * Reads until EOF or failure, collecting delivered bytes into [out] and
     * RETURNING (not throwing) the terminating [IOException] — lets abort tests
     * assert both the failure AND that no post-abort bytes were spliced.
     */
    private fun readCollecting(
        stream: NetworkInputStream,
        out: java.io.ByteArrayOutputStream,
    ): IOException? {
        val buf = ByteArray(7)
        while (true) {
            val n = try {
                stream.read(buf, 0, buf.size)
            } catch (e: IOException) {
                return e
            }
            if (n < 0) return null
            out.write(buf, 0, n)
        }
    }

    @Test
    fun `close racing a reconnect attempt's request phase unblocks the reader promptly -- pendingCall cancel`() {
        val body = "0123456789ABCDEF" // truncation delivers 8
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    // Reconnect attempt: server sits on the response headers far
                    // longer than the reader should ever be stranded post-close.
                    MockResponse()
                        .setResponseCode(206)
                        .setHeadersDelay(8, TimeUnit.SECONDS)
                        .setBody(body.substring(8))
                }
            }
        }
        // Long transport timeouts on purpose: the test must prove the CANCEL
        // (not a timeout) is what unblocks the reader.
        val slowClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val outcome = NetworkInputStream.open(
            url = server.url("/stream.flac").toString(),
            client = slowClient,
            midStreamReconnectBackoffMs = 50L,
        )
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // Drain the pre-break prefix so the next read hits the break + reconnect.
        val buf = ByteArray(8)
        var got = 0
        while (got < 8) {
            val n = stream.read(buf, got, 8 - got)
            if (n < 0) break
            got += n
        }

        val closer = Thread {
            Thread.sleep(600)
            stream.close()
        }.also { it.start() }

        val startNs = System.nanoTime()
        try {
            val r = stream.read(buf, 0, buf.size)
            fail("Expected IOException out of the cancelled reconnect, got $r")
        } catch (_: IOException) {
            // Expected: close() cancelled the pending reconnect Call.
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        closer.join()

        assertTrue(
            "reader must unblock promptly on close ($elapsedMs ms) — a stranded " +
                "request phase would sit until the 10s transport timeout",
            elapsedMs < 3_000L,
        )
    }

    @Test
    fun `latched range-unsupported skips reconnection entirely -- original failure surfaces, zero reconnect requests`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV" // 32 bytes
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    // Seek response: HTTP 200 ignoring the Range header — latches
                    // rangeUnsupported — then cut mid-body (delivers 16 of 32).
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        stream.seek(8L) // 200 fallback: latches the flag, discards 8 of the 16 delivered
        assertTrue("seek must have latched rangeUnsupported", stream.rangeUnsupported)

        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue("the mid-body break must surface as IOException", failure != null)
        assertEquals(
            "only the bytes delivered before the break — no doomed re-send-and-discard",
            body.substring(8, 16),
            String(out.toByteArray()),
        )
        assertEquals(
            "initial GET + the seek only — ZERO reconnect requests against a " +
                "latched range-unsupported server",
            2,
            server.requestCount,
        )
    }

    @Test
    fun `matching validators permit the heal -- ETag and Last-Modified agree with open`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        val etag = "\"v1\""
        val lastModified = "Wed, 21 Oct 2015 07:28:00 GMT"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("ETag", etag)
                        .setHeader("Last-Modified", lastModified)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("ETag", etag)
                        .setHeader("Last-Modified", lastModified)
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val delivered = readAll(stream)
        stream.close()

        assertEquals("matching validators must not impede the heal", body, String(delivered))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `changed ETag aborts the reconnect -- typed failure, no splice, no further attempts`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("ETag", "\"v1\"")
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("ETag", "\"v2\"") // resource changed under us
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue("changed resource must surface as IOException", failure != null)
        assertEquals(
            "NO bytes from the changed resource may be spliced into the decode",
            body.substring(0, 16),
            String(out.toByteArray()),
        )
        assertEquals(
            "a validator mismatch aborts the retry loop outright — exactly one " +
                "reconnect attempt, not the full budget",
            2,
            server.requestCount,
        )
    }

    @Test
    fun `changed Last-Modified aborts the reconnect`() {
        val body = "0123456789ABCDEF"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Last-Modified", "Wed, 21 Oct 2015 07:28:00 GMT")
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Last-Modified", "Thu, 22 Oct 2015 09:00:00 GMT")
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue(failure != null)
        assertEquals(body.substring(0, 8), String(out.toByteArray()))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `reconnect response omitting an open-time validator counts as mismatch -- strict identity`() {
        val body = "0123456789ABCDEF"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("ETag", "\"v1\"")
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    // Same server suddenly serving WITHOUT the validator it
                    // supplied at open — evidence of a different serving path.
                    MockResponse()
                        .setResponseCode(206)
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue(failure != null)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `user seek is not validator-gated -- changed ETag on a seek still succeeds (scope-bound this pass)`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("ETag", "\"v1\"")
                        .setBody(body)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("ETag", "\"v2\"")
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        stream.seek(16L) // user-attributable action: no identity gate this pass
        val delivered = readAll(stream)
        stream.close()

        assertEquals(body.substring(16), String(delivered))
        assertEquals(2, server.requestCount)
    }
}
