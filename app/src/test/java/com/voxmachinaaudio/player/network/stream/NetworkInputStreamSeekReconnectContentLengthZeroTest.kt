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
 * [NetworkInputStream]'s seek/reconnect-side `Content-Length: 0` typed
 * refusal — Native Tongues G2 Gate B cure (Noosphericus P1 / Scrutator).
 * [open]'s own `Content-Length: 0` refusal
 * ([NetworkInputStreamContentLengthTest]) covers the INITIAL connection; this
 * suite covers the sibling seam every seek and mid-stream reconnect swap
 * shares ([NetworkInputStream.refuseIfContentLengthZero]) — a 206 or
 * range-unsupported 200 fallback that declares an empty body must fail
 * typed, never install as a body whose first [NetworkInputStream.read]
 * silently returns `-1` as if the resource genuinely ended there.
 *
 * Mirrors [NetworkInputStreamContentRangeTest]'s own dispatcher-driven
 * two-phase idiom (a real 200 for [NetworkInputStream.open], then a
 * pathological second response for the seek/reconnect under test).
 */
class NetworkInputStreamSeekReconnectContentLengthZeroTest {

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

    private fun readCollecting(stream: NetworkInputStream, out: java.io.ByteArrayOutputStream): IOException? {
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
    // Seek path
    // -----------------------------------------------------------------------

    @Test
    fun `seek answered with 206 and Content-Length 0 fails typed, not silent EOF`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 16-31/32")
                        .setHeader("Content-Length", "0")
                        .setBody("")
                }
        }

        val stream = openOrFail("/stream.flac")
        try {
            stream.seek(16L)
            fail("Expected IOException for a Content-Length: 0 206 response")
        } catch (e: IOException) {
            assertTrue(
                "refusal must name Content-Length, got: ${e.message}",
                e.message!!.contains("Content-Length"),
            )
        } finally {
            stream.close()
        }
    }

    @Test
    fun `seek answered with 200-fallback and Content-Length 0 fails typed, not silent EOF`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    // Range-unsupported fallback — server ignores Range and answers
                    // 200, but ALSO declares zero length.
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Length", "0")
                        .setBody("")
                }
        }

        val stream = openOrFail("/stream.flac")
        try {
            stream.seek(16L)
            fail("Expected IOException for a Content-Length: 0 200-fallback response")
        } catch (e: IOException) {
            assertTrue(
                "refusal must name Content-Length, got: ${e.message}",
                e.message!!.contains("Content-Length"),
            )
        } finally {
            stream.close()
        }
    }

    @Test
    fun `seek 206 with a normal non-zero Content-Length is unaffected`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 16-31/32")
                        .setBody(body.substring(16))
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
    fun `seek 206 with a chunked (absent Content-Length) body is unaffected`() {
        val body = "0123456789ABCDEFGHIJKLMNOPQRSTUV"
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(body)
                } else {
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 16-31/32")
                        .setChunkedBody(body.substring(16), 4)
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
    // Reconnect path
    // -----------------------------------------------------------------------

    @Test
    fun `reconnect answered with Content-Length 0 aborts -- no splice, no further attempts`() {
        val body = "0123456789ABCDEF" // 16 bytes; truncation delivers 8
        server.dispatcher = object : Dispatcher() {
            val calls = AtomicInteger(0)
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(body)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 8-15/16")
                        .setHeader("Content-Length", "0")
                        .setBody("")
                }
        }

        val stream = openOrFail("/stream.flac")
        val out = java.io.ByteArrayOutputStream()
        val failure = readCollecting(stream, out)
        stream.close()

        assertTrue("a Content-Length: 0 reconnect swap must surface as IOException", failure != null)
        assertEquals(body.substring(0, 8), String(out.toByteArray()))
        assertEquals(
            "an empty-body reconnect aborts the retry loop outright — exactly one " +
                "reconnect attempt, not the full budget",
            2,
            server.requestCount,
        )
    }
}
