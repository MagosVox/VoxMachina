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
 * Risen Wire robustness wave — Content-Range verification (R-3 + R-11).
 *
 * RFC 7233 §4.2: every 206 carries `Content-Range: bytes S-E/T`. Before this
 * wave, a 206 was installed with `position = byteOffset` asserted and the
 * header never read — a server that CLAMPED the start while answering 206 put
 * silently wrong bytes under the decode.
 *
 * **Invariants under test:**
 * 1. Seek: a 206 whose Content-Range start diverges from the requested offset
 *    throws [IOException] — the honest refusal the AVIO bridge maps to -1.
 * 2. Seek: a correct Content-Range passes transparently.
 * 3. Seek: an ABSENT Content-Range is accepted with a log (documented
 *    permissive choice — the lie is only detectable when the header exists;
 *    validator-less embedded servers must not be punished).
 * 4. Reconnect: a clamped-start 206 aborts the retry loop outright
 *    (ResourceChangedException-class) — no splice, no further attempts, the
 *    ORIGINAL failure surfaces.
 * 5. Reconnect (R-11): a Content-Range complete-length diverging from the
 *    open-time Content-Length aborts identically — a shorter changed resource
 *    must not masquerade as early EOF.
 * 6. Reconnect: a correct Content-Range (start and total both matching) heals.
 */
class NetworkInputStreamContentRangeTest {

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

    /** Reads until EOF or failure, collecting bytes; returns the failure or null. */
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

    // -----------------------------------------------------------------------
    // Seek path (R-3)
    // -----------------------------------------------------------------------

    @Test
    fun `seek 206 with clamped Content-Range start is refused with IOException`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV" // 32 bytes
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    // Server answers 206 but CLAMPED the start to 0 — its own
                    // header confesses the lie the positional assert would hide.
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-31/32")
                        .setBody(body)
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        try {
            stream.seek(16L)
            fail("Expected IOException for the clamped Content-Range")
        } catch (e: IOException) {
            assertTrue(
                "refusal must name Content-Range, got: ${e.message}",
                e.message!!.contains("Content-Range"),
            )
        } finally {
            stream.close()
        }
    }

    @Test
    fun `seek 206 with correct Content-Range passes transparently`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 16-31/32")
                        .setBody(body.substring(16))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        stream.seek(16L)
        val out = java.io.ByteArrayOutputStream()
        assertTrue(readCollecting(stream, out) == null)
        stream.close()

        assertEquals(body.substring(16), String(out.toByteArray()))
    }

    @Test
    fun `seek 206 without Content-Range is accepted -- documented permissive choice`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    MockResponse().setResponseCode(206).setBody(body.substring(16))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        stream.seek(16L)
        val out = java.io.ByteArrayOutputStream()
        assertTrue(readCollecting(stream, out) == null)
        stream.close()

        assertEquals(body.substring(16), String(out.toByteArray()))
    }

    // -----------------------------------------------------------------------
    // Reconnect path (R-3 + R-11)
    // -----------------------------------------------------------------------

    @Test
    fun `reconnect 206 with clamped Content-Range aborts -- no splice, no further attempts`() {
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
                    // Reconnect answered 206 from byte 0 — clamped start.
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-15/16")
                        .setBody(body)
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue("mispositioned reconnect must surface as IOException", failure != null)
        assertEquals(
            "NO mispositioned bytes may be spliced into the decode",
            body.substring(0, 8),
            String(out.toByteArray()),
        )
        assertEquals(
            "a positional mismatch aborts the retry loop outright — exactly one " +
                "reconnect attempt, not the full budget",
            2,
            server.requestCount,
        )
    }

    @Test
    fun `reconnect 206 with changed complete-length aborts -- R-11 total check`() {
        val body = "0123456789ABCDEF" // open Content-Length = 16
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    // Correct start, but the resource SHRANK to 12 bytes under us —
                    // an early EOF from this body would be a silent truncation.
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 8-11/12")
                        .setBody(body.substring(8, 12))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue("changed resource length must surface as IOException", failure != null)
        assertEquals(body.substring(0, 8), String(out.toByteArray()))
        assertEquals("length mismatch aborts outright", 2, server.requestCount)
    }

    @Test
    fun `reconnect 206 with correct Content-Range and matching total heals`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV" // 32 bytes; truncation delivers 16
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $offset-31/32")
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        assertTrue(readCollecting(stream, out) == null)
        stream.close()

        assertEquals("byte-identical continuity (WL-21)", body, String(out.toByteArray()))
        assertEquals(2, server.requestCount)
    }

    // -----------------------------------------------------------------------
    // Walked Seam G7 (P2-6) — reconnect container-identity guard
    // -----------------------------------------------------------------------

    /**
     * A reconnect that answers with a DIFFERENT container Content-Type than the one
     * witnessed at open (FLAC opened → MP3 spliced on the Range retry) must be refused,
     * even though its Content-Range is positionally correct — no cross-container splice
     * into an ongoing decode.
     */
    @Test
    fun `reconnect with a different container Content-Type is refused -- no cross-container splice`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV" // 32 bytes; disconnect delivers 16
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/flac")
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Type", "audio/mpeg") // container SWAP on the retry
                        .setHeader("Content-Range", "bytes $offset-31/32")
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue("a container change under reconnect must surface as IOException", failure != null)
        assertEquals("only the pre-disconnect bytes are delivered, no splice", body.substring(0, 16), String(out.toByteArray()))
        assertEquals(2, server.requestCount)
    }

    /**
     * Fail-open (§7): a reconnect that ERASES the type to `application/octet-stream` proceeds —
     * absence of evidence is not evidence of a splice (parity with the open-path octet carve).
     */
    @Test
    fun `reconnect with octet-stream Content-Type proceeds -- fail-open carve`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/flac")
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Type", "application/octet-stream")
                        .setHeader("Content-Range", "bytes $offset-31/32")
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        assertTrue("octet-stream reconnect must not be refused", readCollecting(stream, out) == null)
        stream.close()
        assertEquals(body, String(out.toByteArray()))
        assertEquals(2, server.requestCount)
    }

    /**
     * Fail-open (§7): a reconnect that omits `Content-Type` entirely proceeds — there is
     * nothing to compare, an honest residual, not a guarantee.
     */
    @Test
    fun `reconnect with absent Content-Type proceeds -- fail-open`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/flac")
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    val offset = request.getHeader("Range")!!
                        .removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $offset-31/32")
                        .setBody(body.substring(offset))
                }
            }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        assertTrue("absent-Content-Type reconnect must not be refused", readCollecting(stream, out) == null)
        stream.close()
        assertEquals(body, String(out.toByteArray()))
        assertEquals(2, server.requestCount)
    }
}
